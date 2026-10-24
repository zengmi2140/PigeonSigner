package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.CardChannel

private class StaleCardChannel : CardChannel {
    var calls = 0
    var closes = 0

    override fun transmit(apdu: ByteArray): ByteArray {
        calls++
        return byteArrayOf(0x90.toByte(), 0x00)
    }

    override fun isConnected(): Boolean = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

fun main() = runBlocking {
    val generator = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val decoded = parseAuthentikeyHex(generator) ?: error("valid compressed reference rejected")
    check(decoded.size == 33 && authentikeyHex(decoded) == generator)
    decoded.fill(0)
    check(parseAuthentikeyHex(generator.dropLast(2)) == null)
    check(parseAuthentikeyHex("gg$generator".dropLast(2)) == null)
    check(parseAuthentikeyHex("Ｆ${generator.drop(1)}") == null) { "non-ASCII hex must be rejected" }
    check(!isAuthentikeyHex("Ｆ${generator.drop(1)}")) { "the UI must not accept Unicode hex digits" }
    check(parseAuthentikeyHex("04${generator.drop(2)}")?.get(0) == 4.toByte())
    val fingerprint = parseFingerprintHex("73c5da0a") ?: error("valid fingerprint rejected")
    check(fingerprint.contentEquals(byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)))
    check(fingerprintHex(fingerprint) == "73c5da0a")
    fingerprint.fill(0)
    check(parseFingerprintHex("73c5da0") == null)
    check(parseFingerprintHex("７３c5da0a") == null) { "non-ASCII fingerprint must be rejected" }

    val attempts = CardAttemptGate()
    val first = attempts.begin()
    check(attempts.accepts(first))
    attempts.invalidate()
    check(!attempts.accepts(first)) { "cancelled bootstrap result must be stale" }
    val second = attempts.begin()
    check(second != first && attempts.accepts(second))
    attempts.begin()
    check(!attempts.accepts(second)) { "a newer identity attempt must reject late callbacks" }

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits = 0
    val controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    controller.showCardIdentity()
    controller.startCardIdentity(generator, bootstrapFirst = true)
    idle()
    check(controller.state.value.page == HostPage.CARD_BOOTSTRAP)
    val submittedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(submittedPin))
    check(submittedPin.all { it == 0.toByte() })
    val staleToken = controller.state.value.cardAttemptToken
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.HOME)
    check(controller.state.value.cardIdentityReference == null)
    check(controller.state.value.cardIdentityResult == null)
    check(controller.state.value.cardAuthentikey == null)
    check(controller.state.value.cardFingerprintPreview == null)
    check(controller.state.value.review == null && controller.state.value.signProgress == null)
    check(controller.state.value.signedPsbt == null && controller.state.value.accountExport == null)
    controller.beginImport()
    idle()
    check(controller.state.value.page == HostPage.IMPORT)
    check(!controller.state.value.cardMode && controller.state.value.fingerprint == null)
    check(controller.state.value.cardIdentityReference == null && controller.state.value.cardAuthentikey == null)
    check(controller.state.value.review == null && controller.state.value.signProgress == null)
    check(controller.state.value.signedPsbt == null && controller.state.value.accountExport == null)
    controller.cancelEmptyImport()
    idle()
    val staleChannel = StaleCardChannel()
    controller.bootstrapCardIdentity(staleChannel, staleToken)
    check(staleChannel.calls == 0 && staleChannel.closes == 1) {
        "a late bootstrap callback must close its channel without sending an APDU"
    }

    controller.showCardIdentity()
    controller.startCardIdentity(generator, bootstrapFirst = true)
    idle()
    val backgroundPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(backgroundPin))
    check(backgroundPin.all { it == 0.toByte() })
    val backgroundToken = controller.state.value.cardAttemptToken
    val pinRevision = controller.state.value.cardPinRevision
    controller.background()
    check(!controller.state.value.foreground && controller.state.value.page == HostPage.HOME)
    check(!controller.state.value.cardWaitingForTap && controller.state.value.cardPinRevision > pinRevision)
    controller.foreground()
    val lateBackgroundChannel = StaleCardChannel()
    controller.bootstrapCardIdentity(lateBackgroundChannel, backgroundToken)
    check(lateBackgroundChannel.calls == 0 && lateBackgroundChannel.closes == 1) {
        "background must erase the staged PIN and reject the old card callback after foreground"
    }

    controller.showCardIdentity()
    controller.startCardIdentity(generator, bootstrapFirst = true)
    idle()
    val endingPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(endingPin))
    check(endingPin.all { it == 0.toByte() })
    val endingToken = controller.state.value.cardAttemptToken
    controller.endSession()
    withTimeout(5000) { while (exits == 0) delay(1) }
    val lateEndChannel = StaleCardChannel()
    controller.bootstrapCardIdentity(lateEndChannel, endingToken)
    check(lateEndChannel.calls == 0 && lateEndChannel.closes == 1) {
        "session end must reject a late card identity callback before APDU transmission"
    }
    println("PASS: compressed Authentikey reference, one-time confirmation, cancel/background/end PIN wiping, and late callback rejection")
}
