package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PolicyCosignerView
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
import org.oms.signer.ui.HardwareCardFace
import org.oms.signer.ui.WalletProfileCardFace
import org.oms.signer.ui.walletFaceHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.MultisigPolicyReviewContent
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.SignerApp
import org.oms.signer.ui.Tiny
import java.io.DataInputStream
import java.util.UUID

/** Public fixture only; the actual encrypted registry is covered separately. */
internal fun checkWalletDetailUi(test: Instrumentation, actionsOnly: Boolean = false): String {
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
                onReorderProfiles = { network, ids ->
                    check(network == AppNetwork.SIGNET)
                    profiles.value = ids.map { id -> profiles.value.single { it.profileId == id } }
                },
                captureReady = true,
            )
        }
    }
    if (!actionsOnly) {
        ui.seek(activity.getString(R.string.common_my_wallets))
        if (HomeViewPreference(activity).mode != HomeViewMode.List) {
            ui.clickTag("chrome_HOME_LIST", activity.getString(R.string.common_list_view))
        }
        ui.seek(activity.getString(R.string.wallet_row_manage, single.name))
        ui.clickTag("wallet_home_profile_row", single.name)
        ui.seek(activity.getString(R.string.wallet_detail_title))
        ui.centeredTitle(activity.getString(R.string.wallet_detail_title))
        ui.seek(single.name)
        ui.clickTag("wallet_detail_receive_addresses", activity.getString(R.string.account_address_receive_chain))
        ui.seek(activity.getString(R.string.account_wallet_verify_address))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("wallet_detail_export_account", activity.getString(R.string.common_export_account))
        ui.seek(activity.getString(R.string.account_export_qr_description))
        ui.clickTag("account_export_options", activity.getString(R.string.account_export_formats_toggle))
        ui.seek(activity.getString(R.string.account_export_density_speed))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("wallet_detail_manage", activity.getString(R.string.wallet_manage))
        ui.seek(activity.getString(R.string.account_wallet_management_rename))
        ui.seek(activity.getString(R.string.common_remove))
        check(signed == null && deleted == null)
        return "PASS: localized list, saved name, wallet details, addresses, export and management"
    }
    ui.seek("我的钱包")
    if (HomeViewPreference(activity).mode == HomeViewMode.List) ui.click("卡片视图")
    ui.seek("列表视图")
    UiSnapshots.capture(test, "home-toggle-deck")
    ui.click("列表视图")
    ui.seek("卡片视图")
    UiSnapshots.capture(test, "home-toggle-list")
    ui.seek("管理钱包 日常钱包")
    val menuAtRest = ui.onScreen("管理钱包 日常钱包")
    val singleHeight = walletRowBounds(ui, single.name).height()
    val multiHeight = walletRowBounds(ui, multi.name).height()
    check(kotlin.math.abs(singleHeight - multiHeight) <= 1) { "List row heights: $singleHeight px, $multiHeight px" }
    swipeWalletLeft(test, ui, single.name)
    ui.seek("移除")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "修改本机上的钱包名称") == null)
    UiSnapshots.capture(test, "wallet-list-swipe-actions")
    ui.click("重命名")
    ui.seek("重命名钱包")
    ui.click("取消")
    ui.await {
        val root = test.uiAutomation.rootInActiveWindow
        ui.find(root, "重命名钱包") == null && ui.find(root, "管理钱包 日常钱包") != null &&
            ui.onScreen("管理钱包 日常钱包") == menuAtRest
    }
    swipeWalletLeft(test, ui, single.name)
    ui.click("移除")
    ui.seek("移除「日常钱包」？")
    ui.click("取消")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "移除「日常钱包」？") == null }
    check(deleted == null)
    if (actionsOnly) {
        test.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    Page {
                        BoxWithConstraints {
                            HardwareCardFace(
                                record = CardIdentityRecord(cardKey, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4, "Keycard #1"),
                                modifier = Modifier.height(walletFaceHeight(maxWidth, LocalDensity.current.fontScale)),
                                sourceBadge = "本机 NFC 写入",
                            )
                        }
                    }
                }
            }
        }
        ui.seek("Keycard #1")
        UiSnapshots.capture(test, "hardware-card-face")
        test.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    Page {
                        BoxWithConstraints {
                            WalletProfileCardFace(
                                profile = single.copy(name = "主力冷储蓄", signerBinding = WalletSignerBinding(cardKeyHex, CardModel.KEYCARD4)),
                                signerLabel = "Keycard #1",
                                modifier = Modifier.height(walletFaceHeight(maxWidth, LocalDensity.current.fontScale)),
                            )
                        }
                    }
                }
            }
        }
        ui.seek("主力冷储蓄")
        UiSnapshots.capture(test, "wallet-card-face")
        return "PASS: wallet list swipe actions and hardware card face"
    }
    dragWallet(test, ui, multi.name, single.name, holdMillis = 340)
    ui.await { ui.onScreen(multi.name).top < ui.onScreen(single.name).top }
    ui.click("卡片视图")
    ui.seek("列表视图")
    dragWallet(test, ui, single.name, multi.name, holdMillis = 340)
    ui.await { ui.onScreen(single.name).top < ui.onScreen(multi.name).top }
    UiSnapshots.capture(test, "u1-wallet-deck")
    ui.click("日常钱包")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "钱包详情") != null }
    ui.centeredTitle("钱包详情")
    ui.seek("日常钱包")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "钱包管理 ⋮") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "退出本次使用") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "返回我的钱包") == null)
    ui.seek("单签")
    ui.seek("64D6 B690")
    ui.seek("原生隔离见证 · P2WPKH")
    ui.seek("m/84h/1h/0h")
    ui.seek("Satochip #1")
    UiSnapshots.capture(test, "186-wallet-detail")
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
    tapWithoutPressOverlay(test, ui, "找零地址")
    ui.seek("显示地址 0 二维码")
    ui.seek("下一页")
    ui.click("下一页")
    ui.seek("显示地址 10 二维码")
    ui.click("返回")

    fun hasTextContaining(node: android.view.accessibility.AccessibilityNodeInfo?, needle: String): Boolean {
        if (node == null) return false
        if (node.isVisibleToUser && node.text?.toString()?.contains(needle) == true) return true
        for (i in 0 until node.childCount) if (hasTextContaining(node.getChild(i), needle)) return true
        return false
    }

    ui.click("导出账户")
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, "UR Crypto-Account 动态码") }
    ui.seek("切换导出格式与速度")
    tapWithoutPressOverlay(test, ui, "切换导出格式与速度")
    tapWithoutPressOverlay(test, ui, "纯公钥 HDKey")
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, "UR Crypto-HDKey 动态码") }
    ui.click("单张文本码")
    ui.seek("静态文本码")
    UiSnapshots.capture(test, "186-single-account-export")
    ui.click("完成")

    ui.click("钱包管理")
    ui.seek("重命名")
    ui.click("重命名")
    ui.seek("钱包名称")
    ui.click("取消")
    ui.click("钱包管理")
    ui.click("移除")
    ui.seek("仅从本机移除该钱包记录，硬件卡内的密钥与链上资产不受影响。")
    ui.click("取消")
    check(deleted == null)

    ui.click("返回")
    ui.seek("我的钱包")
    ui.click("列表视图")
    check(HomeViewPreference(activity).mode == HomeViewMode.List)
    ui.click("管理钱包 日常钱包")
    ui.seek("重命名")
    check(kotlin.math.abs(walletRowBounds(ui, "重命名").height() - walletRowBounds(ui, "移除").height()) <= 1)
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
    ui.seek("仅从本机移除该钱包记录，硬件卡内的密钥与链上资产不受影响。")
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
    ui.seek("本机 · Satochip #1")
    ui.seek("查看多签钱包描述符")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "扫描并替换多签配置") == null)
    UiSnapshots.capture(test, "186-multisig-policy")
    ui.click("返回")
    ui.click("导出多签公钥")
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, "UR Crypto-HDKey 动态码") }
    ui.seek("再用此公钥新建多签钱包")
    ui.click("再用此公钥新建多签钱包")
    ui.seek("扫描多签配置")
    ui.click("返回")
    ui.seek("再用此公钥新建多签钱包")
    ui.click("返回钱包")
    ui.click("返回")
    ui.seek("我的钱包")
    checkCosignerReviewFixture(test, activity, 2)
    checkCosignerReviewFixture(test, activity, 5)
    return "PASS: P08 wallet detail, P07 deck and list reordering, S03 inline actions and management menu, address QR/pagination, P16 export defaults, read-only policy and 2/5 signer review scroll"
}

/** UI-only display fixture: checks all signer rows and the scroll confirmation gate, not policy parsing. */
private fun checkCosignerReviewFixture(test: Instrumentation, activity: MainActivity, signerCount: Int) {
    test.runOnMainSync {
        activity.setContent {
            key(signerCount) {
            val scroll = rememberScrollState()
            val atEnd by remember(scroll) {
                derivedStateOf { scroll.maxValue > 0 && scroll.value >= scroll.maxValue - 10 }
            }
            val imported = remember(signerCount) {
                ImportedMultisigView(
                    descriptor = "UI-only display fixture: $signerCount cosigners",
                    threshold = 2u,
                    accountNumber = 0u,
                    cosigners = List(signerCount) { index ->
                        PolicyCosignerView(
                            path = "m/48h/1h/0h/2h",
                            fingerprint = "%08X".format(index + 1),
                            xpub = "tpub-ui-display-fixture-${index + 1}-${"A".repeat(96)}",
                        )
                    },
                    firstAddress = "",
                )
            }
            Box(Modifier.height(420.dp)) {
                CompositionLocalProvider(LocalPageScroll provides scroll) {
                    Page(compactHeight = 300.dp, foot = {
                        Primary("确认多签钱包", enabled = atEnd) {}
                        if (!atEnd) Tiny("向下滚动核对全部签名者后确认。", center = true)
                    }) {
                        MultisigPolicyReviewContent(
                            imported = imported,
                            network = AppNetwork.SIGNET,
                            intro = "仅用于验证共同签名者列表的排版与滚动门禁。",
                        )
                    }
                }
            }
            }
        }
    }
    val ui = UiActions(test)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "共同签名者 1") != null }
    ui.onScreen("共同签名者 1")
    fun confirmButton(): android.view.accessibility.AccessibilityNodeInfo {
        var node = ui.find(test.uiAutomation.rootInActiveWindow, "确认多签钱包")
        while (node != null && !node.isClickable) node = node.parent
        return checkNotNull(node)
    }
    check(!confirmButton().isEnabled) { "$signerCount signer confirmation must stay locked before reading to the end" }
    ui.scrollToBottom("确认多签钱包")
    ui.onScreen("共同签名者 $signerCount")
    val finalXpub = "tpub-ui-display-fixture-$signerCount-${"A".repeat(96)}"
    ui.seek(finalXpub)
    check(confirmButton().isEnabled)
}

private fun tapWithoutPressOverlay(test: Instrumentation, ui: UiActions, label: String) {
    ui.seek(label)
    val bounds = ui.onScreen(label)
    val x = bounds.centerX()
    val y = bounds.centerY()
    fun pixels(): IntArray {
        val screen = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            return IntArray(81).also { screen.getPixels(it, 0, 9, x - 4, y - 4, 9, 9) }
        } finally {
            screen.recycle()
        }
    }
    test.waitForIdleSync()
    SystemClock.sleep(250)
    val before = pixels()
    val downTime = SystemClock.uptimeMillis()
    fun send(action: Int) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        try { check(test.uiAutomation.injectInputEvent(event, true)) }
        finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN)
    try {
        SystemClock.sleep(230)
        val pressed = pixels()
        check(before.contentEquals(pressed)) {
            val changed = before.indices.first { before[it] != pressed[it] }
            "press overlay on $label at ($x, $y): ${before[changed].toUInt().toString(16)} -> ${pressed[changed].toUInt().toString(16)}"
        }
    } finally {
        send(MotionEvent.ACTION_UP)
    }
}

private fun walletRowBounds(ui: UiActions, name: String): android.graphics.Rect {
    var node = ui.seek(name)
    while (!node.isClickable) node = checkNotNull(node.parent)
    val bounds = android.graphics.Rect()
    node.getBoundsInScreen(bounds)
    return bounds
}

private fun swipeWalletLeft(test: Instrumentation, ui: UiActions, name: String) {
    val row = walletRowBounds(ui, name)
    val y = row.centerY().toFloat()
    val screenWidth = test.targetContext.resources.displayMetrics.widthPixels
    val downTime = SystemClock.uptimeMillis()
    fun send(action: Int, x: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) }
        finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, screenWidth * 0.76f)
    for (step in 1..6) {
        SystemClock.sleep(25)
        send(MotionEvent.ACTION_MOVE, screenWidth * (0.76f - 0.075f * step))
    }
    send(MotionEvent.ACTION_UP, screenWidth * 0.31f)
}
