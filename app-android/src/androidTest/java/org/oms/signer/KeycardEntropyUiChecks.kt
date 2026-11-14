package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage

/** Keycard generation pages: the entropy tap, its failure notice and the mixed 24-word guide. */
fun checkKeycardEntropyUi(test: Instrumentation): String {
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
    val entropy = CardInitView(stage = CardInitStage.CARD_ENTROPY, model = CardModel.KEYCARD4,
        source = CardInitSource.GENERATE, setupComplete = true)
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT, cardInit = entropy),
        "keycard-entropy") {
        ui.seek("贴卡读取卡内随机数")
        ui.seek("贴卡获取随机数")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = entropy.copy(notice = CardInitNotice(CardInitProblem.CHANNEL_LOST))), "keycard-entropy-failed") {
        ui.seek("重新贴卡获取")
        ui.seek("卡片连接中断。请重新贴同一张卡继续；会先核对登记身份。")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "确认仅用手机随机数") == null) {
            "the Keycard entropy page must not offer a phone-only fallback"
        }
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = CardInitView(stage = CardInitStage.COPY_GUIDE, model = CardModel.KEYCARD4,
            source = CardInitSource.GENERATE, setupComplete = true, wordCount = 24)), "keycard-copy-guide") {
        ui.seek("手机随机数 ＋ 卡内随机数")
        ui.seek("混合后生成助记词")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "改选词数") == null) {
            "mixed generation is fixed at 24 words"
        }
    }
    return "PASS: Keycard entropy tap, failure notice and mixed 24-word guide"
}
