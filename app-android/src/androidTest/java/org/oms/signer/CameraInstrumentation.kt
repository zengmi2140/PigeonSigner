package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.camera.SeedFrameScanner
import org.oms.signer.camera.SeedFrameResult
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
        fun attempt():Boolean {
            var found=node(text)
            while(found!=null) {
                if(found.isVisibleToUser && found.isEnabled && found.isClickable && found.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true
                found=found.parent
            }
            return false
        }
        if(attempt()) {test.waitForIdleSync();return}
        for(step in 0 until 6) {
            if(!scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))break
            SystemClock.sleep(250)
            if(attempt()) {test.waitForIdleSync();return}
        }
        try {
            await {
                if(attempt())true else {scroll(test.uiAutomation.rootInActiveWindow);SystemClock.sleep(250);false}
            }
        } catch(failure:Exception) {throw IllegalStateException("no visible enabled action: $text",failure)}
        test.waitForIdleSync()
    }
    // Scan a known native fixture, then dispose without transfer: no owner may survive close.
    val discarded=SeedFrameScanner()
    val fixture=java.io.DataInputStream(test.context.assets.open("vector4_standard.luma"))
    val bytes=ByteArray(240*240)
    try {fixture.readFully(bytes)} finally {fixture.close()}
    try {
        check(discarded.scan(bytes,240,240)==SeedFrameResult.IMPORTED)
        check(bytes.all {it==0.toByte()});discarded.close();check(discarded.takeImported()==null)
    } finally {java.util.Arrays.fill(bytes,0.toByte());discarded.close()}
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    await {activity.hasWindowFocus()}
    if(activity.session.state.value.page==HostPage.GUIDE) {
        click("开始相机检查")
        await {activity.session.state.value.page==HostPage.CAMERA_CHECK}
    }
    if(activity.session.state.value.page==HostPage.CAMERA_CHECK) {
        await {node("相机预览已开启")!=null}
        click("画面正常，开始使用")
        await {activity.session.state.value.page==HostPage.HOME}
    }
    check(activity.session.state.value.page==HostPage.HOME)
    test.runOnMainSync {activity.session.beginImport()}
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.IMPORT}
    repeat(3) {
        click("扫描种子二维码")
        await {activity.session.state.value.page==HostPage.SEED_SCAN && activity.session.state.value.scanCameraRunning}
        // No image is captured or interpreted as an acceptance vector here.
        click("返回")
        await {activity.session.state.value.page==HostPage.IMPORT}
    }
    click("扫描种子二维码")
    await {activity.session.state.value.page==HostPage.SEED_SCAN && activity.session.state.value.scanCameraRunning}
    UiSnapshots.capture(test,"06-seed-scan")
    // External Home/resume now terminates the process and is covered by LifecycleUiChecks.
    test.runOnMainSync { activity.session.requestEnd() }
    click("继续使用")
    await {activity.session.state.value.foreground && activity.session.state.value.scanCameraRunning}
    if(accountSuite) {
        val candidate=org.oms.signer.bindings.SeedEntry()
        repeat(11) {candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
        test.runOnMainSync {activity.session.acceptScannedSeed(candidate)}
    } else {
    val candidate=SeedFrameScanner()
    val stream=java.io.DataInputStream(test.context.assets.open("vector4_compact.luma"))
    val frame=ByteArray(240*240)
    try {stream.readFully(frame)} finally {stream.close()}
    try {
        check(candidate.scan(frame,240,240)==SeedFrameResult.IMPORTED)
        check(frame.all {it==0.toByte()})
        val imported=checkNotNull(candidate.takeImported())
        test.runOnMainSync {activity.session.acceptScannedSeed(imported)}
    } finally {java.util.Arrays.fill(frame,0.toByte());candidate.close()}
    }
    await {activity.session.state.value.page==HostPage.PASSPHRASE_CHOICE}
    UiSnapshots.capture(test,"08-passphrase-choice")
    click("不使用")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.FINGERPRINT}
    check(activity.session.state.value.fingerprint?.length==8)
    UiSnapshots.capture(test,"09-wallet-fingerprint")
    click("一致，继续")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ACCOUNT}
    UiSnapshots.capture(test,"19-account-settings")
    click("继续")
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.WALLET}
    click("扫描交易")
    await {activity.session.state.value.page==HostPage.PSBT_SCAN && activity.session.state.value.scanCameraRunning}
    click("重新开始")
    await {activity.session.state.value.scanCameraRunning}
    click("返回")
    await {activity.session.state.value.page==HostPage.WALLET}
    UiSnapshots.capture(test,"18-wallet")
    check(node("返回")==null) { "wallet home must use the end-session action, not a back arrow" }
    click("结束会话")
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
    test.sendStatus(1,Bundle().apply {
        putString("camera_checks","PASS: native candidate discard/transfer; real camera repeated reopen and internal confirmation; explicit passphrase/fingerprint; public camera restart and native transport; optical untested")
        putInt("pid",android.os.Process.myPid());putString("ready",if(accountSuite) "account" else "camera")
    })
    test.runOnMainSync {activity.session.requestEnd()}
    click("结束并退出")
    SystemClock.sleep(15000)
    error("camera session process survived explicit shutdown")
}
