package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.session.AccountSelection
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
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
    UiSnapshots.capture(test, "card-first-account-selection-initial")
    ui.click("继续")
    check(applied == (0u to AccountType.P2WPKH))
    ui.click("传统 P2PKH")
    ui.click("修改 ⌄")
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
    for (cardMode in java.util.Arrays.asList(false, true)) {
        applied = null
        val editing = state.copy(wallet = wallet, accountSelection = null, cardSession = state.cardSession.copy(cardMode = cardMode), editingAccount = true)
        test.runOnMainSync {
            activity.setContent {
                androidx.compose.runtime.key(cardMode) {
                    CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                        AccountScreen(editing) { account, kind -> applied = account to kind }
                    }
                }
            }
        }
        ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null }
        ui.seek("大多数用户保持默认即可，如有需要可在此核对地址格式与账户编号。")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "原生隔离见证 P2WSH") == null)
        ui.click("传统 P2PKH")
        ui.click("修改 ⌄")
        ui.click("账户编号加一")
        ui.click(if (cardMode) "应用并贴卡" else "应用")
        check(applied == (1u to AccountType.P2PKH))
        UiSnapshots.capture(test, if (cardMode) "card-single-account-settings" else "seed-single-account-settings")
    }
    return "PASS: first wallet selection and single-signature account settings"
}
