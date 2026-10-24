package org.oms.signer

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardIdentityBootstrap
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.TrustedCardIdentity
import org.oms.signer.bindings.WalletSession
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

private data class CardErrorExpectation(val failure: Exception, val expected: HostError)

fun checkCardDeviceFfi() {
    val errorCases = arrayOf(
        CardErrorExpectation(SessionException.CardAppletUnavailable(), HostError.CARD_APPLET_UNAVAILABLE),
        CardErrorExpectation(SessionException.CardUninitialized(), HostError.CARD_UNINITIALIZED),
        CardErrorExpectation(SessionException.CardUnsupportedProfile(), HostError.CARD_UNSUPPORTED_PROFILE),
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
        check(hostErrorMessage(expectation.expected).length > 0)
    }
    check(cardErrorAction(HostError.CARD_PIN_BLOCKED)?.kind == CardErrorActionKind.END_SESSION)
    check(cardErrorAction(HostError.CARD_SECURITY_FAILURE)?.kind == CardErrorActionKind.END_SESSION)
    check(cardErrorAction(HostError.CARD_UNINITIALIZED)?.kind == CardErrorActionKind.CLOSE_FLOW)
    check(cardErrorAction(HostError.CARD_PIN_REJECTED)?.kind == CardErrorActionKind.RETURN_TO_FLOW)

    val validPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val shortPin = byteArrayOf(0x31, 0x32, 0x33)
    try {
        PendingCardPin(shortPin)
        error("short PIN was accepted")
    } catch (_: SessionException.InvalidPin) {
        // The Rust constructor enforces PIN bounds before a card callback can be used.
    } finally {
        java.util.Arrays.fill(shortPin, 0.toByte())
    }

    val generator = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val publicReference = ByteArray(generator.length / 2) { index ->
        Integer.parseInt(generator.substring(index * 2, index * 2 + 2), 16).toByte()
    }
    val trusted = TrustedCardIdentity.fromReference(publicReference)
    try {
        check(java.util.Arrays.equals(trusted.authentikey(), publicReference))
        val badReference = publicReference.clone()
        badReference[0] = 0x04
        try {
            TrustedCardIdentity.fromReference(badReference)
            error("invalid compressed identity reference was accepted")
        } catch (_: SessionException.InvalidCardIdentity) {
            // A card-reported key can never create its own trust reference.
        } finally {
            java.util.Arrays.fill(badReference, 0.toByte())
        }

        val channel = AppletRejectingChannel()
        val adapter = CardChannelAdapter(channel)
        val pin = PendingCardPin(validPinBytes)
        try {
            CardIdentityBootstrap(adapter, pin)
            error("applet rejection was accepted as an identity")
        } catch (_: SessionException.CardAppletUnavailable) {
            check(channel.commands.size == 1) { "bootstrap sent more than SELECT before rejecting the applet" }
            val select = channel.commands[0]
            check(select.size >= 5 && select[0] == 0.toByte() && select[1] == 0xa4.toByte())
            check(channel.closes == 1) { "failed bootstrap did not close the card callback exactly once" }
        } finally {
            java.util.Arrays.fill(validPinBytes, 0.toByte())
            pin.close()
            adapter.close()
        }

        val mismatchChannel = AppletRejectingChannel()
        val mismatchAdapter = CardChannelAdapter(mismatchChannel)
        val mismatchPinBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
        val mismatchPin = PendingCardPin(mismatchPinBytes)
        try {
            WalletSession.newCard(
                mismatchAdapter,
                mismatchPin,
                trusted,
                byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte()),
                AppNetwork.SIGNET,
                0u,
            )
            error("card wallet accepted a malformed fingerprint")
        } catch (_: SessionException.FingerprintMismatch) {
            check(mismatchChannel.commands.isEmpty()) { "wallet mismatch sent an APDU" }
            check(mismatchChannel.closes == 1) { "wallet mismatch did not close its card callback" }
        } finally {
            java.util.Arrays.fill(mismatchPinBytes, 0.toByte())
            mismatchPin.close()
            mismatchAdapter.close()
        }
    } finally {
        trusted.close()
        java.util.Arrays.fill(publicReference, 0.toByte())
    }

    println("PASS: card FFI error mapping, PIN bounds, trusted identity, SELECT-only rejection, wallet mismatch closure")
}
