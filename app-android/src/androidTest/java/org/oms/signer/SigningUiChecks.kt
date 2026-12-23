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
        val locked = !ui.seek(activity.getString(R.string.review_slide_to_sign)).isEnabled
        if (round == 0) needsScroll = locked
        else check(!needsScroll || locked) { "the new transaction inherited review approval" }
        ui.scrollToBottom()
        ui.dragReviewSlider();ui.await{host.state.value.page==HostPage.CARD_REAUTHORIZE && !host.state.value.busy}
        if (UiSnapshots.enabled && round == 0) {
            val active = host.state.value
            val dummyProgress = SignProgress(review.sessionId, review.transactionId, 3u, 12u)
            val value = active.copy(transaction = active.transaction.copy(signProgress = dummyProgress))
            UiSnapshots.state(test, activity, value.copy(page = HostPage.SIGNING), "26-signing-over-eight") {
                ui.seek(activity.getString(R.string.signing_progress, 3, 12))
                ui.click(activity.getString(R.string.common_back))
                ui.seek(activity.getString(R.string.signing_abandon_title))
                UiSnapshots.capture(test, "27-signing-abandon-sheet")
                ui.clickTag("signing_abandon_cancel", activity.getString(R.string.signing_abandon_cancel))
                ui.await { !host.state.value.transaction.confirmSigningAbandon &&
                    ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.signing_abandon_title)) == null }
                check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                ui.seek(activity.getString(R.string.signing_abandon_title))
                check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                ui.await { !host.state.value.transaction.confirmSigningAbandon &&
                    ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.signing_abandon_title)) == null }
            }
            val paused = value.transaction.copy(
                signProgress = SignProgress(review.sessionId, review.transactionId, 1u, 3u),
                signReason = "Disconnected",
            )
            UiSnapshots.state(test, activity, value.copy(page = HostPage.INTERRUPTED, transaction = paused), "28-interrupted") {
                ui.seek(activity.getString(R.string.signing_paused_title))
                ui.seek("1 / 3")
                ui.clickTag("signing_discard", activity.getString(R.string.signing_discard))
                ui.seek(activity.getString(R.string.signing_abandon_title))
                ui.clickTag("signing_abandon_cancel", activity.getString(R.string.signing_abandon_cancel))
                check(host.state.value.page == HostPage.INTERRUPTED && !host.state.value.transaction.confirmSigningAbandon)
            }
            UiSnapshots.state(
                test, activity,
                value.copy(page = HostPage.SIGNED_QR, transaction = value.transaction.copy(
                    signedPsbt = payload.copyOf(),
                    signProgress = SignProgress(review.sessionId, review.transactionId, review.inputCount, review.inputCount),
                )),
                "29-signed-export-layout-fixture",
            ) {
                ui.seek(activity.getString(R.string.signed_qr_description))
                val qrBounds = ui.onScreen(activity.getString(R.string.signed_qr_description))
                val metrics = test.targetContext.resources.displayMetrics
                if (metrics.widthPixels / metrics.density >= 312 && metrics.heightPixels / metrics.density >= 600) {
                    check(qrBounds.width() >= (232 * metrics.density).toInt() - 1) { "QR frame did not reach 232 dp" }
                }
                UiSnapshots.capture(test, "29-signed-export")
                ui.seek(activity.getString(R.string.signed_qr_return_wallet))
                ui.seek(activity.getString(R.string.card_access_exit_clear))
                ui.clickTag("signed_qr_settings_toggle", activity.getString(R.string.signed_qr_settings_open))
                ui.seek(activity.getString(R.string.signed_qr_density_label))
                ui.seek(activity.getString(R.string.signed_qr_speed_label))
                ui.clickTag("signed_qr_density_low", activity.getString(R.string.signed_qr_density_low))
                ui.clickTag("signed_qr_speed_slow", activity.getString(R.string.signed_qr_speed_slow))
                ui.clickTag("signed_qr_playback_toggle", activity.getString(R.string.signed_qr_pause_playback))
                ui.clickTag("signed_qr_playback_toggle", activity.getString(R.string.signed_qr_resume_playback))
                check(checkNotNull(host.state.value.transaction.signedPsbt).contentEquals(payload))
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
        ui.click(activity.getString(R.string.common_back));ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        check(!host.state.value.transaction.reviewConfirmed)
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back));ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.review==null)
    }
    val summary = "PASS: $name card-profile review, confirmation to card tap, fountain/ZXing readback, consecutive transactions"
    test.sendStatus(1,Bundle().apply {
        putString("signing_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","signing")
    })
    writeSessionStatus(test, SIGNING_STATUS, summary)
    ui.click(activity.getString(R.string.common_back))
    ui.await{host.state.value.endConfirmation}
    ui.click(activity.getString(R.string.card_access_exit_clear))
    SystemClock.sleep(15000);error("signing process survived shutdown")
}


private fun checkSigningScannerPermissions(test: Instrumentation, activity: MainActivity, ui: UiActions) {
    val host = activity.session
    fun hasFocus() = activity.hasWindowFocus() && host.state.value.foreground && host.state.value.page == HostPage.PSBT_SCAN
    fun cameraReady() = hasFocus() &&
        test.targetContext.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
        host.state.value.scanCameraRunning
    ui.seek(activity.getString(R.string.common_camera_permission))
    repeat(2) {
        ui.click(activity.getString(R.string.common_allow_camera))
        denyCameraPermissionDialog(test, ui)
        ui.await(::hasFocus)
    }
    ui.click(activity.getString(R.string.common_app_settings))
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
    ui.seek(activity.getString(R.string.common_transaction_hint))
    val crossNetwork = activity.getString(R.string.tx_mainnet)
    test.runOnMainSync { host.scanFailed(crossNetwork) }
    ui.await { host.state.value.scanError == org.oms.signer.session.ScanFailure.Scanner(crossNetwork) && !host.state.value.scanCameraRunning }
    ui.seek(activity.getString(R.string.common_qr_import_error))
    ui.seek(crossNetwork)
    ui.click(activity.getString(R.string.common_scan_again))
    ui.await { host.state.value.scanError == null && host.state.value.page == HostPage.PSBT_SCAN && cameraReady() }
    ui.seek(activity.getString(R.string.common_transaction_hint))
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
