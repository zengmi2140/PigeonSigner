package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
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
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    if (host.state.value.page == HostPage.GUIDE) ui.click("开始相机检查")
    if (host.state.value.page == HostPage.CAMERA_CHECK) {
        ui.seek("相机预览已开启")
        ui.click("画面正常，开始使用")
    }
    test.runOnMainSync { host.beginImport() }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.IMPORT }
    test.runOnMainSync { host.showSeedScanner() }
    val entry = SeedEntry()
    repeat(11) { entry.pushWord(0u) }
    entry.pushWord(3u)
    entry.finishWords()
    test.runOnMainSync { host.acceptScannedSeed(entry) }
    ui.click("不使用")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.FINGERPRINT }
    ui.click("一致，继续")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT }
    UiSnapshots.capture(test, "issue70-single-options")
    ui.click("多签")
    UiSnapshots.capture(test, "issue70-multisig-options")
    ui.click("继续")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    UiSnapshots.capture(test, "issue70-wallet-before")
    ui.seek("⚠ 尚未导入描述符，无法完整验证钱包")
    ui.seek("导入描述符")
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
    check(ui.find(test.uiAutomation.rootInActiveWindow, "账户设置") == null)
    ui.click("导出多签公钥")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ACCOUNT_QR }
    check(host.state.value.accountExport?.text == cosigner)
    ui.click("完成")
    ui.click("扫描交易")
    ui.seek("无法完整验证交易")
    UiSnapshots.capture(test, "issue70-risk-confirmation")
    ui.click("导入描述符")
    check(host.state.value.page == HostPage.POLICY_SCAN)
    test.runOnMainSync { host.leaveScanner() }
    ui.click("扫描交易")
    ui.click("了解风险，继续扫描")
    ui.await { host.state.value.page == HostPage.PSBT_SCAN }
    test.runOnMainSync {
        host.publicScanResult(PublicScanResult.Psbt(psbt.toByteArray(Charsets.US_ASCII)))
    }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    UiSnapshots.capture(test, "issue70-review-unverified")
    ui.seek("有限验证：未导入钱包描述符，无法确认完整钱包策略及找零归属。所有输出均按对外付款展示。")
    ui.seek("输入 0 · 钱包归属未验证")
    ui.seek("部分输入不含本机可验证的签名信息，钱包归属未验证，本机不会为它们签名。")
    ui.seek("疑似找零 · 未验证；仍按付款展示")
    check(host.state.value.review?.change?.isEmpty() == true)
    ui.scrollToBottom()
    ui.onScreen("有限验证：未导入钱包描述符，无法确认完整钱包策略及找零归属。所有输出均按对外付款展示。")
    ui.click("确认并签名")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.SIGNED_QR }
    check(host.state.value.signProgress?.completed == 2u)
    test.sendStatus(1, Bundle().apply {
        putString("multisig_unverified_signed", android.util.Base64.encodeToString(
            checkNotNull(host.state.value.signedPsbt), android.util.Base64.NO_WRAP))
    })
    ui.click("完成")
    ui.click("导入描述符")
    test.runOnMainSync { host.publicScanResult(PublicScanResult.Address(policy)) }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.POLICY_REVIEW }
    UiSnapshots.capture(test, "issue70-descriptor-confirmation")
    ui.scrollToBottom("确认多签钱包")
    ui.click("确认多签钱包")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.WALLET }
    UiSnapshots.capture(test, "issue70-wallet-verified")
    ui.seek("✓ 钱包描述符已验证")
    ui.click("显示钱包地址")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.ADDRESS }
    check(host.state.value.addressRows.first().startsWith("tb1q"))
    ui.click("返回")
    ui.click("扫描交易")
    ui.await { host.state.value.page == HostPage.PSBT_SCAN }
    test.runOnMainSync {
        host.publicScanResult(PublicScanResult.Psbt(psbt.toByteArray(Charsets.US_ASCII)))
    }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    ui.seek("✓ 钱包策略已验证")
    ui.scrollToBottom()
    ui.click("确认并签名")
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.SIGNED_QR }
    check(host.state.value.signProgress?.completed == 2u)
    test.sendStatus(1, Bundle().apply {
        putString("multisig_signed", android.util.Base64.encodeToString(checkNotNull(host.state.value.signedPsbt), android.util.Base64.NO_WRAP))
        putString("result", "PASS: multisig account, policy confirmation, address, review and signing")
    })
    ui.click("完成")
    ui.click("结束会话")
    ui.click("结束并退出")
    SystemClock.sleep(15000)
    error("session did not end")
}
