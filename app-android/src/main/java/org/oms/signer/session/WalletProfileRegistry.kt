package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.bindings.PublicWalletAccount
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal enum class WalletProfileKind { SingleSig, MultiSig }

internal sealed interface WalletSignerBinding {
    data class BoundCard(val cardIdentityPublicKeyHex: String, val cardModel: CardModel) : WalletSignerBinding
    data object SeedOnDemand : WalletSignerBinding
}

internal data class WalletProfile(
    val profileId: UUID,
    val name: String,
    val account: PublicWalletAccount,
    val signerBinding: WalletSignerBinding,
    val createdAt: Long,
) {
    val kind get() = if (account.accountType == AccountType.P2WSH) WalletProfileKind.MultiSig else WalletProfileKind.SingleSig
    val scriptType get() = account.accountType
}

internal interface WalletProfileFile {
    fun present(): Boolean
    fun read(): ByteArray?
    fun beginWrite(rebuild: Boolean)
    fun replaceAndReadBack(bytes: ByteArray): ByteArray
    fun commit()
}

internal interface WalletProfileCrypto {
    fun hasKeys(): Boolean
    fun open(bytes: ByteArray): ByteArray
    fun seal(plaintext: ByteArray, newKeys: Boolean): ByteArray
}

internal class WalletProfileAuthException(val result: DeviceAuthResult) : Exception()

/** One owner in the public process. A successful prompt authorizes exactly one operation. */
internal class WalletProfileRegistry(
    private val file: WalletProfileFile,
    private val crypto: WalletProfileCrypto,
    private val authenticator: DeviceAuthenticator,
    private val isRegistered: (WalletSignerBinding.BoundCard) -> Boolean,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    suspend fun needsUnlock(): Boolean = withContext(io) { mutex.withLock { file.present() } }

    suspend fun unlock(): List<WalletProfile> = authenticate("解锁钱包档案") {
        checkNotNull(load())
    }

    suspend fun enable(): List<WalletProfile> = update("启用工作台解锁") { it }

    /** Add only after the user confirms the actual backend account and any multisig policy. */
    suspend fun add(profile: WalletProfile): List<WalletProfile> = update("保存钱包档案") { profiles ->
        (profile.signerBinding as? WalletSignerBinding.BoundCard)?.let { check(isRegistered(it)) }
        profiles + profile
    }

    suspend fun rename(id: UUID, name: String): List<WalletProfile> = edit(id, "重命名钱包档案") {
        it.copy(name = name)
    }

    /** The host must obtain user confirmation of the new complete policy first. */
    suspend fun updateMultisigDescriptor(id: UUID, descriptor: String): List<WalletProfile> =
        edit(id, "更新多签配置") {
            check(it.kind == WalletProfileKind.MultiSig)
            it.copy(account = it.account.copy(multisigDescriptor = descriptor))
        }

    suspend fun delete(id: UUID): List<WalletProfile> = update("删除钱包档案") { profiles ->
        check(profiles.any { it.profileId == id })
        profiles.filterNot { it.profileId == id }
    }

    /** The host must show a separate destructive confirmation before calling this. */
    suspend fun rebuild(): List<WalletProfile> = authenticate("清空并重建钱包档案库") {
        save(emptyList(), newKeys = true, rebuild = true, beforeWrite = it)
        emptyList()
    }

    private suspend fun edit(id: UUID, title: String, change: (WalletProfile) -> WalletProfile): List<WalletProfile> =
        update(title) { profiles ->
            check(profiles.any { it.profileId == id })
            profiles.map { if (it.profileId == id) change(it) else it }
        }

    private suspend fun update(
        title: String,
        change: (List<WalletProfile>) -> List<WalletProfile>,
    ): List<WalletProfile> = authenticate(title) { beforeWrite ->
        val previous = load()
        val next = change(previous.orEmpty())
        save(next, newKeys = previous == null, rebuild = false, beforeWrite = beforeWrite)
        next
    }

    private fun load(): List<WalletProfile>? {
        val bytes = file.read()
        if (bytes == null) {
            check(!file.present() && !crypto.hasKeys())
            return null
        }
        return decodeProfiles(crypto.open(bytes)).also(::validateProfiles)
    }

    private fun save(
        profiles: List<WalletProfile>,
        newKeys: Boolean,
        rebuild: Boolean,
        beforeWrite: () -> Unit,
    ) {
        validateProfiles(profiles)
        val plaintext = encodeProfiles(profiles)
        val bytes = if (newKeys) {
            beforeWrite()
            // A key replacement counts as a write even if the file has not changed yet.
            file.beginWrite(rebuild)
            crypto.seal(plaintext, newKeys = true)
        } else {
            val encrypted = crypto.seal(plaintext, newKeys = false)
            beforeWrite()
            file.beginWrite(rebuild = false)
            encrypted
        }
        val readBack = file.replaceAndReadBack(bytes)
        check(bytes.contentEquals(readBack))
        check(decodeProfiles(crypto.open(readBack)) == profiles)
        file.commit()
    }

    private suspend fun <T> authenticate(title: String, action: (() -> Unit) -> T): T = mutex.withLock {
        val result = suspendCancellableCoroutine { continuation ->
            val delivered = AtomicBoolean()
            authenticator.authenticate(title, "请使用系统锁屏凭据确认。") { result ->
                if (delivered.compareAndSet(false, true)) continuation.resume(result)
            }
        }
        if (result != DeviceAuthResult.AUTHENTICATED) throw WalletProfileAuthException(result)
        withContext(io) {
            val context = currentCoroutineContext()
            action { context.ensureActive() }
        }
    }
}

private const val MAX_PROFILES = 256

private fun validateProfiles(profiles: List<WalletProfile>) {
    check(profiles.size <= MAX_PROFILES)
    check(profiles.map { it.profileId }.toSet().size == profiles.size)
    for (profile in profiles) {
        val name = profile.name
        check(name.length <= 64 && name.codePointCount(0, name.length) in 1..32 && name.isNotBlank())
        check(name.codePoints().allMatch { !Character.isISOControl(it) && it !in 0xD800..0xDFFF })
        check(profile.createdAt >= 0)
        val binding = profile.signerBinding
        if (binding is WalletSignerBinding.BoundCard) {
            check(binding.cardIdentityPublicKeyHex.matches(Regex("0[23][0-9a-fA-F]{64}")))
        }
        PublicWallet.restore(profile.account).close()
    }
}

private fun encodeProfiles(profiles: List<WalletProfile>): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        out.writeInt(profiles.size)
        for (profile in profiles) {
            out.writeLong(profile.profileId.mostSignificantBits)
            out.writeLong(profile.profileId.leastSignificantBits)
            out.writeUTF(profile.name)
            out.writeUTF(profile.account.network.name)
            out.writeUTF(profile.scriptType.name)
            out.writeUTF(profile.account.derivationPath)
            out.writeUTF(profile.account.masterFingerprint)
            out.writeUTF(profile.account.accountXpub)
            out.writeUTF(profile.account.multisigDescriptor.orEmpty())
            when (val binding = profile.signerBinding) {
                WalletSignerBinding.SeedOnDemand -> out.writeBoolean(false)
                is WalletSignerBinding.BoundCard -> {
                    out.writeBoolean(true)
                    out.writeUTF(binding.cardIdentityPublicKeyHex)
                    out.writeUTF(binding.cardModel.name)
                }
            }
            out.writeLong(profile.createdAt)
        }
    }
    return bytes.toByteArray()
}

private fun decodeProfiles(bytes: ByteArray): List<WalletProfile> =
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val count = input.readInt()
        check(count in 0..MAX_PROFILES)
        List(count) {
            val id = UUID(input.readLong(), input.readLong())
            val name = input.readUTF()
            val account = PublicWalletAccount(
                AppNetwork.valueOf(input.readUTF()),
                AccountType.valueOf(input.readUTF()),
                input.readUTF(),
                input.readUTF(),
                input.readUTF(),
                input.readUTF().ifEmpty { null },
            )
            val binding = when (input.readUnsignedByte()) {
                0 -> WalletSignerBinding.SeedOnDemand
                1 -> WalletSignerBinding.BoundCard(input.readUTF(), CardModel.valueOf(input.readUTF()))
                else -> error("Unknown wallet signer binding")
            }
            WalletProfile(id, name, account, binding, input.readLong())
        }.also { check(input.read() == -1) }
    }
