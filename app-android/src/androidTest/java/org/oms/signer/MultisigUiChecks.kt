package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.camera.PublicScanResult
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
    val zh = org.oms.signer.i18n.AppLanguages.localizedContext(test.targetContext, org.oms.signer.i18n.AppLanguage.SIMPLIFIED_CHINESE)
    check(defaultWalletProfileName(
        pendingEnrollment, null,
        multisigPrefix = zh.getString(R.string.common_multisig_wallet),
        walletSuffix = zh.getString(R.string.wallet_name_suffix),
    ) == "多签钱包 #1") {
        "pending P2WSH must default to a multisig wallet name before its descriptor is imported"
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
    ui.seek("临时 · 离开即清空")
    ui.seek("保存后，下次无需贴卡即可审核交易")
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
    check(ui.find(test.uiAutomation.rootInActiveWindow, "账户设置") == null)
    ui.click("导出账户")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT_QR }
    check(host.state.value.accountExport?.text == cosigner)
    ui.click("完成")
    ui.seek("临时 · 离开即清空")
    ui.click("收款地址")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ADDRESS }
    check(host.state.value.addressBook.rows[0].let { it.length >= 4 && it.substring(0, 4) == "tb1q" })
    ui.click("返回")
    ui.click("扫描交易")
    ui.await { host.state.value.page == HostPage.PSBT_SCAN }
    test.runOnMainSync {
        host.publicScanResult(PublicScanResult.Psbt(psbt.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    ui.seek("多签钱包策略已验证")
    ui.scrollToBottom()
    ui.dragReviewSlider()
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.CARD_REAUTHORIZE }
    val summary = "PASS: multisig account, policy confirmation, address, review and card tap confirmation"
    test.sendStatus(1, Bundle().apply {
        putString("result", summary)
        putInt("pid", android.os.Process.myPid()); putString("ready", "multisig")
    })
    writeSessionStatus(test, MULTISIG_STATUS, summary)
    ui.click("返回")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    ui.click("放弃交易")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    ui.click("返回")
    ui.seek("将清空本次临时钱包与未完成的交易数据。")
    ui.click("清空并退出")
    SystemClock.sleep(15000)
    error("session did not end")
}
