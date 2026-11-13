package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.camera.PublicScanResult
import java.io.File
import kotlin.coroutines.ContinuationInterceptor

private class MemoryRegistryFile : RegistryFile {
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

fun main() = runBlocking {
    val file = MemoryRegistryFile()
    val registry = KeycardRegistry(file)
    val backup = "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f"
    val key = org.oms.signer.bindings.parseKeycardIdentityBackup(backup)
    check(registry.read().isEmpty())
    registry.addFromBackup(key)
    check(registry.read().single().key.contentEquals(key))
    check(runCatching { registry.addFromBackup(key) }.isFailure)
    val valid = requireNotNull(file.bytes).copyOf()
    fun reseal(bytes: ByteArray): ByteArray {
        val payloadSize = bytes.size - 32
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(payloadSize)).copyInto(bytes, payloadSize)
        return bytes
    }
    for (bad in listOf(valid.copyOf(valid.size - 1), valid + 0, valid.copyOf().apply { this[0] = 2 },
        valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() },
        reseal(valid.copyOf().apply { this[36] = 2 }),
        reseal(valid.copyOf().apply { fill(0, 3, 36) }))) {
        file.bytes = bad
        check(runCatching { registry.read() }.isFailure)
    }
    file.bytes = valid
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
    registry.reset()
    check(registry.read().isEmpty())
    val testKey = File.createTempFile("oms-public-test-key-", ".der")
    try {
        testKey.writeBytes(hex("302e0201010420" + "00".repeat(31) + "05" + "a00706052b8104000a"))
        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val controller = SessionController(true, dispatcher = dispatcher, exitProcess = {}, keycardRegistry = registry)
        controller.showCardTypes()
        controller.showCardActions(CardModel.KEYCARD4)
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        val card = VectorCard(testKey)
        val recoveryBackup = keycardIdentityBackup(card.identity)
        controller.publicScanResult(PublicScanResult.Address(recoveryBackup))
        check(controller.state.value.page == HostPage.KEYCARD_RECOVERY && registry.read().isEmpty())
        controller.confirmKeycardIdentity()
        check(!controller.state.value.keycardPinAllowed && registry.read().isEmpty())
        controller.confirmKeycardBackupSource()
        check(controller.state.value.keycardRecovering && controller.state.value.cardWaitingForTap)
        val pin = "246810".toByteArray()
        check(!controller.submitCardPin(pin) && pin.all { it == 0.toByte() })
        controller.authorizeCardFirstUse(card, controller.state.value.cardAttemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(card.instructions == listOf(0xa4, 0x10) && card.closed)
        check(controller.state.value.page == HostPage.KEYCARD_REGISTRY)
        check(registry.read().single().key.contentEquals(card.identity))
        check(controller.state.value.keycardRecords.single().key.contentEquals(card.identity))
        controller.showKeycardDetail(card.identity)
        controller.showKeycardBackup()
        check(controller.state.value.keycardBackupText == recoveryBackup)
        controller.showKeycardRegistry()
        registry.delete(card.identity)
        controller.showKeycardRegistry()
        controller.showKeycardBackupScanner()
        controller.publicScanResult(PublicScanResult.Address(backup))
        controller.confirmKeycardBackupSource()
        val wrongCard = VectorCard(testKey)
        controller.authorizeCardFirstUse(wrongCard, controller.state.value.cardAttemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(registry.read().isEmpty() && controller.state.value.keycardRecovering)
        check(!controller.state.value.keycardPinAllowed && wrongCard.instructions == listOf(0xa4, 0x10))
        val cancelledAttempt = controller.state.value.cardAttemptToken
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
        controller.authorizeCardFirstUse(writeFailureCard, controller.state.value.cardAttemptToken)
        withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.KEYCARD_REGISTRY && controller.state.value.keycardRegistryError != null)
        file.failWrite = false
        check(registry.read().isEmpty())
        check(writeFailureCard.instructions == listOf(0xa4, 0x10))
        file.bytes = byteArrayOf(1, 2, 3)
        controller.showKeycardRegistry()
        check(controller.state.value.keycardRegistryDamaged)
        controller.confirmKeycardRegistryReset()
        check(runCatching { registry.read() }.isFailure)
        controller.requestKeycardRegistryReset()
        controller.confirmKeycardRegistryReset()
        check(registry.read().isEmpty() && !controller.state.value.keycardRegistryDamaged)

        controller.backFromKeycardRegistry()
        suspend fun idle() = withTimeout(5000) { while (controller.state.value.busy) delay(1) }
        suspend fun probeUnknown(): Long {
            controller.showKeycardFirstTap()
            val token = controller.state.value.cardAttemptToken
            val probe = VectorCard(testKey)
            controller.authorizeCardFirstUse(probe, token)
            idle()
            check(probe.instructions == listOf(0xa4, 0x10) && probe.closed)
            check(controller.state.value.keycardCanAcceptRisk && !controller.state.value.keycardPinAllowed)
            return token
        }
        probeUnknown()
        controller.confirmKeycardIdentity()
        val withoutConsent = "246810".toByteArray()
        check(!controller.submitCardPin(withoutConsent) && withoutConsent.all { it == 0.toByte() })
        controller.acceptUnknownKeycardRisk()
        check(controller.state.value.keycardPinAllowed)
        check(controller.submitCardPin("246810".toByteArray()))
        val cancelledToken = controller.state.value.cardAttemptToken
        controller.cancelCardIdentityFlow()
        val cancelled = VectorCard(testKey)
        controller.authorizeCardFirstUse(cancelled, cancelledToken)
        check(cancelled.instructions.isEmpty() && cancelled.closed)

        val probeToken = probeUnknown()
        controller.acceptUnknownKeycardRisk()
        check(controller.submitCardPin("246810".toByteArray()))
        val stale = VectorCard(testKey)
        controller.authorizeCardFirstUse(stale, probeToken)
        check(stale.instructions.isEmpty() && stale.closed)
        val corrupt = VectorCard(testKey, corruptPinResponse = true)
        controller.authorizeCardFirstUse(corrupt, controller.state.value.cardAttemptToken)
        idle()
        check(corrupt.instructions == listOf(0xa4, 0x10, 0x18) && corrupt.closed)
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
        check(!controller.state.value.keycardPinAllowed && !controller.state.value.keycardCanAcceptRisk)
        check(controller.state.value.wallet == null && controller.state.value.signProgress == null)
        check(registry.read().isEmpty())
    } finally {
        testKey.delete()
    }
    println("PASS: Keycard registry refuses corruption; unknown-card consent, stale callbacks and invalid PIN response fail closed")
}
