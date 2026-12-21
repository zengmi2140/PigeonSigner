package org.oms.signer

import android.app.Instrumentation
import android.os.SystemClock
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.session.AccountSelection
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage

/** Renders public fixtures only; host JVM checks exercise live scripted handshakes. */
fun checkKeycardUnknownUi(test: Instrumentation): String {
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_SIGN, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_UNKNOWN_STATUS, 600_000)
}

/**
 * Session side: the first tap, unknown-issuer disclosure and the account page the signing entry
 * opens after the risk is accepted. Cancelling the first tap returns to the card actions page,
 * which ends the session, so the summary is written first.
 */
internal fun keycardUnknownSession(test: Instrumentation) {
    val (activity, _) = openKeycardPage(test, HostPage.CARD_FIRST_TAP)
    val host = activity.session
    val ui = UiActions(test)
    ui.seek(R.string.common_tap)
    ui.seek(R.string.card_access_hold_no_pin)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_digit, 1) == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "继续选择账户") == null)
    // The live page is waiting for a tap; the disclosure state is the one shown after it.
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.CARD_FIRST_TAP,
        cardSession = host.state.value.cardSession.copy(
            waitingForTap = false,
            keycardIdentityStatus = KeycardIdentityStatus.UNKNOWN_ISSUER,
            verifiedKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            canAcceptRisk = true,
        ),
    ), "keycard-unknown-risk") {
        ui.seek(R.string.card_access_confirm_ownership)
        ui.seek(R.string.card_access_view_identity)
        ui.seek(R.string.card_access_confirm_continue)
        check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_digit, 1) == null)
    }
    // Account selection follows confirmation of the unregistered identity. Back revokes that verification.
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.ACCOUNT,
        accountSelection = AccountSelection(HostPage.CARD_FIRST_TAP, java.util.Arrays.asList(
            AccountType.P2PKH, AccountType.P2WPKH, AccountType.P2WSH)),
    ), "keycard-unknown-account") {
        ui.seek(ui.cardProgress(2, R.string.card_access_tap_steps, R.string.card_access_choose_account, R.string.card_access_enter_pin))
        ui.seek(R.string.common_choose_type)
        ui.click(R.string.account_mode_multisig)
        ui.seek(R.string.account_choice_native_multisig)
        ui.click(R.string.common_continue)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.CARD_FINGERPRINT,
        homeNetwork = AppNetwork.BITCOIN,
        cardSession = host.state.value.cardSession.copy(
            identityKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            fingerprintPreview = "73c5da0a",
            walletReference = CardWalletReference(
                "m/84h/0h/0h",
                "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPj4ZeZXYVUhLv1VMrjPC7PW6V",
                "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
            ),
            canRegisterOnFingerprint = true,
        ),
    ), "keycard-unknown-wallet") {
        ui.seek(R.string.card_access_enter_temporary)
        ui.seek(R.string.account_xpub_label)
        ui.seek(R.string.card_access_ownership)
    }
    publishKeycardSuite(test, KEYCARD_UNKNOWN_STATUS, "keycardunknown",
        "PASS: Keycard first tap, risk disclosure and independent wallet reference UI")
    ui.click(R.string.common_cancel)
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    SystemClock.sleep(15000)
    error("keycardunknown session process survived shutdown")
}
