package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent

/** Only the non-secret onboarding preference is changed; no wallet or card is accessed. */
fun checkStartupPreference(test: Instrumentation, scenario: String): String {
    val prefs = test.targetContext.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    val revision = when (scenario) {
        "confirmed" -> 1
        "newer" -> 2
        "outdated", "unconfirmed", "failure" -> 0
        else -> error("unknown startup preference scenario")
    }
    val editor = prefs.edit()
    if (scenario == "unconfirmed") editor.remove("startup_notice_revision")
    else editor.putInt("startup_notice_revision", revision)
    check(editor.commit())
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    if (revision > 0) {
        ui.seek("卡片钱包，贴卡即可签名，私钥全程保存在芯片卡内（推荐）")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null)
        ui.click("应用设置")
        ui.click("安全说明")
        ui.seek("1 · 使用专用离线设备")
        check(prefs.getInt("startup_notice_revision", 0) == revision)
    } else {
        ui.seek("用前须知")
        if (scenario == "failure") {
            test.runOnMainSync {
                check(activity.session.beginStartupRiskSave())
                activity.session.finishStartupRiskSave(false)
            }
            ui.seek("未能保存确认记录，请重试。")
            check(!activity.session.state.value.startupRiskAcknowledged)
        }
        check(prefs.getInt("startup_notice_revision", 0) == 0)
    }
    return "PASS: startup preference $scenario, revision=$revision"
}
