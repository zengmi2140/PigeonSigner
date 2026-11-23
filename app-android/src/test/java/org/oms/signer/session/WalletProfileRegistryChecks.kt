package org.oms.signer.session

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.SeedEntry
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
    var failWrite = false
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
        return bytes.copyOf()
    }
    override fun commit() {
        check(pending)
        pending = false
    }
}

private class ProfileCrypto : WalletProfileCrypto {
    var openCalls = 0
    var keyChecks = 0
    var aes: SecretKey? = null
    var mac: SecretKey? = null
    override fun hasKeys(): Boolean {
        keyChecks++
        return aes != null || mac != null
    }
    override fun open(bytes: ByteArray): ByteArray {
        openCalls++
        return WalletProfileEnvelope.open(bytes, checkNotNull(aes), checkNotNull(mac))
    }
    override fun seal(plaintext: ByteArray, newKeys: Boolean): ByteArray {
        if (newKeys) {
            aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            mac = KeyGenerator.getInstance("HmacSHA256").apply { init(256) }.generateKey()
        }
        return WalletProfileEnvelope.seal(plaintext, checkNotNull(aes), checkNotNull(mac))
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

private val card = WalletSignerBinding.BoundCard(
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

private suspend fun seedEnrollmentChecks(
    dispatcher: CoroutineDispatcher,
    imported: String,
    registry: WalletProfileStartup,
) {
    var exited = false
    var clean = false
    val controller = SessionController(true, dispatcher, { exited = true },
        onSessionClosed = { cleaned, _, _ -> clean = cleaned })
    suspend fun idle() = withTimeout(5000) { while (controller.state.value.busy) delay(1) }
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    controller.configureEnrollment(enroll = true, temporary = false, policy = imported)
    controller.beginSeedEnrollment()
    idle()
    controller.showSeedScanner()
    val candidate = SeedEntry()
    repeat(11) { candidate.pushWord(0u) }
    candidate.pushWord(3u)
    candidate.finishWords()
    controller.acceptScannedSeed(candidate)
    controller.choosePassphrase(byteArrayOf())
    idle()
    check(controller.state.value.page == HostPage.POLICY_REVIEW) { controller.state.value }
    controller.confirmMultisig()
    idle()
    check(controller.state.value.enrollmentAccount?.multisigDescriptor == imported)
    check(controller.takeEnrollmentResult() == null && !exited)
    controller.saveWalletEnrollment()
    withTimeout(5000) { while (!exited) delay(1) }
    val result = checkNotNull(controller.takeEnrollmentResult())
    check(clean && result.binding == WalletSignerBinding.SeedOnDemand && result.validate(AppNetwork.SIGNET))
    check(controller.state.value.page == HostPage.ENDED && controller.state.value.wallet == null)
    check(controller.takeEnrollmentResult() == null)
    registry.add(profile("助记词多签", result.account, result.binding))
    check(registry.state.value.profiles.single().signerBinding == WalletSignerBinding.SeedOnDemand)

    exited = false
    val temporary = SessionController(true, dispatcher, { exited = true })
    suspend fun idleTemporary() = withTimeout(5000) { while (temporary.state.value.busy) delay(1) }
    temporary.selectHomeNetwork(AppNetwork.BITCOIN)
    temporary.configureEnrollment(enroll = true, temporary = false, policy = null)
    temporary.beginSeedEnrollment()
    check(temporary.state.value.page == HostPage.ACCOUNT)
    temporary.applyAccountSelection(0u, AccountType.P2WPKH)
    idleTemporary()
    temporary.showSeedScanner()
    val temporarySeed = SeedEntry()
    repeat(11) { temporarySeed.pushWord(0u) }
    temporarySeed.pushWord(3u)
    temporarySeed.finishWords()
    temporary.acceptScannedSeed(temporarySeed)
    temporary.choosePassphrase(byteArrayOf())
    idleTemporary()
    check(temporary.state.value.enrollmentAccount?.network == AppNetwork.BITCOIN)
    temporary.keepWalletTemporary()
    temporary.saveWalletEnrollment()
    check(!exited && temporary.state.value.enrollmentAccount == null && temporary.state.value.page == HostPage.WALLET)
    temporary.endSession()
    withTimeout(5000) { while (!exited) delay(1) }
    check(temporary.takeEnrollmentResult() == null && registry.state.value.profiles.size == 1)
}

private suspend fun savedSeedProfileChecks(dispatcher: CoroutineDispatcher) {
    fun seed(): SeedEntry = SeedEntry().also { entry ->
        repeat(11) { entry.pushWord(0u) }
        entry.pushWord(3u)
        entry.finishWords()
    }
    val source = seed()
    val fingerprint = source.choosePassphrase(byteArrayOf())
    val original = source.confirm(fingerprint, AppNetwork.SIGNET, 0u)
    val selection = WalletEnrollmentResult(original.confirmedProfileAccount(), WalletSignerBinding.SeedOnDemand)
    original.endSession(); original.close(); source.close()
    var exited = false
    val host = SessionController(true, dispatcher, { exited = true })
    suspend fun idle() = withTimeout(5000) { while (host.state.value.busy) delay(1) }
    val walletField = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
    host.selectHomeNetwork(AppNetwork.SIGNET)
    host.configureSelectedProfile(selection)
    host.openSavedSeedProfile(); idle()
    val wallet = checkNotNull(walletField.get(host) as? org.oms.signer.bindings.WalletSession)
    check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.savedProfile)
    check(host.state.value.wallet?.path == selection.account.derivationPath)
    check(!wallet.hasActiveSeed())
    host.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(
        File("build/generated/binding-fixtures/single-sig-p2wpkh-3-ALL.psbt").readBytes()))
    idle()
    val review = checkNotNull(host.state.value.transaction.review)
    host.confirmAndSign(review.sessionId, review.transactionId); idle()
    check(host.state.value.page == HostPage.IMPORT && host.state.value.seedOnDemandSigning)
    host.showSeedScanner(); host.acceptScannedSeed(seed())
    host.choosePassphrase("different".encodeToByteArray()); idle()
    check(host.state.value.error == HostError.WALLET_ACCOUNT_MISMATCH)
    check(host.state.value.page == HostPage.PASSPHRASE_CHOICE && host.state.value.seedOnDemandSigning)
    check(!wallet.hasActiveSeed())
    host.retrySeedProfilePassphrase()
    host.choosePassphrase(byteArrayOf()); idle()
    check(host.state.value.page == HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.completed == 3u)
    check(!wallet.hasActiveSeed() && !host.state.value.seedOnDemandSigning)
    host.finishTransaction(); idle()
    host.showAccountSettings()
    check(host.state.value.page == HostPage.WALLET)
    host.endSession()
    withTimeout(5000) { while (!exited) delay(1) }
}

fun main() = runBlocking {
    savedSeedProfileChecks(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
    val file = ProfileFile()
    val crypto = ProfileCrypto()
    val auth = ProfileAuth()
    val registry = WalletProfileRegistry(file, crypto, auth, { it == card })
    val first = profile("日常", signet)
    val original = multisigPolicy("multisig-sparrow.json")
    val alternate = multisigPolicy("multisig-core.json")
    check(alternate != original)
    val multisig = profile("金库", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WSH, "m/48h/1h/0h/2h", "73C5DA0A",
        original.substringAfter("73c5da0a/48h/1h/0h/2h]").substringBefore("/"), original,
    ))

    val inspected = inspectMultisig(AppNetwork.SIGNET, original, byteArrayOf())
    val mainnet = PublicWalletAccount(
        AppNetwork.BITCOIN, AccountType.P2WPKH, "m/84h/0h/0h", "73C5DA0A",
        org.oms.signer.bindings.SeedEntry().use { seed ->
            repeat(11) { seed.pushWord(0u) }
            seed.pushWord(3u)
            seed.finishWords()
            val fingerprint = seed.choosePassphraseClearing(byteArrayOf())
            seed.confirmWithType(fingerprint, AppNetwork.BITCOIN, 0u, AccountType.P2WPKH).use {
                it.confirmedProfileAccount().accountXpub
            }
        },
        null,
    )
    check(inspected.matchProfiles(AppNetwork.SIGNET, listOf(first, multisig)) == listOf(multisig))
    check(inspected.matchProfiles(AppNetwork.BITCOIN, listOf(multisig)).isEmpty())
    check(inspected.matchProfiles(AppNetwork.SIGNET, listOf(multisig.copy(
        account = multisig.account.copy(accountXpub = first.account.accountXpub),
    ))).isEmpty())
    check(inspected.bind(multisig).validate(AppNetwork.SIGNET))
    check(!WalletEnrollmentResult(signet, card, initializedCard = true).validate(AppNetwork.BITCOIN))
    val enrollmentStorage = ProfileFile()
    val enrollmentAuth = ProfileAuth()
    val enrollmentRegistry = WalletProfileStartup(WalletProfileRegistry(enrollmentStorage,
        ProfileCrypto(), enrollmentAuth, { it == card }))
    enrollmentRegistry.checkPresence()
    seedEnrollmentChecks(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        inspected.descriptor, enrollmentRegistry)
    check(enrollmentAuth.requested == 1)
    enrollmentRegistry.add(profile("主网", mainnet))
    enrollmentRegistry.add(first)
    enrollmentRegistry.add(multisig)
    check(enrollmentRegistry.state.value.profiles.filter { it.signerBinding == card }.map { it.account.network }.toSet() ==
        setOf(AppNetwork.BITCOIN, AppNetwork.SIGNET))
    check(enrollmentRegistry.state.value.profiles.count { it.signerBinding == card } == 3)

    val fresh = WalletProfileStartup(registry)
    fresh.checkPresence()
    check(fresh.state.value.stage == WalletProfileStage.Disabled)
    check(file.reads == 0 && crypto.openCalls == 0 && auth.requested == 0)
    fresh.enable()
    check(fresh.state.value.stage == WalletProfileStage.Open && fresh.state.value.profiles.isEmpty())
    check(registry.add(first) == listOf(first))
    check(registry.add(multisig) == listOf(first, multisig))
    val renamed = first.copy(name = "常用钱包")
    check(registry.rename(first.profileId, renamed.name) == listOf(renamed, multisig))
    val updated = multisig.copy(account = multisig.account.copy(multisigDescriptor = alternate))
    check(registry.updateMultisigDescriptor(multisig.profileId, alternate) == listOf(renamed, updated))
    check(registry.unlock() == listOf(renamed, updated))
    check(!checkNotNull(file.bytes).decodeToString().contains(first.account.accountXpub))
    expectFailure<Exception> { registry.add(renamed) }
    expectFailure<Exception> { registry.add(profile("其他卡", signet, card.copy(cardModel = CardModel.KEYCARD4))) }
    expectFailure<Exception> { registry.updateMultisigDescriptor(multisig.profileId, "wsh(invalid)") }
    check(registry.unlock() == listOf(renamed, updated))

    auth.result = DeviceAuthResult.CANCELLED
    val readsBeforeDenial = file.reads
    val writesBeforeDenial = file.writes
    for (operation in listOf<suspend () -> Any?>(
        { registry.unlock() }, { registry.enable() }, { registry.add(first) },
        { registry.rename(first.profileId, "拒绝") }, { registry.delete(first.profileId) },
        { registry.updateMultisigDescriptor(multisig.profileId, original) }, { registry.rebuild() },
    )) {
        expectFailure<WalletProfileAuthException>(operation)
    }
    check(file.writes == writesBeforeDenial && file.reads == readsBeforeDenial)

    auth.defer = true
    val late = launch { registry.delete(first.profileId) }
    yield()
    val callback = checkNotNull(auth.callback)
    late.cancelAndJoin()
    callback(DeviceAuthResult.AUTHENTICATED)
    check(file.writes == writesBeforeDenial && file.reads == readsBeforeDenial)
    auth.defer = false

    val cold = WalletProfileStartup(registry)
    val readsBeforeSkip = file.reads
    val cryptoBeforeSkip = crypto.openCalls
    val keyChecksBeforeSkip = crypto.keyChecks
    val promptsBeforeSkip = auth.requested
    cold.checkPresence()
    check(cold.state.value.stage == WalletProfileStage.Locked && cold.state.value.profiles.isEmpty())
    check(cold.skip() && cold.state.value.stage == WalletProfileStage.Temporary)
    cold.checkPresence()
    cold.unlock()
    check(file.reads == readsBeforeSkip && crypto.openCalls == cryptoBeforeSkip &&
        crypto.keyChecks == keyChecksBeforeSkip && auth.requested == promptsBeforeSkip)

    cold.returnToUnlock()
    cold.unlock()
    check(cold.state.value.stage == WalletProfileStage.Locked)
    auth.result = DeviceAuthResult.AUTHENTICATED
    cold.unlock()
    check(cold.state.value.stage == WalletProfileStage.Open && cold.state.value.profiles == listOf(renamed, updated))
    auth.result = DeviceAuthResult.CANCELLED
    val writesBeforeEdit = file.writes
    expectFailure<WalletProfileAuthException> { cold.rename(updated.profileId, "拒绝") }
    check(file.writes == writesBeforeEdit && cold.state.value.profiles == listOf(renamed, updated))
    auth.result = DeviceAuthResult.AUTHENTICATED
    cold.rename(updated.profileId, "新名称")
    check(cold.state.value.profiles.single { it.profileId == updated.profileId }.name == "新名称")
    cold.rename(updated.profileId, updated.name)
    cold.updateMultisigDescriptor(updated.profileId, original)
    check(cold.state.value.profiles.single { it.profileId == updated.profileId }.account.multisigDescriptor == original)
    cold.updateMultisigDescriptor(updated.profileId, alternate)
    cold.relock()
    check(cold.state.value.stage == WalletProfileStage.Locked && cold.state.value.profiles.isEmpty())
    check(registry.delete(renamed.profileId) == listOf(updated))
    check(registry.delete(updated.profileId).isEmpty())
    check(registry.needsUnlock() && registry.unlock().isEmpty())

    val untouched = checkNotNull(file.bytes).copyOf()
    file.bytes = untouched.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
    cold.unlock()
    check(cold.state.value.stage == WalletProfileStage.Failed)
    expectFailure<Exception> { registry.enable() }
    auth.result = DeviceAuthResult.CANCELLED
    cold.rebuild()
    check(cold.state.value.stage == WalletProfileStage.Failed && !checkNotNull(file.bytes).contentEquals(untouched))

    auth.result = DeviceAuthResult.AUTHENTICATED
    cold.rebuild()
    check(cold.state.value.stage == WalletProfileStage.Open && cold.state.value.profiles.isEmpty())
    check(registry.unlock().isEmpty())
    crypto.aes = null
    expectFailure<Exception> { registry.unlock() }
    expectFailure<Exception> { registry.add(first) }
    check(crypto.aes == null)
    registry.rebuild()

    file.bytes = crypto.seal(byteArrayOf(0, 0, 0, 1), false)
    expectFailure<Exception> { registry.unlock() }
    file.bytes = null
    check(registry.needsUnlock())
    expectFailure<Exception> { registry.enable() }
    registry.rebuild()
    file.failWrite = true
    expectFailure<IOException> { registry.add(first) }
    check(file.pending)
    expectFailure<Exception> { registry.unlock() }
    file.failWrite = false
    check(registry.rebuild().isEmpty())
    check(!file.pending && registry.unlock().isEmpty())

    val aes = SecretKeySpec(ByteArray(32) { 1 }, "AES")
    val hmac = SecretKeySpec(ByteArray(32) { 2 }, "HmacSHA256")
    val otherAes = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    val payload = byteArrayOf(4, 5, 6)
    val firstSeal = WalletProfileEnvelope.seal(payload, aes, hmac)
    val secondSeal = WalletProfileEnvelope.seal(payload, aes, hmac)
    check(!firstSeal.contentEquals(secondSeal))
    check(WalletProfileEnvelope.open(firstSeal, aes, hmac).contentEquals(payload))
    expectFailure<javax.crypto.AEADBadTagException> { WalletProfileEnvelope.open(firstSeal, otherAes, hmac) }
}
