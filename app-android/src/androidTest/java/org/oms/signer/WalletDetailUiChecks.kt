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
    val single = WalletProfile(UUID.randomUUID(), "Everyday wallet", PublicWalletAccount(
        AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        binding, 0L)
    val policyText = DataInputStream(test.context.assets.open("multisig-native.bin")).use { it.readUTF() }
    val policy = inspectMultisig(AppNetwork.SIGNET, policyText, byteArrayOf())
    val local = policy.cosigners.single { it.fingerprint == "73C5DA0A" }
    val multi = WalletProfile(UUID.randomUUID(), "Family vault", PublicWalletAccount(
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
        UiSnapshots.capture(test, "186-wallet-detail")
        ui.clickTag("wallet_detail_receive_addresses", activity.getString(R.string.account_address_receive_chain))
        ui.seek(activity.getString(R.string.account_wallet_verify_address))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("wallet_detail_export_account", activity.getString(R.string.common_export_account))
        ui.seek(activity.getString(R.string.account_export_qr_description))
        ui.clickTag("account_export_options", activity.getString(R.string.account_export_formats_toggle))
        ui.click("Crypto-Account")
        ui.seek(activity.getString(R.string.account_export_density_speed))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("wallet_detail_manage", activity.getString(R.string.wallet_manage))
        ui.seek(activity.getString(R.string.account_wallet_management_rename))
        ui.seek(activity.getString(R.string.common_remove))
        check(signed == null && deleted == null)
        return "PASS: localized list, saved name, wallet details, addresses, export and management"
    }
    ui.seek(R.string.common_my_wallets)
    if (HomeViewPreference(activity).mode == HomeViewMode.List) ui.click(R.string.common_card_view)
    ui.seek(R.string.common_list_view)
    UiSnapshots.capture(test, "home-toggle-deck")
    ui.click(R.string.common_list_view)
    ui.seek(R.string.common_card_view)
    UiSnapshots.capture(test, "home-toggle-list")
    val manage = ui.string(R.string.wallet_row_manage, single.name)
    val remove = ui.string(R.string.account_wallet_management_remove_title, single.name)
    ui.seek(manage)
    val menuAtRest = ui.onScreen(manage)
    val singleHeight = walletRowBounds(ui, single.name).height()
    val multiHeight = walletRowBounds(ui, multi.name).height()
    check(kotlin.math.abs(singleHeight - multiHeight) <= 1) { "List row heights: $singleHeight px, $multiHeight px" }
    swipeWalletLeft(test, ui, single.name)
    ui.seek(R.string.common_remove)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_wallet_management_rename_help) == null)
    UiSnapshots.capture(test, "wallet-list-swipe-actions")
    ui.click(R.string.wallet_profile_manage_rename)
    ui.seek(R.string.account_wallet_management_rename_title)
    ui.click(R.string.common_cancel)
    ui.await {
        val root = test.uiAutomation.rootInActiveWindow
        ui.find(root, R.string.account_wallet_management_rename_title) == null && ui.find(root, manage) != null &&
            ui.onScreen(manage) == menuAtRest
    }
    swipeWalletLeft(test, ui, single.name)
    ui.click(R.string.common_remove)
    ui.seek(remove)
    ui.click(R.string.common_cancel)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, remove) == null }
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
                                sourceBadge = activity.getString(R.string.card_manage_local_nfc),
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
                                profile = single.copy(name = "Cold savings", signerBinding = WalletSignerBinding(cardKeyHex, CardModel.KEYCARD4)),
                                signerLabel = "Keycard #1",
                                modifier = Modifier.height(walletFaceHeight(maxWidth, LocalDensity.current.fontScale)),
                            )
                        }
                    }
                }
            }
        }
        ui.seek("Cold savings")
        UiSnapshots.capture(test, "wallet-card-face")
        return "PASS: wallet list swipe actions and hardware card face"
    }
    dragWallet(test, ui, multi.name, single.name, holdMillis = 340)
    ui.await { ui.onScreen(multi.name).top < ui.onScreen(single.name).top }
    ui.click(R.string.common_card_view)
    ui.seek(R.string.common_list_view)
    dragWallet(test, ui, single.name, multi.name, holdMillis = 340)
    ui.await { ui.onScreen(single.name).top < ui.onScreen(multi.name).top }
    UiSnapshots.capture(test, "u1-wallet-deck")
    ui.click(single.name)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.wallet_detail_title) != null }
    ui.centeredTitle(R.string.wallet_detail_title)
    ui.seek(single.name)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "钱包管理 ⋮") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "退出本次使用") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "返回我的钱包") == null)
    ui.seek(R.string.account_mode_singlesig)
    ui.seek("64D6 B690")
    ui.seek(R.string.account_type_native_segwit)
    ui.seek("m/84h/1h/0h")
    ui.seek("Satochip #1")
    UiSnapshots.capture(test, "186-wallet-detail")
    ui.click(R.string.common_scan_tx)
    check(signed == single.profileId)
    signed = null

    ui.click(R.string.account_address_receive_chain)
    ui.seek(R.string.account_wallet_verify_address)
    ui.seek(R.string.account_wallet_show_address_qr, 0)
    UiSnapshots.capture(test, "154-single-addresses")
    ui.click(R.string.account_wallet_show_address_qr, 0)
    ui.seek(R.string.account_wallet_qr_description)
    UiSnapshots.capture(test, "154-single-address-qr")
    ui.click(R.string.common_close)
    tapWithoutPressOverlay(test, ui, ui.string(R.string.account_address_change_chain))
    ui.seek(R.string.account_wallet_show_address_qr, 0)
    ui.seek(R.string.account_wallet_next_page)
    ui.click(R.string.account_wallet_next_page)
    ui.seek(R.string.account_wallet_show_address_qr, 10)
    ui.click(R.string.common_back)

    fun hasTextContaining(node: android.view.accessibility.AccessibilityNodeInfo?, needle: String): Boolean {
        if (node == null) return false
        if (node.isVisibleToUser && node.text?.toString()?.contains(needle) == true) return true
        for (i in 0 until node.childCount) if (hasTextContaining(node.getChild(i), needle)) return true
        return false
    }

    ui.click(R.string.common_export_account)
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, ui.string(R.string.account_export_mode_text)) }
    ui.seek(R.string.account_export_formats_toggle)
    tapWithoutPressOverlay(test, ui, ui.string(R.string.account_export_formats_toggle))
    tapWithoutPressOverlay(test, ui, "Crypto-Account")
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, ui.string(R.string.account_export_mode_account)) }
    ui.click(R.string.account_export_text_qr)
    ui.seek(R.string.account_export_mode_text)
    UiSnapshots.capture(test, "186-single-account-export")
    ui.click(R.string.common_done)

    ui.click(R.string.wallet_manage)
    ui.seek(R.string.wallet_profile_manage_rename)
    ui.click(R.string.wallet_profile_manage_rename)
    ui.seek(R.string.account_wallet_name_label)
    ui.click(R.string.common_cancel)
    ui.click(R.string.wallet_manage)
    ui.click(R.string.common_remove)
    ui.seek(R.string.account_wallet_management_remove_help)
    ui.click(R.string.common_cancel)
    check(deleted == null)

    ui.click(R.string.common_back)
    ui.seek(R.string.common_my_wallets)
    ui.click(R.string.common_list_view)
    check(HomeViewPreference(activity).mode == HomeViewMode.List)
    ui.click(manage)
    ui.seek(R.string.wallet_profile_manage_rename)
    check(kotlin.math.abs(walletRowBounds(ui, ui.string(R.string.account_wallet_management_rename)).height() - walletRowBounds(ui, ui.string(R.string.common_remove)).height()) <= 1)
    UiSnapshots.capture(test, "u1-wallet-sheet")
    test.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").close()
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.wallet_profile_manage_rename) == null }
    ui.seek(R.string.common_my_wallets)
    ui.click(manage)
    ui.click(R.string.wallet_profile_manage_rename)
    ui.seek(R.string.account_wallet_name_label)
    ui.click(R.string.common_cancel)
    ui.click(manage)
    ui.click(R.string.common_remove)
    ui.seek(R.string.account_wallet_management_remove_help)
    ui.click(R.string.common_cancel)
    check(deleted == null)
    ui.click(manage)
    ui.click(R.string.common_remove)
    ui.click(R.string.account_wallet_management_remove_confirm)
    ui.seek(R.string.common_my_wallets)
    check(deleted == single.profileId)
    deleted = null

    ui.click(multi.name)
    ui.click(R.string.wallet_detail_multisig_config_title)
    ui.seek(R.string.account_cosigner_indexed, 1)
    ui.seek(R.string.account_multisig_local_source, "Satochip #1")
    ui.seek(R.string.account_descriptor_toggle)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "扫描并替换多签配置") == null)
    UiSnapshots.capture(test, "186-multisig-policy")
    ui.click(R.string.common_back)
    ui.click(R.string.wallet_export_multisig_key)
    ui.await { hasTextContaining(test.uiAutomation.rootInActiveWindow, ui.string(R.string.account_export_mode_text)) }
    ui.seek(R.string.account_export_reuse_key)
    ui.click(R.string.account_export_reuse_key)
    ui.seek(R.string.wallet_detail_scan_multisig_title)
    ui.click(R.string.common_back)
    ui.seek(R.string.account_export_reuse_key)
    ui.click(R.string.account_wallet_scanner_return)
    ui.click(R.string.common_back)
    ui.seek(R.string.common_my_wallets)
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
                        Primary(activity.getString(R.string.wallet_multisig_save_config), enabled = atEnd) {}
                        if (!atEnd) Tiny(activity.getString(R.string.wallet_multisig_review_scroll), center = true)
                    }) {
                        MultisigPolicyReviewContent(
                            imported = imported,
                            network = AppNetwork.SIGNET,
                            intro = "Cosigner list layout and scroll gate fixture.",
                        )
                    }
                }
            }
            }
        }
    }
    val ui = UiActions(test)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_cosigner_indexed, 1) != null }
    ui.onScreen(R.string.account_cosigner_indexed, 1)
    fun confirmButton(): android.view.accessibility.AccessibilityNodeInfo {
        var node = ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.wallet_multisig_save_config))
        while (node != null && !node.isClickable) node = node.parent
        return checkNotNull(node)
    }
    check(!confirmButton().isEnabled) { "$signerCount signer confirmation must stay locked before reading to the end" }
    ui.scrollToBottom(activity.getString(R.string.wallet_multisig_save_config))
    ui.onScreen(R.string.account_cosigner_indexed, signerCount)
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
