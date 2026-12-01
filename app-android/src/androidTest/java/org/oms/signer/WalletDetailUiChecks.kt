package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.SignerApp
import java.io.DataInputStream
import java.util.UUID

/** Public fixture only; the actual encrypted registry is covered separately. */
internal fun checkWalletDetailUi(test: Instrumentation): String {
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    val cardKey = ByteArray(33) { index -> if (index == 0) 0x02 else 0x11 }
    val cardKeyHex = "02" + "11".repeat(32)
    val binding = WalletSignerBinding(cardKeyHex, CardModel.SATOCHIP_V0_16)
    val cardRecords = listOf(
        CardIdentityRecord(cardKey, CardIdentityRecordSource.NFC_SETUP, CardModel.SATOCHIP_V0_16, "Satochip #1"),
    )
    val single = WalletProfile(UUID.randomUUID(), "日常钱包", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        binding, 0L)
    val policyText = DataInputStream(test.context.assets.open("multisig-native.bin")).use { it.readUTF() }
    val policy = inspectMultisig(AppNetwork.SIGNET, policyText, byteArrayOf())
    val local = policy.cosigners.single { it.fingerprint == "73C5DA0A" }
    val multi = WalletProfile(UUID.randomUUID(), "家庭金库", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WSH, local.path, local.fingerprint, local.xpub, policy.descriptor),
        binding, 0L, colorSlot = 2)
    var signed: UUID? = null
    var deleted: UUID? = null
    val nfc = MainActivity::class.java.getDeclaredField("nfcReader").apply { isAccessible = true }
        .get(activity) as NfcReaderController
    test.runOnMainSync {
        activity.setContent {
            val profiles = remember { mutableStateOf(listOf(single, multi)) }
            SignerApp(
                state = HostState(HostPage.HOME, homeNetwork = AppNetwork.SIGNET, connectivity = Connectivity(true, false, false, true), startupRiskAcknowledged = true),
                session = activity.session, nfcReader = nfc, visible = true, cameraPermission = CameraPermission(granted = false),
                wordList = emptyList(), acknowledgeStartupRisk = {}, requestCamera = {}, openSettings = {},
                openSystemSettings = {}, back = {}, startSession = {},
                walletProfileState = WalletProfileStartupState(WalletProfileStage.Open, profiles.value),
                startWorkbenchSession = { _, _, _ -> },
                cardRecords = cardRecords,
                onSignProfile = { signed = it.profileId },
                onRenameProfile = { id, name ->
                    profiles.value = profiles.value.map { if (it.profileId == id) it.copy(name = name) else it }
                },
                onDeleteProfile = { id -> deleted = id; profiles.value = profiles.value.filterNot { it.profileId == id } },
            )
        }
    }
    ui.seek("我的钱包")
    if (HomeViewPreference(activity).mode == HomeViewMode.List) ui.click("卡片视图")
    ui.seek("列表视图")
    check(ui.onScreen("日常钱包").top < ui.onScreen("家庭金库").top)
    UiSnapshots.capture(test, "u1-wallet-deck")
    ui.click("日常钱包")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "钱包详情") != null }
    ui.centeredTitle("钱包详情")
    ui.seek("日常钱包")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "钱包管理 ⋮") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "退出本次使用") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "返回我的钱包") == null)
    ui.seek("Satochip #1")
    ui.seek("账户详情")
    ui.click("账户详情")
    ui.seek("m/84h/1h/0h")
    UiSnapshots.capture(test, "154-workbench-detail-initial")
    ui.click("账户详情")
    ui.click("扫描交易")
    check(signed == single.profileId)
    signed = null

    ui.click("收款地址")
    ui.seek("扫码核验地址")
    ui.seek("显示地址 0 二维码")
    UiSnapshots.capture(test, "154-single-addresses")
    ui.click("显示地址 0 二维码")
    ui.seek("地址二维码")
    UiSnapshots.capture(test, "154-single-address-qr")
    ui.click("关闭")
    ui.click("找零地址")
    ui.seek("显示地址 0 二维码")
    ui.seek("下一页")
    ui.click("下一页")
    ui.seek("显示地址 10 二维码")
    ui.click("返回")

    ui.click("导出账户")
    ui.seek("通用动态码")
    ui.click("纯公钥码")
    ui.click("单张文本码")
    UiSnapshots.capture(test, "154-single-account-export")
    ui.click("返回")

    ui.click("返回")
    ui.seek("我的钱包")
    ui.click("列表视图")
    check(HomeViewPreference(activity).mode == HomeViewMode.List)
    ui.click("管理钱包 日常钱包")
    UiSnapshots.capture(test, "u1-wallet-sheet")
    test.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").close()
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "重命名") == null }
    ui.seek("我的钱包")
    ui.click("管理钱包 日常钱包")
    ui.click("重命名")
    ui.seek("钱包名称")
    ui.click("取消")
    ui.click("管理钱包 日常钱包")
    ui.click("移除")
    ui.seek("将从这台手机移除「日常钱包」的公开资料。卡内的钱包与链上资金不会受到任何影响，随时可重新贴卡添加。")
    ui.click("取消")
    check(deleted == null)
    ui.click("管理钱包 日常钱包")
    ui.click("移除")
    ui.click("移除钱包")
    ui.seek("我的钱包")
    check(deleted == single.profileId)
    deleted = null

    ui.click("家庭金库")
    ui.click("多签配置")
    ui.seek("共同签名者 1")
    ui.seek("本机")
    ui.seek("扫描并替换多签配置")
    UiSnapshots.capture(test, "154-multisig-policy")
    ui.click("返回")
    ui.click("导出多签公钥")
    ui.seek("通用动态码")
    ui.click("返回")
    ui.click("返回")
    ui.seek("我的钱包")
    return "PASS: unified wallet detail, list management, address QR and pagination, export modes and multisig policy"
}
