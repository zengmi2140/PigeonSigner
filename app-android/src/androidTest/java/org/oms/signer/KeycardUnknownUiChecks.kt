package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage

/** Renders public fixtures only; host JVM checks exercise live scripted handshakes. */
fun checkKeycardUnknownUi(test: Instrumentation): String {
    val context = test.targetContext
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
        .putBoolean("deployment_camera_checked", true).putInt("startup_notice_revision", 1).commit())
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val host = activity.session
    ui.await { activity.hasWindowFocus() && host.state.value.page == HostPage.HOME }
    isolateCardUiNfc(test, activity)
    ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
    ui.click("Keycard 4.0，先贴卡核验身份")
    ui.click("连接其他卡，贴卡核验身份并查看证书状态")
    ui.click("多签")
    ui.seek("原生隔离见证 P2WSH")
    ui.click("继续")
    ui.seek("首次贴卡")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    ui.click("取消")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    UiSnapshots.state(test, activity, host.state.value.copy(
        page = HostPage.CARD_FIRST_TAP,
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
            "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V",
            "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
        ),
    ), "keycard-unknown-wallet") {
        ui.seek("继续使用此钱包")
        ui.seek("账户 xpub")
        ui.seek("收款地址 0")
        ui.seek("可以移开卡片。没有独立参照也可继续，应用不会将此钱包标为已核验。")
    }
    return "PASS: Keycard first tap, risk disclosure and independent wallet reference UI"
}
