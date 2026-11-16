package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRegistry

private fun entropyHex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private val ENTROPY_REGISTERED =
    entropyHex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")

/** Keycard generation pages: the entropy tap, its failure notice and the mixed 24-word guide. */
fun checkKeycardEntropyUi(test: Instrumentation): String {
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    val context = test.targetContext
    keycardIdentityBackup(ENTROPY_REGISTERED)
    val registry = KeycardRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    if (registry.read().none { it.key.contentEquals(ENTROPY_REGISTERED) }) registry.addFromBackup(ENTROPY_REGISTERED)
    try {
        val home = startEntryHome(test)
        launchSessionFromHome(home, SessionAction.KEYCARD_REGISTRY, CardModel.KEYCARD4)
        return awaitSessionStatus(test, KEYCARD_ENTROPY_STATUS, 600_000)
    } finally {
        if (registry.read().any { it.key.contentEquals(ENTROPY_REGISTERED) }) registry.delete(ENTROPY_REGISTERED)
    }
}

/** Session side: registry detail to the card-init pages, rendered from public synthetic states. */
internal fun keycardEntropySession(test: Instrumentation) {
    val (activity, _) = openKeycardPage(test, HostPage.KEYCARD_REGISTRY)
    val host = activity.session
    val ui = UiActions(test)
    ui.click("卡片 ${KeycardRecord(ENTROPY_REGISTERED).fingerprint}，来自独立备份 · 查看完整公钥")
    ui.click("生成或导入钱包")
    ui.await { host.state.value.page == HostPage.CARD_INIT }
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
    finishKeycardSuite(test, activity, KEYCARD_ENTROPY_STATUS, "keycardentropy",
        "PASS: Keycard entropy tap, failure notice and mixed 24-word guide")
}
