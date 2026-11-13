package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.parseKeycardIdentityBackup
import org.oms.signer.session.AndroidKeycardSetupJournal
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardRegistry
import org.oms.signer.session.KeycardRecordSource
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.KeycardSetupView

/** Public UI and scripted refusal only; never connects to a physical card. */
fun checkKeycardSetupUi(test: Instrumentation): String {
    val context = test.targetContext
    val testDirectory = java.io.File.createTempFile("keycard-journal-", "", context.cacheDir)
    check(testDirectory.delete() && testDirectory.mkdir())
    try {
        val key = parseKeycardIdentityBackup("PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f")
        val certificate = key + ByteArray(65)
        val journal = AndroidKeycardSetupJournal(testDirectory)
        val registry = KeycardRegistry(AndroidRegistryFile(testDirectory), journal)
        journal.begin(certificate)
        registry.addFromNfc(key)
        check(registry.read().isEmpty())
        val reopenedJournal = AndroidKeycardSetupJournal(testDirectory)
        val reopenedRegistry = KeycardRegistry(AndroidRegistryFile(testDirectory), reopenedJournal)
        check(reopenedJournal.read()?.contentEquals(certificate) == true && reopenedRegistry.read().isEmpty())
        reopenedJournal.clear(certificate)
        check(reopenedRegistry.read().single().source == KeycardRecordSource.NFC_SETUP)
    } finally { testDirectory.deleteRecursively() }
    check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
        .putBoolean("deployment_camera_checked", true).putInt("startup_notice_revision", 1).commit())
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val host = activity.session
    ui.await { activity.hasWindowFocus() && host.state.value.page == HostPage.HOME }
    val nfc = isolateCardUiNfc(test, activity)
    ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
    ui.click("Keycard 4.0，先贴卡核验身份")
    ui.click("设置自刷卡身份")
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.WARNING }
    ui.seek("写入前无法确定卡里是否已有 PIN 或钱包。请确认卡片来源、刷写过程和现场可信。")
    ui.seek("身份私钥将通过 NFC 明文发送，附近设备可能复制它；写后核对不能发现复制。")
    check(nfc.discover == null)
    UiSnapshots.capture(test, "keycard-setup-warning")
    ui.click("我已了解风险，继续")
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.WAIT_WRITE && nfc.discover != null }
    UiSnapshots.capture(test, "keycard-setup-tap")
    val refused = ResetUiChannel()
    test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(refused)) }
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.STOPPED && !host.state.value.busy }
    ui.seek("卡片可能已有身份，或连接和状态不符合要求。本次没有发送写入命令，已有有效身份不可覆盖。")
    check(refused.closed && refused.instructions == listOf(0xa4))
    check(!java.io.File(context.noBackupFilesDir, "keycard-identity-write").exists())
    UiSnapshots.capture(test, "keycard-setup-refused")
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.REVIEW, oldSettings = true)), "keycard-setup-old-settings") {
        ui.seek("卡片报告已有 PIN 或钱包。新身份已经写入；此步骤没有修改旧设置。请确认这是你的卡，并用独立备份核对钱包。")
        ui.seek("确认登记身份")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.PENDING)), "keycard-setup-pending") {
        ui.seek("卡片可能已经被修改。只能只读核对，不会重新写入身份。")
        ui.seek("贴卡只读核对")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.SUCCESS,
        backupText = "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f")),
        "keycard-setup-backup") {
        ui.seek("卡片身份备份二维码")
        ui.seek("结束会话")
    }
    return "PASS: identity risk and one-tap refusal UI; no physical NFC"
}
