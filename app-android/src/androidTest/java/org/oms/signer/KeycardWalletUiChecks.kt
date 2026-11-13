package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRegistry
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardModel

private fun walletHex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/**
 * The Keycard wallet pages with real Rust backup entry and a scripted identity, so no seed
 * reaches a card. The write tap is refused before any PIN because the scripted certificate
 * is not the registered identity; the remaining result pages use public synthetic states.
 */
fun checkKeycardWalletUi(test: Instrumentation): String {
    val context = test.targetContext
    check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
        .putBoolean("deployment_camera_checked", true).putInt("startup_notice_revision", 1).commit())
    val registered = walletHex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")
    keycardIdentityBackup(registered)
    val registry = KeycardRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    if (registry.read().none { it.key.contentEquals(registered) }) registry.addFromBackup(registered)
    val certificate = walletHex(
        "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" +
            "ebbaed6f0203e3fe193538f047ecb28f68dcbb2aa31eadb8fa0db947d74fc87426" +
            "8dd2a2c9ba354c678e363ceebb1b09d4186c6e1d418c006efbf92589f734f900")
    try {
        val ui = UiActions(test)
        val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val host = activity.session
        ui.await { activity.hasWindowFocus() && host.state.value.page == HostPage.HOME }
        val nfc = isolateCardUiNfc(test, activity)
        ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
        ui.click("Keycard 4.0，先贴卡核验身份")
        ui.click("使用已登记卡，查看、备份或恢复本机卡片身份")
        ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
        ui.click("卡片 ${KeycardRecord(registered).fingerprint}，来自独立备份 · 查看完整公钥")
        ui.click("生成或导入钱包")
        ui.await { host.state.value.page == HostPage.CARD_INIT && host.state.value.cardInit?.stage == CardInitStage.SOURCE }
        ui.seek("创建新备份")
        ui.seek("导入已有备份")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "初始化进度：第 1 步，共 3 步：设置卡片、准备备份、写入卡片。") == null) {
            "the Keycard wallet flow must not show the Satochip setup progress"
        }
        UiSnapshots.capture(test, "keycard-wallet-source")

        ui.click("导入已有备份")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.BACKUP_ENTRY }
        ui.click("输入助记词")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS &&
            host.state.value.cardInit?.wordCount == 12 }
        val words = dictionary(test)
        // Public A-014 integration fixture; never fund it.
        val vector = intArrayOf(75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788)
        for (position in 0 until 12) {
            ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == position }
            typeWord(ui, words, vector[position], position)
        }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == 12 }
        ui.click("确认并校验")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE }
        ui.click("不使用密码短语")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.FINGERPRINT }
        ui.seek("核对钱包指纹")
        UiSnapshots.capture(test, "keycard-wallet-fingerprint")
        ui.click("指纹一致，输入 PIN")
        ui.await { host.state.value.cardInit?.stage == CardInitStage.PIN }
        ui.seek("输入这张卡片的 6 位 PIN。")
        for (digit in listOf(2, 4, 6, 8, 1, 0)) ui.click("数字键 $digit")
        UiSnapshots.capture(test, "keycard-wallet-pin")
        ui.click("确认 PIN")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.WRITE &&
            host.state.value.cardInit?.waitingForTap == true }
        ui.seek("贴卡写入")
        UiSnapshots.capture(test, "keycard-wallet-write")

        // The scripted card is not the registered identity: refused after SELECT, no PIN or seed.
        val refused = KeycardCredentialUiChannel(certificate)
        test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(refused)) }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.WRITE &&
            host.state.value.cardInit?.waitingForTap == false && host.state.value.cardInit?.notice != null }
        ui.seek("卡片身份核验失败，没有写入种子，通道已关闭。")
        check(refused.closed && refused.instructions == listOf(0xa4))
        check(host.state.value.cardInit?.notice?.problem == CardInitProblem.IDENTITY_FAILED)
        UiSnapshots.capture(test, "keycard-wallet-refused")

        UiSnapshots.state(test, activity, host.state.value.copy(cardInit = CardInitView(
            stage = CardInitStage.VERIFY, model = CardModel.KEYCARD4, setupComplete = true, waitingForTap = true)), "keycard-wallet-verify") {
            ui.seek("贴卡核对")
            ui.seek("写入结果未知。请贴同一张卡，用新通道只读核对；不会再次发送助记词。")
        }
        UiSnapshots.state(test, activity, host.state.value.copy(cardInit = CardInitView(
            stage = CardInitStage.RESULT, model = CardModel.KEYCARD4, setupComplete = true,
            outcome = CardInitOutcome.READBACK_MATCHED)), "keycard-wallet-result") {
            ui.seek("卡片账户与备份核对一致。")
            ui.seek("返回卡片钱包")
        }
        UiSnapshots.state(test, activity, host.state.value.copy(cardInit = CardInitView(
            stage = CardInitStage.STOPPED, model = CardModel.KEYCARD4, setupComplete = true,
            notice = CardInitNotice(CardInitProblem.WALLET_NOT_WRITTEN), outcome = CardInitOutcome.SEED_NOT_SENT)), "keycard-wallet-stopped") {
            ui.seek("只读核对显示卡片仍没有钱包。本次没有重发助记词；如需继续，请重新开始流程。")
        }
        return "PASS: Keycard wallet source, backup entry, fingerprint, 6-digit PIN, write page and untrusted-card refusal; no physical NFC"
    } finally {
        if (registry.read().any { it.key.contentEquals(registered) }) registry.delete(registered)
    }
}
