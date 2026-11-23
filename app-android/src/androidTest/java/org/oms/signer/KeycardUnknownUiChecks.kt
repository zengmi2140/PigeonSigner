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
    ui.seek("将卡片贴近手机背面，保持不动")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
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
        ui.seek("未保存的卡片")
        ui.seek("卡片识别码")
        ui.seek("确认是我的卡，继续")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    }
    // 未登记身份确认之后才选账户；从账户页返回会撤销这次身份核验。
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.ACCOUNT,
        accountSelection = AccountSelection(HostPage.CARD_FIRST_TAP, java.util.Arrays.asList(
            AccountType.P2PKH, AccountType.P2WPKH, AccountType.P2WSH)),
    ), "keycard-unknown-account") {
        ui.seek("贴卡步骤：第 2 步，共 3 步：识别卡片、选择账户、输入 PIN。")
        ui.seek("选择地址类型")
        ui.click("多签")
        ui.seek("原生隔离见证 P2WSH")
        ui.click("继续")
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
        ui.seek("继续使用此钱包")
        ui.seek("确认指纹无误，保存为本机常用卡")
        ui.seek("账户 xpub")
        ui.seek("收款地址 0")
        ui.seek("现在可以移开卡片。若暂无独立备份也可继续，但应用不会将此卡标记为已绑定。")
    }
    publishKeycardSuite(test, KEYCARD_UNKNOWN_STATUS, "keycardunknown",
        "PASS: Keycard first tap, risk disclosure and independent wallet reference UI")
    ui.click("取消")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    SystemClock.sleep(15000)
    error("keycardunknown session process survived shutdown")
}
