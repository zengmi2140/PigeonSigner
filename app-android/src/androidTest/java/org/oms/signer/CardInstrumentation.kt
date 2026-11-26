package org.oms.signer

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardTapAuthorization
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardSetupSession
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SessionException
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.HostError
import org.oms.signer.session.cardErrorAction
import org.oms.signer.session.hostErrorFor
import org.oms.signer.session.hostErrorMessage

private class AppletRejectingChannel : CardChannel {
    val commands = java.util.ArrayList<ByteArray>()
    var closes = 0

    override fun transmit(apdu: ByteArray): ByteArray {
        commands.add(apdu.clone())
        return byteArrayOf(0x6a, 0x82.toByte())
    }

    override fun isConnected(): Boolean = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

private class LegacyStatusChannel : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        return when (ins) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, 1, 1, 1, 0x90.toByte(), 0)
            else -> error("a mismatched profile must not receive PIN or secure channel commands")
        }
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private data class CardErrorExpectation(val failure: Exception, val expected: HostError)

fun checkCardDeviceFfi() {
    val errorCases = arrayOf(
        CardErrorExpectation(SessionException.CardAppletUnavailable(), HostError.CARD_APPLET_UNAVAILABLE),
        CardErrorExpectation(SessionException.CardUninitialized(), HostError.CARD_UNINITIALIZED),
        CardErrorExpectation(SessionException.CardUnsupportedVersion(), HostError.CARD_UNSUPPORTED_VERSION),
        CardErrorExpectation(SessionException.CardTwoFactorEnabled(), HostError.CARD_TWO_FACTOR),
        CardErrorExpectation(SessionException.CardPinRejected(), HostError.CARD_PIN_REJECTED),
        CardErrorExpectation(SessionException.CardPinBlocked(), HostError.CARD_PIN_BLOCKED),
        CardErrorExpectation(SessionException.CardAuthorizationRequired(), HostError.CARD_REAUTHORIZATION_REQUIRED),
        CardErrorExpectation(SessionException.CardChannelFailed(), HostError.CARD_CHANNEL_FAILED),
        CardErrorExpectation(SessionException.CardSecurityFailure(), HostError.CARD_SECURITY_FAILURE),
        CardErrorExpectation(SessionException.CardWalletMismatch(), HostError.CARD_WALLET_MISMATCH),
    )
    for (expectation in errorCases) {
        check(hostErrorFor(expectation.failure, cardContext = true) == expectation.expected)
        check(hostErrorMessage(expectation.expected, CardModel.SATOCHIP_V0_12).length > 0)
    }
    check(cardErrorAction(HostError.CARD_PIN_BLOCKED)?.kind == CardErrorActionKind.END_SESSION)
    check(cardErrorAction(HostError.CARD_SECURITY_FAILURE)?.kind == CardErrorActionKind.END_SESSION)
    check(cardErrorAction(HostError.CARD_UNINITIALIZED)?.kind == CardErrorActionKind.CLOSE_FLOW)
    check(cardErrorAction(HostError.CARD_PIN_REJECTED)?.kind == CardErrorActionKind.RETURN_TO_FLOW)

    val validPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val shortPin = byteArrayOf(0x31, 0x32, 0x33)
    try {
        PendingCardPin.newForModel(shortPin, CardModel.SATOCHIP_V0_12)
        error("short PIN was accepted")
    } catch (_: SessionException.InvalidPin) {
        // The Rust constructor enforces PIN bounds before a card callback can be used.
    } finally {
        java.util.Arrays.fill(shortPin, 0.toByte())
    }

    val channel = AppletRejectingChannel()
    val adapter = CardChannelAdapter(channel)
    val pin = PendingCardPin.newForModel(validPinBytes, CardModel.SATOCHIP_V0_12)
    try {
        CardTapAuthorization.firstUseForModel(adapter, pin, CardModel.SATOCHIP_V0_12)
        error("applet rejection was accepted as a first-use authorization")
    } catch (_: SessionException.CardAppletUnavailable) {
        check(channel.commands.size == 1) { "first use sent more than SELECT before rejecting the applet" }
        val select = channel.commands[0]
        check(select.size >= 5 && select[0] == 0.toByte() && select[1] == 0xa4.toByte())
        check(channel.closes == 1) { "failed first use did not close the card callback exactly once" }
    } finally {
        java.util.Arrays.fill(validPinBytes, 0.toByte())
        pin.close()
        adapter.close()
    }

    val consumedChannel = AppletRejectingChannel()
    val consumedAdapter = CardChannelAdapter(consumedChannel)
    val consumedPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val consumedPin = PendingCardPin.newForModel(consumedPinBytes, CardModel.SATOCHIP_V0_12)
    try {
        consumedPin.cancel()
        CardTapAuthorization.firstUseForModel(consumedAdapter, consumedPin, CardModel.SATOCHIP_V0_12)
        error("a cancelled PIN handle authorized a card")
    } catch (_: SessionException.InvalidState) {
        check(consumedChannel.commands.isEmpty()) { "a cancelled PIN reached the card" }
        check(consumedChannel.closes == 1) { "a cancelled PIN did not close its card callback" }
    } finally {
        java.util.Arrays.fill(consumedPinBytes, 0.toByte())
        consumedPin.close()
        consumedAdapter.close()
    }

    val pinFirstBlocked = LegacyStatusChannel()
    val pinFirstBlockedAdapter = CardChannelAdapter(pinFirstBlocked)
    val pinFirstBlockedPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val pinFirstBlockedPin = PendingCardPin.newForModel(pinFirstBlockedPinBytes, CardModel.SATOCHIP_V0_12)
    try {
        CardTapAuthorization.firstUseForModel(pinFirstBlockedAdapter, pinFirstBlockedPin, CardModel.SATOCHIP_V0_16)
        error("0.16 accepted PIN-first firstUseForModel")
    } catch (_: SessionException.InvalidState) {
        check(pinFirstBlocked.instructions.isEmpty() && pinFirstBlocked.closed)
    } finally {
        java.util.Arrays.fill(pinFirstBlockedPinBytes, 0.toByte())
        pinFirstBlockedPin.close()
        pinFirstBlockedAdapter.close()
    }

    val legacy = LegacyStatusChannel()
    val mismatchAdapter = CardChannelAdapter(legacy)
    try {
        SatochipIdentityProbe.probeAgainstRegistry(mismatchAdapter, CardModel.SATOCHIP_V0_16, java.util.Collections.emptyList())
        error("0.12 card accepted as 0.16")
    } catch (_: SessionException.CardVersionMismatch) {
        check(legacy.instructions.size == 2 && legacy.instructions[0] == 0xa4 &&
            legacy.instructions[1] == 0x3c && legacy.closed)
    } finally {
        mismatchAdapter.close()
    }
    val setupPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val setupPin = try { PendingCardPin.newForModel(setupPinBytes, CardModel.SATOCHIP_V0_16) } finally { java.util.Arrays.fill(setupPinBytes, 0.toByte()) }
    val setup = CardSetupSession.newForModel(setupPin, null, CardInitPinKind.EXISTING, CardModel.SATOCHIP_V0_16)
    try {
        try {
            setup.generateMnemonic()
            error("unready setup generated mnemonic")
        } catch (_: CardInitException.NotReady) { }
        setup.cancel()
        try {
            setup.generateMnemonic()
            error("cancelled setup generated mnemonic")
        } catch (_: CardInitException.InvalidState) { }
    } finally {
        setup.close()
        setupPin.close()
    }
    println("PASS: card FFI error mapping, PIN bounds, first-use SELECT-only rejection, cancelled PIN closure")
}
