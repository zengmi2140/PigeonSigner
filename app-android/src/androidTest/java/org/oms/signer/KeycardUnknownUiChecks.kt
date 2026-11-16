package org.oms.signer

import android.app.Instrumentation
import android.os.SystemClock
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage

/** Renders public fixtures only; host JVM checks exercise live scripted handshakes. */
fun checkKeycardUnknownUi(test: Instrumentation): String {
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_OTHER, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_UNKNOWN_STATUS, 600_000)
}

/**
 * Session side: the account selection, first tap and unknown-issuer pages the handoff opens. Cancelling
 * the first tap returns to the card actions page, which ends the session, so the summary is written first.
 */
internal fun keycardUnknownSession(test: Instrumentation) {
    val (activity, _) = openKeycardPage(test, HostPage.ACCOUNT)
    val host = activity.session
    val ui = UiActions(test)
    ui.click("多签")
    ui.seek("原生隔离见证 P2WSH")
    ui.click("继续")
    ui.seek("首次贴卡")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    // The live page is waiting for a tap; the disclosure state is the one shown after it.
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.CARD_FIRST_TAP,
        cardWaitingForTap = false,
        keycardIdentityStatus = KeycardIdentityStatus.UNKNOWN_ISSUER,
        keycardCanAcceptRisk = true,
    ), "keycard-unknown-risk") {
        ui.seek("接受风险并输入 PIN")
        ui.seek("如果这张卡是冒充的，对方可能读到 PIN，或提供由对方控制的钱包。")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.CARD_FINGERPRINT,
        homeNetwork = AppNetwork.BITCOIN,
        cardFingerprintPreview = "73c5da0a",
        cardWalletReference = CardWalletReference(
            "m/84h/0h/0h",
            "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPj4ZeZXYVUhLv1VMrjPC7PW6V",
            "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
        ),
    ), "keycard-unknown-wallet") {
        ui.seek("继续使用此钱包")
        ui.seek("账户 xpub")
        ui.seek("收款地址 0")
        ui.seek("可以移开卡片。没有独立参照也可继续，应用不会将此钱包标为已核验。")
    }
    publishKeycardSuite(test, KEYCARD_UNKNOWN_STATUS, "keycardunknown",
        "PASS: Keycard first tap, risk disclosure and independent wallet reference UI")
    ui.click("取消")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    SystemClock.sleep(15000)
    error("keycardunknown session process survived shutdown")
}
