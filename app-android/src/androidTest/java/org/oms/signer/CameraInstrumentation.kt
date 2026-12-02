package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.session.HostPage

/** No screenshots; injected native fixtures do not count as optical acceptance. */
fun checkCameraPipeline(test:Instrumentation,accountSuite:Boolean=false) {
    fun await(condition:()->Boolean) {
        val deadline=SystemClock.elapsedRealtime()+15000
        while(!condition()) {check(SystemClock.elapsedRealtime()<deadline) {"camera integration timeout"};SystemClock.sleep(100)}
    }
    fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text))return node
        for(i in 0 until node.childCount) {val found=find(node.getChild(i),text);if(found!=null)return found}
        return null
    }
    fun node(text:String):AccessibilityNodeInfo? {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        return find(test.uiAutomation.rootInActiveWindow,text)
    }
    fun scroll(node:AccessibilityNodeInfo?,action:Int=AccessibilityNodeInfo.ACTION_SCROLL_FORWARD):Boolean {
        if(node==null)return false
        if(node.isScrollable && node.performAction(action))return true
        for(i in 0 until node.childCount)if(scroll(node.getChild(i),action))return true
        return false
    }
    fun click(text:String) {
        val started=SystemClock.elapsedRealtime()
        fun attempt():Boolean {
            var found=node(text)
            while(found!=null) {
                if(found.isVisibleToUser && found.isEnabled && found.isClickable) {
                    val elapsed=SystemClock.elapsedRealtime()-started
                    if(elapsed<350)SystemClock.sleep(350-elapsed)
                    if(found.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true
                }
                found=found.parent
            }
            return false
        }
        SystemClock.sleep(350)
        if(attempt()) {test.waitForIdleSync();return}
        for(step in 0 until 6) {
            if(!scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))break
            SystemClock.sleep(250)
            SystemClock.sleep(350)
        if(attempt()) {test.waitForIdleSync();return}
        }
        try {
            await {
                if(attempt())true else {scroll(test.uiAutomation.rootInActiveWindow);SystemClock.sleep(250);false}
            }
        } catch(failure:Exception) {throw IllegalStateException("no visible enabled action: $text",failure)}
        test.waitForIdleSync()
    }
    val activity=openCardProfileWallet(test)
    click("扫描交易")
    await {activity.session.state.value.page==HostPage.PSBT_SCAN && activity.session.state.value.scanCameraRunning}
    check(node("重新扫描") == null && node("重新开始") == null)
    test.runOnMainSync { activity.session.scanFailed("测试扫码提示") }
    await {activity.session.state.value.scanError != null && node("重新扫描") != null}
    click("重新扫描")
    await {activity.session.state.value.scanCameraRunning && activity.session.state.value.scanError == null}
    click("返回")
    await {activity.session.state.value.page==HostPage.WALLET}
    UiSnapshots.capture(test,"18-wallet")
    check(node("退出本次使用") == null) { "legacy top-bar exit button must stay removed" }
    click("返回")
    await { activity.session.state.value.endConfirmation }
    check(activity.session.state.value.page==HostPage.WALLET)
    click("继续使用")
    await { !activity.session.state.value.endConfirmation && activity.session.state.value.page==HostPage.WALLET }
    val publicScanner=org.oms.signer.camera.PublicQrScanner()
    val cases=java.io.DataInputStream(test.context.assets.open("cases.bin"))
    try {
        check(cases.readInt()==8);cases.readUTF()
        val expected=ByteArray(cases.readInt());cases.readFully(expected)
        check(cases.readInt()==1)
        val publicFrame=cases.readUTF().toByteArray(java.nio.charset.StandardCharsets.US_ASCII)
        val decoded=publicScanner.receive(publicFrame)
        check(decoded is org.oms.signer.camera.PublicScanResult.Psbt && decoded.bytes.contentEquals(expected))
    } finally {cases.close();publicScanner.close()}
    if(accountSuite)checkAccountUi(test,activity,::click,::await)
    val summary = "PASS: native candidate discard/transfer; real camera repeated reopen and internal confirmation; explicit passphrase/fingerprint; public camera restart and native transport; optical untested"
    test.sendStatus(1,Bundle().apply {
        putString("camera_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready",if(accountSuite) "account" else "camera")
    })
    writeSessionStatus(test, CAMERA_STATUS, summary)
    check(activity.session.state.value.page == HostPage.WALLET)
    click("返回")
    await { activity.session.state.value.endConfirmation }
    click(org.oms.signer.session.sessionExitCopy(activity.session.state.value).confirmLabel)
    SystemClock.sleep(15000)
    error("camera session process survived explicit shutdown")
}
