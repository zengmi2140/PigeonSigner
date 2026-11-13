package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.parseKeycardIdentityBackup
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRegistry

/** Test APK only: synthetic public record and scanner result, no physical card. */
fun checkKeycardRegistryUi(test: Instrumentation): String {
    val context = test.targetContext
    check(runCatching { KeycardRegistry(AndroidRegistryFile(null)).read() }.isFailure)
    check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
        .putBoolean("deployment_camera_checked", true).putInt("startup_notice_revision", 1).commit())
    val backup = "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f"
    val key = parseKeycardIdentityBackup(backup)
    val registry = KeycardRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    check(registry.read().none { it.key.contentEquals(key) })
    registry.addFromBackup(key)
    val pending = java.io.File(context.noBackupFilesDir, "keycard-identities.pending")
    check(pending.createNewFile())
    try { check(runCatching { registry.read() }.isFailure) } finally { check(pending.delete()) }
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
        UiSnapshots.capture(test, "keycard-registry-list")
        val label = "卡片 ${KeycardRecord(key).fingerprint}，来自独立备份 · 查看完整公钥"
        ui.click(label)
        ui.seek("完整身份公钥")
        ui.click("导出身份备份")
        ui.await { host.state.value.page == HostPage.KEYCARD_BACKUP && host.state.value.keycardBackupText == backup }
        ui.seek("卡片身份备份二维码")
        UiSnapshots.capture(test, "keycard-registry-backup")
        ui.click("返回")
        ui.click(label)
        ui.click("删除本机记录")
        ui.seek("删除只影响这台手机，不会修改卡片。请确认已另行保存身份备份。")
        ui.click("确认删除本机记录")
        ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY && registry.read().none { it.key.contentEquals(key) } }
        check(nfc.discover == null)
        check(pending.createNewFile())
        test.runOnMainSync { host.showKeycardRegistry() }
        ui.click("重建登记库")
        ui.seek("重建会删除这台手机的全部卡片身份记录，不会修改卡片。请先确认每张卡都有独立可信备份。")
        ui.click("确认清除全部记录并重建")
        ui.await { !pending.exists() && host.state.value.keycardRegistryError == null }
        check(registry.read().isEmpty())
        ui.click("从备份恢复")
        ui.await { host.state.value.page == HostPage.KEYCARD_SCAN }
        test.runOnMainSync { host.publicScanResult(PublicScanResult.Address(backup)) }
        ui.await { host.state.value.page == HostPage.KEYCARD_RECOVERY }
        ui.seek("确认来源可信并贴卡")
        UiSnapshots.capture(test, "keycard-registry-confirm")
        check(registry.read().none { it.key.contentEquals(key) })
        ui.click("确认来源可信并贴卡")
        ui.seek("首次贴卡")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
        ui.await { nfc.discover != null }
        val malformed = ResetUiChannel()
        test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(malformed)) }
        ui.seek("无法继续")
        check(malformed.closed && malformed.instructions == listOf(0xa4))
        check(registry.read().none { it.key.contentEquals(key) })
        return "PASS: registry list, export, delete and untrusted recovery UI; no real NFC or optical scan"
    } finally {
        if (registry.read().any { it.key.contentEquals(key) }) registry.delete(key)
    }
}
