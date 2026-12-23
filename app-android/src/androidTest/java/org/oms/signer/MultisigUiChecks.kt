package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.session.HostPage
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.ui.defaultWalletProfileName

fun checkMultisigUi(test: Instrumentation) {
    val pendingEnrollment = WalletEnrollmentResult(
        PublicWalletAccount(
            AppNetwork.SIGNET,
            AccountType.P2WSH,
            "m/48h/1h/0h/2h",
            "9F124E8B",
            "",
            null,
        ),
        WalletSignerBinding("02" + "1111111111111111111111111111111111111111111111111111111111111111", CardModel.SATOCHIP_V0_16),
    )
    for (language in AppLanguage.entries) {
        val copy = AppLanguages.localizedContext(test.targetContext, language)
        val prefix = copy.getString(R.string.common_multisig_wallet)
        check(defaultWalletProfileName(
            pendingEnrollment, null,
            multisigPrefix = prefix,
            walletSuffix = copy.getString(R.string.wallet_name_suffix),
        ) == "$prefix #1") {
            "pending P2WSH must default to a multisig wallet name before its descriptor is imported"
        }
    }
    val fixture = java.io.DataInputStream(test.context.assets.open("multisig-native.bin"))
    val policy = fixture.readUTF()
    val cosigner = fixture.readUTF()
    val psbt = fixture.readUTF()
    fixture.close()
    val ui = UiActions(test)
    val activity = openCardProfileWallet(test)
    val host = activity.session
    UiSnapshots.capture(test, "issue70-wallet-verified")
    ui.seek(activity.getString(R.string.account_wallet_temporary_cleared))
    ui.seek(activity.getString(R.string.account_wallet_saved_review_without_card))
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
    check(ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.common_account_settings)) == null)
    ui.click(activity.getString(R.string.common_export_account))
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT_QR }
    check(host.state.value.accountExport?.text == cosigner)
    ui.click(activity.getString(R.string.common_done))
    ui.seek(activity.getString(R.string.account_wallet_temporary_cleared))
    ui.click(activity.getString(R.string.account_address_receive_chain))
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ADDRESS }
    check(host.state.value.addressBook.rows[0].let { it.length >= 4 && it.substring(0, 4) == "tb1q" })
    ui.click(activity.getString(R.string.common_back))
    ui.click(activity.getString(R.string.common_scan_tx))
    ui.await { host.state.value.page == HostPage.PSBT_SCAN }
    test.runOnMainSync {
        host.publicScanResult(PublicScanResult.Psbt(psbt.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    ui.seek(activity.getString(R.string.review_multisig_policy_verified))
    ui.scrollToBottom()
    ui.dragReviewSlider()
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.CARD_REAUTHORIZE }
    val summary = "PASS: multisig account, policy confirmation, address, review and card tap confirmation"
    test.sendStatus(1, Bundle().apply {
        putString("result", summary)
        putInt("pid", android.os.Process.myPid()); putString("ready", "multisig")
    })
    writeSessionStatus(test, MULTISIG_STATUS, summary)
    ui.click(activity.getString(R.string.common_back))
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    ui.click(activity.getString(R.string.common_back))
    ui.seek(activity.getString(R.string.card_access_exit_wallet_body))
    ui.click(activity.getString(R.string.card_access_exit_clear))
    SystemClock.sleep(15000)
    error("session did not end")
}
