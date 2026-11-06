package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import org.oms.signer.session.HostPage

/** Blank public UI states only; no secret values, product hooks, or backend operations. */
fun checkUiRefinement(test: Instrumentation): String {
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    check(host.state.value.page == HostPage.HOME)
    check(UiSnapshots.enabled) { "blank-state UI checks require Debug capture_ui=true" }
    val original = host.state.value
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE), "refinement-passphrase-blank") {
        ui.seek("输入附加密码")
        val bounds = ui.onScreen("输入附加密码")
        val window = android.graphics.Rect()
        checkNotNull(test.uiAutomation.rootInActiveWindow).getBoundsInScreen(window)
        check(kotlin.math.abs(bounds.centerX() - window.centerX()) <= 3) { "passphrase title is not centered" }
        ui.seek("提交 passphrase")
        ui.seek("键 z")
        ui.click("数字与符号")
        ui.seek("键 ~")
        ui.seek("提交 passphrase")
        UiSnapshots.capture(test, "refinement-passphrase-symbols")
        ui.click("Unicode 码点")
        ui.seek("码点 F")
        ui.seek("删除一位码点")
        ui.seek("确认码点")
        UiSnapshots.capture(test, "refinement-passphrase-unicode")
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.FINGERPRINT, fingerprint = "73c5da0a"), "refinement-fingerprint") {
        ui.seek("核对钱包指纹")
        ui.seek("一致，继续")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "YOUR WALLET") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "卡片身份") == null)
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE_CHOICE), "refinement-passphrase-choice") {
        ui.seek("不使用")
        ui.seek("输入附加密码")
    }
    return "PASS: blank passphrase modes, all keys reachable, fingerprint and unique titles; no secret entered"
}
