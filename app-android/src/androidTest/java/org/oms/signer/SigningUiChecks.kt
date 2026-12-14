package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.QrImage
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostPage

/** Public fixture transport is machine acceptance; screen-to-camera return remains 3.15. */
fun checkSigningUi(test: Instrumentation, multi: Boolean, scanPermissions: Boolean = false) {
    val ui=UiActions(test)
    val name=if(multi) "multi" else "review"
    val activity=openCardProfileWallet(test)
    val host=activity.session
    val source=test.context.assets.open("$name.psbt")
    val payload=ByteArray(source.available())
    try{java.io.DataInputStream(source).readFully(payload)}finally{source.close()}
    var previousId=0L
    var needsScroll = false
    repeat(2) { round ->
        test.runOnMainSync{host.showPsbtScanner()}
        if (scanPermissions && round == 0) checkSigningScannerPermissions(test, activity, ui)
        if(UiSnapshots.enabled) {ui.await{host.state.value.page==HostPage.PSBT_SCAN};UiSnapshots.capture(test,"22-transaction-scan")}
        test.runOnMainSync{host.publicScanResult(PublicScanResult.Psbt(payload))}
        ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        val review=checkNotNull(host.state.value.transaction.review)
        check(review.transactionId.toLong()>previousId);previousId=review.transactionId.toLong()
        val locked = !ui.seek("滑动确认交易").isEnabled
        if (round == 0) needsScroll = locked
        else check(!needsScroll || locked) { "the new transaction inherited review approval" }
        ui.scrollToBottom()
        ui.dragReviewSlider();ui.await{host.state.value.page==HostPage.CARD_REAUTHORIZE && !host.state.value.busy}
        if (UiSnapshots.enabled && round == 0) {
            val active = host.state.value
            val dummyProgress = SignProgress(review.sessionId, review.transactionId, 3u, 12u)
            val value = active.copy(transaction = active.transaction.copy(signProgress = dummyProgress))
            UiSnapshots.state(test, activity, value.copy(page = HostPage.SIGNING), "26-signing-over-eight") {
                ui.seek("已完成 3 / 12 条签名")
                ui.click("返回")
                ui.seek("放弃这笔未签完的交易？")
                UiSnapshots.capture(test, "27-signing-abandon-sheet")
                ui.click("继续签名")
                ui.await { !host.state.value.transaction.confirmSigningAbandon &&
                    ui.find(test.uiAutomation.rootInActiveWindow, "放弃这笔未签完的交易？") == null }
                check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                ui.seek("放弃这笔未签完的交易？")
                check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                ui.await { !host.state.value.transaction.confirmSigningAbandon &&
                    ui.find(test.uiAutomation.rootInActiveWindow, "放弃这笔未签完的交易？") == null }
            }
            val paused = value.transaction.copy(
                signProgress = SignProgress(review.sessionId, review.transactionId, 1u, 3u),
                signReason = "Disconnected",
            )
            UiSnapshots.state(test, activity, value.copy(page = HostPage.INTERRUPTED, transaction = paused), "28-interrupted") {
                ui.seek("1 / 3")
                ui.click("放弃交易")
                ui.seek("放弃这笔未签完的交易？")
                ui.click("继续签名")
                check(host.state.value.page == HostPage.INTERRUPTED && !host.state.value.transaction.confirmSigningAbandon)
            }
            UiSnapshots.state(
                test, activity,
                value.copy(page = HostPage.SIGNED_QR, transaction = value.transaction.copy(
                    signedPsbt = payload,
                    signProgress = SignProgress(review.sessionId, review.transactionId, review.inputCount, review.inputCount),
                )),
                "29-signed-export-layout-fixture",
            ) {
                ui.seek("签名交易二维码")
                val qrBounds = ui.onScreen("签名交易二维码")
                val metrics = test.targetContext.resources.displayMetrics
                if (metrics.widthPixels / metrics.density >= 312 && metrics.heightPixels / metrics.density >= 600) {
                    check(qrBounds.width() >= (232 * metrics.density).toInt() - 1) { "QR frame did not reach 232 dp" }
                }
                UiSnapshots.capture(test, "29-signed-export")
                ui.seek("返回钱包")
                ui.seek("清空并退出")
                ui.click("调节二维码密度与速度")
                ui.seek("单帧密度")
                ui.seek("切换速度")
                ui.click("低")
                ui.click("慢速")
            }
        }
        if(round==0) {
            for(density in intArrayOf(10,30,120)) {
                val encoder=UrEncoder("crypto-psbt",cborBytes(payload),density)
                val decoder=org.oms.signer.camera.PublicQrScanner()
                var recovered:ByteArray?=null
                repeat(encoder.partCount){encoder.nextPart()}
                var frames=0
                while(recovered==null && frames++<encoder.partCount*12) {
                    val frame=encoder.nextPart()
                    check(frame==frame.uppercase(java.util.Locale.ROOT))
                    val received=decoder.receive(frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
                    if(received is PublicScanResult.Psbt)recovered=received.bytes
                    // The independent native decoder reads generated public bitmap frames.
                    val bitmap=QrImage.encode(frame)
                    try {
                        val decoded=zxingcpp.BarcodeReader().read(bitmap)
                        check(decoded.size==1 && java.util.Arrays.equals(decoded[0].bytes,frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
                    } finally{bitmap.recycle()}
                }
                check(java.util.Arrays.equals(recovered,payload))
                decoder.close();encoder.close()
            }
        }
        ui.click("返回");ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        ui.click("放弃交易");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.review==null)
    }
    val summary = "PASS: $name card-profile review, confirmation to card tap, fountain/ZXing readback, consecutive transactions"
    test.sendStatus(1,Bundle().apply {
        putString("signing_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","signing")
    })
    writeSessionStatus(test, SIGNING_STATUS, summary)
    ui.click("返回")
    ui.await{host.state.value.endConfirmation}
    ui.click("清空并退出")
    SystemClock.sleep(15000);error("signing process survived shutdown")
}


private fun checkSigningScannerPermissions(test: Instrumentation, activity: MainActivity, ui: UiActions) {
    val host = activity.session
    fun hasFocus() = activity.hasWindowFocus() && host.state.value.foreground && host.state.value.page == HostPage.PSBT_SCAN
    fun cameraReady() = hasFocus() &&
        test.targetContext.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
        host.state.value.scanCameraRunning
    ui.seek("需要相机权限")
    repeat(2) {
        ui.click("允许使用相机")
        denyCameraPermissionDialog(test, ui)
        ui.await(::hasFocus)
    }
    ui.click("打开应用设置")
    ui.await {
        !activity.hasWindowFocus() &&
            test.uiAutomation.rootInActiveWindow?.packageName?.toString() == "com.android.settings"
    }
    val packageName = test.targetContext.packageName
    val grant = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand("pm grant $packageName android.permission.CAMERA"),
    )
    try { while (grant.read() != -1) Unit } finally { grant.close() }
    check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
    ui.await(::cameraReady)
    ui.seek("支持 UR / BBQr 交易码")
    val crossNetwork = "这是比特币主网数据，当前处于 Signet 测试网模式。"
    test.runOnMainSync { host.scanFailed(crossNetwork) }
    ui.await { host.state.value.scanError == org.oms.signer.session.ScanFailure.Scanner(crossNetwork) && !host.state.value.scanCameraRunning }
    ui.seek("二维码无法导入")
    ui.seek(crossNetwork)
    ui.click("重新扫描")
    ui.await { host.state.value.scanError == null && host.state.value.page == HostPage.PSBT_SCAN && cameraReady() }
    ui.seek("支持 UR / BBQr 交易码")
    test.sendStatus(1, Bundle().apply {
        putString("scan_permissions", "PASS: permanent denial opens application settings; camera reopens; scan error retries")
    })
}

private fun denyCameraPermissionDialog(test: Instrumentation, ui: UiActions) {
    fun deny(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if(node == null)return null
        when(node.viewIdResourceName) {
            "com.android.permissioncontroller:id/permission_deny_button",
            "com.google.android.permissioncontroller:id/permission_deny_button",
            "com.android.permissioncontroller:id/permission_deny_and_dont_ask_again_button",
            "com.google.android.permissioncontroller:id/permission_deny_and_dont_ask_again_button" -> return node
        }
        for(i in 0 until node.childCount)deny(node.getChild(i))?.let { return it }
        return null
    }
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }
    ui.await { deny(test.uiAutomation.rootInActiveWindow) != null }
    check(checkNotNull(deny(test.uiAutomation.rootInActiveWindow)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
}
