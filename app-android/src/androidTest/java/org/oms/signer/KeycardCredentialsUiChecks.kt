package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardCredentialStatus
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardCredentialStage
import org.oms.signer.session.KeycardCredentialView

/** Scripted public identity only; no physical card and no credential leaves the app. */
internal class KeycardCredentialUiChannel(private val certificate: ByteArray) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        if (ins != 0xa4) error("unexpected credential UI instruction")
        return concatBytes(byteArrayOf(0xa4.toByte(), 111, 2, 2, 4, 0, 0x8c.toByte(), 1, 0, 0x8e.toByte(), 0,
            0x8d.toByte(), 1, 1, 0x8a.toByte(), 98), certificate, byteArrayOf(0x90.toByte(), 0))
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private fun credentialHex(text: String): ByteArray = decodeTestHex(text)

fun checkKeycardCredentialsUi(test: Instrumentation): String {
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_MANAGE, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_CREDENTIALS_STATUS, 600_000)
}

/** Session side: the identified card's no-PIN route to the credential pages. */
internal fun keycardCredentialsSession(test: Instrumentation) {
    val certificate = credentialHex(
        "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" +
            "ebbaed6f0203e3fe193538f047ecb28f68dcbb2aa31eadb8fa0db947d74fc87426" +
            "8dd2a2c9ba354c678e363ceebb1b09d4186c6e1d418c006efbf92589f734f900")
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    val host = activity.session
    val ui = UiActions(test)
    val windowCapture = WindowProtectionAssertions(test, activity)
    windowCapture.expectSensitive(false, "KEYCARD_MANAGE")
    tapManageCard(test, ui, host, platform, pinSet = false, hasWallet = false)
    ui.click(R.string.card_manage_set_credentials)
    ui.await { host.state.value.page == HostPage.KEYCARD_CREDENTIALS && host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WARNING }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/WARNING")
    ui.seek(R.string.card_manage_setup_keycard)
    ui.click(R.string.card_manage_pin_help)
    ui.seek(R.string.card_manage_credential_channel)
    ui.seek(R.string.card_manage_pin_exists)
    ui.click(R.string.card_manage_pin_help)
    UiSnapshots.capture(test, "keycard-credentials-warning")
    ui.click(R.string.card_manage_start_pin)
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/PIN")
    ui.seek(R.string.card_manage_set_keycard_pin)
    for (digit in intArrayOf(1, 2, 3, 4, 5, 6)) ui.click(R.string.card_access_digit, digit)
    UiSnapshots.capture(test, "keycard-credentials-pin")
    ui.click(R.string.common_continue)
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN_CONFIRM }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/PIN_CONFIRM")
    ui.seek(R.string.card_manage_repeat_pin)
    for (digit in intArrayOf(1, 2, 3, 4, 5, 6)) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_manage_show_puk)
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PUK }
    windowCapture.expectSensitive(true, "KEYCARD_CREDENTIALS/PUK")
    ui.seek(R.string.card_manage_puk_length, 12)
    ui.seek(R.string.card_manage_backup_done)
    UiSnapshots.capture(test, "keycard-credentials-puk")
    ui.click(R.string.card_manage_backup_done)
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WAIT_WRITE && platform.discover != null }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/WAIT_WRITE")
    val refused = KeycardCredentialUiChannel(certificate)
    test.runOnMainSync { platform.discover?.invoke(ResetTestTag(refused)) }
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.STOPPED && !host.state.value.busy }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/STOPPED")
    ui.seek(R.string.card_manage_different_card)
    check(refused.closed && refused.instructions == java.util.Arrays.asList(0xa4))
    UiSnapshots.capture(test, "keycard-credentials-refused")
    check(host.state.value.keycardCredentials?.waitingForTap == false)
    UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
        stage = KeycardCredentialStage.REVIEW,
        status = KeycardCredentialStatus(true, 3u, 5u, false),
        pukAvailable = true,
        verifyAvailable = true)), "keycard-credentials-review") {
        ui.seek(R.string.card_manage_credentials_set)
        ui.seek(R.string.card_manage_pin_remaining)
        ui.seek(ui.quantity(R.plurals.card_manage_attempt_count, 3, 3))
        ui.seek(R.string.card_manage_verify_pin_once)
        ui.seek(R.string.card_manage_continue_keys)
        ui.seek(R.string.common_back)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
        stage = KeycardCredentialStage.VERIFIED,
        status = KeycardCredentialStatus(true, 3u, 5u, false),
        verifyRemaining = 2)), "keycard-credentials-wrong-pin") {
        ui.seek(ui.quantity(R.plurals.card_manage_wrong_pin_check, 2, 2))
        ui.seek(R.string.card_manage_back_status)
    }
    finishKeycardSuite(test, activity, KEYCARD_CREDENTIALS_STATUS, "keycardcredentials",
        "PASS: manage no-PIN route, credential warning, PIN keyboard, PUK backup and identity-mismatch refusal; no physical NFC")
}
