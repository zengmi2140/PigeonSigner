package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.AccountSelection
import org.oms.signer.session.CardSessionUiState
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.ui.CardFingerprintScreen
import org.oms.signer.ui.CardPinKeyboard
import org.oms.signer.ui.AccountScreen
import org.oms.signer.ui.LocalPageScroll

/** Public fixture for the first card account selection page only. */
fun checkCardAccountSelectionUi(test: Instrumentation): String {
    val ui = UiActions(test)
    check(AppLanguages.select(test.targetContext, AppLanguage.SIMPLIFIED_CHINESE)) {
        "could not set the Chinese language fixture"
    }
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val types = java.util.Arrays.asList(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val wallet = WalletSnapshot(AccountType.P2WPKH, types, byteArrayOf(1, 2, 3, 4),
        AppNetwork.SIGNET, 0u, "m/84h/1h/0h", "")
    val selectionTypes = types + listOf(AccountType.P2SH_P2WSH, AccountType.P2SH_MULTISIG)
    val state = HostState(page = HostPage.ACCOUNT, accountSelection = AccountSelection(HostPage.CARD_ACTIONS, selectionTypes))
    UiSnapshots.state(test, activity, state, "card-first-account-product-shell")
    var applied: Pair<UInt, AccountType>? = null
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                AccountScreen(state) { account, kind ->
                    applied = account to kind
                }
            }
        }
    }
    test.waitForIdleSync()
    ui.seek("原生隔离见证")
    ui.onScreen("地址类型")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "派生路径") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "网络") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "已认出") == null)
    UiSnapshots.capture(test, "card-first-account-selection-initial")
    ui.click("继续")
    check(applied == (0u to AccountType.P2WPKH))
    ui.click("传统 P2PKH")
    ui.click("账户编号加一")
    ui.click("继续")
    check(applied == (1u to AccountType.P2PKH))
    ui.click("账户编号减一")
    ui.click("继续")
    check(applied == (0u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-first-account-selection")
    ui.click("多签")
    ui.seek("原生隔离见证 P2WSH")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "嵌套多签 P2SH-P2WSH") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "传统多签 P2SH") == null)
    UiSnapshots.capture(test, "card-multisig-default")
    ui.click("继续")
    check(applied == (0u to AccountType.P2WSH))
    ui.click("单签")
    ui.click("继续")
    check(applied == (0u to AccountType.P2WPKH))
    applied = null
    val editing = state.copy(wallet = wallet, accountSelection = null, editingAccount = true)
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                AccountScreen(editing) { account, kind -> applied = account to kind }
            }
        }
    }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null }
    ui.seek("原生隔离见证")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "原生隔离见证 P2WSH") == null)
    ui.click("传统 P2PKH")
    ui.click("账户编号加一")
    ui.click("应用并贴卡")
    check(applied == (1u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-single-account-settings")

    val cardKey = ByteArray(33) { if (it == 0) 2 else 0x11 }
    val record = CardIdentityRecord(cardKey, CardIdentityRecordSource.NFC_SETUP, CardModel.SATOCHIP_V0_16, "Satochip #1")
    val reference = CardWalletReference(
        path = "m/84h/1h/0h",
        xpub = "tpub-public-account-xpub",
        firstReceiveAddress = "tb1q-public-receive-address",
    )
    val fingerprintBase = HostState(
        page = HostPage.CARD_FINGERPRINT,
        homeNetwork = AppNetwork.SIGNET,
        enrollingWallet = true,
        cardSession = CardSessionUiState(
            fingerprintPreview = "73C5DA0A",
            targetAccount = 0u,
            walletReference = reference,
        ),
    )
    fun renderFingerprint(state: HostState) {
        test.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    CardFingerprintScreen(state, activity.session)
                }
            }
        }
        test.waitForIdleSync()
    }
    renderFingerprint(fingerprintBase)
    ui.seek("收款地址 0")
    ui.seek("钱包归属尚未核验。请与观察钱包或备份核对。")
    check(ui.onScreen("73C5 DA0A").top < ui.onScreen("账户 xpub").top)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "请核对下方钱包指纹、派生路径、账户 xpub 与收款地址 0。") == null)
    UiSnapshots.capture(test, "card-first-enrollment-fingerprint-unregistered")
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(matchedRecord = record)))
    ui.seek("账户 xpub")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null) {
        "a registered card must not show the first receive address on the enrollment review"
    }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "钱包归属尚未核验。请与观察钱包或备份核对。") == null) {
        "a registered card must keep neutral account confirmation copy"
    }
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(
        walletReference = reference.copy(firstReceiveAddress = null, accountType = AccountType.P2WSH),
    )))
    ui.seek("原生隔离见证 P2WSH")
    ui.seek("保存钱包并继续")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null) {
        "multisig account confirmation must not show a single-signature receive address"
    }
    checkSharedPinKeyboard(test, activity, ui)
    return "PASS: P13/P14 account selection and disclosure, P25 Satochip/Keycard shared keypad"
}

private fun checkSharedPinKeyboard(test: Instrumentation, activity: MainActivity, ui: UiActions) {
    val model = mutableStateOf(CardModel.SATOCHIP_V0_16)
    val revision = mutableIntStateOf(0)
    val cardName = mutableStateOf("Satochip #1")
    var submittedLength = 0
    var cleanup: (() -> Unit)? = null
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                CardPinKeyboard(
                    model = model.value,
                    revision = revision.intValue,
                    targetCard = cardName.value,
                    registerCleanup = { erase -> cleanup = erase; { cleanup = null } },
                    onSubmit = { submittedLength = it.size; false },
                    onCancel = {},
                )
            }
        }
    }
    fun pressDigits(count: Int) = repeat(count) { ui.click("数字键 1") }
    fun verifyLength(length: Int, valid: Boolean) {
        ui.seek("PIN 长度 $length 位")
        check(ui.hasEnabledAction("确认并贴卡") == valid) { "PIN length $length has wrong submit state" }
    }

    ui.seek("目标卡片：Satochip #1")
    val digitOneBounds = ui.onScreen("数字键 1")
    val clearBounds = ui.onScreen("清空 PIN")
    val deleteBounds = ui.onScreen("删除 PIN 末位")
    pressDigits(3)
    check(ui.onScreen("数字键 1") == digitOneBounds) { "PIN keypad moved during one input" }
    check(ui.onScreen("清空 PIN") == clearBounds) { "clear key moved during one input" }
    check(ui.onScreen("删除 PIN 末位") == deleteBounds) { "delete key moved during one input" }
    verifyLength(3, false)
    pressDigits(1)
    verifyLength(4, true)
    pressDigits(2)
    verifyLength(6, true)
    pressDigits(1)
    verifyLength(7, true)
    pressDigits(3)
    verifyLength(10, true)
    pressDigits(1)
    verifyLength(11, true)
    test.runOnMainSync { cardName.value = "Satochip #2" }
    ui.seek("目标卡片：Satochip #2")
    verifyLength(11, true)
    ui.click("删除 PIN 末位")
    verifyLength(10, true)
    pressDigits(6)
    verifyLength(16, true)
    check(!ui.hasEnabledAction("数字键 1"))
    test.runOnMainSync {
        checkNotNull(cleanup).invoke()
        revision.intValue++
    }
    verifyLength(0, false)

    test.runOnMainSync {
        model.value = CardModel.KEYCARD4
        cardName.value = "Keycard #1"
    }
    ui.seek("目标卡片：Keycard #1")
    pressDigits(5)
    verifyLength(5, false)
    pressDigits(1)
    verifyLength(6, true)
    check(!ui.hasEnabledAction("数字键 1"))
    ui.click("确认并贴卡")
    check(submittedLength == 6)
    verifyLength(0, false)
}
