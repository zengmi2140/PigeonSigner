package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardInitInspection
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitMaterial
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardWalletStatus
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.KeycardCredentialStatus
import org.oms.signer.bindings.KeycardSetupStatus
import org.oms.signer.bindings.SessionException
import org.oms.signer.ui.sourceLabel
import org.oms.signer.ui.sourceListLabel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor

internal class MemoryRegistryFile : RegistryFile {
    var bytes: ByteArray? = null
    var failRead = false
    var failWrite = false
    override fun read(): ByteArray? {
        if (failRead) error("read failure")
        return bytes?.copyOf()
    }
    override fun write(bytes: ByteArray) {
        if (failWrite) error("write failure")
        this.bytes = bytes.copyOf()
    }
    override fun reset(bytes: ByteArray) = write(bytes)
}

internal class MemorySetupJournal : KeycardSetupJournal {
    var certificate: ByteArray? = null
    var failClear = false
    override fun read() = certificate?.copyOf()
    override fun begin(certificate: ByteArray) {
        check(this.certificate == null)
        this.certificate = certificate.copyOf()
    }
    override fun clear(certificate: ByteArray) {
        if (failClear) error("clear failure")
        check(this.certificate?.contentEquals(certificate) == true)
        this.certificate = null
    }
}

private class SetupTestPort(private val publicCertificate: ByteArray) : KeycardSetupPort {
    var didAttempt = false
    var rejected = false
    var lostResponse = false
    var oldSettings = false
    var cancelled = false
    var writes = 0
    override fun certificate() = publicCertificate.copyOf()
    override fun confirm() = Unit
    override fun attempted() = didAttempt
    override fun write(channel: CardChannel): KeycardSetupStatus {
        if (rejected) error("preflight rejected")
        didAttempt = true
        writes++
        if (lostResponse) error("response lost")
        return KeycardSetupStatus(oldSettings, oldSettings)
    }
    override fun cancel() { cancelled = true }
    override fun close() = Unit
}

private class SetupTestHost : KeycardSetupHost {
    var view = KeycardSetupView()
    var secretSession = false
    override fun checkOwner() = Unit
    override fun available() = true
    override fun beginSecretSession() { secretSession = true }
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = done(runCatching(work))
    override fun publish(view: KeycardSetupView) { this.view = view }
}

private class SetupTestChannel : CardChannel {
    override fun transmit(apdu: ByteArray): ByteArray = error("not used by this state-machine test")
    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() = Unit
}

/** Uses the generated test identity to answer the real Rust handshake via OpenSSL. */
private class WritableSetupCard(private val keyFile: File) : CardChannel {
    private var certificate: ByteArray? = null
    private var identity: ByteArray? = null
    private val v2 = File("../test-vectors/keycard/v2-vectors.json").readText()
    private val cardPublic = hex(Regex("\"handshake_response\"\\s*:\\s*\"([^\"]+)\"")
        .find(v2)!!.groupValues[1]).copyOfRange(0, 65)
    val instructions = mutableListOf<Int>()
    var closed = false

    override fun transmit(apdu: ByteArray): ByteArray {
        try {
            val ins = apdu[1].toInt() and 0xff
            instructions += ins
            if (ins == 0xa4 && apdu[12] == 4.toByte()) {
                return (certificate ?: byteArrayOf()) + byteArrayOf(0x90.toByte(), 0)
            }
            if (ins == 0xa4) {
                val cert = certificate ?: return byteArrayOf(0x69, 0x85.toByte())
                return byteArrayOf(0xa4.toByte(), 111, 2, 2, 4, 0, 0x8c.toByte(), 1, 0,
                    0x8e.toByte(), 0, 0x8d.toByte(), 1, 1, 0x8a.toByte(), 98) + cert + byteArrayOf(0x90.toByte(), 0)
            }
            if (ins == 0xe2) {
                check(certificate == null && apdu.size == 135)
                certificate = apdu.copyOfRange(5, 103)
                identity = apdu.copyOfRange(103, 135)
                return byteArrayOf(0x90.toByte(), 0)
            }
            check(ins == 0x10 && apdu.size == 102)
            val key = hex("302e0201010420") + requireNotNull(identity) + hex("a00706052b8104000a")
            try {
                keyFile.writeBytes(key)
                val transcript = "sc_v2_ccm".toByteArray() + apdu.copyOfRange(5, 102) + cardPublic
                val process = ProcessBuilder("openssl", "dgst", "-sha256", "-sign", keyFile.absolutePath,
                    "-keyform", "DER").start()
                process.outputStream.use { it.write(transcript) }
                val signature = process.inputStream.readBytes()
                check(process.waitFor() == 0)
                return cardPublic + signature + byteArrayOf(0x90.toByte(), 0)
            } finally { key.fill(0); keyFile.delete() }
        } finally { apdu.fill(0) }
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true; identity?.fill(0); identity = null }
}

private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { i ->
    text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
}

/** Real FFI handshake, with the public test identity from the fixed SDK vector. */
private class VectorCard(private val keyFile: File, private val corruptPinResponse: Boolean = false) : CardChannel {
    private val selectJson = File("../test-vectors/keycard/select-vectors.json").readText()
    private val v2Json = File("../test-vectors/keycard/v2-vectors.json").readText()
    private fun field(json: String, name: String): String =
        Regex("\"$name\"\\s*:\\s*\"([^\"]+)\"").find(json)!!.groupValues[1]
    private val selectBlock = selectJson.substringAfter("\"initialized_applet_4_0\"")
    private val original = field(selectJson.substringAfter("\"test_ca\""), "certificate")
    private val certificate = field(v2Json, "certificate")
    private val select = hex(field(selectBlock, "response").replace(original, certificate))
    val identity: ByteArray = hex(certificate).copyOfRange(0, 33)
    private val cardPublic = hex(field(v2Json, "handshake_response")).copyOfRange(0, 65)
    val instructions = mutableListOf<Int>()
    var closed = false

    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        if (ins == 0xa4) return select
        if (ins == 0x18 && corruptPinResponse) {
            // The first encrypted response has an invalid CCM tag and a successful outer SW.
            return ByteArray(12).apply { this[10] = 0x90.toByte() }
        }
        check(ins == 0x10 && apdu.size == 102)
        val transcript = "sc_v2_ccm".toByteArray() + apdu.copyOfRange(5, 102) + cardPublic
        val process = ProcessBuilder("openssl", "dgst", "-sha256", "-sign", keyFile.absolutePath,
            "-keyform", "DER").start()
        process.outputStream.use { it.write(transcript) }
        val signature = process.inputStream.readBytes()
        check(process.waitFor() == 0)
        return cardPublic + signature + byteArrayOf(0x90.toByte(), 0)
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}


private class CredentialTestPort(
    var statusInitialized: Boolean = true,
    var loseWriteResponse: Boolean = false,
    var failBeforeSend: Boolean = false,
    var verifyFailure: Exception? = null,
    private val verificationStarted: CountDownLatch? = null,
    private val verificationRelease: CountDownLatch? = null,
) : KeycardCredentialPort {
    var writes = 0
    var checks = 0
    var verifies = 0
    var freshPin = false
    var didAttempt = false
    var cancelled = false
    var closed = false
    override fun confirm(confirmation: ByteArray) {
        if (!confirmation.contentEquals("123456".toByteArray())) throw SessionException.PinMismatch()
    }
    override fun pukLen() = 12
    override fun pukDigitAt(index: Int): Int {
        val puk = "987654321098"
        if (index !in puk.indices) throw SessionException.InvalidPosition()
        return puk[index] - '0'
    }
    override fun attempted() = didAttempt
    override fun write(channel: CardChannel) {
        writes++
        if (failBeforeSend) throw SessionException.InvalidCardIdentity()
        didAttempt = true
        if (loseWriteResponse) throw SessionException.CardChannelFailed()
    }
    override fun verifyStatus(channel: CardChannel): KeycardCredentialStatus {
        checks++
        return KeycardCredentialStatus(statusInitialized, 3u, 5u, false)
    }
    override fun reenterPin(pin: ByteArray) {
        check(cancelled && pin.contentEquals("135790".toByteArray()))
        freshPin = true
    }
    override fun verifyPin(channel: CardChannel) {
        verifies++
        verificationStarted?.countDown()
        verificationRelease?.let { check(it.await(5, TimeUnit.SECONDS)) }
        verifyFailure?.let { throw it }
    }
    override fun cancel() { cancelled = true }
    override fun close() { closed = true }
}

private class CredentialTestHost : KeycardCredentialHost {
    var view = KeycardCredentialView()
    var secretSession = false
    override fun checkOwner() = Unit
    override fun available() = true
    override fun beginSecretSession() { secretSession = true }
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = done(runCatching(work))
    override fun publish(view: KeycardCredentialView) { this.view = view }
}

private class AsyncVerifyCredentialTestHost : KeycardCredentialHost {
    var view = KeycardCredentialView()
    private var runCount = 0
    private var verificationThread: Thread? = null
    override fun checkOwner() = Unit
    override fun available() = true
    override fun beginSecretSession() = Unit
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        runCount++
        if (runCount < 3) {
            done(runCatching(work))
        } else {
            verificationThread = Thread { done(runCatching(work)) }.also(Thread::start)
        }
    }
    override fun publish(view: KeycardCredentialView) { this.view = view }
    fun joinVerification() {
        val thread = checkNotNull(verificationThread)
        thread.join(5000)
        check(!thread.isAlive)
    }
}

private class CredentialTestChannel : CardChannel {
    override fun transmit(apdu: ByteArray): ByteArray = error("not used by this state-machine test")
    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() = Unit
}

private fun newCredentialFlow(port: CredentialTestPort): Pair<KeycardCredentialsFlow, CredentialTestHost> {
    val host = CredentialTestHost()
    return KeycardCredentialsFlow("02".repeat(33).toByteArray(), host, create = { _, _ -> port }) to host
}



// Keycard wallet flow: the existing generation/import flow prepares the backup, then one
// LOAD KEY writes it and the account readback decides the result.

private class WalletTestPort(
    var writeAction: () -> Unit = {},
    var verifyHasWallet: Boolean = true,
    var verifyAction: () -> Unit = {},
    var retryAction: (ByteArray) -> Unit = {},
) : KeycardWalletPort {
    var attempted = false
    var writes = 0
    var verifies = 0
    var retries = 0
    var cancelled = false
    var closed = false
    override fun attempted() = attempted
    override fun write(channel: CardChannel): KeycardWalletStatus {
        writes++
        writeAction()
        return KeycardWalletStatus(true)
    }
    override fun verify(channel: CardChannel): KeycardWalletStatus {
        verifies++
        verifyAction()
        return KeycardWalletStatus(verifyHasWallet)
    }
    override fun retry(pin: ByteArray) {
        retries++
        check(pin.size == 6)
        retryAction(pin)
    }
    override fun cancel() { cancelled = true }
    override fun close() { closed = true }
}

private class WalletTestMaterial(private val port: WalletTestPort) : CardInitMaterialPort {
    var seeds = 0
    override fun keycardWallet(pin: ByteArray): KeycardWalletPort {
        check(pin.size == 6)
        seeds++
        return port
    }
    override fun account() = CardInitAccount(AppNetwork.BITCOIN, 0u, "m/84h/0h/0h",
        byteArrayOf(0x34, 0x42, 0x19, 0x3e), "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V",
        ByteArray(33) { if (it == 0) 0x03 else 0x30 })
    override fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind) = error("not used")
    override fun cancel() {}
    override fun close() {}
}

private class WalletTestBackup(private val material: CardInitMaterialPort) : CardInitBackupPort {
    var passphraseMismatches = 0
    var passphraseAttempts = 0
    var closes = 0
    override fun beginWords(count: Int) = Unit
    override fun resizeWordTarget(count: Int) = Unit
    override fun replaceWord(position: Int, index: Int) = Unit
    override fun wordAt(position: Int) = 0
    override fun pushWord(index: Int) = Unit
    override fun popWord() = Unit
    override fun finishWords() = Unit
    override fun wordCount() = 12
    override fun chooseEmptyPassphrase(network: AppNetwork, account: UInt) = material
    override fun choosePassphraseInput(
        input: org.oms.signer.bindings.PassphraseInput,
        revision: ULong,
        confirmation: org.oms.signer.bindings.PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort {
        passphraseAttempts++
        val first = List(input.characterCount().toInt()) { input.readScalar(it.toUInt(), revision) }
        val second = List(confirmation.characterCount().toInt()) { confirmation.readScalar(it.toUInt(), confirmationRevision) }
        if (first != second) {
            passphraseMismatches++
            throw CardInitException.PassphraseMismatch()
        }
        return material
    }
    override fun cancel() {}
    override fun close() { closes++ }
}

private class WalletTestPorts(
    private val backup: CardInitBackupPort,
    private val onEntropy: (() -> CardEntropyPort)? = null,
    private val onMixed: ((CardEntropyPort) -> CardInitGenerationPort)? = null,
) : CardInitPorts {
    var entropyFetches = 0
    var mixedGenerations = 0
    override fun fetchCardEntropy(channel: CardChannel): CardEntropyPort {
        entropyFetches++
        return onEntropy?.invoke() ?: error("not used")
    }
    override fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort {
        mixedGenerations++
        return onMixed?.invoke(entropy) ?: error("not used")
    }
    override fun backupEntry(): CardInitBackupPort = backup
    override fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection = error("not used")
    override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort = error("not used")
}

private class EntropyTestHandle : CardEntropyPort {
    var discards = 0
    override fun discard() { discards++ }
}

private class EntropyTestGeneration : CardInitGenerationPort {
    var closed = false
    override fun wordAt(position: Int) = position
    override fun setVerificationWord(position: Int, index: Int) = Unit
    override fun resetVerification() = Unit
    override fun verifyBackup() = Unit
    override fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort = error("not used")
    override fun finishWithPassphrase(
        passphrase: org.oms.signer.bindings.PassphraseInput,
        passphraseRevision: ULong,
        confirmation: org.oms.signer.bindings.PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort = error("not used")
    override fun cancel() {}
    override fun close() { closed = true }
}

private class WalletTestHost : CardInitHost {
    var view = CardInitView()
    var left = false
    var ended = false
    override fun checkOwner() = Unit
    override fun available() = true
    override fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit) = done(runCatching(work))
    override fun publish(view: CardInitView) { this.view = view }
    override fun leave() { left = true }
    override fun end() { ended = true }
}

private class WalletTestChannel : CardChannel {
    override fun transmit(apdu: ByteArray): ByteArray = error("not used by this state-machine test")
    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() = Unit
}

private class WalletFlowRig(port: WalletTestPort) {
    val material = WalletTestMaterial(port)
    val backup = WalletTestBackup(material)
    val host = WalletTestHost()
    val flow = CardInitFlow(WalletTestPorts(backup), host, AppNetwork.BITCOIN, CardModel.KEYCARD4)

    fun reachPassphraseChoice() {
        flow.start(List(2048) { "w$it" })
        check(host.view.stage == CardInitStage.SOURCE && host.view.model == CardModel.KEYCARD4)
        flow.chooseBackup()
        check(host.view.stage == CardInitStage.BACKUP_WORDS && host.view.wordCount == 12)
        repeat(11) { flow.selectWord(0, host.view.inputRevision) }
        flow.selectWord(3, host.view.inputRevision)
        flow.confirmBackupWords()
        check(host.view.stage == CardInitStage.PASSPHRASE_CHOICE)
    }

    fun reachFingerprint() {
        reachPassphraseChoice()
        flow.skipPassphrase()
        check(host.view.stage == CardInitStage.FINGERPRINT)
    }

    fun reachWrite() {
        reachFingerprint()
        flow.confirmFingerprint()
        check(host.view.stage == CardInitStage.PIN && host.view.pinKind == CardInitPinKind.EXISTING)
        flow.submitPin("246810".toByteArray())
        check(host.view.stage == CardInitStage.WRITE && host.view.waitingForTap)
    }

    fun tap() = flow.onChannel(WalletTestChannel(), host.view.tapToken)
}

private fun checkKeycardRestorePassphraseIsRepeated() {
    val rig = WalletFlowRig(WalletTestPort())
    fun type(text: String) {
        for (letter in text) rig.flow.typeScalar(letter.code)
        rig.flow.submitPassphrase(); rig.flow.confirmPassphrase()
    }
    rig.reachPassphraseChoice()
    rig.flow.enterPassphrase()
    type("Ab")
    check(rig.host.view.stage == CardInitStage.PASSPHRASE_REPEAT && rig.backup.passphraseAttempts == 0)
    type("Ac")
    check(rig.host.view.stage == CardInitStage.PASSPHRASE && rig.host.view.notice?.problem == CardInitProblem.PASSPHRASE_MISMATCH)
    check(rig.backup.passphraseMismatches == 1 && rig.backup.closes == 0)
    type("Ab"); type("Ab")
    check(rig.host.view.stage == CardInitStage.FINGERPRINT && rig.host.view.passphraseUsed && rig.backup.closes == 1)
    rig.flow.confirmFingerprint()
    check(rig.host.view.stage == CardInitStage.PIN && rig.host.view.pinKind == CardInitPinKind.EXISTING)
    rig.flow.close().forEach(CardInitFlow::dispose)
}

private fun checkKeycardEntropyFlow() {
    // Generation taps the card first: 32 card bytes plus phone input, fixed at 24 words.
    var handle: EntropyTestHandle? = null
    var generation: EntropyTestGeneration? = null
    val ports = WalletTestPorts(
        // The generation path never touches the import backup.
        backup = WalletTestBackup(WalletTestMaterial(WalletTestPort())),
        onEntropy = { EntropyTestHandle().also { handle = it } },
        onMixed = { EntropyTestGeneration().also { generation = it } },
    )
    val host = WalletTestHost()
    val flow = CardInitFlow(ports, host, AppNetwork.BITCOIN, CardModel.KEYCARD4)
    flow.start(List(2048) { "w$it" })
    check(host.view.stage == CardInitStage.SOURCE)
    flow.chooseGenerate()
    check(host.view.stage == CardInitStage.CARD_ENTROPY && !host.view.waitingForTap)
    flow.waitForTap()
    check(host.view.stage == CardInitStage.CARD_ENTROPY && host.view.waitingForTap)
    flow.onChannel(WalletTestChannel(), host.view.tapToken)
    check(ports.entropyFetches == 1 && ports.mixedGenerations == 1)
    check(handle?.discards == 1)
    check(host.view.stage == CardInitStage.COPY_GUIDE && host.view.wordCount == 24 && !host.view.waitingForTap)
    // Leaving the word page discards the round; the next generation taps the card again.
    check(flow.back())
    check(host.view.stage == CardInitStage.SOURCE)
    check(generation?.closed == true)
    flow.close()

    // A failed tap keeps the page open for another tap; nothing falls back to phone-only.
    var failures = 1
    val retryPorts = WalletTestPorts(
        // The generation path never touches the import backup.
        backup = WalletTestBackup(WalletTestMaterial(WalletTestPort())),
        onEntropy = {
            if (failures-- > 0) throw CardInitException.CardChannelFailed()
            EntropyTestHandle()
        },
        onMixed = { EntropyTestGeneration() },
    )
    val retryHost = WalletTestHost()
    val retryFlow = CardInitFlow(retryPorts, retryHost, AppNetwork.BITCOIN, CardModel.KEYCARD4)
    retryFlow.start(List(2048) { "w$it" })
    retryFlow.chooseGenerate()
    check(retryHost.view.stage == CardInitStage.CARD_ENTROPY && !retryHost.view.waitingForTap)
    retryFlow.waitForTap()
    retryFlow.onChannel(WalletTestChannel(), retryHost.view.tapToken)
    check(retryHost.view.stage == CardInitStage.CARD_ENTROPY && !retryHost.view.waitingForTap)
    check(retryHost.view.notice?.problem == CardInitProblem.CHANNEL_LOST)
    check(retryPorts.mixedGenerations == 0)
    retryFlow.waitForTap()
    check(retryHost.view.waitingForTap)
    retryFlow.onChannel(WalletTestChannel(), retryHost.view.tapToken)
    check(retryHost.view.stage == CardInitStage.COPY_GUIDE && retryHost.view.wordCount == 24)
    retryFlow.close()
}

private fun checkKeycardWalletFlow() {
    // One write, one readback, then the result page.
    val port = WalletTestPort()
    val rig = WalletFlowRig(port)
    rig.reachWrite()
    check(rig.material.seeds == 1)
    rig.tap()
    check(port.writes == 1 && rig.host.view.stage == CardInitStage.RESULT)
    check(rig.host.view.outcome == CardInitOutcome.READBACK_MATCHED)
    check(rig.flow.current.stage == CardInitStage.RESULT)
    val handles = rig.flow.close()
    check(CardInitFlow.disposeAllChecked(handles))
    check(port.cancelled && port.closed)

    // A lost write result only offers the read-only check; the seed is never sent twice.
    val unknownPort = WalletTestPort()
    unknownPort.writeAction = {
        unknownPort.attempted = true
        throw CardInitException.CardChannelFailed()
    }
    var verifyFailures = 1
    unknownPort.verifyAction = {
        if (verifyFailures-- > 0) throw CardInitException.CardChannelFailed()
    }
    val unknown = WalletFlowRig(unknownPort)
    unknown.reachWrite()
    unknown.tap()
    check(unknownPort.writes == 1 && unknown.host.view.stage == CardInitStage.VERIFY && unknown.host.view.waitingForTap)
    check(unknown.material.seeds == 1)
    unknown.tap()
    check(unknownPort.writes == 1 && unknownPort.verifies == 1 && unknown.host.view.stage == CardInitStage.VERIFY)
    check(!unknown.host.view.waitingForTap && unknown.host.view.notice?.problem == CardInitProblem.CHANNEL_LOST)
    unknown.flow.waitForTap()
    unknown.tap()
    check(unknownPort.writes == 1 && unknownPort.verifies == 2 && unknown.host.view.stage == CardInitStage.RESULT)
    unknown.flow.close()

    // A PIN refusal during readback ends the session; only transport errors are retryable.
    val verifyRefusedPort = WalletTestPort()
    verifyRefusedPort.writeAction = {
        verifyRefusedPort.attempted = true
        throw CardInitException.CardChannelFailed()
    }
    verifyRefusedPort.verifyAction = { throw CardInitException.WrongPin(2u) }
    val verifyRefused = WalletFlowRig(verifyRefusedPort)
    verifyRefused.reachWrite()
    verifyRefused.tap()
    verifyRefused.tap()
    check(verifyRefused.host.view.stage == CardInitStage.STOPPED)
    check(verifyRefused.host.view.notice?.problem == CardInitProblem.WRONG_PIN)
    check(verifyRefused.host.view.outcome == CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP)
    check(verifyRefusedPort.writes == 1 && verifyRefusedPort.verifies == 1)
    verifyRefused.flow.close()

    // A read-only check that finds no wallet stops without rewriting.
    val emptyPort = WalletTestPort(verifyHasWallet = false)
    emptyPort.writeAction = {
        emptyPort.attempted = true
        throw CardInitException.CardChannelFailed()
    }
    val empty = WalletFlowRig(emptyPort)
    empty.reachWrite()
    empty.tap()
    empty.tap()
    check(empty.host.view.stage == CardInitStage.STOPPED)
    check(empty.host.view.notice?.problem == CardInitProblem.WALLET_NOT_WRITTEN)
    check(emptyPort.writes == 1)
    empty.flow.close()

    // A confirmed readback mismatch is terminal and retains the backup outcome.
    val mismatchPort = WalletTestPort()
    mismatchPort.writeAction = {
        mismatchPort.attempted = true
        throw CardInitException.ReadbackMismatch()
    }
    val mismatch = WalletFlowRig(mismatchPort)
    mismatch.reachWrite()
    mismatch.tap()
    check(mismatch.host.view.stage == CardInitStage.STOPPED)
    check(mismatch.host.view.notice?.problem == CardInitProblem.READBACK_MISMATCH)
    check(mismatch.host.view.outcome == CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP)
    mismatch.flow.onChannel(WalletTestChannel(), mismatch.host.view.tapToken)
    check(mismatchPort.writes == 1 && mismatchPort.verifies == 0)
    mismatch.flow.close()

    // Any other terminal error after sending also stops; it cannot offer another write.
    val terminalPort = WalletTestPort()
    terminalPort.writeAction = {
        terminalPort.attempted = true
        throw CardInitException.CardSecurityFailure()
    }
    val terminal = WalletFlowRig(terminalPort)
    terminal.reachWrite()
    terminal.tap()
    check(terminal.host.view.stage == CardInitStage.STOPPED)
    check(terminal.host.view.outcome == CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP)
    terminal.flow.onChannel(WalletTestChannel(), terminal.host.view.tapToken)
    check(terminalPort.writes == 1 && terminalPort.verifies == 0)
    terminal.flow.close()

    // A refused PIN returns to the keyboard and is replaced, never reused.
    val refusedPort = WalletTestPort()
    refusedPort.writeAction = { throw CardInitException.WrongPin(2u) }
    var usedReplacementPin = false
    refusedPort.retryAction = { pin ->
        usedReplacementPin = pin.contentEquals("135790".toByteArray())
    }
    val refused = WalletFlowRig(refusedPort)
    refused.reachWrite()
    refused.tap()
    check(refused.host.view.stage == CardInitStage.PIN && refused.host.view.notice?.problem == CardInitProblem.WRONG_PIN)
    check(!refused.host.view.writing && !refused.host.view.waitingForTap)
    val replacementPin = "135790".toByteArray()
    refused.flow.submitPin(replacementPin)
    check(replacementPin.all { it == 0.toByte() })
    check(refusedPort.retries == 1 && refused.material.seeds == 1)
    check(usedReplacementPin)
    check(refused.host.view.stage == CardInitStage.WRITE && refused.host.view.waitingForTap)
    refused.flow.close()

    // A wrong PIN with no attempts left is terminal; do not invite another PIN entry.
    val blockedPort = WalletTestPort(writeAction = { throw CardInitException.WrongPin(0u) })
    val blocked = WalletFlowRig(blockedPort)
    blocked.reachWrite()
    blocked.tap()
    check(blocked.host.view.stage == CardInitStage.STOPPED)
    check(blocked.host.view.notice?.problem == CardInitProblem.PIN_BLOCKED)
    check(blockedPort.retries == 0 && blockedPort.writes == 1)
    blocked.flow.close()

    // A card that already holds a wallet is refused without a retry page.
    val seededPort = WalletTestPort(writeAction = { throw CardInitException.AlreadySeeded() })
    val seeded = WalletFlowRig(seededPort)
    seeded.reachWrite()
    seeded.tap()
    check(seeded.host.view.stage == CardInitStage.STOPPED && seeded.host.view.notice?.problem == CardInitProblem.ALREADY_SEEDED)
    check(seededPort.writes == 1)
    seeded.flow.close()

    // Leaving the flow before the tap erases the wallet setup.
    val cancelPort = WalletTestPort()
    val cancelled = WalletFlowRig(cancelPort)
    cancelled.reachWrite()
    val cancelledHandles = cancelled.flow.close()
    check(CardInitFlow.disposeAllChecked(cancelledHandles))
    check(cancelPort.cancelled && cancelPort.writes == 0)
}

private fun checkCredentialFlow() {
    val port = CredentialTestPort()
    val (flow, host) = newCredentialFlow(port)
    flow.start()
    check(host.view.stage == KeycardCredentialStage.WARNING)
    flow.confirmRisk()
    check(host.secretSession && host.view.stage == KeycardCredentialStage.PIN)
    flow.submitPin("123456".toByteArray())
    check(host.view.stage == KeycardCredentialStage.PIN_CONFIRM)
    flow.submitPin("123456".toByteArray())
    check(host.view.stage == KeycardCredentialStage.PUK && host.view.pukLength == 12)
    check(flow.pukDigit(0) == 9 && flow.pukDigit(11) == 8)
    flow.acknowledgePuk()
    check(host.view.stage == KeycardCredentialStage.WAIT_WRITE && host.view.waitingForTap)
    flow.onChannel(CredentialTestChannel(), host.view.tapToken)
    check(host.view.stage == KeycardCredentialStage.WAIT_CHECK && host.view.waitingForTap)
    flow.onChannel(CredentialTestChannel(), host.view.tapToken)
    check(host.view.stage == KeycardCredentialStage.REVIEW && host.view.status?.initialized == true)
    check(host.view.verifyAvailable && host.view.pukAvailable)
    flow.startVerification()
    flow.onChannel(CredentialTestChannel(), host.view.tapToken)
    check(host.view.stage == KeycardCredentialStage.VERIFIED && host.view.pinVerified)
    check(!host.view.verifyAvailable && !host.view.pukAvailable)
    check(port.cancelled && port.closed && !flow.hasSecretMaterial())
    flow.close()

    val resumedPort = CredentialTestPort(loseWriteResponse = true)
    val (resumed, resumedHost) = newCredentialFlow(resumedPort)
    resumed.start()
    resumed.confirmRisk()
    resumed.submitPin("123456".toByteArray())
    resumed.submitPin("123456".toByteArray())
    resumed.acknowledgePuk()
    resumed.onChannel(CredentialTestChannel(), resumedHost.view.tapToken)
    val staleToken = resumedHost.view.tapToken
    resumed.onTierBBackground(HostPage.KEYCARD_CREDENTIALS)
    resumed.onTierBBackground(HostPage.KEYCARD_CREDENTIALS)
    resumed.onChannel(CredentialTestChannel(), staleToken)
    check(resumedPort.cancelled && resumedPort.writes == 1 && resumedPort.checks == 0)
    check(resumedHost.view.stage == KeycardCredentialStage.WAIT_CHECK && !resumedHost.view.pukAvailable)
    resumed.retryTap()
    resumed.onChannel(CredentialTestChannel(), resumedHost.view.tapToken)
    resumed.startVerification()
    check(resumedHost.view.stage == KeycardCredentialStage.VERIFY_PIN && resumedPort.verifies == 0)
    val freshPin = "135790".toByteArray()
    resumed.submitPin(freshPin)
    check(freshPin.all { it == 0.toByte() } && resumedPort.freshPin)
    resumed.onChannel(CredentialTestChannel(), resumedHost.view.tapToken)
    check(resumedPort.verifies == 1 && resumedPort.writes == 1 && resumedHost.view.pinVerified)
    resumed.close()

    val mismatchPort = CredentialTestPort()
    val (mismatch, mismatchHost) = newCredentialFlow(mismatchPort)
    mismatch.start()
    mismatch.confirmRisk()
    mismatch.submitPin("123456".toByteArray())
    mismatch.submitPin("123457".toByteArray())
    check(mismatchHost.view.stage == KeycardCredentialStage.PIN && mismatchPort.cancelled && mismatchPort.writes == 0)
    mismatch.close()

    val unknownPort = CredentialTestPort(loseWriteResponse = true)
    val (unknown, unknownHost) = newCredentialFlow(unknownPort)
    unknown.start()
    unknown.confirmRisk()
    unknown.submitPin("123456".toByteArray())
    unknown.submitPin("123456".toByteArray())
    unknown.acknowledgePuk()
    unknown.onChannel(CredentialTestChannel(), unknownHost.view.tapToken)
    check(unknownPort.writes == 1 && unknownHost.view.stage == KeycardCredentialStage.WAIT_CHECK)
    unknown.onChannel(CredentialTestChannel(), unknownHost.view.tapToken)
    check(unknownPort.writes == 1 && unknownPort.checks == 1 && unknownHost.view.stage == KeycardCredentialStage.REVIEW)
    unknown.close()

    val uninitializedPort = CredentialTestPort(statusInitialized = false)
    val (uninitialized, uninitializedHost) = newCredentialFlow(uninitializedPort)
    uninitialized.start()
    uninitialized.confirmRisk()
    uninitialized.submitPin("123456".toByteArray())
    uninitialized.submitPin("123456".toByteArray())
    uninitialized.acknowledgePuk()
    uninitialized.onChannel(CredentialTestChannel(), uninitializedHost.view.tapToken)
    uninitialized.onChannel(CredentialTestChannel(), uninitializedHost.view.tapToken)
    check(uninitializedHost.view.stage == KeycardCredentialStage.STOPPED &&
        !uninitializedHost.view.verifyAvailable && !uninitializedHost.view.pukAvailable)
    check(!uninitialized.hasSecretMaterial() && uninitializedPort.cancelled && uninitializedPort.closed)
    uninitialized.close()

    val preflightPort = CredentialTestPort(failBeforeSend = true)
    val (preflight, preflightHost) = newCredentialFlow(preflightPort)
    preflight.start()
    preflight.confirmRisk()
    preflight.submitPin("123456".toByteArray())
    preflight.submitPin("123456".toByteArray())
    preflight.acknowledgePuk()
    preflight.onChannel(CredentialTestChannel(), preflightHost.view.tapToken)
    check(preflightHost.view.stage == KeycardCredentialStage.STOPPED &&
        !preflightPort.didAttempt && preflightPort.cancelled && !preflight.hasSecretMaterial())
    preflight.close()

    val verifyPort = CredentialTestPort(verifyFailure = SessionException.CardWrongPin(2u))
    val (verify, verifyHost) = newCredentialFlow(verifyPort)
    verify.start()
    verify.confirmRisk()
    verify.submitPin("123456".toByteArray())
    verify.submitPin("123456".toByteArray())
    verify.acknowledgePuk()
    verify.onChannel(CredentialTestChannel(), verifyHost.view.tapToken)
    verify.onChannel(CredentialTestChannel(), verifyHost.view.tapToken)
    verify.startVerification()
    verify.onChannel(CredentialTestChannel(), verifyHost.view.tapToken)
    check(verifyHost.view.stage == KeycardCredentialStage.VERIFIED && verifyHost.view.verifyRemaining == 2)
    check(verifyPort.verifies == 1)
    check(!verifyHost.view.verifyAvailable && !verifyHost.view.pukAvailable)
    check(!verify.hasSecretMaterial() && verifyPort.cancelled && verifyPort.closed)
    verify.returnToReview()
    verify.startVerification()
    check(verifyHost.view.stage == KeycardCredentialStage.REVIEW && verifyPort.verifies == 1)
    verify.close()

    val prePinPort = CredentialTestPort(verifyFailure = SessionException.InvalidCardIdentity())
    val (prePin, prePinHost) = newCredentialFlow(prePinPort)
    prePin.start()
    prePin.confirmRisk()
    prePin.submitPin("123456".toByteArray())
    prePin.submitPin("123456".toByteArray())
    prePin.acknowledgePuk()
    prePin.onChannel(CredentialTestChannel(), prePinHost.view.tapToken)
    prePin.onChannel(CredentialTestChannel(), prePinHost.view.tapToken)
    prePin.startVerification()
    prePin.onTapCancelled()
    check(prePinHost.view.stage == KeycardCredentialStage.WAIT_VERIFY &&
        !prePinHost.view.waitingForTap && prePinHost.view.verifyAvailable)
    prePin.retryTap()
    prePin.onChannel(CredentialTestChannel(), prePinHost.view.tapToken)
    check(prePinHost.view.stage == KeycardCredentialStage.WAIT_VERIFY && prePinHost.view.verifyAvailable)
    prePinPort.verifyFailure = null
    prePin.retryTap()
    prePin.onChannel(CredentialTestChannel(), prePinHost.view.tapToken)
    check(prePinHost.view.stage == KeycardCredentialStage.VERIFIED && prePinHost.view.pinVerified)
    check(!prePinHost.view.verifyAvailable && !prePinHost.view.pukAvailable && prePinPort.verifies == 2)
    check(!prePin.hasSecretMaterial() && prePinPort.cancelled && prePinPort.closed)
    prePin.close()

    val verificationStarted = CountDownLatch(1)
    val verificationRelease = CountDownLatch(1)
    val inFlightPort = CredentialTestPort(
        verificationStarted = verificationStarted,
        verificationRelease = verificationRelease,
    )
    val inFlightHost = AsyncVerifyCredentialTestHost()
    val inFlight = KeycardCredentialsFlow(
        "02".repeat(33).toByteArray(),
        inFlightHost,
        create = { _, _ -> inFlightPort },
    )
    inFlight.start()
    inFlight.confirmRisk()
    inFlight.submitPin("123456".toByteArray())
    inFlight.submitPin("123456".toByteArray())
    inFlight.acknowledgePuk()
    inFlight.onChannel(CredentialTestChannel(), inFlightHost.view.tapToken)
    inFlight.onChannel(CredentialTestChannel(), inFlightHost.view.tapToken)
    inFlight.startVerification()
    inFlight.onChannel(CredentialTestChannel(), inFlightHost.view.tapToken)
    check(verificationStarted.await(5, TimeUnit.SECONDS))
    inFlight.onTapCancelled()
    check(inFlightHost.view.stage == KeycardCredentialStage.STOPPED)
    check(!inFlightHost.view.verifyAvailable && inFlightPort.cancelled)
    verificationRelease.countDown()
    inFlightHost.joinVerification()
    check(!inFlight.hasSecretMaterial() && inFlightPort.closed)
    inFlight.retryTap()
    inFlight.startVerification()
    check(inFlightHost.view.stage == KeycardCredentialStage.STOPPED && inFlightPort.verifies == 1)
    inFlight.close()

    val cancelPort = CredentialTestPort()
    val (cancel, cancelHost) = newCredentialFlow(cancelPort)
    cancel.start()
    cancel.confirmRisk()
    cancel.submitPin("123456".toByteArray())
    cancel.submitPin("123456".toByteArray())
    cancel.acknowledgePuk()
    cancel.onTapCancelled()
    check(cancelHost.view.stage == KeycardCredentialStage.STOPPED && cancelPort.writes == 0)
    cancel.close()
}

internal class TestCardIdentityCrypto : CardIdentityCrypto {
    private val random = java.security.SecureRandom()
    private var aes = newKey("AES")
    private var mac = newKey("HmacSHA256")
    private var initialized = false
    var keyMissing = false

    override fun hasKeys(): Boolean = initialized

    override fun open(bytes: ByteArray): ByteArray {
        check(!keyMissing)
        return CardIdentityEnvelope.open(bytes, aes, mac)
    }

    override fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray {
        if (allowNewKey) {
            aes = newKey("AES")
            mac = newKey("HmacSHA256")
            keyMissing = false
        }
        check(!keyMissing)
        initialized = true
        return CardIdentityEnvelope.seal(plaintext, aes, mac)
    }

    private fun newKey(algorithm: String) =
        javax.crypto.spec.SecretKeySpec(ByteArray(32).also(random::nextBytes), algorithm)
}

private fun checkLegacyCardSlots() {
    val fixtures = java.io.File("../test-vectors/android-registry")
    val file = MemoryRegistryFile()
    val crypto = TestCardIdentityCrypto()
    val registry = CardIdentityRegistry(file, crypto)
    for ((name, count) in listOf("empty" to 0, "two" to 2, "max" to 128)) {
        val legacy = java.io.File(fixtures, "card-$name.bin").readBytes()
        file.bytes = crypto.seal(legacy, allowNewKey = true)
        val records = registry.readAll()
        check(records.map { it.colorSlot } == List(count) { it % 3 })
        check(records.all { it.label == "🐦".repeat(24) })
        check(crypto.open(file.bytes!!).contentEquals(legacy))
        if (count == 0) registry.reset() else registry.rename(records[0].key, records[0].model, records[0].label)
        val upgraded = crypto.open(file.bytes!!)
        check(upgraded[0] == 4.toByte() && upgraded.size == legacy.size + count)
        check(file.bytes!!.size <= MAX_CARD_REGISTRY_BYTES)
        check(CardIdentityRegistry(file, crypto).readAll().map { it.colorSlot } == records.map { it.colorSlot })
        for (bad in listOf(upgraded + 0, upgraded.copyOf(upgraded.size - 1),
            upgraded.copyOf().apply { this[0] = 5 }, legacy + 0)) {
            check(runCatching { registry.decodeRecords(bad) }.isFailure)
        }
        if (count > 0) {
            check(runCatching { registry.decodeRecords(upgraded.copyOf().apply { this[lastIndex] = 3 }) }.isFailure)
        }
    }
}

fun main() = runBlocking {
    org.oms.signer.i18n.installCardLanguage()
    checkLegacyCardSlots()
    val file = MemoryRegistryFile()
    val mac = TestCardIdentityCrypto()
    val registry = CardIdentityRegistry(file, mac)
    val key = hex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
    org.oms.signer.bindings.validateCardIdentityKey(key)
    check(registry.read().isEmpty())
    registry.addFromBackup(key)
    check(registry.read().single().key.contentEquals(key))
    check(runCatching { registry.addFromBackup(key) }.isFailure)

    // Unified Satochip registration alongside Keycard in the same authenticated store
    val scKey = hex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")
    org.oms.signer.bindings.validateCardIdentityKey(scKey)
    check(runCatching {
        registry.addSatochipConfirmed(
            CardModel.SATOCHIP_V0_16,
            byteArrayOf(0x02) + ByteArray(31) { 0x11 } + byteArrayOf(0x01),
            CardIdentityRecordSource.NFC_SETUP,
        )
    }.isFailure)
    registry.addSatochipConfirmed(CardModel.SATOCHIP_V0_12, key, CardIdentityRecordSource.FIRST_USE_CONFIRMED)
    registry.addSatochipConfirmed(CardModel.SATOCHIP_V0_16, scKey, CardIdentityRecordSource.NFC_SETUP)
    check(registry.read().single().key.contentEquals(key))
    check(registry.readFor(CardModel.SATOCHIP_V0_12).single().source == CardIdentityRecordSource.FIRST_USE_CONFIRMED)
    check(registry.readFor(CardModel.SATOCHIP_V0_16).single().source == CardIdentityRecordSource.NFC_SETUP)
    check(CardIdentityRecord(key, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4).sourceLabel() == "本机 NFC 写入")
    check(CardIdentityRecord(key, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4).sourceListLabel() == "本机写入")
    check(CardIdentityRecord(scKey, CardIdentityRecordSource.NFC_SETUP, CardModel.SATOCHIP_V0_16).sourceLabel() == "本机初始化")
    check(CardIdentityRecord(key, CardIdentityRecordSource.BACKUP, CardModel.KEYCARD4).sourceLabel() == "历史导入记录")
    check(CardIdentityRecord(key, CardIdentityRecordSource.BACKUP, CardModel.KEYCARD4).sourceListLabel() == "历史导入")
    check(registry.readSatochip().size == 2)
    registry.addFirstUseConfirmed(CardModel.KEYCARD4, scKey)
    check(registry.read().any { it.key.contentEquals(scKey) && it.source == CardIdentityRecordSource.FIRST_USE_CONFIRMED })
    check(CardIdentityRecord(scKey, CardIdentityRecordSource.FIRST_USE_CONFIRMED, CardModel.KEYCARD4).sourceLabel() == "首次核对保存")
    check(registry.readAll().map { it.colorSlot } == listOf(0, 1, 2, 0))
    registry.delete(key, CardModel.SATOCHIP_V0_12)
    registry.addFirstUseConfirmed(CardModel.SATOCHIP_V0_12, key)
    check(registry.readAll().map { it.colorSlot } == listOf(0, 2, 0, 1))
    registry.delete(scKey, CardModel.KEYCARD4)
    registry.delete(scKey, CardModel.SATOCHIP_V0_16)
    registry.delete(key, CardModel.SATOCHIP_V0_12)
    check(registry.readSatochip().isEmpty() && registry.read().single().key.contentEquals(key))

    // SEC-06: unkeyed SHA-256 reseal and missing Keystore key fail closed and never mint a replacement key
    val valid = requireNotNull(file.bytes).copyOf()
    fun resealUnkeyedSha256(bytes: ByteArray): ByteArray {
        val payloadSize = bytes.size - 32
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(payloadSize)).copyInto(bytes, payloadSize)
        return bytes
    }
    for (bad in listOf(valid.copyOf(valid.size - 1), valid + 0, valid.copyOf().apply { this[0] = 1 },
        valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() },
        resealUnkeyedSha256(valid.copyOf()),
        resealUnkeyedSha256(valid.copyOf().apply { this[37] = 3 }),
        resealUnkeyedSha256(valid.copyOf().apply { fill(0, 3, 38) }))) {
        file.bytes = bad
        check(runCatching { registry.read() }.isFailure)
    }
    file.bytes = valid
    mac.keyMissing = true
    check(runCatching { registry.read() }.isFailure)
    check(runCatching { registry.addFromBackup(scKey, CardModel.SATOCHIP_V0_16) }.isFailure)
    mac.keyMissing = false
    file.failRead = true
    check(runCatching { registry.read() }.isFailure)
    file.failRead = false
    file.failWrite = true
    check(runCatching { registry.delete(key) }.isFailure)
    check(registry.read().single().key.contentEquals(key))
    file.failWrite = false
    registry.delete(key)
    check(registry.read().isEmpty())
    file.bytes = byteArrayOf(1, 2, 3)
    check(runCatching { registry.read() }.isFailure)
    mac.keyMissing = true
    registry.reset()
    check(!mac.keyMissing && registry.read().isEmpty())
    val journal = MemorySetupJournal()
    val guarded = CardIdentityRegistry(file, mac, journal)
    val certificate = key + ByteArray(65)
    journal.begin(certificate)
    guarded.addFromNfc(key)
    check(guarded.read().isEmpty())
    journal.clear(certificate)
    check(guarded.read().single().source == CardIdentityRecordSource.NFC_SETUP)
    guarded.delete(key)
    val setupHost = SetupTestHost()
    val setupJournal = MemorySetupJournal()
    val setupRegistry = CardIdentityRegistry(file, mac, setupJournal)
    val setupPort = SetupTestPort(certificate).apply { lostResponse = true }
    val setup = KeycardSetupFlow(setupRegistry, setupJournal, setupHost, create = { setupPort },
        verify = { _, _ -> KeycardSetupStatus(false, false) })
    setup.start()
    check(setupHost.view.stage == KeycardSetupStage.WARNING && setupJournal.read() == null)
    setup.confirmWrite()
    check(setupHost.secretSession && setupJournal.read() != null && setupHost.view.waitingForTap)
    setup.onChannel(SetupTestChannel(), setupHost.view.tapToken)
    check(setupPort.writes == 1 && setupHost.view.stage == KeycardSetupStage.PENDING)
    check(setupRegistry.read().isEmpty())
    setup.close()
    val recoveredHost = SetupTestHost()
    var readOnlyChecks = 0
    val recovered = KeycardSetupFlow(setupRegistry, setupJournal, recoveredHost,
        verify = { _, _ -> readOnlyChecks++; KeycardSetupStatus(true, true) })
    recovered.start()
    check(recoveredHost.view.stage == KeycardSetupStage.PENDING)
    recovered.checkPending()
    recovered.onChannel(SetupTestChannel(), recoveredHost.view.tapToken)
    check(readOnlyChecks == 1 && recoveredHost.view.stage == KeycardSetupStage.REVIEW && recoveredHost.view.oldSettings)
    check(setupRegistry.read().isEmpty())
    file.failWrite = true
    recovered.confirmRegistration()
    check(setupRegistry.read().isEmpty() && setupJournal.read() != null)
    file.failWrite = false
    recovered.checkPending()
    recovered.onChannel(SetupTestChannel(), recoveredHost.view.tapToken)
    recovered.confirmRegistration()
    check(recoveredHost.view.stage == KeycardSetupStage.SUCCESS && setupJournal.read() == null)
    check(setupRegistry.read().single().source == CardIdentityRecordSource.NFC_SETUP && setupPort.writes == 1)
    setupRegistry.delete(key)

    val refusedHost = SetupTestHost()
    val refusedPort = SetupTestPort(certificate).apply { rejected = true }
    val refused = KeycardSetupFlow(setupRegistry, setupJournal, refusedHost, create = { refusedPort })
    refused.start()
    refused.confirmWrite()
    refused.onChannel(SetupTestChannel(), refusedHost.view.tapToken)
    check(refusedHost.view.stage == KeycardSetupStage.STOPPED && refusedPort.writes == 0 && setupJournal.read() == null)
    refused.close()
    val cancelledHost = SetupTestHost()
    val cancelledPort = SetupTestPort(certificate)
    val cancelled = KeycardSetupFlow(setupRegistry, setupJournal, cancelledHost, create = { cancelledPort })
    cancelled.start()
    cancelled.confirmWrite()
    cancelled.close()?.close()
    check(cancelledPort.cancelled && cancelledPort.writes == 0 && setupJournal.read() == null)

    val clearHost = SetupTestHost()
    val clearPort = SetupTestPort(certificate)
    val clearFlow = KeycardSetupFlow(setupRegistry, setupJournal, clearHost, create = { clearPort },
        verify = { _, _ -> KeycardSetupStatus(false, false) })
    clearFlow.start()
    clearFlow.confirmWrite()
    setupJournal.failClear = true
    clearFlow.onChannel(SetupTestChannel(), clearHost.view.tapToken)
    check(clearHost.view.stage == KeycardSetupStage.PENDING && setupRegistry.read().isEmpty())
    setupJournal.failClear = false
    clearFlow.checkPending()
    clearFlow.onChannel(SetupTestChannel(), clearHost.view.tapToken)
    check(clearHost.view.stage == KeycardSetupStage.SUCCESS && setupRegistry.read().size == 1)
    setupRegistry.delete(key)
    val testKey = File.createTempFile("oms-public-test-key-", ".der")
    try {
        val writable = WritableSetupCard(testKey)
        val ffiSetup = FfiKeycardSetupPort()
        ffiSetup.confirm()
        val setupStatus = ffiSetup.write(writable)
        check(!setupStatus.initialized && !setupStatus.hasWallet && ffiSetup.attempted())
        check(writable.closed && writable.instructions == listOf(0xa4, 0xa4, 0xe2, 0xa4, 0xa4, 0x10))
        ffiSetup.close()
        testKey.writeBytes(hex("302e0201010420" + "00".repeat(31) + "05" + "a00706052b8104000a"))
        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val lifecycleJournal = MemorySetupJournal()
        val lifecycleRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto(), lifecycleJournal)
        var exited = false
        val lifecycle = SessionController(dispatcher = dispatcher, exitProcess = { exited = true },
            keycardRegistry = lifecycleRegistry, keycardSetupJournal = lifecycleJournal)
        lifecycle.finishStartupRiskSave(true)
        lifecycle.restoreCardActions(CardModel.KEYCARD4)
        lifecycle.beginKeycardSetup()
        lifecycle.keycardSetup.confirmWrite()
        check(lifecycle.state.value.keycardSetup?.stage == KeycardSetupStage.WAIT_WRITE && lifecycleJournal.read() != null)
        lifecycle.background()
        withTimeout(5000) { while (!exited) delay(1) }
        check(lifecycleJournal.read() == null && lifecycleRegistry.read().isEmpty())
        val preflightFile = MemoryRegistryFile().also { it.failRead = true }
        val preflightRegistry = CardIdentityRegistry(preflightFile, TestCardIdentityCrypto(), MemorySetupJournal())
        val preflight = SessionController(dispatcher = dispatcher, exitProcess = {},
            keycardRegistry = preflightRegistry, keycardSetupJournal = MemorySetupJournal())
        preflight.finishStartupRiskSave(true)
        preflight.restoreCardActions(CardModel.KEYCARD4)
        preflight.beginKeycardSetup()
        check(preflight.state.value.page == HostPage.KEYCARD_REGISTRY && preflight.state.value.cardRegistry.error != null) {
            "a new identity must not be written when the registry cannot be read"
        }
        check(preflight.state.value.keycardSetup == null)
        preflightFile.failRead = false
        preflight.backFromKeycardRegistry()
        preflight.beginKeycardSetup()
        check(preflight.state.value.page == HostPage.KEYCARD_SETUP && preflight.state.value.keycardSetup != null)
        val credentialJournal = MemorySetupJournal()
        val credentialRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto(), credentialJournal)
        credentialRegistry.addFromBackup(key)
        var credentialExited = false
        val credentialLifecycle = SessionController(dispatcher = dispatcher,
            exitProcess = { credentialExited = true },
            keycardRegistry = credentialRegistry, keycardSetupJournal = credentialJournal,
            keycardPendingReset = MemoryPendingReset())
        credentialLifecycle.finishStartupRiskSave(true)
        credentialLifecycle.restoreCardActions(CardModel.KEYCARD4)
        credentialLifecycle.showKeycardRegistry()
        credentialLifecycle.showKeycardDetail(key)
        credentialLifecycle.startKeycardCredentials(key)
        check(credentialLifecycle.state.value.page == HostPage.KEYCARD_CREDENTIALS)
        credentialLifecycle.keycardCredentials.confirmRisk()
        val credPinRevisionBeforeBg = credentialLifecycle.state.value.keycardCredentials?.pinRevision ?: 0
        credentialLifecycle.background()
        check(!credentialExited && credentialLifecycle.state.value.page == HostPage.KEYCARD_CREDENTIALS &&
            (credentialLifecycle.state.value.keycardCredentials?.pinRevision ?: 0) > credPinRevisionBeforeBg) {
            "Tier B empty PIN keypad must clear revision and keep KEYCARD_CREDENTIALS across background"
        }
        credentialLifecycle.foreground()
        credentialLifecycle.keycardCredentials.submitPin("123456".toByteArray())
        check(credentialLifecycle.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN_CONFIRM)
        credentialLifecycle.background()
        check(!credentialExited && credentialLifecycle.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN) {
            "Background must clear the first PIN and keep the credential flow"
        }
        for (verified in listOf(true, false)) {
            var result: Pair<Boolean, CardModel?>? = null
            var finished = false
            val host = SessionController(dispatcher = dispatcher, exitProcess = { finished = true },
                onSessionClosed = { cleaned, model, _ -> result = cleaned to model },
                keycardRegistry = credentialRegistry, keycardSetupJournal = credentialJournal,
                keycardPendingReset = MemoryPendingReset())
            host.finishStartupRiskSave(true)
            host.restoreCardActions(CardModel.KEYCARD4)
            host.showKeycardRegistry()
            host.showKeycardDetail(key)
            host.startKeycardCredentials(key)
            host.keycardCredentials.confirmRisk()
            val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val state = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
            state.value = state.value.copy(keycardCredentials = KeycardCredentialView(
                stage = KeycardCredentialStage.VERIFIED, pinVerified = verified))
            host.leaveKeycardCredentials()
            withTimeout(5000) { while (!finished) delay(1) }
            check(result == (true to if (verified) CardModel.KEYCARD4 else null))
        }
        run {
            val linearHost = SessionController(dispatcher = dispatcher, exitProcess = {},
                keycardRegistry = credentialRegistry, keycardSetupJournal = credentialJournal,
                keycardPendingReset = MemoryPendingReset())
            linearHost.finishStartupRiskSave(true)
            linearHost.restoreCardActions(CardModel.KEYCARD4)
            linearHost.startKeycardCredentials(key)
            val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val linearState = stateField.get(linearHost) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
            linearState.value = linearState.value.copy(keycardCredentials = KeycardCredentialView(
                stage = KeycardCredentialStage.REVIEW,
                status = KeycardCredentialStatus(true, 3u, 5u, false),
            ))
            linearHost.continueKeycardEnrollment(File("src/main/assets/bip39-english.txt").readLines())
            check(!linearHost.state.value.enrollingWallet &&
                linearHost.state.value.page == HostPage.CARD_INIT &&
                linearHost.state.value.cardInit?.stage == CardInitStage.SOURCE) {
                "Card Tools linear Keycard credential continuation must transition directly to CARD_INIT SOURCE"
            }
            linearHost.endSession()
        }
        val controller = SessionController(dispatcher = dispatcher, exitProcess = {}, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        val card = VectorCard(testKey)
        registry.addFirstUseConfirmed(CardModel.KEYCARD4, card.identity)
        controller.finishStartupRiskSave(true)
        controller.restoreCardActions(CardModel.KEYCARD4)
        controller.showKeycardRegistry()
        check(controller.state.value.page == HostPage.KEYCARD_REGISTRY)
        check(registry.read().single().key.contentEquals(card.identity))
        check(controller.state.value.cardRegistry.records.single().key.contentEquals(card.identity))
        controller.showKeycardDetail(card.identity)
        check(controller.state.value.page == HostPage.KEYCARD_DETAIL)
        controller.showKeycardRegistry()
        controller.backFromKeycardRegistry()
        controller.beginKeycardSign()
        check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
        val signProbe = VectorCard(testKey)
        controller.authorizeCardFirstUse(signProbe, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.cardSession.keycardIdentityStatus ==
            org.oms.signer.bindings.KeycardIdentityStatus.REGISTERED)
        controller.confirmCardIdentity()
        check(controller.state.value.page == HostPage.ACCOUNT)
        controller.leaveAccountSelection()
        check(controller.state.value.page == HostPage.CARD_ACTIONS)
        controller.beginKeycardSign()
        val accountProbe = VectorCard(testKey)
        controller.authorizeCardFirstUse(accountProbe, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        controller.confirmCardIdentity()
        controller.applyAccountSelection(3u, org.oms.signer.bindings.AccountType.P2WSH)
        check(controller.state.value.page == HostPage.CARD_FIRST_TAP)
        check(controller.state.value.accountSelection == null && controller.state.value.cardSession.pinAllowed)
        controller.cancelCardIdentityFlow()
        registry.delete(card.identity)
        file.bytes = byteArrayOf(1, 2, 3)
        controller.showKeycardRegistry()
        check(controller.state.value.cardRegistry.error != null)
        registry.reset()
        controller.showKeycardRegistry()
        check(controller.state.value.cardRegistry.error == null && registry.read().isEmpty())

        controller.backFromKeycardRegistry()
        suspend fun idle() = withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        suspend fun probeUnknown(): Long {
            controller.beginKeycardSign()
            val token = controller.state.value.cardSession.attemptToken
            val probe = VectorCard(testKey)
            controller.authorizeCardFirstUse(probe, token)
            idle()
            check(probe.instructions == listOf(0xa4, 0x10) && probe.closed)
            check(controller.state.value.cardSession.canAcceptRisk && !controller.state.value.cardSession.pinAllowed)
            return token
        }
        probeUnknown()
        controller.confirmCardIdentity()
        val withoutConsent = "246810".toByteArray()
        check(!controller.submitCardPin(withoutConsent) && withoutConsent.all { it == 0.toByte() })
        controller.acceptUnknownCardRisk()
        check(controller.state.value.page == HostPage.ACCOUNT)
        controller.applyAccountSelection(0u, org.oms.signer.bindings.AccountType.P2WPKH)
        check(controller.state.value.cardSession.pinAllowed)
        check(controller.submitCardPin("246810".toByteArray()))
        val cancelledToken = controller.state.value.cardSession.attemptToken
        controller.cancelCardIdentityFlow()
        val cancelled = VectorCard(testKey)
        controller.authorizeCardFirstUse(cancelled, cancelledToken)
        check(cancelled.instructions.isEmpty() && cancelled.closed)

        val probeToken = probeUnknown()
        controller.acceptUnknownCardRisk()
        controller.applyAccountSelection(0u, org.oms.signer.bindings.AccountType.P2WPKH)
        check(controller.submitCardPin("246810".toByteArray()))
        val stale = VectorCard(testKey)
        controller.authorizeCardFirstUse(stale, probeToken)
        check(stale.instructions.isEmpty() && stale.closed)
        val corrupt = VectorCard(testKey, corruptPinResponse = true)
        controller.authorizeCardFirstUse(corrupt, controller.state.value.cardSession.attemptToken)
        idle()
        check(corrupt.instructions == listOf(0xa4, 0x10, 0x18) && corrupt.closed)
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
        check(!controller.state.value.cardSession.pinAllowed && !controller.state.value.cardSession.canAcceptRisk)
        check(controller.state.value.wallet == null && controller.state.value.transaction.signProgress == null)
        check(registry.read().isEmpty())
    } finally {
        testKey.delete()
    }
    checkCredentialFlow()
    checkKeycardWalletFlow()
    checkKeycardRestorePassphraseIsRepeated()
    checkKeycardEntropyFlow()
    checkCardLabelAndDeviceAuth(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
    println("PASS: Keycard identity setup, credential and wallet flows, read-only recovery, registry labels/HMAC, device-credential write gates and unknown-card authorization")
}

private class RecordingDeviceAuthenticator(
    var nextResult: DeviceAuthResult = DeviceAuthResult.AUTHENTICATED,
) : DeviceAuthenticator {
    val requests = mutableListOf<String>()
    override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) {
        requests += title
        onResult(nextResult)
    }
}

private suspend fun checkCardLabelAndDeviceAuth(dispatcher: CoroutineDispatcher) {
    val key1 = hex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
    val key2 = hex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")
    val file = MemoryRegistryFile()
    val mac = TestCardIdentityCrypto()
    val registry = CardIdentityRegistry(file, mac)

    // Default numbering per family, custom labels, rename, and validation.
    registry.addFromBackup(key1, CardModel.KEYCARD4)
    registry.addFromBackup(key2, CardModel.SATOCHIP_V0_16)
    val initial = registry.readAll()
    check(initial.single { it.model == CardModel.KEYCARD4 }.label == "Keycard #1")
    check(initial.single { it.model == CardModel.SATOCHIP_V0_16 }.label == "Satochip #1")
    check(registry.nextDefaultLabel(CardModel.KEYCARD4) == "Keycard #2")
    check(registry.nextDefaultLabel(CardModel.SATOCHIP_V0_12) == "Satochip #2")
    check(normalizeCardLabel("  ") == null)
    check(normalizeCardLabel("a\nb") == null)
    check(normalizeCardLabel("x".repeat(CARD_LABEL_MAX_LENGTH + 1)) == null)
    check(normalizeCardLabel("  主用金库卡 #1  ") == "主用金库卡 #1")

    val renamed = registry.rename(key1, CardModel.KEYCARD4, "主用金库卡")
    check(renamed.label == "主用金库卡")
    check(registry.readFor(CardModel.KEYCARD4).single().label == "主用金库卡")
    check(runCatching { registry.rename(key1, CardModel.KEYCARD4, "") }.isFailure)

    // Tampering with any label byte inside the authenticated file must fail closed (never empty).
    val validV3 = file.bytes!!.copyOf()
    val labelByteIndex = 3 + 36 // first UTF-8 byte of the first record's label
    val tampered = validV3.copyOf().apply { this[labelByteIndex] = (this[labelByteIndex].toInt() xor 0x01).toByte() }
    file.bytes = tampered
    check(runCatching { registry.readAll() }.isFailure) { "tampered label byte must fail HMAC verification" }
    file.bytes = validV3

    file.bytes = null
    check(runCatching { registry.readAll() }.isFailure) { "disappearing registry must not appear empty" }
    check(runCatching { registry.addFromBackup(key1, CardModel.KEYCARD4) }.isFailure)
    file.bytes = validV3
    registry.delete(key1, CardModel.KEYCARD4)

    // In-session card registry operations (rename, delete, reset, backup recovery) skip secondary device-auth prompts.
    val auth = RecordingDeviceAuthenticator(DeviceAuthResult.CANCELLED)
    val controller = SessionController(
        dispatcher = dispatcher,
        exitProcess = {},
        keycardRegistry = registry,
        keycardPendingReset = MemoryPendingReset(),
        deviceAuthenticator = auth,
    )
    controller.showCardTools()
    controller.showKeycardRegistry()
    controller.showKeycardDetail(key2, CardModel.SATOCHIP_V0_16)
    controller.renameKeycardRecord("已免密改名")
    check(auth.requests.isEmpty() && registry.readAll().single().label == "已免密改名") {
        "in-session rename must complete without secondary system lock prompt"
    }
    check(controller.state.value.cardRegistry.selected?.label == "已免密改名")

    controller.deleteKeycardRecord()
    check(auth.requests.isEmpty() && registry.readAll().isEmpty()) {
        "in-session delete must complete without secondary system lock prompt"
    }
    check(controller.state.value.page == HostPage.KEYCARD_REGISTRY)

    // KeycardSetupFlow auto-remembers blank card without oldSettings and routes through REVIEW when oldSettings exist.
    val setupJournal = MemorySetupJournal()
    val setupRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto(), setupJournal)
    val cert = key1 + ByteArray(65)
    var readyCalled = 0
    val setupHost = object : KeycardSetupHost {
        var view = KeycardSetupView()
        override fun checkOwner() = Unit
        override fun available() = true
        override fun beginSecretSession() = Unit
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = done(runCatching(work))
        override fun publish(view: KeycardSetupView) { this.view = view }
        override fun onIdentityReady(identityKey: ByteArray, status: KeycardSetupStatus): Boolean {
            readyCalled++
            return false
        }
    }
    val blankFlow = KeycardSetupFlow(setupRegistry, setupJournal, setupHost, create = { SetupTestPort(cert) },
        verify = { _, _ -> KeycardSetupStatus(false, false) })
    blankFlow.start()
    blankFlow.confirmWrite()
    blankFlow.onChannel(SetupTestChannel(), setupHost.view.tapToken)
    check(readyCalled == 1 && setupHost.view.stage == KeycardSetupStage.SUCCESS &&
        setupRegistry.read().single().displayName == "Keycard #1" &&
        setupRegistry.read().single().source == CardIdentityRecordSource.NFC_SETUP)
    setupRegistry.delete(key1)

    val oldFlow = KeycardSetupFlow(setupRegistry, setupJournal, setupHost, create = { SetupTestPort(cert).apply { oldSettings = true } },
        verify = { _, _ -> KeycardSetupStatus(true, false) })
    oldFlow.start()
    oldFlow.confirmWrite()
    oldFlow.onChannel(SetupTestChannel(), setupHost.view.tapToken)
    check(setupHost.view.stage == KeycardSetupStage.REVIEW && setupRegistry.read().isEmpty())
    oldFlow.confirmRegistration("自刷主力卡")
    check(setupHost.view.stage == KeycardSetupStage.SUCCESS && setupRegistry.read().single().label == "自刷主力卡")

    // Associated wallet query, fail-closed delete guard, and cross-network jump vs prompt.
    val linkedKey = key2
    val guardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
    guardRegistry.addFromBackup(linkedKey, CardModel.KEYCARD4)
    val mainWalletId = java.util.UUID.randomUUID()
    val signetWalletId = java.util.UUID.randomUUID()
    val mainWallet = LinkedWalletSummary(
        mainWalletId, "主网日常", AppNetwork.BITCOIN,
        org.oms.signer.bindings.AccountType.P2WPKH, "m/84h/0h/0h", pendingMultisig = false,
    )
    val signetWallet = LinkedWalletSummary(
        signetWalletId, "Signet 测试", AppNetwork.SIGNET,
        org.oms.signer.bindings.AccountType.P2WPKH, "m/84h/1h/0h", pendingMultisig = false,
    )
    var lookupMode: AssociatedWalletsLookup = AssociatedWalletsLookup.Ready(listOf(mainWallet, signetWallet))
    val openedWallets = mutableListOf<java.util.UUID>()
    val guardController = SessionController(
        dispatcher = dispatcher,
        exitProcess = {},
        keycardRegistry = guardRegistry,
        keycardPendingReset = MemoryPendingReset(),
        deviceAuthenticator = auth,
        queryAssociatedWallets = { _, _ -> lookupMode },
        onOpenLinkedWallet = { id -> openedWallets += id; true },
    )
    guardController.selectHomeNetwork(AppNetwork.BITCOIN)
    guardController.showCardTools()
    guardController.showKeycardRegistry()
    guardController.showKeycardDetail(linkedKey, CardModel.KEYCARD4)
    val loaded = guardController.state.value.cardRegistry.associatedWallets as AssociatedWalletsLookup.Ready
    check(loaded.wallets.size == 2)

    guardController.deleteKeycardRecord()
    check(guardRegistry.readAll().size == 1 && guardController.state.value.cardRegistry.deleteBlockedExpandWallets)

    guardController.openLinkedWallet(signetWallet)
    check(guardController.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(guardController.state.value.cardRegistry.crossNetworkNotice?.contains("Signet") == true)
    check(openedWallets.isEmpty())

    guardController.openLinkedWallet(mainWallet)
    check(openedWallets == listOf(mainWalletId) && guardController.state.value.cardRegistry.crossNetworkNotice == null)

    guardController.showCardTools()
    guardController.showKeycardRegistry()
    guardController.showKeycardDetail(linkedKey, CardModel.KEYCARD4)
    lookupMode = AssociatedWalletsLookup.Unavailable("密码保护已锁定")
    guardController.deleteKeycardRecord()
    check(guardRegistry.readAll().size == 1 && guardController.state.value.cardRegistry.error?.contains("已锁定") == true)

    lookupMode = AssociatedWalletsLookup.Unavailable("读取失败")
    guardController.deleteKeycardRecord()
    check(guardRegistry.readAll().size == 1 && guardController.state.value.cardRegistry.error?.contains("失败") == true)

    lookupMode = AssociatedWalletsLookup.Ready(emptyList())
    guardController.deleteKeycardRecord()
    check(guardRegistry.readAll().isEmpty() && guardController.state.value.page == HostPage.KEYCARD_REGISTRY)

    // P32 refresh-before-confirm never deletes on initial Unavailable -> Ready(empty), and atomic guard blocks late link/lock.
    guardRegistry.addFromBackup(linkedKey, CardModel.KEYCARD4)
    var guardResult: GuardedCardWriteResult = GuardedCardWriteResult.Blocked(listOf(mainWallet))
    var guardWrites = 0
    var recoveryExits = 0
    var openProfileCalls = 0
    val atomicController = SessionController(
        dispatcher = dispatcher,
        exitProcess = { recoveryExits++ },
        keycardRegistry = guardRegistry,
        keycardPendingReset = MemoryPendingReset(),
        deviceAuthenticator = auth,
        queryAssociatedWallets = { _, _ -> lookupMode },
        guardedCardDelete = { _, write ->
            guardWrites++
            if (guardResult == GuardedCardWriteResult.Committed) write()
            guardResult
        },
        onOpenLinkedWallet = { openProfileCalls++; true },
    )
    atomicController.selectHomeNetwork(AppNetwork.BITCOIN)
    atomicController.showCardTools()
    atomicController.showKeycardRegistry()
    lookupMode = AssociatedWalletsLookup.Unavailable("存储暂时不可用")
    atomicController.showKeycardDetail(linkedKey, CardModel.KEYCARD4)
    check(atomicController.state.value.cardRegistry.associatedWallets is AssociatedWalletsLookup.Unavailable)
    lookupMode = AssociatedWalletsLookup.Ready(emptyList())
    val refreshed = atomicController.refreshCardAssociatedWallets()
    check(refreshed is AssociatedWalletsLookup.Ready && refreshed.wallets.isEmpty())
    check(guardWrites == 0 && guardRegistry.readAll().size == 1) { "refreshCardAssociatedWallets must never write or skip confirmation" }

    // Atomic guard rejects delete if a concurrent wallet link or relock occurred after UI check.
    guardResult = GuardedCardWriteResult.Blocked(listOf(mainWallet))
    atomicController.deleteKeycardRecord()
    check(guardWrites == 1 && guardRegistry.readAll().size == 1 && atomicController.state.value.cardRegistry.deleteBlockedExpandWallets)
    guardResult = GuardedCardWriteResult.Unavailable("密码保护已重锁")
    atomicController.deleteKeycardRecord()
    check(guardWrites == 2 && guardRegistry.readAll().size == 1 && atomicController.state.value.cardRegistry.error == "密码保护已重锁")
    guardResult = GuardedCardWriteResult.Committed
    atomicController.deleteKeycardRecord()
    check(guardWrites == 3 && guardRegistry.readAll().isEmpty() && atomicController.state.value.page == HostPage.KEYCARD_REGISTRY)

    // :session recovery P31/P32 (e.g. from KEYCARD_OTHER failure) hands openProfileId back cleanly on same network.
    guardRegistry.addFromBackup(linkedKey, CardModel.KEYCARD4)
    val childController = SessionController(
        dispatcher = dispatcher,
        exitProcess = { recoveryExits++ },
        keycardRegistry = guardRegistry,
        keycardPendingReset = MemoryPendingReset(),
        deviceAuthenticator = auth,
        secretsAllowed = true,
        queryAssociatedWallets = { _, _ -> AssociatedWalletsLookup.Ready(listOf(mainWallet)) },
        onOpenLinkedWallet = null,
    )
    childController.selectHomeNetwork(AppNetwork.BITCOIN)
    childController.showCardTools()
    childController.showKeycardRegistry()
    childController.showKeycardDetail(linkedKey, CardModel.KEYCARD4)
    childController.openLinkedWallet(mainWallet)
    withTimeout(5000) { while (recoveryExits == 0) delay(1) }
    check(childController.takeOpenProfileId() == mainWalletId)
}
