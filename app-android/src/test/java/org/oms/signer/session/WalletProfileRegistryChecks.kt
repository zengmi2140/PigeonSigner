package org.oms.signer.session

import org.oms.signer.i18n.chineseString
import org.oms.signer.i18n.englishString
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.hdkeyCbor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.inspectMultisig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

private class ProfileFile : WalletProfileFile {
    var bytes: ByteArray? = null
    var pending = false
    var provisioned = false
    var afterCommit: () -> Unit = {}
    var corruptReadBack = false
    var failWrite = false
    var corruptProtectionReadBack = false
    var failProtectionCommit = false
    var failAfterProtectionCommit = false
    var reads = 0
    var writes = 0
    override fun present(): Boolean = provisioned || pending || bytes != null
    override fun read(): ByteArray? {
        reads++
        check(!pending)
        return bytes?.copyOf()
    }
    override fun beginWrite(rebuild: Boolean) {
        check(!pending || rebuild)
        pending = true
        provisioned = true
    }
    override fun replaceAndReadBack(bytes: ByteArray): ByteArray {
        if (failWrite) throw IOException()
        writes++
        this.bytes = bytes.copyOf()
        return if (corruptReadBack) bytes + 0 else bytes.copyOf()
    }
    override fun commit() {
        check(pending)
        pending = false
        afterCommit()
    }
    override fun replaceProtection(bytes: ByteArray, verify: (ByteArray) -> Unit) {
        verify(if (corruptProtectionReadBack) bytes + 0 else bytes.copyOf())
        if (failProtectionCommit) throw IOException()
        this.bytes = bytes.copyOf()
        if (failAfterProtectionCommit) throw IOException()
    }
}

private class ProfileCrypto : WalletProfileCrypto {
    var openCalls = 0
    var keyChecks = 0
    var openAes: SecretKey? = null
    var openMac: SecretKey? = null
    var legacyAes: SecretKey? = null
    var legacyMac: SecretKey? = null
    var kek: SecretKey? = null
    var dek: ByteArray? = null
    var mak: ByteArray? = null
    var wrappedBlock: ByteArray? = null
    override fun isProtected(bytes: ByteArray): Boolean = WalletProfileEnvelope.isProtected(bytes)
    override fun hasKeys(): Boolean {
        keyChecks++
        return openAes != null || openMac != null || kek != null || legacyAes != null
    }
    override fun open(bytes: ByteArray): ByteArray {
        openCalls++
        return when {
            WalletProfileEnvelope.isV2Open(bytes) ->
                WalletProfileEnvelope.openV2Open(bytes, checkNotNull(openAes), checkNotNull(openMac))
            WalletProfileEnvelope.isV2Protected(bytes) -> {
                val opened = WalletProfileEnvelope.openV2Protected(bytes, checkNotNull(kek))
                dek = opened.dek
                mak = opened.mak
                wrappedBlock = opened.wrappedBlock
                opened.plaintext
            }
            WalletProfileEnvelope.isLegacyV1(bytes) ->
                WalletProfileEnvelope.openLegacyV1(bytes, checkNotNull(legacyAes), checkNotNull(legacyMac))
            else -> error("Unknown wallet profile header")
        }
    }
    override fun openInSession(bytes: ByteArray): ByteArray {
        check(!isProtected(bytes) || (WalletProfileEnvelope.isV2Protected(bytes) && wrappedBlock != null))
        return open(bytes)
    }
    override fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean): ByteArray {
        return if (protected) {
            if (newKeys || dek == null || mak == null || wrappedBlock == null) {
                if (newKeys || kek == null) {
                    kek = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                }
                val newDek = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                val newMak = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                val sealed = WalletProfileEnvelope.sealV2ProtectedNew(plaintext, checkNotNull(kek), newDek, newMak)
                dek = newDek
                mak = newMak
                wrappedBlock = sealed.wrappedBlock
                sealed.bytes
            } else {
                WalletProfileEnvelope.sealV2ProtectedReuse(plaintext, checkNotNull(dek), checkNotNull(mak), checkNotNull(wrappedBlock))
            }
        } else {
            if (newKeys || openAes == null || openMac == null) {
                openAes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                openMac = KeyGenerator.getInstance("HmacSHA256").apply { init(256) }.generateKey()
            }
            WalletProfileEnvelope.sealV2Open(plaintext, checkNotNull(openAes), checkNotNull(openMac))
        }
    }
    fun sealLegacyV1(plaintext: ByteArray): ByteArray {
        legacyAes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        legacyMac = KeyGenerator.getInstance("HmacSHA256").apply { init(256) }.generateKey()
        return WalletProfileEnvelope.sealLegacyV1(plaintext, checkNotNull(legacyAes), checkNotNull(legacyMac))
    }
    override fun lock() {
        dek?.fill(0)
        dek = null
        mak?.fill(0)
        mak = null
        wrappedBlock?.fill(0)
        wrappedBlock = null
    }

    override fun retireInactive(protected: Boolean) {
        if (protected) {
            openAes = null
            openMac = null
        } else kek = null
    }
}

private class ProfileAuth : DeviceAuthenticator {
    var result = DeviceAuthResult.AUTHENTICATED
    var requested = 0
    var defer = false
    var callback: ((DeviceAuthResult) -> Unit)? = null
    override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) {
        requested++
        if (defer) callback = onResult else onResult(result)
    }
}

private val card = WalletSignerBinding(
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
    CardModel.SATOCHIP_V0_16,
)
private val signet = PublicWalletAccount(
    AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
    "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S",
    null,
)

private fun multisigPolicy(file: String): String =
    checkNotNull(Regex(""""policy": "(wsh\([^"]+)"""").find(File("../test-vectors/psbt/$file").readText()))
        .groupValues[1]

private fun profile(name: String, account: PublicWalletAccount, binding: WalletSignerBinding = card) =
    WalletProfile(UUID.randomUUID(), name, account, binding, 1_000_000L)

private suspend inline fun <reified T : Throwable> expectFailure(noinline operation: suspend () -> Any?) {
    val error = runCatching { operation() }.exceptionOrNull()
    check(error is T) { "Expected ${T::class.simpleName}, got ${error?.javaClass}" }
}

private suspend fun checkSharedProtection() {
    val walletFile = ProfileFile()
    val walletCrypto = ProfileCrypto()
    val auth = ProfileAuth()
    val openFile = MemoryRegistryFile()
    val lockedFile = MemoryRegistryFile()
    val openCards = EncryptedCardIdentityStorage(openFile, TestCardIdentityCrypto())
    val lockedCards = EncryptedCardIdentityStorage(lockedFile, TestCardIdentityCrypto())
    var preference = false
    val cards = CardRegistryProtection(openCards, lockedCards, { openFile.bytes = null }, { lockedFile.bytes = null }, {})
    val registry = CardIdentityRegistry(cards)
    val wallets = WalletProfileRegistry(::chineseString,
        walletFile, walletCrypto, auth, { it == card },
        preferenceProtected = { preference },
        setPreferenceProtected = { preference = it },
        cardProtection = cards,
    )
    check(wallets.openIfUnprotected()?.profiles?.isEmpty() == true)
    check(registry.readAll().isEmpty())
    wallets.setPasswordProtection(true)
    check(lockedCards.read()!!.contentEquals(byteArrayOf(4, 0, 0)))
    wallets.setPasswordProtection(false)
    check(openCards.read()!!.contentEquals(byteArrayOf(4, 0, 0)))
    val fixtures = File("../test-vectors/android-registry")
    openCards.reset(File(fixtures, "card-two.bin").readBytes())
    val previousCards = registry.readAll()
    check(previousCards.size == 2)
    val remembered = previousCards.first()
    val label = remembered.label
    walletFile.bytes = walletCrypto.seal(File(fixtures, "wallet-mixed.bin").readBytes(), false, true)
    val saved = checkNotNull(wallets.openIfUnprotected()).profiles
    check(saved.map { it.colorSlot } == listOf(0, 1, 2))

    walletFile.corruptProtectionReadBack = true
    expectFailure<Exception> { wallets.setPasswordProtection(true) }
    walletFile.corruptProtectionReadBack = false
    check(checkNotNull(wallets.openIfUnprotected()).profiles == saved && !preference)
    check(registry.readAll().map { it.colorSlot } == listOf(0, 1))

    walletFile.failProtectionCommit = true
    expectFailure<IOException> { wallets.setPasswordProtection(true) }
    check(!preference && !walletFile.pending && WalletProfileEnvelope.isV2Open(checkNotNull(walletFile.bytes)))
    check(runCatching { registry.readAll() }.isFailure)
    walletFile.failProtectionCommit = false
    check(wallets.openIfUnprotected()?.profiles == saved)
    check(registry.readAll().first().label == label && lockedFile.bytes == null)

    walletFile.failAfterProtectionCommit = true
    expectFailure<IOException> { wallets.setPasswordProtection(true) }
    check(!preference && WalletProfileEnvelope.isV2Protected(checkNotNull(walletFile.bytes)))
    check(openFile.bytes != null && lockedFile.bytes != null)
    check(wallets.openIfUnprotected() == null)
    walletFile.failAfterProtectionCommit = false
    check(wallets.unlock().profiles == saved)
    check(auth.requested == 6 && preference && openFile.bytes == null && walletCrypto.openAes == null)
    check(registry.readAll().first().label == label && lockedFile.bytes != null)
    registry.rename(remembered.key, remembered.model, "加密卡片")
    check(auth.requested == 6)
    wallets.lock()
    check(wallets.openIfUnprotected() == null)
    check(runCatching { registry.readAll() }.isFailure)
    check(runCatching { registry.reset() }.isFailure)
    auth.result = DeviceAuthResult.CANCELLED
    expectFailure<WalletProfileAuthException> { wallets.unlock() }
    check(runCatching { registry.readAll() }.isFailure)
    auth.result = DeviceAuthResult.AUTHENTICATED
    check(wallets.unlock().profiles == saved)
    check(auth.requested == 8 && registry.readAll().first().label == "加密卡片")

    walletFile.failProtectionCommit = true
    expectFailure<IOException> { wallets.setPasswordProtection(false) }
    check(preference && WalletProfileEnvelope.isV2Protected(checkNotNull(walletFile.bytes)))
    check(runCatching { registry.readAll() }.isFailure)
    walletFile.failProtectionCommit = false
    check(wallets.unlock().profiles == saved)
    check(openFile.bytes == null && registry.readAll().first().label == "加密卡片")
    wallets.setPasswordProtection(false)
    check(!preference && lockedFile.bytes == null && registry.readAll().first().label == "加密卡片")

    val validCards = checkNotNull(openFile.bytes).copyOf()
    openFile.bytes = byteArrayOf(1, 2, 3)
    check(wallets.openIfUnprotected()?.profiles == saved)
    check(runCatching { registry.readAll() }.isFailure)
    openFile.bytes = validCards
    check(registry.readAll().first().label == "加密卡片")
    openFile.bytes = byteArrayOf(1, 2, 3)
    check(runCatching { registry.readAll() }.isFailure)
    registry.reset()
    check(registry.readAll().isEmpty() && wallets.openIfUnprotected()?.profiles == saved)
}

private fun taggedProfilePayload(profile: WalletProfile, tag: Int): ByteArray {
    val bytes = java.io.ByteArrayOutputStream()
    java.io.DataOutputStream(bytes).use { out ->
        out.writeInt(1)
        out.writeLong(profile.profileId.mostSignificantBits)
        out.writeLong(profile.profileId.leastSignificantBits)
        out.writeUTF(profile.name)
        out.writeUTF(profile.account.network.name)
        out.writeUTF(profile.account.accountType.name)
        out.writeUTF(profile.account.derivationPath)
        out.writeUTF(profile.account.masterFingerprint)
        out.writeUTF(profile.account.accountXpub)
        out.writeUTF(profile.account.multisigDescriptor.orEmpty())
        out.writeByte(tag)
        if (tag == 1) {
            out.writeUTF(profile.signerBinding.cardIdentityPublicKeyHex)
            out.writeUTF(profile.signerBinding.cardModel.name)
        }
        out.writeLong(profile.createdAt)
    }
    return bytes.toByteArray()
}

private suspend fun checkLegacyOrdering() {
    val file = ProfileFile()
    val crypto = ProfileCrypto()
    var registered = true
    val registry = WalletProfileRegistry(::chineseString, file, crypto, ProfileAuth(), { registered })
    val startup = WalletProfileStartup(registry)
    val fixtures = File("../test-vectors/android-registry")
    val mixed = File(fixtures, "wallet-mixed.bin").readBytes()
    val empty = File(fixtures, "wallet-empty.bin").readBytes()
    for (protected in listOf(false, true)) {
        file.bytes = crypto.seal(empty, protected, true)
        check(registry.unlock().profiles.isEmpty())
        file.bytes = crypto.seal(mixed, protected, false)
        val old = registry.unlock().profiles
        check(old.map { it.colorSlot } == listOf(0, 1, 2))
        val ids = old.map { it.profileId }
        val before = file.writes
        for (bad in listOf(ids, ids.take(1), listOf(ids[0], ids[0]), listOf(ids[0], UUID.randomUUID()))) {
            expectFailure<Exception> { registry.reorder(AppNetwork.SIGNET, bad) }
        }
        check(file.writes == before && crypto.open(file.bytes!!).contentEquals(mixed))
        val sorted = registry.reorder(AppNetwork.SIGNET, listOf(ids[2], ids[0]))
        check(sorted == listOf(old[2], old[1], old[0]) && file.writes == before + 1)
        check(registry.unlock().profiles == sorted)
        val current = crypto.open(file.bytes!!)
        for (bad in listOf(current.copyOf().apply { this[4] = 2 }, current.copyOf().apply { this[lastIndex] = 6 },
            current.copyOf(current.size - 1), current + 0, mixed + 0, mixed.copyOf(mixed.size - 1))) {
            file.bytes = crypto.seal(bad, protected, false)
            expectFailure<Exception> { registry.unlock() }
        }
    }
    val maxRecords = java.io.ByteArrayOutputStream().also { buffer ->
        java.io.DataOutputStream(buffer).use { out ->
            out.writeInt(256)
            repeat(256) { index ->
                val legacy = taggedProfilePayload(profile("W".repeat(32), signet).copy(profileId = UUID(0, index.toLong())), 1)
                out.write(legacy, 4, legacy.size - 4)
            }
        }
    }.toByteArray()
    file.bytes = crypto.seal(maxRecords, false, true)
    val full = registry.unlock().profiles
    check(full.map { it.colorSlot } == List(256) { it % 6 })
    expectFailure<Exception> { registry.add(profile("extra", signet)) }
    val reversed = registry.reorder(AppNetwork.SIGNET, full.map { it.profileId }.reversed())
    check(registry.unlock().profiles == reversed && reversed == full.reversed())
    file.bytes = crypto.seal(mixed, false, true)
    startup.checkPresence()
    check(startup.associatedWallets(card).map { it.account.network } ==
        listOf(AppNetwork.SIGNET, AppNetwork.BITCOIN, AppNetwork.SIGNET))
    val valid = file.bytes!!
    file.bytes = valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
    expectFailure<Exception> { startup.associatedWallets(card) }
    file.bytes = valid
    check(startup.associatedWallets(card.copy(cardModel = CardModel.KEYCARD4)).isEmpty())
    registered = false
    expectFailure<Exception> { startup.associatedWallets(card) }
    registered = true
    repeat(4) { startup.add(profile("new", signet)) }
    check(startup.state.value.profiles.map { it.colorSlot } == listOf(0, 1, 2, 3, 4, 5, 0))
    startup.delete(startup.state.value.profiles[1].profileId)
    startup.add(profile("reuse", signet))
    check(registry.unlock().profiles.map { it.colorSlot } == listOf(0, 2, 3, 4, 5, 0, 1))
    startup.setPasswordProtection(true)
    startup.relock()
    expectFailure<Exception> { startup.associatedWallets(card) }
    expectFailure<Exception> { registry.associatedWallets(card) }
    expectFailure<Exception> { registry.reorder(AppNetwork.SIGNET, emptyList()) }
    startup.unlock()
    val ids = startup.state.value.profiles.filter { it.account.network == AppNetwork.SIGNET }.map { it.profileId }
    file.afterCommit = startup::relock
    startup.reorder(AppNetwork.SIGNET, ids.reversed())
    check(startup.state.value.stage == WalletProfileStage.Locked && startup.state.value.profiles.isEmpty())
    file.afterCommit = {}
    startup.unlock()
    check(startup.state.value.profiles.filter { it.account.network == AppNetwork.SIGNET }.map { it.profileId } == ids.reversed())
    file.corruptReadBack = true
    expectFailure<Exception> { startup.reorder(AppNetwork.SIGNET, ids.reversed()) }
    check(file.pending && startup.state.value.stage == WalletProfileStage.Failed)

}

private suspend fun checkLanguageSwitch(
    completionFile: ProfileFile,
    completionCrypto: ProfileCrypto,
    first: WalletProfile,
    completed: WalletProfile,
) {
    val englishRegistry = WalletProfileRegistry(::englishString, completionFile, completionCrypto, ProfileAuth(), { true })
    val englishProfiles = checkNotNull(englishRegistry.openIfUnprotected()).profiles
    check(englishProfiles == listOf(first, completed))
    for ((originalProfile, translatedProfile) in listOf(first, completed).zip(englishProfiles)) {
        PublicWallet.restore(originalProfile.account).use { before ->
            PublicWallet.restore(translatedProfile.account).use { after ->
                for (chain in listOf(AddressChain.RECEIVE, AddressChain.CHANGE)) {
                    check(before.address(chain, 0u) == after.address(chain, 0u))
                }
                val source = before.exportAccount()
                val restored = after.exportAccount()
                check(source.text == restored.text)
                check(accountCbor(source).contentEquals(accountCbor(restored)))
                check(hdkeyCbor(source).contentEquals(hdkeyCbor(restored)))
            }
        }
    }
}

fun main() {
    runBlocking {
        checkSharedProtection()
    var preferenceProtected = false
    val file = ProfileFile()
    val crypto = ProfileCrypto()
    val auth = ProfileAuth()
    val registry = WalletProfileRegistry(::chineseString,
        file,
        crypto,
        auth,
        { it == card },
        preferenceProtected = { preferenceProtected },
        setPreferenceProtected = { preferenceProtected = it },
    )
    val first = profile("日常", signet)
    val original = multisigPolicy("multisig-sparrow.json")
    val alternate = multisigPolicy("multisig-core.json")
    check(alternate != original)
    val multisig = profile("金库", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WSH, "m/48h/1h/0h/2h", "73C5DA0A",
        original.substringAfter("73c5da0a/48h/1h/0h/2h]").substringBefore("/"), original,
    ))

    val completionFile = ProfileFile()
    val completionCrypto = ProfileCrypto()
    fun reopenCompletion() = WalletProfileRegistry(::chineseString, completionFile, completionCrypto, ProfileAuth(), { true })
    val completion = reopenCompletion()
    completion.add(first)
    val pending = multisig.copy(account = multisig.account.copy(multisigDescriptor = null))
    check(completion.add(pending).last() == pending.copy(colorSlot = 1))
    val reopenedPending = reopenCompletion()
    check(reopenedPending.openIfUnprotected()?.profiles?.last() == pending.copy(colorSlot = 1))
    expectFailure<WalletProfileConflictException> { reopenedPending.updateMultisigDescriptor(pending.profileId, "wsh(invalid)") }
    val completed = multisig.copy(colorSlot = 1)
    check(reopenedPending.updateMultisigDescriptor(pending.profileId, original).last() == completed)
    val reopenedComplete = reopenCompletion()
    check(reopenedComplete.openIfUnprotected()?.profiles == listOf(first, completed))
    checkLanguageSwitch(completionFile, completionCrypto, first, completed)
    val writesBeforeConflict = completionFile.writes
    expectFailure<WalletProfileConflictException> { reopenedComplete.updateMultisigDescriptor(pending.profileId, alternate) }
    expectFailure<WalletProfileConflictException> { reopenedComplete.updateMultisigDescriptor(UUID.randomUUID(), alternate) }
    expectFailure<WalletProfileConflictException> { reopenedComplete.reuseMultisigPolicy(completed, UUID.randomUUID(), original, 2) }
    check(completionFile.writes == writesBeforeConflict)
    val reusedId = UUID.randomUUID()
    val reusedProfiles = reopenedComplete.reuseMultisigPolicy(completed, reusedId, alternate, 2)
    val reused = reusedProfiles.last()
    check(reusedProfiles.dropLast(1) == listOf(first, completed))
    check(reused.profileId == reusedId && reused.profileId != completed.profileId)
    check(reused.name != completed.name && reused.colorSlot != completed.colorSlot)
    check(reused.account.multisigDescriptor == alternate && reused.signerBinding == completed.signerBinding)
    expectFailure<WalletProfileConflictException> { reopenedComplete.reuseMultisigPolicy(completed, UUID.randomUUID(), alternate, 3) }
    check(reopenCompletion().openIfUnprotected()?.profiles == reusedProfiles)

    val inspected = inspectMultisig(AppNetwork.SIGNET, original, byteArrayOf())
    val mainnet = PublicWalletAccount(
        AppNetwork.BITCOIN, AccountType.P2WPKH, "m/84h/0h/0h", "73C5DA0A",
        org.oms.signer.bindings.CardInitBackupEntry().use { entry ->
            repeat(11) { entry.pushWord(0u) }
            entry.pushWord(3u)
            entry.finishWords()
            entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u).use { material ->
                material.account().accountXpub
            }
        },
        null,
    )
    checkLegacyOrdering()
    check(inspected.matchProfiles(AppNetwork.SIGNET, listOf(first, multisig)) == listOf(multisig))
    check(inspected.matchProfiles(AppNetwork.BITCOIN, listOf(multisig)).isEmpty())
    check(inspected.matchProfiles(AppNetwork.SIGNET, listOf(multisig.copy(
        account = multisig.account.copy(accountXpub = first.account.accountXpub),
    ))).isEmpty())
    check(inspected.bind(multisig).validate(AppNetwork.SIGNET))
    check(!WalletEnrollmentResult(signet, card, initializedCard = true).validate(AppNetwork.BITCOIN))
    var enrollmentPref = false
    val enrollmentStorage = ProfileFile()
    val enrollmentCrypto = ProfileCrypto()
    val enrollmentAuth = ProfileAuth()
    val enrollmentRegistry = WalletProfileStartup(WalletProfileRegistry(::chineseString,
        enrollmentStorage,
        enrollmentCrypto,
        enrollmentAuth,
        { it == card },
        preferenceProtected = { enrollmentPref },
        setPreferenceProtected = { enrollmentPref = it },
    ))
    enrollmentRegistry.checkPresence()
    check(enrollmentRegistry.state.value.stage == WalletProfileStage.Open && !enrollmentRegistry.state.value.passwordProtectionEnabled)
    check(enrollmentAuth.requested == 0)
    enrollmentRegistry.add(profile("主网", mainnet))
    enrollmentRegistry.add(first)
    enrollmentRegistry.add(multisig)
    check(enrollmentAuth.requested == 0)
    check(enrollmentRegistry.state.value.profiles.filter { it.signerBinding == card }.map { it.account.network }.toSet() ==
        setOf(AppNetwork.BITCOIN, AppNetwork.SIGNET))
    check(enrollmentRegistry.state.value.profiles.count { it.signerBinding == card } == 3)
    enrollmentRegistry.setPasswordProtection(true)
    check(enrollmentAuth.requested == 1 && enrollmentPref && enrollmentRegistry.state.value.passwordProtectionEnabled)
    // Legacy tag == 1 payload reads cleanly and re-encrypts with tag == 1 preserved.
    val legacyTag1Bytes = taggedProfilePayload(first, tag = 1)
    enrollmentStorage.bytes = enrollmentCrypto.seal(legacyTag1Bytes, protected = true, newKeys = false)
    enrollmentRegistry.relock()
    enrollmentRegistry.unlock()
    check(enrollmentRegistry.state.value.stage == WalletProfileStage.Open &&
        enrollmentRegistry.state.value.profiles == listOf(first))
    enrollmentRegistry.rename(first.profileId, "兼容旧档案")
    val reencryptedPlaintext = enrollmentCrypto.open(checkNotNull(enrollmentStorage.bytes))
    check(reencryptedPlaintext.size == legacyTag1Bytes.size + 9 + ("兼容旧档案".toByteArray().size - first.name.toByteArray().size))
    java.io.DataInputStream(java.io.ByteArrayInputStream(reencryptedPlaintext)).use { input ->
        check(input.readInt() == -1 && input.readUnsignedByte() == 1)
        check(input.readInt() == 1)
        input.readLong(); input.readLong()
        check(input.readUTF() == "兼容旧档案")
        repeat(6) { input.readUTF() }
        check(input.readUnsignedByte() == 1)
        check(input.readUTF() == card.cardIdentityPublicKeyHex)
        check(input.readUTF() == card.cardModel.name)
        input.readLong()
        check(input.readInt() == 0 && input.read() == -1)
    }
    for (badTag in listOf(0, 2, 255)) {
        enrollmentStorage.bytes = enrollmentCrypto.seal(taggedProfilePayload(first, tag = badTag), protected = true, newKeys = false)
        enrollmentRegistry.relock()
        enrollmentRegistry.unlock()
        check(enrollmentRegistry.state.value.stage == WalletProfileStage.Failed) { "unknown tag $badTag must fail closed" }
    }
    enrollmentRegistry.rebuild()
    check(enrollmentRegistry.state.value.stage == WalletProfileStage.Open &&
        enrollmentRegistry.state.value.profiles.isEmpty() &&
        !enrollmentRegistry.state.value.passwordProtectionEnabled && !enrollmentPref)

    // Unprotected cold start opens without device authentication and edits without secondary prompts.
    val fresh = WalletProfileStartup(registry)
    fresh.checkPresence()
    check(fresh.state.value.stage == WalletProfileStage.Open && !fresh.state.value.passwordProtectionEnabled)
    check(file.reads == 1 && crypto.openCalls == 0 && auth.requested == 0)
    check(registry.add(first) == listOf(first))
    check(registry.add(pending) == listOf(first, pending.copy(colorSlot = 1)))
    val renamed = first.copy(name = "常用钱包")
    check(registry.rename(first.profileId, renamed.name) == listOf(renamed, pending.copy(colorSlot = 1)))
    val updated = multisig.copy(colorSlot = 1, account = multisig.account.copy(multisigDescriptor = alternate))
    check(registry.updateMultisigDescriptor(multisig.profileId, alternate) == listOf(renamed, updated))
    check(auth.requested == 0 && !WalletProfileEnvelope.isProtected(checkNotNull(file.bytes)))
    check(!checkNotNull(file.bytes).decodeToString().contains(first.account.accountXpub))
    expectFailure<Exception> { registry.add(renamed) }
    expectFailure<Exception> { registry.add(profile("其他卡", signet, card.copy(cardModel = CardModel.KEYCARD4))) }
    expectFailure<Exception> { registry.updateMultisigDescriptor(multisig.profileId, "wsh(invalid)") }

    // Unprotected cold restart opens cleanly via openIfUnprotected with zero prompts.
    val reopened = WalletProfileStartup(registry)
    reopened.checkPresence()
    check(reopened.state.value.stage == WalletProfileStage.Open && reopened.state.value.profiles == listOf(renamed, updated))
    check(!reopened.state.value.passwordProtectionEnabled && auth.requested == 0)

    // Enable password protection -> migrates store to OMSW\x02\x01 and prompts once.
    reopened.setPasswordProtection(true)
    check(auth.requested == 1 && preferenceProtected && reopened.state.value.passwordProtectionEnabled)
    check(WalletProfileEnvelope.isV2Protected(checkNotNull(file.bytes)))

    // Cancelled auth leaves unlock / toggle unchanged and never reads/writes disk.
    auth.result = DeviceAuthResult.CANCELLED
    val readsBeforeDenial = file.reads
    val writesBeforeDenial = file.writes
    for (operation in listOf<suspend () -> Any?>(
        { registry.unlock() },
        { registry.setPasswordProtection(false) },
    )) {
        expectFailure<WalletProfileAuthException>(operation)
    }
    check(file.writes == writesBeforeDenial && file.reads == readsBeforeDenial)

    // Cancellation during auth prompt drops late callback.
    auth.defer = true
    val late = launch { registry.setPasswordProtection(false) }
    yield()
    val callback = checkNotNull(auth.callback)
    late.cancelAndJoin()
    callback(DeviceAuthResult.AUTHENTICATED)
    check(file.writes == writesBeforeDenial && file.reads == readsBeforeDenial)
    auth.defer = false

    // Protected cold start stays Locked until unlocked, then edits without secondary prompts.
    reopened.relock()
    check(reopened.state.value.stage == WalletProfileStage.Locked && reopened.state.value.profiles.isEmpty())
    check(crypto.dek == null && crypto.mak == null)
    val cold = WalletProfileStartup(registry)
    cold.checkPresence()
    check(cold.state.value.stage == WalletProfileStage.Locked && cold.state.value.passwordProtectionEnabled)
    val promptsBeforeUnlock = auth.requested
    auth.result = DeviceAuthResult.AUTHENTICATED
    cold.unlock()
    check(auth.requested == promptsBeforeUnlock + 1)
    check(cold.state.value.stage == WalletProfileStage.Open && cold.state.value.profiles == listOf(renamed, updated))
    check(crypto.dek != null && crypto.mak != null)

    // Secondary auth is NEVER requested during foreground session edits while protected & unlocked.
    auth.result = DeviceAuthResult.CANCELLED
    cold.rename(updated.profileId, "新名称")
    check(cold.state.value.profiles.single { it.profileId == updated.profileId }.name == "新名称")
    cold.rename(updated.profileId, updated.name)
    expectFailure<WalletProfileConflictException> { cold.updateMultisigDescriptor(updated.profileId, original) }
    check(cold.state.value.stage == WalletProfileStage.Open && cold.state.value.profiles.last() == updated)
    cold.relock()
    check(cold.state.value.stage == WalletProfileStage.Locked && cold.state.value.profiles.isEmpty() && crypto.dek == null)
    auth.result = DeviceAuthResult.AUTHENTICATED
    cold.unlock()
    check(registry.delete(renamed.profileId) == listOf(updated))
    check(registry.delete(updated.profileId).isEmpty())
    check(registry.unlock().profiles.isEmpty())

    // Corrupted DB -> Failed; rebuild clears without auth prompt and returns to unprotected Open.
    cold.relock()
    val untouched = checkNotNull(file.bytes).copyOf()
    file.bytes = untouched.copyOf().also { it[25] = (it[25].toInt() xor 1).toByte() }
    cold.unlock()
    check(cold.state.value.stage == WalletProfileStage.Failed)
    auth.result = DeviceAuthResult.CANCELLED
    cold.rebuild()
    check(cold.state.value.stage == WalletProfileStage.Open &&
        cold.state.value.profiles.isEmpty() &&
        !cold.state.value.passwordProtectionEnabled && !preferenceProtected)
    check(registry.openIfUnprotected()?.profiles?.isEmpty() == true)

    // Legacy OMSW\x01 transparent migration to OMSW\x02\x01 on unlock.
    auth.result = DeviceAuthResult.AUTHENTICATED
    file.failWrite = false
    registry.add(first)
    val payloadBytes = WalletProfileEnvelope.openV2Open(checkNotNull(file.bytes), checkNotNull(crypto.openAes), checkNotNull(crypto.openMac))
    file.bytes = crypto.sealLegacyV1(payloadBytes)
    preferenceProtected = true
    check(WalletProfileEnvelope.isLegacyV1(checkNotNull(file.bytes)) && WalletProfileEnvelope.isProtected(checkNotNull(file.bytes)))
    check(registry.openIfUnprotected() == null)
    val migrated = registry.unlock()
    check(migrated.profiles == listOf(first) && migrated.passwordProtectionEnabled)
    check(WalletProfileEnvelope.isV2Protected(checkNotNull(file.bytes)))

    crypto.kek = null
    expectFailure<Exception> { registry.unlock() }
    registry.rebuild()

    file.bytes = crypto.seal(byteArrayOf(0, 0, 0, 1), protected = true, newKeys = true)
    expectFailure<Exception> { registry.unlock() }
    file.bytes = null
    expectFailure<IllegalStateException> { registry.openIfUnprotected() }
    val freshProtectedOnly = WalletProfileRegistry(::chineseString,
        ProfileFile(),
        ProfileCrypto(),
        auth,
        { it == card },
        preferenceProtected = { true },
    )
    check(freshProtectedOnly.openIfUnprotected() == null)
    registry.rebuild()
    file.failWrite = true
    expectFailure<IOException> { registry.add(first) }
    check(file.pending)
    expectFailure<Exception> { registry.unlock() }
    file.failWrite = false
    check(registry.rebuild().profiles.isEmpty())
    check(!file.pending && registry.openIfUnprotected()?.profiles?.isEmpty() == true)

    val aes = SecretKeySpec(ByteArray(32) { 1 }, "AES")
    val hmac = SecretKeySpec(ByteArray(32) { 2 }, "HmacSHA256")
    val kek = SecretKeySpec(ByteArray(32) { 9 }, "AES")
    val otherAes = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    val payload = byteArrayOf(4, 5, 6)
    val firstOpen = WalletProfileEnvelope.sealV2Open(payload, aes, hmac)
    val secondOpen = WalletProfileEnvelope.sealV2Open(payload, aes, hmac)
    check(WalletProfileEnvelope.isV2Open(firstOpen) && !WalletProfileEnvelope.isProtected(firstOpen))
    check(!firstOpen.contentEquals(secondOpen))
    check(WalletProfileEnvelope.openV2Open(firstOpen, aes, hmac).contentEquals(payload))
    expectFailure<javax.crypto.AEADBadTagException> { WalletProfileEnvelope.openV2Open(firstOpen, otherAes, hmac) }
    val dek = ByteArray(32) { 11 }
    val mak = ByteArray(32) { 12 }
    val protectedSeal = WalletProfileEnvelope.sealV2ProtectedNew(payload, kek, dek, mak)
    check(WalletProfileEnvelope.isV2Protected(protectedSeal.bytes) && WalletProfileEnvelope.isProtected(protectedSeal.bytes))
    val openedProtected = WalletProfileEnvelope.openV2Protected(protectedSeal.bytes, kek)
    check(openedProtected.plaintext.contentEquals(payload))
    val reusedSeal = WalletProfileEnvelope.sealV2ProtectedReuse(payload, openedProtected.dek, openedProtected.mak, openedProtected.wrappedBlock)
    check(WalletProfileEnvelope.openV2Protected(reusedSeal, kek).plaintext.contentEquals(payload))
    expectFailure<javax.crypto.AEADBadTagException> { WalletProfileEnvelope.openV2Protected(protectedSeal.bytes, otherAes) }

    // OMSC\x01 authenticated encryption
    val cardPlaintext = byteArrayOf(3, 0, 1, 2, 3) + ByteArray(33) { 0x11 } + byteArrayOf(1)
    val sealedCard = CardIdentityEnvelope.seal(cardPlaintext, aes, hmac)
    val sealedCard2 = CardIdentityEnvelope.seal(cardPlaintext, aes, hmac)
    check(CardIdentityEnvelope.matches(sealedCard) && !sealedCard.contentEquals(sealedCard2))
    check(CardIdentityEnvelope.open(sealedCard, aes, hmac).contentEquals(cardPlaintext))
    expectFailure<javax.crypto.AEADBadTagException> { CardIdentityEnvelope.open(sealedCard, otherAes, hmac) }
    val tamperedCard = sealedCard.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
    expectFailure<IllegalArgumentException> { CardIdentityEnvelope.open(tamperedCard, aes, hmac) }

    val cardFile = object : RegistryFile {
        var data: ByteArray? = null
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
        override fun reset(bytes: ByteArray) { data = bytes.copyOf() }
    }
    val cardKey = card.cardIdentityPublicKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = CardIdentityRegistry(cardFile, TestCardIdentityCrypto())
    cardRegistry.addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey, "登记卡")
    check(CardIdentityEnvelope.matches(checkNotNull(cardFile.data)))
    check(cardRegistry.readAll().single().label == "登记卡")

    // WalletProfileHostCoordinator first-save prompt, device-lock sheet, and zero-auth enrollment save
    val coordScope = CoroutineScope(SupervisorJob() + checkNotNull(coroutineContext[ContinuationInterceptor]))
    try {
        var coordPref = false
        val coordFile = ProfileFile()
        val coordCrypto = ProfileCrypto()
        val coordAuth = ProfileAuth()
        val coordRegistry = WalletProfileRegistry(::chineseString,
            coordFile,
            coordCrypto,
            coordAuth,
            { true },
            preferenceProtected = { coordPref },
            setPreferenceProtected = { coordPref = it },
        )
        val coordStartup = WalletProfileStartup(coordRegistry)
        coordStartup.checkPresence()
        var firstSavedCalls = 0
        val coordNotices = mutableListOf<String>()
        var requireLockCalls = 0
        val coordinator = org.oms.signer.WalletProfileHostCoordinator(::chineseString,
            startup = coordStartup,
            scope = coordScope,
            cardRegistry = cardRegistry,
            canAccessProfiles = { true },
            isForegroundReady = { true },
            onLaunchSavedWallet = { _, _, _, _ -> },
            onNotice = { coordNotices.add(it) },
            onFirstWalletSaved = { firstSavedCalls++ },
        )
        coordinator.acceptEnrollment(WalletEnrollmentResult(signet, card))
        coordinator.saveEnrollment("第一个钱包", null)
        withTimeout(5000) { while (coordinator.enrollmentSaving || coordStartup.state.value.profiles.isEmpty()) delay(1) }
        check(firstSavedCalls == 1 && coordNotices.isEmpty() && coordAuth.requested == 0)
        coordinator.acceptEnrollment(WalletEnrollmentResult(mainnet, card))
        coordinator.saveEnrollment("第二个钱包", null)
        withTimeout(5000) { while (coordinator.enrollmentSaving || coordStartup.state.value.profiles.size < 2) delay(1) }
        check(firstSavedCalls == 1 && coordNotices.lastOrNull() == "钱包已保存。" && coordAuth.requested == 0)
        val savedSignet = coordStartup.state.value.profiles.first()
        check(!coordinator.requestOpenProfile(savedSignet.profileId, AppNetwork.BITCOIN))
        check(!coordinator.requestOpenProfile(UUID.randomUUID(), AppNetwork.SIGNET))
        check(coordinator.requestOpenProfile(savedSignet.profileId, AppNetwork.SIGNET))
        check(coordinator.requestedProfileId == savedSignet.profileId)
        coordinator.consumeRequestedProfileId()
        check(coordinator.requestedProfileId == null)
        coordinator.togglePasswordProtection(enabled = true, deviceSecure = false) { requireLockCalls++ }
        check(requireLockCalls == 1 && coordAuth.requested == 0 && !coordStartup.state.value.passwordProtectionEnabled)
        coordinator.togglePasswordProtection(enabled = true, deviceSecure = true) { requireLockCalls++ }
        withTimeout(5000) { while (coordinator.passwordToggleBusy || !coordStartup.state.value.passwordProtectionEnabled) delay(1) }
        check(coordAuth.requested == 1 && coordNotices.lastOrNull() == "已开启密码保护。")

        // U3: reorder, pending multisig completion, reuse-new creation, duplicate rejection, and error clearing
        val pendingCoord = pending.copy(profileId = UUID.randomUUID(), name = "待配置多签协调器")
        coordStartup.add(pendingCoord)
        val addedPending = coordStartup.state.value.profiles.single { it.profileId == pendingCoord.profileId }
        val mainnetSecond = mainnet.copy(accountType = AccountType.P2TR, derivationPath = "m/86h/0h/0h")
        coordinator.acceptEnrollment(WalletEnrollmentResult(mainnetSecond, card))
        coordinator.saveEnrollment("主网第二个钱包", null)
        withTimeout(5000) { while (coordinator.enrollmentSaving || coordStartup.state.value.profiles.size < 4) delay(1) }

        val signetBefore = coordStartup.state.value.profiles.filter { it.account.network == AppNetwork.SIGNET }.map { it.profileId }
        val mainnetBefore = coordStartup.state.value.profiles.filter { it.account.network == AppNetwork.BITCOIN }.map { it.profileId }
        check(signetBefore.size == 2 && mainnetBefore.size == 2)
        val authBeforeReorder = coordAuth.requested
        coordinator.reorder(AppNetwork.SIGNET, signetBefore.reversed())
        withTimeout(5000) {
            while (coordinator.profileEditBusy ||
                coordStartup.state.value.profiles.filter { it.account.network == AppNetwork.SIGNET }.map { it.profileId } != signetBefore.reversed()
            ) delay(1)
        }
        check(coordAuth.requested == authBeforeReorder)
        check(coordStartup.state.value.profiles.filter { it.account.network == AppNetwork.BITCOIN }.map { it.profileId } == mainnetBefore)

        coordinator.completeMultisigPolicy(pendingCoord.profileId, original)
        withTimeout(5000) {
            while (coordinator.profileEditBusy ||
                coordStartup.state.value.profiles.single { it.profileId == pendingCoord.profileId }.pendingMultisig
            ) delay(1)
        }
        val completedCoord = coordStartup.state.value.profiles.single { it.profileId == pendingCoord.profileId }
        check(completedCoord.colorSlot == addedPending.colorSlot && completedCoord.account.multisigDescriptor == original)

        val countBeforeReuse = coordStartup.state.value.profiles.size
        coordinator.reuseMultisigPolicy(completedCoord.profileId, alternate)
        withTimeout(5000) {
            while (coordinator.profileEditBusy || coordStartup.state.value.profiles.size <= countBeforeReuse) delay(1)
        }
        val reusedCoord = coordStartup.state.value.profiles.last()
        check(reusedCoord.profileId != completedCoord.profileId && reusedCoord.colorSlot != completedCoord.colorSlot)
        check(reusedCoord.account.multisigDescriptor == alternate && coordinator.requestedProfileId == reusedCoord.profileId)
        coordinator.consumeRequestedProfileId()

        val countBeforeDup = coordStartup.state.value.profiles.size
        coordinator.reuseMultisigPolicy(completedCoord.profileId, alternate)
        withTimeout(5000) { while (coordinator.profileEditBusy || coordinator.profileEditError == null) delay(1) }
        check(coordStartup.state.value.profiles.size == countBeforeDup && coordinator.requestedProfileId == null)
        coordinator.clearProfileEditError()
        check(coordinator.profileEditError == null)
    } finally {
        coordScope.cancel()
    }

    // U3: dual-view reorder math and list item move helpers
    check(org.oms.signer.ui.WALLET_REORDER_LONG_PRESS_MILLIS == 280L)
    check(org.oms.signer.ui.walletReorderTargetIndex(emptyList(), 0, 50f) == 0)
    val evenCenters = listOf(100f, 200f, 300f)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 0, 49f) == 0)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 0, 51f) == 1)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 0, 151f) == 2)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 2, -51f) == 1)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 2, -500f) == 0)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 1, Float.NaN) == 1)
    check(org.oms.signer.ui.walletReorderTargetIndex(evenCenters, 1, Float.POSITIVE_INFINITY) == 1)
    val tallRowCenters = listOf(40f, 150f, 220f)
    check(org.oms.signer.ui.walletReorderTargetIndex(tallRowCenters, 0, 54f) == 0)
    check(org.oms.signer.ui.walletReorderTargetIndex(tallRowCenters, 0, 56f) == 1)
    check(org.oms.signer.ui.moveWalletItem(listOf("a", "b", "c"), 0, 2) == listOf("b", "c", "a"))
    check(org.oms.signer.ui.moveWalletItem(listOf("a", "b", "c"), 2, 0) == listOf("c", "a", "b"))
    check(org.oms.signer.ui.moveWalletItem(listOf("a", "b", "c"), 1, 1) == listOf("a", "b", "c"))
    check(org.oms.signer.ui.moveWalletItem(listOf("a", "b", "c"), 5, 0) == listOf("a", "b", "c"))
    }
    runBlocking { checkAtomicCardWriteGuardAndRelockRecovery(signet) }
}

private suspend fun checkAtomicCardWriteGuardAndRelockRecovery(signet: PublicWalletAccount) {
    // U5 #3 / #5: atomic unlink write guard inside mutex + unprotected & protected relock/recovery.
    val guardHex = card.cardIdentityPublicKeyHex
    val guardKey = guardHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val guardBinding = WalletSignerBinding(guardHex, CardModel.KEYCARD4)
    class PlainCardStore(private val gatedLock: () -> Boolean = { false }) : CardIdentityStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? {
            check(!gatedLock()) { "protected card store locked" }
            return bytes?.copyOf()
        }
        override fun write(payload: ByteArray) {
            check(!gatedLock()) { "protected card store locked" }
            bytes = payload.copyOf()
        }
        override fun reset(payload: ByteArray) {
            check(!gatedLock()) { "protected card store locked" }
            bytes = payload.copyOf()
        }
    }
    var cardProtectedLocked = false
    val openCardStore = PlainCardStore()
    val protectedCardStore = PlainCardStore { cardProtectedLocked }
    val guardCardProtection = CardRegistryProtection(
        openStore = openCardStore,
        protectedStore = protectedCardStore,
        retireOpen = { openCardStore.bytes = null },
        retireProtected = { protectedCardStore.bytes = null },
        lockProtected = { cardProtectedLocked = true },
        protectedKeyExists = { protectedCardStore.bytes != null },
    )
    val guardCardRegistry = CardIdentityRegistry(guardCardProtection, MemorySetupJournal())
    var guardPref = false
    val guardProfileFile = ProfileFile()
    val guardProfileCrypto = ProfileCrypto()
    val guardAuth = ProfileAuth().apply { result = DeviceAuthResult.AUTHENTICATED }
    val guardWalletRegistry = WalletProfileRegistry(::chineseString,
        guardProfileFile,
        guardProfileCrypto,
        object : DeviceAuthenticator {
            override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
                guardAuth.authenticate(title, description) { res ->
                    if (res == DeviceAuthResult.AUTHENTICATED) cardProtectedLocked = false
                    onResult(res)
                }
        },
        isRegistered = { b -> guardCardRegistry.readAll().any { it.model == b.cardModel && it.keyHex == b.cardIdentityPublicKeyHex } },
        preferenceProtected = { guardPref },
        setPreferenceProtected = { guardPref = it },
        cardProtection = guardCardProtection,
    )
    val guardStartup = WalletProfileStartup(guardWalletRegistry)
    guardStartup.checkPresence()
    check(guardStartup.state.value.stage == WalletProfileStage.Open && !guardStartup.state.value.passwordProtectionEnabled)
    guardCardRegistry.addFromBackup(guardKey, CardModel.KEYCARD4, "联动测试卡")

    // Unprotected background relock -> Checking -> checkPresence re-opens both wallet & card stores without prompt.
    val authCallsBeforeUnprotectedRelock = guardAuth.requested
    guardStartup.relock()
    check(guardStartup.state.value.stage == WalletProfileStage.Checking)
    expectFailure<IllegalStateException> { guardCardRegistry.readAll() }
    guardStartup.checkPresence()
    check(guardStartup.state.value.stage == WalletProfileStage.Open && guardAuth.requested == authCallsBeforeUnprotectedRelock)
    check(guardCardRegistry.readAll().single().keyHex == guardHex)

    // Protected relock locks card storage until unlock().
    guardStartup.setPasswordProtection(true)
    guardStartup.relock()
    check(guardStartup.state.value.stage == WalletProfileStage.Locked && cardProtectedLocked)
    expectFailure<Exception> { guardCardRegistry.readAll() }
    check(guardWalletRegistry.withUnlinkedCardsWriteGuard(listOf(guardBinding), isOpenCheck = {
        guardStartup.state.value.stage == WalletProfileStage.Open
    }) { error("must not write while locked") } is GuardedCardWriteResult.Unavailable)
    guardStartup.unlock()
    check(guardStartup.state.value.stage == WalletProfileStage.Open && guardCardRegistry.readAll().single().keyHex == guardHex)

    // Atomic guard blocks delete while a wallet (on any network) is still associated, then commits once removed.
    val linkedProfile = WalletProfile(
        UUID.randomUUID(), "关联测试钱包",
        signet,
        guardBinding, 10L, 0,
    )
    guardStartup.add(linkedProfile)
    var atomicWrites = 0
    val blockedRes = guardWalletRegistry.withUnlinkedCardsWriteGuard(listOf(guardBinding)) {
        atomicWrites++
        guardCardRegistry.delete(guardKey, CardModel.KEYCARD4)
    }
    check(blockedRes is GuardedCardWriteResult.Blocked && blockedRes.wallets.single().profileId == linkedProfile.profileId)
    check(atomicWrites == 0 && guardCardRegistry.readAll().size == 1)

    guardStartup.delete(linkedProfile.profileId)
    val committedRes = guardWalletRegistry.withUnlinkedCardsWriteGuard(listOf(guardBinding)) {
        atomicWrites++
        guardCardRegistry.delete(guardKey, CardModel.KEYCARD4)
    }
    check(committedRes == GuardedCardWriteResult.Committed && atomicWrites == 1 && guardCardRegistry.readAll().isEmpty())

    // Step 2 regression: active :session gateway queries associated wallets + commits unlink write while waitingForSession == true,
    // fails closed once locked/revoked, and allows PROFILE_CARD/PROFILE_CARD_LIMITED UUID returns.
    guardCardRegistry.addFromBackup(guardKey, CardModel.KEYCARD4, "子进程会话卡")
    val sessionLinked = WalletProfile(UUID.randomUUID(), "子进程同网钱包", signet, guardBinding, 20L, 0)
    guardStartup.add(sessionLinked)
    var gatewayUnlocked = true
    val sessionLookup = if (guardStartup.state.value.stage == WalletProfileStage.Open && gatewayUnlocked) {
        AssociatedWalletsLookup.Ready(
            guardWalletRegistry.associatedWallets(guardBinding).map {
                LinkedWalletSummary(it.profileId, it.name, it.account.network, it.scriptType, it.account.derivationPath, it.pendingMultisig)
            },
        )
    } else {
        AssociatedWalletsLookup.Unavailable("locked")
    }
    check(sessionLookup is AssociatedWalletsLookup.Ready && sessionLookup.wallets.single().profileId == sessionLinked.profileId)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val sessionController = SessionController(
        dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        exitProcess = {},
        keycardRegistry = guardCardRegistry,
        initialHomeNetwork = AppNetwork.SIGNET,
        queryAssociatedWallets = { model, keyHex ->
            if (!gatewayUnlocked || guardStartup.state.value.stage !in setOf(WalletProfileStage.Open, WalletProfileStage.Locked)) {
                AssociatedWalletsLookup.Unavailable("网关已锁")
            } else {
                kotlinx.coroutines.runBlocking {
                    runCatching {
                        guardWalletRegistry.associatedWallets(WalletSignerBinding(keyHex, model)).map {
                            LinkedWalletSummary(it.profileId, it.name, it.account.network, it.scriptType, it.account.derivationPath, it.pendingMultisig)
                        }
                    }.map { AssociatedWalletsLookup.Ready(it) }.getOrElse { AssociatedWalletsLookup.Unavailable("存储未解锁") }
                }
            }
        },
        guardedCardDelete = { record, action ->
            kotlinx.coroutines.runBlocking {
                guardWalletRegistry.withUnlinkedCardsWriteGuard(
                    listOf(WalletSignerBinding(record.keyHex, record.model)),
                    isOpenCheck = { gatewayUnlocked },
                    writeAction = action,
                )
            }
        },
    )
    sessionController.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    sessionController.foreground()
    sessionController.showKeycardRegistry()
    val rec = checkNotNull(guardCardRegistry.readAll().singleOrNull())
    sessionController.showKeycardDetail(rec.key, rec.model)
    val detailState = checkNotNull(sessionController.state.value.cardRegistry.associatedWallets as? AssociatedWalletsLookup.Ready)
    check(detailState.wallets.single().profileId == sessionLinked.profileId)
    sessionController.openLinkedWallet(detailState.wallets.single())
    withTimeout(5000) {
        while (sessionController.state.value.page != HostPage.ENDED || sessionController.state.value.busy) delay(1)
    }
    check(sessionController.takeOpenProfileId() == sessionLinked.profileId)

    // Verify OPEN_PROFILE_ALLOWED_ACTIONS includes PROFILE_CARD & PROFILE_CARD_LIMITED.
    val handoffKtClass = Class.forName("org.oms.signer.SessionHandoffKt")
    val allowedField = handoffKtClass.getDeclaredField("OPEN_PROFILE_ALLOWED_ACTIONS").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val allowedActions = allowedField.get(null) as Set<org.oms.signer.SessionAction>
    check(org.oms.signer.SessionAction.PROFILE_CARD in allowedActions)
    check(org.oms.signer.SessionAction.PROFILE_CARD_LIMITED in allowedActions)

    // Relock rejects further guarded write inside mutex without deadlocking.
    guardStartup.relock()
    gatewayUnlocked = false
    check(guardWalletRegistry.withUnlinkedCardsWriteGuard(
        listOf(guardBinding),
        isOpenCheck = { gatewayUnlocked },
    ) { error("must fail closed") } is GuardedCardWriteResult.Unavailable)

    checkMainOnStopWalletRevocationPolicy()
    runBlocking { checkResumeProtectedSessionCardProtectionCheck(signet) }
}

private fun checkMainOnStopWalletRevocationPolicy() {
    // API 26-29 full-screen ConfirmDeviceCredential puts MainActivity into onStop without cancelling auth.
    check(
        !org.oms.signer.shouldRevokeMainWalletAccessOnStop(
            sessionActivity = false,
            isChangingConfigurations = false,
            waitingForSession = false,
            hasPendingLegacyWalletCredential = true,
        ),
    )
    // Normal backgrounding or API 30+ BiometricPrompt flow (legacy credential absent) must relock immediately.
    check(
        org.oms.signer.shouldRevokeMainWalletAccessOnStop(
            sessionActivity = false,
            isChangingConfigurations = false,
            waitingForSession = false,
            hasPendingLegacyWalletCredential = false,
        ),
    )
    // Configuration changes, handoff waiting, and :session activity skip the main-process revocation branch.
    check(
        !org.oms.signer.shouldRevokeMainWalletAccessOnStop(
            sessionActivity = false,
            isChangingConfigurations = true,
            waitingForSession = false,
            hasPendingLegacyWalletCredential = false,
        ),
    )
    check(
        !org.oms.signer.shouldRevokeMainWalletAccessOnStop(
            sessionActivity = false,
            isChangingConfigurations = false,
            waitingForSession = true,
            hasPendingLegacyWalletCredential = false,
        ),
    )
    check(
        !org.oms.signer.shouldRevokeMainWalletAccessOnStop(
            sessionActivity = true,
            isChangingConfigurations = false,
            waitingForSession = false,
            hasPendingLegacyWalletCredential = false,
        ),
    )
}

private suspend fun checkResumeProtectedSessionCardProtectionCheck(signet: PublicWalletAccount) {
    class MemoryCardStore(private val gatedLock: () -> Boolean) : CardIdentityStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? {
            check(!gatedLock()) { "protected card store locked" }
            return bytes?.copyOf()
        }
        override fun write(payload: ByteArray) {
            check(!gatedLock()) { "protected card store locked" }
            bytes = payload.copyOf()
        }
        override fun reset(payload: ByteArray) {
            check(!gatedLock()) { "protected card store locked" }
            bytes = payload.copyOf()
        }
    }
    var cardLocked = false
    val openStore = MemoryCardStore { false }
    val protectedStore = MemoryCardStore { cardLocked }
    val protection = CardRegistryProtection(
        openStore = openStore,
        protectedStore = protectedStore,
        retireOpen = { openStore.bytes = null },
        retireProtected = { protectedStore.bytes = null },
        lockProtected = { cardLocked = true },
        protectedKeyExists = { protectedStore.bytes != null },
    )
    var prefProtected = false
    val profileFile = ProfileFile()
    val profileCrypto = ProfileCrypto()
    val auth = ProfileAuth().apply { result = DeviceAuthResult.AUTHENTICATED }
    val registry = WalletProfileRegistry(::chineseString,
        profileFile,
        profileCrypto,
        object : DeviceAuthenticator {
            override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
                auth.authenticate(title, description) { res ->
                    if (res == DeviceAuthResult.AUTHENTICATED) cardLocked = false
                    onResult(res)
                }
        },
        isRegistered = { true },
        preferenceProtected = { prefProtected },
        setPreferenceProtected = { prefProtected = it },
        cardProtection = protection,
    )
    val startup = WalletProfileStartup(registry)
    startup.checkPresence()
    startup.add(WalletProfile(UUID.randomUUID(), "空卡库测试钱包", signet, card, 1L, 0))
    startup.setPasswordProtection(true)
    startup.relock()
    check(startup.state.value.stage == WalletProfileStage.Locked && cardLocked)

    // Positive: empty protected card store resumes cleanly without falsely tripping verifyActive().
    cardLocked = false
    profileCrypto.open(checkNotNull(profileFile.bytes))
    val emptyResumed = registry.resumeProtectedSession()
    check(emptyResumed.passwordProtectionEnabled && emptyResumed.profiles.size == 1)

    // Negative: corrupt protected card store fails resumeProtectedSession() immediately and relocks.
    protectedStore.bytes = "corrupt-card-registry".toByteArray()
    expectFailure<IllegalStateException> { registry.resumeProtectedSession() }
    check(cardLocked)
}
