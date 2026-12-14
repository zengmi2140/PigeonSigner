package org.oms.signer.session

import org.oms.signer.R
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
import java.io.InvalidObjectException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal enum class WalletProfileKind { SingleSig, MultiSig }

internal data class WalletSignerBinding(
    val cardIdentityPublicKeyHex: String,
    val cardModel: CardModel,
)

sealed interface GuardedCardWriteResult {
    data object Committed : GuardedCardWriteResult
    data class Blocked(val wallets: List<LinkedWalletSummary>) : GuardedCardWriteResult
    data class Unavailable(val reason: String) : GuardedCardWriteResult
    data object WriteFailed : GuardedCardWriteResult
}

internal data class WalletProfile(
    val profileId: UUID,
    val name: String,
    val account: PublicWalletAccount,
    val signerBinding: WalletSignerBinding,
    val createdAt: Long,
    val colorSlot: Int = 0,
) {
    val kind get() = if (account.accountType == AccountType.P2WSH) WalletProfileKind.MultiSig else WalletProfileKind.SingleSig
    val scriptType get() = account.accountType
    val pendingMultisig get() = kind == WalletProfileKind.MultiSig && account.multisigDescriptor == null
}

internal interface WalletProfileFile {
    fun present(): Boolean
    fun read(): ByteArray?
    fun beginWrite(rebuild: Boolean)
    fun replaceAndReadBack(bytes: ByteArray): ByteArray
    fun commit()
    fun replaceProtection(bytes: ByteArray, verify: (ByteArray) -> Unit) {
        beginWrite(rebuild = false)
        verify(replaceAndReadBack(bytes))
        commit()
    }
}

internal interface WalletProfileCrypto {
    fun isProtected(bytes: ByteArray): Boolean
    fun hasKeys(): Boolean
    fun open(bytes: ByteArray): ByteArray
    fun openInSession(bytes: ByteArray): ByteArray
    fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean): ByteArray
    fun lock()
    fun sealProtection(plaintext: ByteArray, protected: Boolean): ByteArray =
        seal(plaintext, protected, newKeys = true)
    fun retireInactive(protected: Boolean) = Unit
}

internal class WalletProfileAuthException(val result: DeviceAuthResult) : Exception()
internal class WalletProfileConflictException(message: String) : Exception(message)

internal data class WalletProfileOpenResult(
    val profiles: List<WalletProfile>,
    val passwordProtectionEnabled: Boolean,
)

/** One owner in the public process. Cold start unlocks protected stores once per foreground session. */
internal class WalletProfileRegistry(
    private val text: (Int) -> String,
    private val file: WalletProfileFile,
    private val crypto: WalletProfileCrypto,
    private val authenticator: DeviceAuthenticator,
    private val isRegistered: (WalletSignerBinding) -> Boolean,
    private val preferenceProtected: () -> Boolean = { false },
    private val setPreferenceProtected: (Boolean) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cardProtection: CardRegistryProtection? = null,
) {
    private val mutex = Mutex()

    suspend fun openIfUnprotected(): WalletProfileOpenResult? = withContext(io) {
        mutex.withLock {
            val bytes = file.read()
            if (bytes == null) {
                check(!file.present() && !crypto.hasKeys())
                if (preferenceProtected()) return@withContext null
                cardProtection?.activate(false)
                WalletProfileOpenResult(emptyList(), passwordProtectionEnabled = false)
            } else {
                val protectedOnDisk = crypto.isProtected(bytes)
                if (protectedOnDisk) {
                    setPreferenceProtected(true)
                    return@withContext null
                }
                val profiles = decodeProfiles(crypto.open(bytes)).also(::validateProfiles)
                activateProtection(false)
                setPreferenceProtected(false)
                WalletProfileOpenResult(profiles, passwordProtectionEnabled = false)
            }
        }
    }

    suspend fun unlock(): WalletProfileOpenResult = authenticate(text(R.string.common_unlock)) { beforeWrite ->
        val loaded = load()
        if (loaded == null) {
            check(preferenceProtected())
            save(emptyList(), protected = true, newKeys = true, rebuild = false, beforeWrite = beforeWrite)
            activateProtection(true)
            setPreferenceProtected(true)
            WalletProfileOpenResult(emptyList(), passwordProtectionEnabled = true)
        } else {
            val (profiles, bytes) = loaded
            val protectedOnDisk = crypto.isProtected(bytes)
            // Transparently migrate legacy OMSW\x01 to OMSW\x02\x01 wrapped session key format.
            if (WalletProfileEnvelope.isLegacyV1(bytes)) {
                save(profiles, protected = true, newKeys = true, rebuild = false, beforeWrite = beforeWrite)
            }
            activateProtection(protectedOnDisk)
            setPreferenceProtected(protectedOnDisk)
            WalletProfileOpenResult(profiles, passwordProtectionEnabled = protectedOnDisk)
        }
    }

    suspend fun setPasswordProtection(enabled: Boolean): WalletProfileOpenResult =
        authenticate(if (enabled) text(R.string.common_enable_protection) else text(R.string.common_disable_protection)) { beforeWrite ->
            val loaded = load()
            val current = loaded?.first.orEmpty()
            if (cardProtection == null) {
                save(current, protected = enabled, newKeys = true, rebuild = false, beforeWrite = beforeWrite)
            } else {
                // The committed wallet envelope selects the matching card store.
                if (loaded == null) save(current, protected = false, newKeys = true, rebuild = false, beforeWrite = beforeWrite)
                try {
                    beforeWrite()
                    cardProtection.stage(enabled)
                    val bytes = crypto.sealProtection(encodeProfiles(current), enabled)
                    beforeWrite()
                    file.replaceProtection(bytes) { readBack ->
                        check(bytes.contentEquals(readBack))
                        check(decodeProfiles(crypto.open(readBack)) == current)
                    }
                    activateProtection(enabled)
                    cardProtection.verifyActive()
                } catch (error: Exception) {
                    lock()
                    throw error
                }
            }
            setPreferenceProtected(enabled)
            if (!enabled) crypto.lock()
            WalletProfileOpenResult(current, passwordProtectionEnabled = enabled)
        }

    /** Add only after the user confirms the actual backend account and any multisig policy. */
    suspend fun add(profile: WalletProfile): List<WalletProfile> = updateWithoutAuth { profiles ->
        check(isRegistered(profile.signerBinding))
        profiles + profile.copy(colorSlot = nextColor(profiles))
    }

    suspend fun reorder(network: AppNetwork, orderedIds: List<UUID>): List<WalletProfile> {
        val ids = orderedIds.toList()
        return updateWithoutAuth { profiles ->
            val selected = profiles.filter { it.account.network == network }.associateBy { it.profileId }
            if (ids.size != selected.size || ids.toSet() != selected.keys) {
                throw WalletProfileConflictException(text(R.string.common_reorder_error))
            }
            val ordered = ids.iterator()
            profiles.map { if (it.account.network == network) selected.getValue(ordered.next()) else it }
        }
    }

    suspend fun associatedWallets(binding: WalletSignerBinding): List<WalletProfile> = withContext(io) {
        mutex.withLock {
            check(isRegistered(binding)) { "Card identity has changed" }
            load(crypto::openInSession)?.first.orEmpty().filter {
                it.signerBinding.cardModel == binding.cardModel &&
                    it.signerBinding.cardIdentityPublicKeyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
            }
        }
    }

    suspend fun withUnlinkedCardsWriteGuard(
        bindings: List<WalletSignerBinding>,
        isOpenCheck: () -> Boolean = { true },
        writeAction: () -> Unit,
    ): GuardedCardWriteResult = withContext(io) {
        mutex.withLock {
            if (!isOpenCheck()) {
                return@withLock GuardedCardWriteResult.Unavailable(text(R.string.common_unlock_linked))
            }
            val profiles = try {
                load(crypto::openInSession)?.first.orEmpty()
            } catch (_: Exception) {
                return@withLock GuardedCardWriteResult.Unavailable(text(R.string.common_unlock_linked))
            }
            for (binding in bindings) {
                val registered = runCatching { isRegistered(binding) }.getOrDefault(false)
                if (!registered) {
                    return@withLock GuardedCardWriteResult.Unavailable(text(R.string.common_card_changed))
                }
                val matched = profiles.filter {
                    it.signerBinding.cardModel == binding.cardModel &&
                        it.signerBinding.cardIdentityPublicKeyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
                }.map {
                    LinkedWalletSummary(
                        profileId = it.profileId,
                        name = it.name,
                        network = it.account.network,
                        accountType = it.scriptType,
                        derivationPath = it.account.derivationPath,
                        pendingMultisig = it.pendingMultisig,
                    )
                }
                if (matched.isNotEmpty()) {
                    return@withLock GuardedCardWriteResult.Blocked(matched)
                }
            }
            try {
                writeAction()
                GuardedCardWriteResult.Committed
            } catch (_: Exception) {
                GuardedCardWriteResult.WriteFailed
            }
        }
    }

    suspend fun rename(id: UUID, name: String): List<WalletProfile> = editWithoutAuth(id) {
        it.copy(name = name)
    }

    /** Applies the confirmed policy only to the original pending profile. */
    suspend fun updateMultisigDescriptor(id: UUID, descriptor: String): List<WalletProfile> =
        updateWithoutAuth { profiles ->
            val target = profiles.singleOrNull { it.profileId == id && it.pendingMultisig }
                ?: throw WalletProfileConflictException(text(R.string.common_removed))
            val configured = withValidatedMultisigDescriptor(target, descriptor)
            profiles.map { if (it.profileId == id) configured else it }
        }

    /** Reuses the registered public account while leaving the original complete profile untouched. */
    suspend fun reuseMultisigPolicy(
        source: WalletProfile,
        newId: UUID,
        descriptor: String,
        createdAt: Long,
    ): List<WalletProfile> = updateWithoutAuth { profiles ->
        val current = profiles.singleOrNull { it.profileId == source.profileId }
        if (current == null || current.account != source.account || current.signerBinding != source.signerBinding ||
            current.kind != WalletProfileKind.MultiSig || current.pendingMultisig || !isRegistered(current.signerBinding)
        ) throw WalletProfileConflictException(text(R.string.common_source_changed))
        val configured = withValidatedMultisigDescriptor(current, descriptor)
        if (profiles.any { it.profileId == newId ||
                (it.account == configured.account && it.signerBinding == configured.signerBinding) }) {
            throw WalletProfileConflictException(text(R.string.common_duplicate))
        }
        if (profiles.size >= MAX_PROFILES) throw WalletProfileConflictException(text(R.string.common_full))
        val names = profiles.map { it.name.trim() }.toSet()
        val prefix = text(R.string.common_multisig_wallet)
        val name = generateSequence(1) { it + 1 }.map { "$prefix #$it" }.first { it !in names }
        profiles + configured.copy(
            profileId = newId,
            name = name,
            createdAt = createdAt,
            colorSlot = nextColor(profiles, current.colorSlot),
        )
    }

    private fun withValidatedMultisigDescriptor(profile: WalletProfile, descriptor: String): WalletProfile {
        val candidate = profile.copy(account = profile.account.copy(multisigDescriptor = descriptor))
        if (descriptor.length !in 1..MAX_ENROLLMENT_POLICY ||
            !runCatching { PublicWallet.restore(candidate.account).use { } }.isSuccess) {
            throw WalletProfileConflictException(text(R.string.common_policy_mismatch))
        }
        return candidate
    }

    private fun nextColor(profiles: List<WalletProfile>, exclude: Int? = null): Int {
        val slot = (0 until WALLET_COLORS).firstOrNull { candidate -> profiles.none { it.colorSlot == candidate } }
            ?: (profiles.size % WALLET_COLORS)
        return if (slot == exclude) (slot + 1) % WALLET_COLORS else slot
    }

    suspend fun delete(id: UUID): List<WalletProfile> = updateWithoutAuth { profiles ->
        check(profiles.any { it.profileId == id })
        profiles.filterNot { it.profileId == id }
    }

    /** The host must show a separate destructive confirmation before calling this. */
    suspend fun rebuild(): WalletProfileOpenResult {
        if (cardProtection != null && (preferenceProtected() || withContext(io) { cardProtection.hasProtectedData() })) {
            return authenticate(text(R.string.common_rebuild_profiles)) { rebuildProfiles(true, it) }
        }
        return withContext(io) {
            mutex.withLock {
                val context = currentCoroutineContext()
                rebuildProfiles(false) { context.ensureActive() }
            }
        }
    }

    private fun rebuildProfiles(protected: Boolean, beforeWrite: () -> Unit): WalletProfileOpenResult {
        crypto.lock()
        save(emptyList(), protected = protected, newKeys = true, rebuild = true, beforeWrite = beforeWrite)
        activateProtection(protected)
        setPreferenceProtected(protected)
        return WalletProfileOpenResult(emptyList(), passwordProtectionEnabled = protected)
    }

    fun lock() {
        crypto.lock()
        cardProtection?.lock()
    }

    fun resumeProtectedSession(): WalletProfileOpenResult {
        try {
            val (profiles, bytes) = checkNotNull(load())
            check(crypto.isProtected(bytes))
            activateProtection(true)
            cardProtection?.checkAvailable()
            return WalletProfileOpenResult(profiles, passwordProtectionEnabled = true)
        } catch (error: Exception) {
            lock()
            throw error
        }
    }

    private fun activateProtection(protected: Boolean) {
        if (cardProtection != null) {
            cardProtection.activate(protected)
            crypto.retireInactive(protected)
        }
    }

    private suspend fun editWithoutAuth(id: UUID, change: (WalletProfile) -> WalletProfile): List<WalletProfile> =
        updateWithoutAuth { profiles ->
            check(profiles.any { it.profileId == id })
            profiles.map { if (it.profileId == id) change(it) else it }
        }

    private suspend fun updateWithoutAuth(
        change: (List<WalletProfile>) -> List<WalletProfile>,
    ): List<WalletProfile> = withContext(io) {
        mutex.withLock {
            val context = currentCoroutineContext()
            val loaded = load(crypto::openInSession)
            val previous = loaded?.first
            val protected = loaded?.second?.let(crypto::isProtected) ?: preferenceProtected()
            val next = change(previous.orEmpty())
            save(next, protected = protected, newKeys = previous == null, rebuild = false) {
                context.ensureActive()
            }
            next
        }
    }

    private fun load(open: (ByteArray) -> ByteArray = crypto::open): Pair<List<WalletProfile>, ByteArray>? {
        val bytes = file.read()
        if (bytes == null) {
            check(!file.present() && !crypto.hasKeys())
            return null
        }
        return decodeProfiles(open(bytes)).also(::validateProfiles) to bytes
    }

    private fun save(
        profiles: List<WalletProfile>,
        protected: Boolean,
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
            crypto.seal(plaintext, protected = protected, newKeys = true)
        } else {
            val encrypted = crypto.seal(plaintext, protected = protected, newKeys = false)
            beforeWrite()
            file.beginWrite(rebuild = false)
            encrypted
        }
        val readBack = file.replaceAndReadBack(bytes)
        check(bytes.contentEquals(readBack))
        check(decodeProfiles(crypto.openInSession(readBack)) == profiles)
        file.commit()
    }

    private suspend fun <T> authenticate(title: String, action: (() -> Unit) -> T): T = mutex.withLock {
        val result = suspendCancellableCoroutine { continuation ->
            val delivered = AtomicBoolean()
            authenticator.authenticate(title, text(R.string.common_auth_prompt)) { result ->
                if (delivered.compareAndSet(false, true)) continuation.resume(result)
            }
        }
        if (result != DeviceAuthResult.AUTHENTICATED) throw WalletProfileAuthException(result)
        withContext(io) {
            val context = currentCoroutineContext()
            try {
                context.ensureActive()
                action { context.ensureActive() }.also { context.ensureActive() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                lock()
                throw cancelled
            }
        }
    }
}

private const val PAYLOAD_MARKER = -1
private const val PAYLOAD_VERSION = 1
private const val WALLET_COLORS = 6
private const val MAX_PROFILES = 256

private fun validateProfiles(profiles: List<WalletProfile>) {
    check(profiles.size <= MAX_PROFILES)
    check(profiles.map { it.profileId }.toSet().size == profiles.size)
    for (profile in profiles) {
        check(profile.colorSlot in 0 until WALLET_COLORS)
        check(validWalletName(profile.name))
        check(profile.signerBinding.cardIdentityPublicKeyHex.matches(Regex("0[23][0-9a-fA-F]{64}")))
        PublicWallet.restore(profile.account).close()
    }
}

private fun encodeProfiles(profiles: List<WalletProfile>): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        out.writeInt(PAYLOAD_MARKER)
        out.writeByte(PAYLOAD_VERSION)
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
            val binding = profile.signerBinding
            out.writeByte(1)
            out.writeUTF(binding.cardIdentityPublicKeyHex)
            out.writeUTF(binding.cardModel.name)
            out.writeLong(profile.createdAt)
            out.writeInt(profile.colorSlot)
        }
    }
    return bytes.toByteArray()
}

private fun decodeProfiles(bytes: ByteArray): List<WalletProfile> =
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val header = input.readInt()
        val count = if (header == PAYLOAD_MARKER) {
            check(input.readUnsignedByte() == PAYLOAD_VERSION) { "Unknown wallet payload version" }
            input.readInt()
        } else header
        check(count in 0..MAX_PROFILES)
        List(count) { index ->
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
            val tag = input.readUnsignedByte()
            if (tag != 1) throw InvalidObjectException("Unsupported signer binding")
            val binding = WalletSignerBinding(input.readUTF(), CardModel.valueOf(input.readUTF()))
            val createdAt = input.readLong()
            val slot = if (header == PAYLOAD_MARKER) input.readInt() else index % WALLET_COLORS
            WalletProfile(id, name, account, binding, createdAt, slot)
        }.also { check(input.read() == -1) }
    }
