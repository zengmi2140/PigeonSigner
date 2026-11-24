package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.HostPage

fun checkMultisigUi(test: Instrumentation) {
    val fixture = java.io.DataInputStream(test.context.assets.open("multisig-native.bin"))
    val policy = fixture.readUTF()
    val cosigner = fixture.readUTF()
    val psbt = fixture.readUTF()
    fixture.close()
    val ui = UiActions(test)
    val activity = openImportPage(test)
    val host = activity.session
    ui.await { !host.state.value.busy }
    test.runOnMainSync { host.showSeedScanner() }
    val entry = SeedEntry()
    repeat(11) { entry.pushWord(0u) }
    entry.pushWord(3u)
    entry.finishWords()
    test.runOnMainSync { host.acceptScannedSeed(entry) }
    ui.click("不使用密码短语（推荐大多数用户）")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.FINGERPRINT }
    ui.click("指纹一致，继续")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT }
    UiSnapshots.capture(test, "issue70-single-options")
    ui.click("多签")
    UiSnapshots.capture(test, "issue70-multisig-options")
    ui.click("继续")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    UiSnapshots.capture(test, "issue70-wallet-before")
    ui.seek("尚未导入多签配置，暂无法完整验证找零与归属")
    ui.seek("导入多签配置")
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
    check(ui.find(test.uiAutomation.rootInActiveWindow, "账户设置") == null)
    ui.click("导出多签公钥")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT_QR }
    check(host.state.value.accountExport?.text == cosigner)
    ui.click("完成")
    ui.click("扫描交易")
    ui.seek("尚未导入多签配置")
    UiSnapshots.capture(test, "issue70-risk-confirmation")
    ui.click("导入多签配置")
    check(host.state.value.page == HostPage.POLICY_SCAN)
    test.runOnMainSync { host.leaveScanner() }
    ui.click("扫描交易")
    ui.click("了解风险，继续扫描")
    ui.await { host.state.value.page == HostPage.PSBT_SCAN }
    test.runOnMainSync {
        host.publicScanResult(PublicScanResult.Psbt(psbt.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    UiSnapshots.capture(test, "issue70-review-unverified")
    ui.seek("有限验证：尚未导入多签钱包配置，本机无法确认哪笔是找零。以下所有输出均按对外转出展示，请逐一核对。")
    ui.seek("输入 1 · 钱包归属未验证")
    ui.seek("部分输入不包含本机可验证的签名信息，钱包归属未验证，本机不会为它们签名。")
    ui.seek("疑似找零（未验证，仍按对外转出展示）")
    check(host.state.value.transaction.review?.change?.isEmpty() == true)
    ui.scrollToBottom()
    ui.onScreen("有限验证：尚未导入多签钱包配置，本机无法确认哪笔是找零。以下所有输出均按对外转出展示，请逐一核对。")
    ui.click("确认并签名")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.SIGNED_QR }
    check(host.state.value.transaction.signProgress?.completed == 2u)
    test.sendStatus(1, Bundle().apply {
        putString("multisig_unverified_signed", android.util.Base64.encodeToString(
            checkNotNull(host.state.value.transaction.signedPsbt), android.util.Base64.NO_WRAP))
    })
    ui.click("已在观察钱包扫码，返回钱包")
    ui.click("导入多签配置")
    test.runOnMainSync { host.publicScanResult(PublicScanResult.Address(policy)) }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.POLICY_REVIEW }
    UiSnapshots.capture(test, "issue70-descriptor-confirmation")
    ui.scrollToBottom("确认多签钱包")
    ui.click("确认多签钱包")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    UiSnapshots.capture(test, "issue70-wallet-verified")
    ui.seek("多签钱包配置已验证")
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
    ui.seek("✓ 多签钱包策略已验证")
    ui.scrollToBottom()
    ui.click("确认并签名")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.SIGNED_QR }
    check(host.state.value.transaction.signProgress?.completed == 2u)
    val summary = "PASS: multisig account, policy confirmation, address, review and signing"
    test.sendStatus(1, Bundle().apply {
        putString("multisig_signed", android.util.Base64.encodeToString(checkNotNull(host.state.value.transaction.signedPsbt), android.util.Base64.NO_WRAP))
        putString("result", summary)
        putInt("pid", android.os.Process.myPid()); putString("ready", "multisig")
    })
    writeSessionStatus(test, MULTISIG_STATUS, summary)
    ui.seek("请用观察钱包扫描此二维码")
    ui.click("已在观察钱包扫码，返回钱包")
    ui.click("结束会话")
    ui.click("清空并离开")
    SystemClock.sleep(15000)
    error("session did not end")
}
