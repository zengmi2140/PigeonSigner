package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.card.NfcReaderController
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.SignerApp
import org.oms.signer.ui.WalletDetail
import java.io.DataInputStream
import java.util.UUID

/** Public fixture only; the actual encrypted registry is covered separately. */
internal fun checkWalletDetailUi(test: Instrumentation): String {
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    val single = WalletProfile(UUID.randomUUID(), "日常钱包", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        WalletSignerBinding.SeedOnDemand, 0L)
    val policyText = DataInputStream(test.context.assets.open("multisig-native.bin")).use { it.readUTF() }
    val policy = inspectMultisig(AppNetwork.SIGNET, policyText, byteArrayOf())
    val local = policy.cosigners.single { it.fingerprint == "73C5DA0A" }
    val multi = WalletProfile(UUID.randomUUID(), "家庭金库", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WSH, local.path, local.fingerprint, local.xpub, policy.descriptor),
        WalletSignerBinding.SeedOnDemand, 0L)
    var signed: UUID? = null
    var deleted: UUID? = null
    val nfc = MainActivity::class.java.getDeclaredField("nfcReader").apply { isAccessible = true }
        .get(activity) as NfcReaderController
    test.runOnMainSync {
        activity.setContent {
            val profiles = remember { mutableStateOf(listOf(single)) }
            SignerApp(
                state = HostState(HostPage.HOME, connectivity = Connectivity(true, false, false), startupRiskAcknowledged = true),
                session = activity.session, nfcReader = nfc, visible = true, cameraPermission = CameraPermission(granted = true),
                wordList = emptyList(), acknowledgeStartupRisk = {}, requestCamera = {}, openSettings = {},
                openSystemSettings = {}, completeGuide = {}, back = {}, startSession = {},
                walletProfileState = WalletProfileStartupState(WalletProfileStage.Open, profiles.value),
                startWorkbenchSession = { _, _, _ -> }, onSignProfile = { signed = it.profileId },
                onDeleteProfile = { id -> deleted = id; profiles.value = profiles.value.filterNot { it.profileId == id } },
            )
        }
    }
    ui.seek("我的钱包")
    ui.click("日常钱包")
    ui.seek("钱包管理 ⋮")
    UiSnapshots.capture(test, "154-workbench-detail-initial")
    ui.seek("显示地址 0 二维码")
    UiSnapshots.capture(test, "154-workbench-detail")
    ui.click("扫描交易签名")
    check(signed == single.profileId)
    signed = null
    ui.click("钱包管理 ⋮")
    ui.click("删除此钱包档案")
    ui.click("删除档案")
    ui.seek("我的钱包")
    check(deleted == single.profileId)
    deleted = null
    fun show(profile: WalletProfile) = test.runOnMainSync {
        activity.setContent {
            val current = remember(profile.profileId) { mutableStateOf(profile) }
            MaterialTheme {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    WalletDetail(current.value, "助记词签名", true, CameraPermission(granted = false), activity.session,
                        false, null, {}, {}, {}, { signed = it.profileId },
                        { _, name -> current.value = current.value.copy(name = name) },
                        { deleted = it }, { _, _ -> })
                }
            }
        }
    }
    show(single)
    ui.seek("日常钱包")
    ui.seek("显示地址 0 二维码")
    UiSnapshots.capture(test, "154-single-addresses")
    ui.click("显示地址 0 二维码")
    ui.seek("地址二维码")
    UiSnapshots.capture(test, "154-single-address-qr")
    ui.click("关闭")
    ui.click("找零地址")
    ui.seek("下一页")
    ui.click("下一页")
    ui.seek("显示地址 10 二维码")
    ui.click("导出与配置")
    ui.seek("通用动态码")
    ui.click("纯公钥码")
    ui.click("单张文本码")
    UiSnapshots.capture(test, "154-single-account-export")
    ui.click("钱包管理 ⋮")
    ui.click("重命名钱包")
    ui.seek("钱包名称")
    ui.click("取消")
    ui.click("钱包管理 ⋮")
    ui.click("删除此钱包档案")
    ui.seek("删除此钱包档案？")
    ui.click("取消")
    check(deleted == null)
    ui.click("扫描交易签名")
    check(signed == single.profileId)

    show(multi)
    ui.seek("家庭金库")
    ui.click("导出与配置")
    ui.seek("本机共同签名者")
    ui.seek("扫描并替换多签配置")
    UiSnapshots.capture(test, "154-multisig-policy")
    return "PASS: public wallet detail, address QR and pagination, export modes, management confirmation and multisig policy"
}
