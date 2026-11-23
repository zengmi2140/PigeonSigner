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
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.ui.sourceLabel
import org.oms.signer.ui.sourceListLabel
import java.io.File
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
) : KeycardCredentialPort {
    var writes = 0
    var checks = 0
    var verifies = 0
    var didAttempt = false
    var cancelled = false
    var closed = false
    override fun confirm(confirmation: ByteArray) {
        if (!confirmation.contentEquals("123456".toByteArray())) throw SessionException.PinMismatch()
    }
    override fun pukDigits() = "987654321098".toByteArray()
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
    override fun verifyPin(channel: CardChannel) {
        verifies++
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
    var retryAction: () -> Unit = {},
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
        return KeycardWalletStatus(verifyHasWallet)
    }
    override fun retry(pin: ByteArray) {
        retries++
        check(pin.size == 6)
        retryAction()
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
    override fun beginWords(count: Int) = Unit
    override fun replaceWord(position: Int, index: Int) = Unit
    override fun wordAt(position: Int) = 0
    override fun pushWord(index: Int) = Unit
    override fun popWord() = Unit
    override fun clearWords() = Unit
    override fun finishWords() = Unit
    override fun wordCount() = 12
    override fun choosePassphrase(passphrase: ByteArray, network: AppNetwork, account: UInt) = material
    override fun cancel() {}
    override fun close() {}
}

private class WalletTestPorts(
    private val backup: CardInitBackupPort,
    private val onEntropy: (() -> CardEntropyPort)? = null,
    private val onMixed: ((CardEntropyPort) -> CardInitGenerationPort)? = null,
) : CardInitPorts {
    var entropyFetches = 0
    var mixedGenerations = 0
    override fun generate(wordCount: Int): CardInitGenerationPort = error("not used")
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
    override fun regenerate(wordCount: Int) = Unit
    override fun wordAt(position: Int) = position
    override fun setVerificationWord(position: Int, index: Int) = Unit
    override fun verifyBackup() = Unit
    override fun finish(passphrase: ByteArray, confirmation: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort = error("not used")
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

    fun reachFingerprint() {
        flow.start(List(2048) { "w$it" })
        check(host.view.stage == CardInitStage.SOURCE && host.view.model == CardModel.KEYCARD4)
        flow.chooseBackup()
        check(host.view.stage == CardInitStage.BACKUP_ENTRY)
        flow.showScanner()
        check(host.view.stage == CardInitStage.BACKUP_SCAN)
        flow.acceptScannedBackup(backup)
        check(host.view.stage == CardInitStage.PASSPHRASE_CHOICE)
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
    val unknown = WalletFlowRig(unknownPort)
    unknown.reachWrite()
    unknown.tap()
    check(unknownPort.writes == 1 && unknown.host.view.stage == CardInitStage.VERIFY && unknown.host.view.waitingForTap)
    check(unknown.material.seeds == 1)
    unknown.tap()
    check(unknownPort.writes == 1 && unknownPort.verifies == 1 && unknown.host.view.stage == CardInitStage.RESULT)
    unknown.flow.close()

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

    // A refused PIN returns to the keyboard and is replaced, never reused.
    val refusedPort = WalletTestPort()
    refusedPort.writeAction = { throw CardInitException.WrongPin(2u) }
    val refused = WalletFlowRig(refusedPort)
    refused.reachWrite()
    refused.tap()
    check(refused.host.view.stage == CardInitStage.PIN && refused.host.view.notice?.problem == CardInitProblem.WRONG_PIN)
    refused.flow.submitPin("135790".toByteArray())
    check(refusedPort.retries == 1 && refused.material.seeds == 1)
    check(refused.host.view.stage == CardInitStage.WRITE && refused.host.view.waitingForTap)
    refused.flow.close()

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
    val (flow, host) = newCredentialFlow(CredentialTestPort())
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
    flow.startVerification()
    flow.onChannel(CredentialTestChannel(), host.view.tapToken)
    check(host.view.stage == KeycardCredentialStage.VERIFIED && host.view.pinVerified)
    check(flow.close() != null)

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

    val preflightPort = CredentialTestPort(failBeforeSend = true)
    val (preflight, preflightHost) = newCredentialFlow(preflightPort)
    preflight.start()
    preflight.confirmRisk()
    preflight.submitPin("123456".toByteArray())
    preflight.submitPin("123456".toByteArray())
    preflight.acknowledgePuk()
    preflight.onChannel(CredentialTestChannel(), preflightHost.view.tapToken)
    check(preflightHost.view.stage == KeycardCredentialStage.STOPPED && !preflightPort.didAttempt)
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
    verify.close()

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

internal class TestRegistryMacProvider : RegistryMacProvider {
    var keyBytes: ByteArray = ByteArray(32) { (it + 1).toByte() }
    var keyMissing: Boolean = false
    var failVerify: Boolean = false

    override fun sign(payload: ByteArray, allowNewKey: Boolean): ByteArray {
        if (allowNewKey) {
            keyMissing = false
            keyBytes = ByteArray(32) { (it + 7).toByte() }
        }
        check(!keyMissing) { "Keystore key missing" }
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(keyBytes, "HmacSHA256"))
        return mac.doFinal(payload)
    }

    override fun verify(payload: ByteArray, tag: ByteArray): Boolean {
        if (failVerify || keyMissing || tag.size != 32) return false
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(keyBytes, "HmacSHA256"))
        return java.security.MessageDigest.isEqual(mac.doFinal(payload), tag)
    }
}

fun main() = runBlocking {
    val file = MemoryRegistryFile()
    val mac = TestRegistryMacProvider()
    val registry = CardIdentityRegistry(file, mac)
    val backup = "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f"
    val key = org.oms.signer.bindings.parseKeycardIdentityBackup(backup)
    check(registry.read().isEmpty())
    registry.addFromBackup(key)
    check(registry.read().single().key.contentEquals(key))
    check(runCatching { registry.addFromBackup(key) }.isFailure)

    // Unified Satochip registration alongside Keycard in the same authenticated store
    val scKey = org.oms.signer.bindings.parseSatochipIdentityBackup(
        org.oms.signer.bindings.satochipIdentityBackup(
            CardModel.SATOCHIP_V0_16,
            hex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5"),
        )
    ).identityPublicKey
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
    check(CardIdentityRecord(key, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4).sourceLabel() == "本机 NFC 明文写入")
    check(CardIdentityRecord(key, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4).sourceListLabel() == "本机 NFC 明文写入")
    check(CardIdentityRecord(scKey, CardIdentityRecordSource.NFC_SETUP, CardModel.SATOCHIP_V0_16).sourceLabel() == "本机 NFC 初始化")
    check(CardIdentityRecord(key, CardIdentityRecordSource.BACKUP, CardModel.KEYCARD4).sourceLabel() == "独立可信备份")
    check(CardIdentityRecord(key, CardIdentityRecordSource.BACKUP, CardModel.KEYCARD4).sourceListLabel() == "来自独立备份")
    check(registry.readSatochip().size == 2)
    registry.addFirstUseConfirmed(CardModel.KEYCARD4, scKey)
    check(registry.read().any { it.key.contentEquals(scKey) && it.source == CardIdentityRecordSource.FIRST_USE_CONFIRMED })
    check(CardIdentityRecord(scKey, CardIdentityRecordSource.FIRST_USE_CONFIRMED, CardModel.KEYCARD4).sourceLabel() == "首次核对确认")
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
    clearFlow.onChannel(SetupTestChannel(), clearHost.view.tapToken)
    setupJournal.failClear = true
    clearFlow.confirmRegistration()
    check(clearHost.view.stage == KeycardSetupStage.PENDING && setupRegistry.read().isEmpty())
    setupJournal.failClear = false
    clearFlow.checkPending()
    clearFlow.onChannel(SetupTestChannel(), clearHost.view.tapToken)
    clearFlow.confirmRegistration()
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
        val lifecycleRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider(), lifecycleJournal)
        var exited = false
        val lifecycle = SessionController(true, dispatcher = dispatcher, exitProcess = { exited = true },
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
        val preflightRegistry = CardIdentityRegistry(preflightFile, TestRegistryMacProvider(), MemorySetupJournal())
        val preflight = SessionController(true, dispatcher = dispatcher, exitProcess = {},
            keycardRegistry = preflightRegistry, keycardSetupJournal = MemorySetupJournal())
        preflight.finishStartupRiskSave(true)
        preflight.restoreCardActions(CardModel.KEYCARD4)
        preflight.beginKeycardSetup()
        check(preflight.state.value.page == HostPage.KEYCARD_REGISTRY && preflight.state.value.cardRegistry.damaged) {
            "a new identity must not be written when the registry cannot be read"
        }
        check(preflight.state.value.keycardSetup == null)
        preflightFile.failRead = false
        preflight.backFromKeycardRegistry()
        preflight.beginKeycardSetup()
        check(preflight.state.value.page == HostPage.KEYCARD_SETUP && preflight.state.value.keycardSetup != null)
        val credentialJournal = MemorySetupJournal()
        val credentialRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider(), credentialJournal)
        credentialRegistry.addFromBackup(key)
        var credentialExited = false
        val credentialLifecycle = SessionController(true, dispatcher = dispatcher,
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
        withTimeout(5000) { while (!credentialExited) delay(1) }
        for (verified in listOf(true, false)) {
            var result: Pair<Boolean, CardModel?>? = null
            var finished = false
            val host = SessionController(true, dispatcher = dispatcher, exitProcess = { finished = true },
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
        val controller = SessionController(true, dispatcher = dispatcher, exitProcess = {}, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        controller.showCardTools()
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        val card = VectorCard(testKey)
        val recoveryBackup = keycardIdentityBackup(card.identity)
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup))
        check(controller.state.value.page == HostPage.KEYCARD_RECOVERY && registry.read().isEmpty())
        controller.confirmCardIdentity()
        check(!controller.state.value.cardSession.pinAllowed && registry.read().isEmpty())
        controller.confirmKeycardBackupSource()
        check(controller.state.value.cardSession.recovering && controller.state.value.cardSession.waitingForTap)
        val pin = "246810".toByteArray()
        check(!controller.submitCardPin(pin) && pin.all { it == 0.toByte() })
        controller.authorizeCardFirstUse(card, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(card.instructions == listOf(0xa4, 0x10) && card.closed)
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
        controller.showKeycardRegistry()
        controller.showKeycardDetail(card.identity)
        controller.showKeycardBackup()
        check(controller.state.value.cardRegistry.backupText == recoveryBackup)
        controller.showKeycardRegistry()
        registry.delete(card.identity)
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        controller.publicScanResult(PublicScanResult.Address(backup))
        controller.confirmKeycardBackupSource()
        val wrongCard = VectorCard(testKey)
        controller.authorizeCardFirstUse(wrongCard, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(registry.read().isEmpty() && controller.state.value.cardSession.recovering)
        check(!controller.state.value.cardSession.pinAllowed && wrongCard.instructions == listOf(0xa4, 0x10))
        val cancelledAttempt = controller.state.value.cardSession.attemptToken
        controller.cancelCardIdentityFlow()
        val late = VectorCard(testKey)
        controller.authorizeCardFirstUse(late, cancelledAttempt)
        check(late.instructions.isEmpty() && late.closed && registry.read().isEmpty())
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup.dropLast(1) + "x"))
        check(controller.state.value.scanError != null && registry.read().isEmpty())
        controller.restartScanner()
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup))
        controller.confirmKeycardBackupSource()
        file.failWrite = true
        val writeFailureCard = VectorCard(testKey)
        controller.authorizeCardFirstUse(writeFailureCard, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.KEYCARD_REGISTRY && controller.state.value.cardRegistry.error != null)
        file.failWrite = false
        check(registry.read().isEmpty())
        check(writeFailureCard.instructions == listOf(0xa4, 0x10))
        file.bytes = byteArrayOf(1, 2, 3)
        controller.showKeycardRegistry()
        check(controller.state.value.cardRegistry.damaged)
        controller.confirmKeycardRegistryReset()
        check(runCatching { registry.read() }.isFailure)
        controller.requestKeycardRegistryReset()
        controller.confirmKeycardRegistryReset()
        check(registry.read().isEmpty() && !controller.state.value.cardRegistry.damaged)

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
    val mac = TestRegistryMacProvider()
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

    // Legacy V2 file compatibility: reads with generated default labels, rewrites as V3.
    val v2Payload = ByteArray(3 + 35)
    v2Payload[0] = 2 // VERSION_V2
    v2Payload[1] = 0
    v2Payload[2] = 1
    v2Payload[3] = 3 // MODEL_SATOCHIP_V0_16
    key2.copyInto(v2Payload, 4)
    v2Payload[37] = 1 // SOURCE_BACKUP
    val v2Tag = mac.sign(v2Payload, allowNewKey = false)
    file.bytes = v2Payload + v2Tag
    val migrated = registry.readAll().single()
    check(migrated.model == CardModel.SATOCHIP_V0_16 && migrated.label == "Satochip #1")
    registry.rename(key2, CardModel.SATOCHIP_V0_16, "备用 Satochip")
    check(file.bytes!![0] == 3.toByte()) { "rewriting a migrated V2 record must upgrade to V3" }
    check(registry.readAll().single().label == "备用 Satochip")

    // DeviceAuthenticator gates: rename, delete, reset, backup recovery, and Keycard setup registration.
    val auth = RecordingDeviceAuthenticator(DeviceAuthResult.CANCELLED)
    val controller = SessionController(
        guideComplete = true,
        dispatcher = dispatcher,
        exitProcess = {},
        keycardRegistry = registry,
        keycardPendingReset = MemoryPendingReset(),
        deviceAuthenticator = auth,
    )
    controller.showCardTools()
    controller.showKeycardRegistry()
    controller.showKeycardDetail(key2, CardModel.SATOCHIP_V0_16)
    controller.renameKeycardRecord("非法未认证改名")
    check(auth.requests.size == 1 && registry.readAll().single().label == "备用 Satochip") {
        "cancelled device auth must block rename"
    }
    check(controller.state.value.cardRegistry.error != null)

    auth.nextResult = DeviceAuthResult.UNAVAILABLE
    controller.deleteKeycardRecord()
    check(auth.requests.size == 2 && registry.readAll().size == 1) {
        "unavailable device auth must block delete"
    }

    auth.nextResult = DeviceAuthResult.AUTHENTICATED
    controller.renameKeycardRecord("已认证新名称")
    check(auth.requests.size == 3 && registry.readAll().single().label == "已认证新名称")
    check(controller.state.value.cardRegistry.selected?.label == "已认证新名称")

    controller.deleteKeycardRecord()
    check(auth.requests.size == 4 && registry.readAll().isEmpty())
    check(controller.state.value.page == HostPage.KEYCARD_REGISTRY)

    // Damaged registry reset also requires device credential authentication.
    file.bytes = byteArrayOf(3, 0, 1, 9, 9)
    controller.showKeycardRegistry()
    check(controller.state.value.cardRegistry.damaged)
    controller.requestKeycardRegistryReset()
    auth.nextResult = DeviceAuthResult.CANCELLED
    controller.confirmKeycardRegistryReset()
    check(auth.requests.size == 5 && runCatching { registry.readAll() }.isFailure) {
        "cancelled device auth must block registry reset"
    }
    controller.requestKeycardRegistryReset()
    auth.nextResult = DeviceAuthResult.AUTHENTICATED
    controller.confirmKeycardRegistryReset()
    check(auth.requests.size == 6 && registry.readAll().isEmpty() && !controller.state.value.cardRegistry.damaged)

    // KeycardSetupFlow registration gate: CANCELLED refuses write; AUTHENTICATED saves custom label.
    val setupJournal = MemorySetupJournal()
    val setupRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider(), setupJournal)
    val cert = key1 + ByteArray(65)
    var setupAuthResult = DeviceAuthResult.CANCELLED
    val setupHost = object : KeycardSetupHost {
        var view = KeycardSetupView()
        override fun checkOwner() = Unit
        override fun available() = true
        override fun beginSecretSession() = Unit
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = done(runCatching(work))
        override fun publish(view: KeycardSetupView) { this.view = view }
        override fun authenticateDevice(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
            onResult(setupAuthResult)
    }
    val setupFlow = KeycardSetupFlow(setupRegistry, setupJournal, setupHost, create = { SetupTestPort(cert) })
    setupFlow.start()
    setupFlow.confirmWrite()
    setupFlow.onChannel(SetupTestChannel(), setupHost.view.tapToken)
    check(setupHost.view.stage == KeycardSetupStage.REVIEW)
    setupFlow.confirmRegistration("自刷主力卡")
    check(setupHost.view.stage == KeycardSetupStage.REVIEW && setupRegistry.read().isEmpty()) {
        "cancelled device auth must block setup registration"
    }
    setupAuthResult = DeviceAuthResult.AUTHENTICATED
    setupFlow.confirmRegistration("自刷主力卡")
    check(setupHost.view.stage == KeycardSetupStage.SUCCESS && setupRegistry.read().single().label == "自刷主力卡")

    // Backup recovery write gate: CANCELLED refuses write after handshake; AUTHENTICATED saves custom label.
    val recoveryKeyFile = File.createTempFile("oms-recovery-auth-key-", ".der")
    try {
        recoveryKeyFile.writeBytes(hex("302e0201010420" + "00".repeat(31) + "05" + "a00706052b8104000a"))
        val recoveryCard = VectorCard(recoveryKeyFile)
        val recoveryBackup = keycardIdentityBackup(recoveryCard.identity)
        auth.nextResult = DeviceAuthResult.CANCELLED
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup))
        check(controller.state.value.page == HostPage.KEYCARD_RECOVERY && controller.state.value.cardRegistry.recoveryLabel == "Keycard #1")
        controller.confirmKeycardBackupSource("异地备份卡")
        controller.authorizeCardFirstUse(recoveryCard, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(auth.requests.size == 7 && registry.readAll().isEmpty()) {
            "cancelled device auth must refuse saving a recovered card backup"
        }
        check(controller.state.value.cardRegistry.error != null)

        auth.nextResult = DeviceAuthResult.AUTHENTICATED
        val recoveryCard2 = VectorCard(recoveryKeyFile)
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup))
        controller.confirmKeycardBackupSource("异地备份卡")
        controller.authorizeCardFirstUse(recoveryCard2, controller.state.value.cardSession.attemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(auth.requests.size == 8 && registry.readAll().single().label == "异地备份卡") {
            "authenticated device credential must save recovered card with custom label"
        }
    } finally {
        recoveryKeyFile.delete()
    }
}
