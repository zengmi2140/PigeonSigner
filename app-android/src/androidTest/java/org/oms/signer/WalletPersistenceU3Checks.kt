package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import java.io.DataInputStream
import java.util.UUID
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.session.AndroidWalletProfileFile
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletSignerBinding

private const val FIXTURE_NAME = "U3 Signet 多签夹具"

/** Runs in separate invocations so both reads are cold starts of the real main-process vault. */
internal fun checkWalletPersistenceU3(test: Instrumentation, args: Bundle): String {
    val phase = args.getString("phase") ?: error("Missing wallet persistence phase")
    val context = test.targetContext
    val policyText = DataInputStream(test.context.assets.open("multisig-native.bin")).use { it.readUTF() }
    val policy = inspectMultisig(AppNetwork.SIGNET, policyText, byteArrayOf())
    val local = policy.cosigners.single { it.fingerprint == "73C5DA0A" }
    val account = PublicWalletAccount(AppNetwork.SIGNET, AccountType.P2WSH, local.path, local.fingerprint, local.xpub, null)
    val binding = WalletSignerBinding("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798", CardModel.SATOCHIP_V0_16)
    if (phase == "save") {
        check(!AndroidWalletProfileFile { context.noBackupFilesDir }.present()) { "Use an empty test installation" }
        check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
            .putString("preferred_bitcoin_network", "SIGNET").commit())
    }
    val activity = startEntryHome(test)
    val coordinator = MainActivity::class.java.getDeclaredField("walletProfiles").apply { isAccessible = true }
        .get(activity) as WalletProfileHostCoordinator
    val ui = UiActions(test)
    ui.await { coordinator.startup.state.value.stage == WalletProfileStage.Open }
    if (phase == "sort" || phase == "verify-sort") {
        return checkWalletSortU3(test, phase, coordinator, WalletEnrollmentResult(account, binding))
    }
    if (phase == "save") {
        check(coordinator.startup.state.value.profiles.isEmpty())
        test.runOnMainSync { coordinator.acceptEnrollment(WalletEnrollmentResult(account, binding, walletName = FIXTURE_NAME)) }
        ui.clickTag("wallet_enrollment_save", "保存并导出公钥")
        ui.await { coordinator.startup.state.value.profiles.singleOrNull()?.pendingMultisig == true }
        ui.seek("待配置")
        val saved = coordinator.startup.state.value.profiles.single()
        return "PASS: saved pending ${saved.profileId} slot ${saved.colorSlot}"
    }
    val id = UUID.fromString(args.getString("profile_id"))
    val slot = checkNotNull(args.getString("color_slot")).toInt()
    val restored = coordinator.startup.state.value.profiles.single()
    check(restored.profileId == id && restored.colorSlot == slot && restored.name == FIXTURE_NAME)
    check(restored.signerBinding == binding && restored.account.copy(multisigDescriptor = null) == account)
    test.runOnMainSync { check(activity.openSavedWalletProfile(id)) }
    if (phase == "complete") {
        check(restored.pendingMultisig)
        ui.seek("待配置")
        ui.clickTag("wallet_detail_scan_transaction", "扫描交易")
        ui.seek("尚未导入多签配置")
        ui.clickTag("account_export_import", "导入多签配置")
        ui.seek("扫描多签配置")
        ui.seek("核对多签配置")
        ui.scrollToBottom("保存多签配置")
        ui.clickTag("wallet_detail_multisig_save", "保存多签配置")
        ui.await { coordinator.startup.state.value.profiles.singleOrNull()?.account?.multisigDescriptor == policy.descriptor }
        val completed = coordinator.startup.state.value.profiles.single()
        check(completed.profileId == id && completed.colorSlot == slot)
        return "PASS: scanned and completed $id slot $slot"
    }
    check(phase == "verify" && restored.account.multisigDescriptor == policy.descriptor)
    ui.clickTag("wallet_detail_multisig_policy", "多签配置")
    ui.seek("查看多签钱包描述符")
    return "PASS: complete descriptor restored for $id slot $slot"
}

private fun checkWalletSortU3(
    test: Instrumentation,
    phase: String,
    coordinator: WalletProfileHostCoordinator,
    enrollment: WalletEnrollmentResult,
): String {
    val ui = UiActions(test)
    fun names() = coordinator.startup.state.value.profiles.filter { it.account.network == AppNetwork.SIGNET }.map { it.name }
    val second = "U3 公开测试钱包乙"
    val original = listOf(FIXTURE_NAME, second)
    if (phase == "verify-sort") {
        check(names() == original.reversed())
        ui.seek("卡片视图")
        check(ui.onScreen(second).top < ui.onScreen(FIXTURE_NAME).top)
        return "PASS: list view and reordered wallets restored after restart"
    }
    check(names() == listOf(FIXTURE_NAME))
    test.runOnMainSync {
        coordinator.acceptEnrollment(enrollment)
        coordinator.saveEnrollment(second, null)
    }
    ui.await { names() == original }
    ui.seek("钱包详情")
    ui.clickTag("chrome_BACK", "返回")
    ui.seek("我的钱包")
    val toggle = ui.find(test.uiAutomation.rootInActiveWindow, "卡片视图")
    if (toggle != null) ui.clickTag("chrome_HOME_CARD", "卡片视图")
    check(ui.onScreen(FIXTURE_NAME).top < ui.onScreen(second).top)
    UiSnapshots.capture(test, "u3-wallet-deck")
    dragWallet(test, ui, FIXTURE_NAME, second, holdMillis = 60)
    check(names() == original)
    dragWallet(test, ui, second, FIXTURE_NAME, holdMillis = 340)
    ui.await { names() == original.reversed() }
    ui.clickTag("chrome_HOME_LIST", "列表视图")
    check(ui.onScreen(second).top < ui.onScreen(FIXTURE_NAME).top)
    dragWallet(test, ui, FIXTURE_NAME, second, holdMillis = 340)
    ui.await { names() == original }
    dragWallet(test, ui, second, FIXTURE_NAME, holdMillis = 340)
    ui.await { names() == original.reversed() }
    UiSnapshots.capture(test, "u3-wallet-list")
    return "PASS: deck/list reorder, short drag ignored, and same order reflected across modes"
}

internal fun dragWallet(test: Instrumentation, ui: UiActions, from: String, to: String, holdMillis: Long) {
    val start = ui.onScreen(from)
    val target = ui.onScreen(to)
    val downTime = SystemClock.uptimeMillis()
    val x = start.centerX().toFloat()
    val y = start.centerY().toFloat()
    fun send(action: Int, atY: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, atY, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) }
        finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, y)
    SystemClock.sleep(holdMillis)
    repeat(10) { step ->
        send(MotionEvent.ACTION_MOVE, y + (target.centerY() - y) * (step + 1) / 10f)
        SystemClock.sleep(14)
    }
    send(MotionEvent.ACTION_UP, target.centerY().toFloat())
    test.waitForIdleSync()
}
