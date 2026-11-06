package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AccountType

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
    val generatorBytes = ByteArray(33) { index -> generator.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    check(authentikeyHex(generatorBytes) == generator)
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
    check(!attempts.accepts(first)) { "cancelled first-tap result must be stale" }
    val second = attempts.begin()
    check(second != first && attempts.accepts(second))
    attempts.begin()
    check(!attempts.accepts(second)) { "a newer identity attempt must reject late callbacks" }

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits = 0
    var controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    controller.selectHomeNetwork(AppNetwork.BITCOIN)
    controller.showCardAccountSelection()
    check(controller.state.value.page == HostPage.ACCOUNT && controller.state.value.wallet == null)
    check(controller.state.value.accountSelection?.types?.contains(AccountType.P2TR) == false)
    controller.leaveAccountSelection()
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.accountSelection == null)
    controller.showCardAccountSelection()
    controller.applyAccountSelection(3u, AccountType.P2TR)
    check(controller.state.value.page == HostPage.ACCOUNT)
    controller.applyAccountSelection(3u, AccountType.P2WSH)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP)
    check(controller.state.value.cardAuthentikey == null && !controller.state.value.cardMode)
    val submittedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(submittedPin))
    check(submittedPin.all { it == 0.toByte() })
    val staleToken = controller.state.value.cardAttemptToken
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.state.value.cardAuthentikey == null)
    check(controller.state.value.cardFingerprintPreview == null)
    check(controller.state.value.review == null && controller.state.value.signProgress == null)
    check(controller.state.value.signedPsbt == null && controller.state.value.accountExport == null)
    val staleChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(staleChannel, staleToken)
    check(staleChannel.calls == 0 && staleChannel.closes == 1) {
        "a late first-tap callback must close its channel without sending an APDU"
    }

    controller.showCardFirstTap()
    val rejectedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(rejectedPin))
    val rejectingChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(rejectingChannel, controller.state.value.cardAttemptToken)
    idle()
    check(rejectingChannel.calls == 2 && rejectingChannel.closes >= 1) {
        "first use must stop after SELECT and GET_STATUS when the status is malformed"
    }
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardAuthentikey == null)
    check(!controller.state.value.cardWaitingForTap)
    controller.dismissError()
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)

    controller.showCardFirstTap()
    val backgroundPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(backgroundPin))
    check(backgroundPin.all { it == 0.toByte() })
    val backgroundToken = controller.state.value.cardAttemptToken
    controller.background()
    check(!controller.state.value.foreground && controller.state.value.page == HostPage.ENDED)
    check(!controller.state.value.cardWaitingForTap)
    controller.foreground()
    val lateBackgroundChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateBackgroundChannel, backgroundToken)
    check(lateBackgroundChannel.calls == 0 && lateBackgroundChannel.closes == 1) {
        "background must erase the staged PIN and reject the old card callback after foreground"
    }

    withTimeout(5000) { while (exits != 1) delay(1) }
    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    controller.showCardFirstTap()
    val endingPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(endingPin))
    check(endingPin.all { it == 0.toByte() })
    val endingToken = controller.state.value.cardAttemptToken
    controller.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }
    val lateEndChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateEndChannel, endingToken)
    check(lateEndChannel.calls == 0 && lateEndChannel.closes == 1) {
        "session end must reject a late first-tap callback before APDU transmission"
    }
    println("PASS: session first-tap entry, malformed-status rejection before PIN, cancel/background/end PIN wiping, and late callback rejection")
}
