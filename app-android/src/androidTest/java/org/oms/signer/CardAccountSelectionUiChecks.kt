package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.WalletSnapshot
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
    val types = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val wallet = WalletSnapshot(AccountType.P2WPKH, types, byteArrayOf(1, 2, 3, 4),
        AppNetwork.SIGNET, 0u, "m/84h/1h/0h", "")
    val state = HostState(page = HostPage.ACCOUNT, wallet = wallet, cardMode = true)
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
    ui.seek("选择地址类型")
    ui.onScreen("选择地址类型")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "派生路径") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "网络") == null)
    UiSnapshots.capture(test, "card-first-account-selection-initial")
    ui.click("应用")
    check(applied == (0u to AccountType.P2WPKH))
    ui.click("传统 P2PKH")
    ui.click("账户编号加一")
    ui.click("应用")
    check(applied == (1u to AccountType.P2PKH))
    ui.click("账户编号减一")
    ui.click("应用")
    check(applied == (0u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-first-account-selection")
    ui.click("多签")
    UiSnapshots.capture(test, "card-multisig-default")
    ui.click("应用")
    check(applied == (0u to AccountType.P2WSH))
    ui.click("单签")
    ui.click("应用")
    check(applied == (0u to AccountType.P2WPKH))
    return "PASS: card first account selection UI with public fixture"
}
