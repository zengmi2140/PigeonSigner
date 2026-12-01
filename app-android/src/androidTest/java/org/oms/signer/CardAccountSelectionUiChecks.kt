package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.AccountSelection
import org.oms.signer.session.CardSessionUiState
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.ui.CardFingerprintScreen
import org.oms.signer.ui.AccountScreen
import org.oms.signer.ui.LocalPageScroll

/** Public fixture for the first card account selection page only. */
fun checkCardAccountSelectionUi(test: Instrumentation): String {
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val types = java.util.Arrays.asList(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val wallet = WalletSnapshot(AccountType.P2WPKH, types, byteArrayOf(1, 2, 3, 4),
        AppNetwork.SIGNET, 0u, "m/84h/1h/0h", "")
    val state = HostState(page = HostPage.ACCOUNT, accountSelection = AccountSelection(HostPage.CARD_ACTIONS, types))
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
    ui.seek("大多数用户保持默认即可，如有需要可在此核对地址格式与账户编号。")
    ui.onScreen("地址类型")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "派生路径") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "网络") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "已认出") == null)
    UiSnapshots.capture(test, "card-first-account-selection-initial")
    ui.click("继续")
    check(applied == (0u to AccountType.P2WPKH))
    ui.click("传统 P2PKH")
    ui.click("修改")
    ui.click("账户编号加一")
    ui.click("继续")
    check(applied == (1u to AccountType.P2PKH))
    ui.click("账户编号减一")
    ui.click("继续")
    check(applied == (0u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-first-account-selection")
    ui.click("多签")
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
    ui.seek("大多数用户保持默认即可，如有需要可在此核对地址格式与账户编号。")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "原生隔离见证 P2WSH") == null)
    ui.click("传统 P2PKH")
    ui.click("修改")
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
    ui.seek("钱包归属尚未核验；请与观察钱包或备份记录对照。")
    UiSnapshots.capture(test, "card-first-enrollment-fingerprint-unregistered")
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(matchedRecord = record)))
    check(ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null) {
        "a registered card must not show the first receive address on the enrollment review"
    }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "钱包归属尚未核验") == null) {
        "a registered card must keep neutral account confirmation copy"
    }
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(
        walletReference = reference.copy(firstReceiveAddress = null),
    )))
    check(ui.find(test.uiAutomation.rootInActiveWindow, "收款地址 0") == null) {
        "multisig account confirmation must not show a single-signature receive address"
    }
    return "PASS: P13 account selection and P14 registered/unregistered address disclosure"
}
