package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage

/** Keycard generation pages: the entropy tap, its failure notice and the mixed 24-word guide. */
fun checkKeycardEntropyUi(test: Instrumentation): String {
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_MANAGE, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_ENTROPY_STATUS, 600_000)
}

/** Session side: the identified card's no-wallet route to the card-init pages. */
internal fun keycardEntropySession(test: Instrumentation) {
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    val host = activity.session
    val ui = UiActions(test)
    tapManageCard(test, ui, host, platform, pinSet = true, hasWallet = false)
    ui.click("创建或导入钱包")
    ui.await { host.state.value.page == HostPage.CARD_INIT }
    val entropy = CardInitView(stage = CardInitStage.CARD_ENTROPY, model = CardModel.KEYCARD4,
        source = CardInitSource.GENERATE, setupComplete = true)
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT, cardInit = entropy),
        "keycard-entropy") {
        ui.seek("采集卡片随机数")
        ui.seek("贴卡获取随机数")
        ui.seek("手机系统")
        ui.seek("卡片芯片")
        ui.seek("共同混合生成")
        ui.seek("24 个助记词")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = entropy.copy(notice = CardInitNotice(CardInitProblem.CHANNEL_LOST))), "keycard-entropy-failed") {
        ui.seek("重新贴卡获取")
        ui.seek("卡片连接中断。请重新贴同一张卡继续；会先核对卡片身份信息。")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "仅用手机随机数生成") == null) {
            "the Keycard entropy page must not offer a phone-only fallback"
        }
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = CardInitView(stage = CardInitStage.COPY_GUIDE, model = CardModel.KEYCARD4,
            source = CardInitSource.GENERATE, setupComplete = true, wordCount = 24)), "keycard-copy-guide") {
        ui.seek("准备纸笔抄写助记词")
        ui.seek("已由手机与卡片芯片共同生成 24 词助记词。")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "改选词数") == null) {
            "mixed generation is fixed at 24 words"
        }
    }
    finishKeycardSuite(test, activity, KEYCARD_ENTROPY_STATUS, "keycardentropy",
        "PASS: manage no-wallet route, Keycard entropy tap, failure notice and mixed 24-word guide")
}
