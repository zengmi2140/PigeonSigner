package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AddressChain
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.QrImage
import org.oms.signer.session.HostPage

private data class AccountGolden(val network:String,val account:Int,val fp:String,val text:String,val receive:Array<String>,val change:Array<String>)

/** Public account fixtures only. Actual screen-to-camera acceptance stays in 3.10b. */
fun checkAccountUi(test:Instrumentation,activity:MainActivity,click:(String)->Unit,await:(()->Boolean)->Unit) {
    val input=java.io.DataInputStream(test.context.assets.open("native-accounts.bin"))
    val cases=ArrayList<AccountGolden>()
    try {
        repeat(input.readInt()) {
            val network=input.readUTF();val account=input.readInt();val fp=input.readUTF();val text=input.readUTF()
            repeat(3){input.readUTF()}
            cases.add(AccountGolden(network,account,fp,text,Array(3){input.readUTF()},Array(3){input.readUTF()}))
        }
    } finally {input.close()}
    fun golden(network:String,account:Int):AccountGolden {
        for(value in cases)if(value.network==network && value.account==account)return value
        error("missing public account golden")
    }
    fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && predicate(node))return node
        for(i in 0 until node.childCount){val found=find(node.getChild(i),predicate);if(found!=null)return found}
        return null
    }
    fun caption():String? {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        return find(test.uiAutomation.rootInActiveWindow) {java.util.regex.Pattern.matches("qr-frame-[0-9]+",it.viewIdResourceName ?: "")}?.viewIdResourceName
    }
    val expected=golden("signet",0)
    val layout=UiActions(test)
    layout.clickTag("wallet_export_account", "导出账户")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ACCOUNT_QR}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,"切换导出格式与速度")!=null
    }
    layout.onScreen("账户二维码")
    layout.clickTag("account_export_options", "切换导出格式与速度")
    layout.seek("动态码密度与速度")
    layout.seek("暂停播放")
    layout.onScreen("低");layout.onScreen("高")
    layout.onScreen("暂停播放");layout.seek("快 · 200 ms")
    UiActions(test).centeredTitle("导出账户")
    UiSnapshots.capture(test,"21-account-export")
    check(activity.session.state.value.accountExport?.text==expected.text)
    test.sendStatus(1,Bundle().apply {putString("account_stage","native fountain")})
    val data=checkNotNull(activity.session.state.value.accountExport)
    val payload=org.oms.signer.qr.accountCbor(data)
    for(density in intArrayOf(10,30,120)) {
        val live=org.oms.signer.qr.UrEncoder("crypto-account",payload,density)
        try {repeat(live.partCount*2+5) {QrImage.matrix(live.nextPart())}} finally {live.close()}
    }
    test.sendStatus(1,Bundle().apply {putString("account_stage","pause/resume")})
    click("暂停播放")
    SystemClock.sleep(250)
    val paused=checkNotNull(caption());check(!java.util.regex.Pattern.matches("qr-frame-0",paused))
    SystemClock.sleep(600);check(caption()==paused) {"paused account QR advanced"}
    click("继续播放")
    SystemClock.sleep(800)
    click("暂停播放")
    SystemClock.sleep(250)
    val resumed=checkNotNull(caption())
    fun frameNumber(value:String):Int {
        val match=java.util.regex.Pattern.compile("qr-frame-([0-9]+)").matcher(value)
        check(match.matches());return Integer.parseInt(checkNotNull(match.group(1)))
    }
    check(frameNumber(resumed)>frameNumber(paused)) {"resumed account QR did not advance"}
    click("继续播放")
    click("低");click("高");click("中");click("快 · 200 ms");click("慢 · 500 ms")
    click("单张文本码")
    val bitmap=QrImage.encode(checkNotNull(activity.session.state.value.accountExport).text)
    try {
        val decoded=zxingcpp.BarcodeReader().read(bitmap)
        check(decoded.size==1 && decoded[0].bytes.contentEquals(expected.text.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    } finally {bitmap.recycle()}
    UiSnapshots.capture(test,"21-account-text")
    click("纯公钥 HDKey")
    click("Crypto-Account（默认）")
    click("完成")
    check(activity.session.state.value.accountExport==null)
    val state={activity.session.state.value}
    click("收款地址")
    await {!state().busy && state().page==HostPage.ADDRESS}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,"收款地址")!=null &&
            layout.find(test.uiAutomation.rootInActiveWindow,"找零地址")!=null
    }
    layout.onScreen("收款地址");layout.onScreen("找零地址")
    UiSnapshots.capture(test,"20-addresses")
    check(layout.find(test.uiAutomation.rootInActiveWindow,"ADDRESS BOOK")==null)
    // Plain java.util.List calls: the release test APK cannot link to the app's shrunk Kotlin stdlib.
    check(state().addressBook.rows.subList(0,3)==java.util.Arrays.asList(*expected.receive))
    click("找零地址")
    await {!state().busy && state().addressBook.chain==AddressChain.CHANGE && state().addressBook.rows.let{!it.isEmpty() && it[0]==expected.change[0]}}
    check(state().addressBook.rows.subList(0,3)==java.util.Arrays.asList(*expected.change))
    click("下一页")
    await {!state().busy && state().addressBook.page==1 && state().addressBook.rows.size==10}
    click("上一页")
    await {!state().busy && state().addressBook.page==0}
    click("显示地址 1 二维码")
    await {state().addressBook.qrIndex==1u}
    UiSnapshots.capture(test,"20B-receive-address")
    click("关闭")
    await {state().addressBook.qrIndex==null}
    click("扫码核验地址")
    await {state().page==HostPage.ADDRESS_SCAN}
    UiSnapshots.capture(test,"20A-address-scan")
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address("bitcoin:"+expected.change[2]+"?amount=0.01"))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup!=null}
    val found=checkNotNull(state().addressBook.lookup?.match)
    check(found.chain==AddressChain.CHANGE && found.index==2u && found.address==expected.change[2])
    layout.seek("这是本钱包的找零地址。")
    check(layout.find(test.uiAutomation.rootInActiveWindow, "这是本钱包的收款地址。") == null)
    click("返回地址列表")
    await {state().page==HostPage.ADDRESS}
    click("扫码核验地址")
    await {state().page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address(expected.receive[0]))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup?.match?.chain == AddressChain.RECEIVE}
    layout.seek("这是本钱包的收款地址。")
    click("返回地址列表")
    await {state().page==HostPage.ADDRESS}
    click("扫码核验地址")
    await {state().page==HostPage.ADDRESS_SCAN}
    // A mainnet address of the same seed is outside the signet wallet and must not be reported as ours.
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address(golden("bitcoin",0).receive[0]))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup!=null}
    check(state().addressBook.lookup?.match==null && state().addressBook.lookup?.invalid==false)
    click("返回地址列表")
    await {state().page==HostPage.ADDRESS}
    click("返回")
    await {state().page==HostPage.WALLET}
    click("账户设置")
    await {!state().busy && state().page==HostPage.ACCOUNT && state().wallet!=null && state().accountSelection==null}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,"地址类型")!=null
    }
    UiSnapshots.capture(test,"wallet-account-settings")
    click("账户编号加一");click("应用并贴卡")
    await {!state().busy && state().page==HostPage.CARD_REAUTHORIZE && state().cardSession.targetAccount==1u}
    click("返回")
    await {!state().busy && state().page==HostPage.ACCOUNT && state().wallet?.account?.toInt()==0}
    click("应用")
    await {!state().busy && state().page==HostPage.WALLET && state().wallet?.account?.toInt()==0}
    check(state().accountExport==null && state().addressBook.lookup==null)
    layout.clickTag("wallet_export_account", "导出账户")
    await {!state().busy && state().accountExport!=null}
    check(state().accountExport?.text==golden("signet",0).text)
    val now=java.util.concurrent.atomic.AtomicLong(0)
    val expired=org.oms.signer.camera.PublicQrScanner(true,{now.get()})
    try {
        now.set(60000)
        check(expired.receive(expected.receive[0].toByteArray(java.nio.charset.StandardCharsets.US_ASCII)) is PublicScanResult.Error)
    } finally {expired.close();expired.close()}
    click("返回")
    await { state().page == HostPage.WALLET }
    test.sendStatus(1,Bundle().apply {putString("account_checks","PASS: external account goldens; UR/text switch and pause; paged address list, QR sheet, bounded scan lookup found/not-found; account/network invalidation; optical untested")})
}
