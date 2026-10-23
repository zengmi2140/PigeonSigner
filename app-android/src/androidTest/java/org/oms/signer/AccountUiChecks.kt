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
        return find(test.uiAutomation.rootInActiveWindow) {java.util.regex.Pattern.matches("UR crypto-account · 已显示第 [0-9]+ 帧",it.text?.toString() ?: "")}?.text?.toString()
    }
    fun setIndex(value:String) {
        test.waitForIdleSync()
        await {
            test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
            if(find(test.uiAutomation.rootInActiveWindow){it.isEditable}!=null)true else {
                find(test.uiAutomation.rootInActiveWindow){it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                SystemClock.sleep(250)
                false
            }
        }
        val field=checkNotNull(find(test.uiAutomation.rootInActiveWindow){it.isEditable})
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)
        }))
        test.waitForIdleSync()
    }
    val expected=golden("signet",0)
    click("导出账户二维码")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ACCOUNT_QR}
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
    val paused=checkNotNull(caption());check(!java.util.regex.Pattern.matches(".*第 0 帧",paused))
    SystemClock.sleep(600);check(caption()==paused) {"paused account QR advanced"}
    click("继续播放")
    SystemClock.sleep(800)
    click("暂停播放")
    SystemClock.sleep(250)
    val resumed=checkNotNull(caption())
    fun frameNumber(value:String):Int {
        val match=java.util.regex.Pattern.compile(".*第 ([0-9]+) 帧").matcher(value)
        check(match.matches());return Integer.parseInt(checkNotNull(match.group(1)))
    }
    check(frameNumber(resumed)>frameNumber(paused)) {"resumed account QR did not advance"}
    click("继续播放")
    click("低密度");click("高密度");click("中密度");click("200 ms");click("500 ms")
    click("切换为文本账户码")
    val bitmap=QrImage.encode(checkNotNull(activity.session.state.value.accountExport).text)
    try {
        val decoded=zxingcpp.BarcodeReader().read(bitmap)
        check(decoded.size==1 && decoded[0].bytes.contentEquals(expected.text.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    } finally {bitmap.recycle()}
    click("切换为 UR 账户码")
    click("返回钱包")
    check(activity.session.state.value.accountExport==null)
    click("收款地址核验")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ADDRESS}
    check(activity.session.state.value.selectedAddress==expected.receive[0])
    click("找零链")
    await {!activity.session.state.value.busy && activity.session.state.value.selectedAddress==expected.change[0]}
    click("扫描桌面钱包地址")
    await {activity.session.state.value.page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address("bitcoin:"+expected.change[0]+"?amount=0.01"))}
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ADDRESS}
    check(activity.session.state.value.addressResult?.matches==true)
    click("扫描桌面钱包地址")
    await {activity.session.state.value.page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address(expected.receive[1]))}
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ADDRESS}
    check(activity.session.state.value.addressResult?.matches==false)
    check(activity.session.state.value.addressResult?.expected==expected.change[0])
    // Public index editing uses the actual field and commit control.
    setIndex("1");click("使用索引")
    await {!activity.session.state.value.busy && activity.session.state.value.addressIndex==1u}
    click("收款链")
    await {!activity.session.state.value.busy && activity.session.state.value.selectedAddress==expected.receive[1]}
    click("返回钱包");click("更改网络或账户")
    setIndex("1");click("使用此账户")
    await {val state=activity.session.state.value;val wallet=state.wallet;!state.busy && wallet!=null && wallet.account.toInt()==1}
    check(activity.session.state.value.accountExport==null && activity.session.state.value.addressResult==null)
    click("导出账户二维码")
    await {!activity.session.state.value.busy && activity.session.state.value.accountExport!=null}
    check(activity.session.state.value.accountExport?.text==golden("signet",1).text)
    click("返回钱包");click("更改网络或账户");click("比特币主网")
    setIndex("0");click("使用此账户")
    await {!activity.session.state.value.busy && activity.session.state.value.wallet?.network==AppNetwork.BITCOIN}
    click("导出账户二维码")
    await {!activity.session.state.value.busy && activity.session.state.value.accountExport!=null}
    check(activity.session.state.value.accountExport?.text==golden("bitcoin",0).text)
    val now=java.util.concurrent.atomic.AtomicLong(0)
    val expired=org.oms.signer.camera.PublicQrScanner(true,{now.get()})
    try {
        now.set(60000)
        check(expired.receive(expected.receive[0].toByteArray(java.nio.charset.StandardCharsets.US_ASCII)) is PublicScanResult.Error)
    } finally {expired.close();expired.close()}
    test.sendStatus(1,Bundle().apply {putString("account_checks","PASS: external account goldens; UR/text switch and pause; native address/URI/index mismatch; account/network invalidation; optical untested")})
}
