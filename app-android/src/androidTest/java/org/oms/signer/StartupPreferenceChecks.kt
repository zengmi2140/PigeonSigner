package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.session.STARTUP_NOTICE_PREFERENCE
import org.oms.signer.session.STARTUP_NOTICE_REVISION

/** Only the non-secret onboarding preference is changed; no wallet or card is accessed. */
fun checkStartupPreference(test: Instrumentation, scenario: String): String {
    val prefs = test.targetContext.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    val revision = when (scenario) {
        "confirmed" -> STARTUP_NOTICE_REVISION
        "newer" -> STARTUP_NOTICE_REVISION + 1
        "outdated" -> STARTUP_NOTICE_REVISION - 1
        "unconfirmed", "failure" -> 0
        else -> error("unknown startup preference scenario")
    }
    val editor = prefs.edit()
    if (scenario == "unconfirmed") editor.remove(STARTUP_NOTICE_PREFERENCE)
    else editor.putInt(STARTUP_NOTICE_PREFERENCE, revision)
    check(editor.commit())
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    if (revision >= STARTUP_NOTICE_REVISION) {
        ui.seek("卡片工具，我的卡片、初始化、PIN 管理、重置")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "临时使用，助记词或贴卡") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null)
        ui.click("应用设置")
        ui.click("安全说明")
        ui.seek("1 · 使用专用离线设备")
        check(prefs.getInt(STARTUP_NOTICE_PREFERENCE, 0) == revision)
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
        check(prefs.getInt(STARTUP_NOTICE_PREFERENCE, 0) == revision)
    }
    return "PASS: startup preference $scenario, revision=$revision"
}
