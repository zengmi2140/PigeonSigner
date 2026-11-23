package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.parseKeycardIdentityBackup
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRegistry

private const val REGISTRY_BACKUP =
    "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f"

/** Test APK only: synthetic public record and scanner result, no physical card. */
fun checkKeycardRegistryUi(test: Instrumentation): String {
    val context = test.targetContext
    check(try { CardIdentityRegistry(AndroidRegistryFile(null)).read(); false } catch (_: Throwable) { true })
    val key = parseKeycardIdentityBackup(REGISTRY_BACKUP)
    val registry = CardIdentityRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    check(registry.read().none { it.key.contentEquals(key) })
    registry.addFromBackup(key)
    val pending = java.io.File(context.noBackupFilesDir, "card-identities.pending")
    check(pending.createNewFile())
    try { check(try { registry.read(); false } catch (_: Throwable) { true }) } finally { check(pending.delete()) }
    try {
        val home = startEntryHome(test)
        launchSessionFromHome(home, SessionAction.KEYCARD_REGISTRY, CardModel.KEYCARD4)
        return awaitSessionStatus(test, KEYCARD_REGISTRY_STATUS, 600_000)
    } finally {
        if (registry.read().any { it.key.contentEquals(key) }) registry.delete(key)
    }
}

/** Session side: the registry pages the handoff opens. */
internal fun keycardRegistrySession(test: Instrumentation) {
    val context = test.targetContext
    val key = parseKeycardIdentityBackup(REGISTRY_BACKUP)
    val registry = CardIdentityRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    val (activity, nfc) = openKeycardPage(test, HostPage.KEYCARD_REGISTRY)
    val host = activity.session
    val ui = UiActions(test)
    UiSnapshots.capture(test, "keycard-registry-list")
    ui.click("核验其他卡")
    ui.seek("贴卡核验")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "继续选择账户") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "接受风险并选择账户") == null)
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
    val label = "卡片 ${CardIdentityRecord(key).fingerprint}，来自独立备份 · 查看完整公钥"
    ui.click(label)
    ui.seek("完整卡片识别公钥")
    ui.click("导出身份备份")
    ui.await { host.state.value.page == HostPage.KEYCARD_BACKUP && host.state.value.cardRegistry.backupText == REGISTRY_BACKUP }
    ui.seek("卡片身份备份二维码")
    UiSnapshots.capture(test, "keycard-registry-backup")
    ui.click("返回")
    ui.click(label)
    ui.click("删除本机记录")
    ui.seek("删除只影响这台手机，不会修改卡片。请确认已另行保存身份备份。")
    ui.click("确认删除本机记录")
    ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY && registry.read().none { it.key.contentEquals(key) } }
    check(nfc.discover == null)
    val pending = java.io.File(context.noBackupFilesDir, "card-identities.pending")
    check(pending.createNewFile())
    test.runOnMainSync { host.showKeycardRegistry() }
    ui.click("重建登记库")
    ui.seek("重建会删除这台手机的全部卡片身份记录，不会修改卡片。请先确认每张卡都有独立可信备份。")
    ui.click("确认清除全部记录并重建")
    ui.await { !pending.exists() && host.state.value.cardRegistry.error == null }
    check(registry.read().isEmpty())
    ui.click("从备份恢复")
    ui.await { host.state.value.page == HostPage.KEYCARD_SCAN }
    test.runOnMainSync { host.publicScanResult(PublicScanResult.Address(REGISTRY_BACKUP)) }
    ui.await { host.state.value.page == HostPage.KEYCARD_RECOVERY }
    ui.seek("确认来源可信并贴卡")
    UiSnapshots.capture(test, "keycard-registry-confirm")
    check(registry.read().none { it.key.contentEquals(key) })
    ui.click("确认来源可信并贴卡")
    ui.seek("贴卡核验")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    ui.await { nfc.discover != null }
    val malformed = ResetUiChannel()
    test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(malformed)) }
    ui.seek("无法继续")
    check(malformed.closed && malformed.instructions == java.util.Arrays.asList(0xa4))
    check(registry.read().none { it.key.contentEquals(key) })
    finishKeycardSuite(test, activity, KEYCARD_REGISTRY_STATUS, "keycardregistry",
        "PASS: registry list, export, delete and untrusted recovery UI; no real NFC or optical scan")
}
