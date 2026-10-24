package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.CardChannel
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.HostPage

private class LateLifecycleCardChannel : CardChannel {
    var transmits = 0
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray {
        transmits++
        return byteArrayOf(0x90.toByte(), 0x00)
    }
    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

/** Platform lifecycle uses real Activity recreation and system events; no seed screenshots. */
fun checkProductLifecycle(test: Instrumentation, phase: Int, operation: String) {
    if (operation == "card-pending") {
        checkCardPendingTapLifecycle(test)
        return
    }
    val ui=UiActions(test)
    var activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await{activity.hasWindowFocus()}
    val host=activity.session
    val current=java.util.concurrent.atomic.AtomicReference(activity)
    val callbacks=object:android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(value:android.app.Activity){if(value is MainActivity) {
            current.set(value)
            test.sendStatus(1,Bundle().apply{putString("lifecycle_event","resume ${System.identityHashCode(value)}; foreground=${host.state.value.foreground}")})
            value.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener {focused ->
                test.sendStatus(1,Bundle().apply{putString("lifecycle_event","focus=$focused; activity=${System.identityHashCode(value)}; current=${System.identityHashCode(current.get())}; destroyed=${value.isDestroyed}; changing=${value.isChangingConfigurations}; foreground=${host.state.value.foreground}")})
            }
        }}
        override fun onActivityCreated(value:android.app.Activity,state:Bundle?)=Unit
        override fun onActivityStarted(value:android.app.Activity)=Unit
        override fun onActivityPaused(value:android.app.Activity){test.sendStatus(1,Bundle().apply{putString("lifecycle_event","pause ${System.identityHashCode(value)}; changing=${value.isChangingConfigurations}; foreground=${host.state.value.foreground}")})}
        override fun onActivityStopped(value:android.app.Activity){test.sendStatus(1,Bundle().apply{putString("lifecycle_event","stop ${System.identityHashCode(value)}; changing=${value.isChangingConfigurations}; foreground=${host.state.value.foreground}")})}
        override fun onActivitySaveInstanceState(value:android.app.Activity,state:Bundle)=Unit
        override fun onActivityDestroyed(value:android.app.Activity)=Unit
    }
    val application=test.targetContext.applicationContext as android.app.Application
    application.registerActivityLifecycleCallbacks(callbacks)
    val screenEvents=object:android.content.BroadcastReceiver() {
        override fun onReceive(context:android.content.Context?,intent:Intent?) {
            test.sendStatus(1,Bundle().apply{putString("screen_event","${intent?.action}; interactive=${test.targetContext.getSystemService(android.os.PowerManager::class.java).isInteractive}; locked=${test.targetContext.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked}; focused=${current.get().hasWindowFocus()}; foreground=${host.state.value.foreground}")})
        }
    }
    val filter=android.content.IntentFilter(Intent.ACTION_SCREEN_OFF)
    filter.addAction(Intent.ACTION_SCREEN_ON);filter.addAction(Intent.ACTION_USER_PRESENT)
    if(android.os.Build.VERSION.SDK_INT>=33)test.targetContext.registerReceiver(screenEvents,filter,android.content.Context.RECEIVER_NOT_EXPORTED)
    else test.targetContext.registerReceiver(screenEvents,filter)
    val cameras=test.targetContext.getSystemService(android.hardware.camera2.CameraManager::class.java)
    val available=java.util.concurrent.ConcurrentHashMap<String,Boolean>()
    val availability=object:android.hardware.camera2.CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id:String){available[id]=true}
        override fun onCameraUnavailable(id:String){available[id]=false}
    }
    var backId:String?=null
    if(phase==1) {
        for(id in cameras.cameraIdList)if(cameras.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)==android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) {backId=id;break}
        check(backId!=null)
        cameras.registerAvailabilityCallback(availability,android.os.Handler(android.os.Looper.getMainLooper()))
    }
    test.runOnMainSync{host.beginImport()};ui.await{!host.state.value.busy}
    if(phase==0) {
        val reader=java.io.BufferedReader(java.io.InputStreamReader(test.targetContext.assets.open("bip39-english.txt"),java.nio.charset.StandardCharsets.UTF_8))
        val words=java.util.ArrayList<String>()
        try {while(true){val line=reader.readLine() ?: break;words.add(line)}}finally{reader.close()}
        test.runOnMainSync{host.startWords(12,words);host.typeLetter('a')}
    } else if(phase==1) {
        test.runOnMainSync{host.showSeedScanner()}
        ui.await{host.state.value.scanCameraRunning}
    } else {
        test.runOnMainSync{host.showSeedScanner()}
        val entry=SeedEntry();val input=java.io.DataInputStream(test.context.assets.open("review-words.bin"))
        try{repeat(12){entry.pushWord(input.readUnsignedShort().toUShort())}}finally{input.close()}
        entry.finishWords();test.runOnMainSync{host.acceptScannedSeed(entry)}
        ui.click("跳过 passphrase");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
        ui.click("确认指纹，开始会话");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
        ui.click("使用此账户");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        val source=test.context.assets.open("review.psbt");val bytes=ByteArray(source.available())
        try{java.io.DataInputStream(source).readFully(bytes)}finally{source.close()}
        test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes))}
        ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        val review=checkNotNull(host.state.value.review)
        test.runOnMainSync{host.confirmReview(review.sessionId,review.transactionId)};ui.await{!host.state.value.busy}
        if(phase==4) {
            test.runOnMainSync{host.startSigning(review.sessionId,review.transactionId)}
            ui.await{!host.state.value.busy && host.state.value.page==HostPage.SIGNED_QR}
        }
    }
    val original=host.state.value.review
    val originalId=if(original!=null)original.transactionId.toLong() else -1L
    fun ready()=test.sendStatus(1,Bundle().apply {
        putInt("pid",android.os.Process.myPid());putString("ready","lifecycle")
        putString("lifecycle_case","phase=$phase; operation=$operation")
    })
    fun shell(command:String) {
        val input=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command))
        try{while(input.read()!=-1)Unit}finally{input.close()}
    }
    if(operation=="sign-cancel" || operation=="sign-background") {
        check(phase==3)
        val review=checkNotNull(host.state.value.review)
        ready()
        test.runOnMainSync {
            host.startSigning(review.sessionId,review.transactionId)
            check(host.state.value.page==HostPage.SIGNING)
            if(operation=="sign-background")host.background() else host.endSession()
            check(host.state.value.signedPsbt==null)
        }
    } else if(operation=="kill") {
        if(phase==3) {
            val review=checkNotNull(host.state.value.review)
            test.runOnMainSync{host.startSigning(review.sessionId,review.transactionId);check(host.state.value.page==HostPage.SIGNING);ready()}
        } else ready() // The independent host kills this PID, then verifies a fresh process.
    } else if(operation=="timeout") {
        test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        ui.await{!host.state.value.foreground};ready()
    } else {
        check(operation=="retain")
        fun verifyPublicQr() {
            check(host.state.value.page==HostPage.SIGNED_QR)
            ui.click("暂停播放");ui.seek("继续播放")
            ui.seek("签名交易二维码").performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            test.waitForIdleSync();SystemClock.sleep(300)
            var bitmap:android.graphics.Bitmap?=null
            test.runOnMainSync {
                // Only this public fixture export is drawn; no seed/input/wallet page is captured.
                check(host.state.value.page==HostPage.SIGNED_QR)
                val view=current.get().window.decorView
                val image=android.graphics.Bitmap.createBitmap(view.width,view.height,android.graphics.Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(image));bitmap=image
            }
            val image=checkNotNull(bitmap)
            try {
                val decoded=zxingcpp.BarcodeReader().read(image)
                test.sendStatus(1,Bundle().apply{putString("public_qr_render","screen=${image.width}x${image.height}; decoded=${decoded.size}")})
                check(decoded.size==1){"rendered public QR is clipped or unreadable"}
                val frame=String(checkNotNull(decoded[0].bytes),java.nio.charset.StandardCharsets.US_ASCII)
                check(java.util.regex.Pattern.matches("UR:CRYPTO-PSBT/.*",frame))
            } finally {image.recycle()}
            ui.click("继续播放")
        }
        val initiallyLandscape=activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
        fun rotate(orientation: Int, start: Boolean) {
            val monitor=test.addMonitor(MainActivity::class.java.name,null,false)
            try {
                test.runOnMainSync {
                    if(start && phase==3) {
                        val review=checkNotNull(host.state.value.review)
                        host.startSigning(review.sessionId,review.transactionId)
                        check(host.state.value.page==HostPage.SIGNING)
                    }
                    activity.requestedOrientation=orientation
                }
                val next=checkNotNull(monitor.waitForActivityWithTimeout(15000)) as MainActivity
                ui.await{next.hasWindowFocus() && host.state.value.foreground && !host.state.value.busy}
                check(next.session===host);activity=next
            } finally {test.removeMonitor(monitor)}
        }
        rotate(if(initiallyLandscape)ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,true)
        if(phase==3)check(host.state.value.page==HostPage.SIGNED_QR)
        if(phase==4)verifyPublicQr()
        rotate(if(initiallyLandscape)ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,false)
        if(phase==4)verifyPublicQr()
        val page=host.state.value.page
        test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        ui.await{!host.state.value.foreground}
        if(phase==1)ui.await{available[checkNotNull(backId)]==true}
        SystemClock.sleep(700)
        test.runOnMainSync{test.targetContext.startActivity(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))}
        ui.await{host.state.value.foreground && current.get().hasWindowFocus()}
        check(host.state.value.page==page && !host.state.value.reviewConfirmed)
        val power=test.targetContext.getSystemService(android.os.PowerManager::class.java)
        val keyguard=test.targetContext.getSystemService(android.app.KeyguardManager::class.java)
        check(!keyguard.isDeviceSecure){"secure lock needs owner unlock"}
        shell("input keyevent 223")
        ui.await{!host.state.value.foreground && !power.isInteractive}
        if(phase==1)ui.await{available[checkNotNull(backId)]==true}
        shell("input keyevent 224")
        ui.await{power.isInteractive}
        test.runOnMainSync{keyguard.requestDismissKeyguard(current.get(),null)}
        try {ui.await{host.state.value.foreground && current.get().hasWindowFocus()}}
        catch(failure:Exception) {
            test.sendStatus(1,Bundle().apply{putString("wake_observation","foreground=${host.state.value.foreground}; page=${host.state.value.page}; focused=${current.get().hasWindowFocus()}; interactive=${power.isInteractive}; locked=${keyguard.isKeyguardLocked}; root=${test.uiAutomation.rootInActiveWindow?.packageName}")})
            throw failure
        }
        check(host.state.value.page==page)
        if(phase==0)check(host.state.value.prefixLength==1)
        if(originalId>=0)check(checkNotNull(host.state.value.review).transactionId.toLong()==originalId)
        if(phase==1) {
            ui.await{host.state.value.scanCameraRunning}
            var middleThreads=0;var middleFds=0;var threads=0;var fds=0
            repeat(10) { round ->
                test.runOnMainSync{host.leaveScanner()}
                ui.await{host.state.value.page==HostPage.IMPORT && available[checkNotNull(backId)]==true}
                test.waitForIdleSync()
                if(round==4 || round==9) {
                    System.gc();System.runFinalization();SystemClock.sleep(500)
                    val countThreads=Thread.getAllStackTraces().size
                    val countFds=checkNotNull(java.io.File("/proc/self/fd").list()).size
                    test.sendStatus(1,Bundle().apply{putString("resource_sample","closed cycles=${round+1}; threads=$countThreads; fd=$countFds")})
                    if(round==4){middleThreads=countThreads;middleFds=countFds}
                    else {threads=countThreads;fds=countFds}
                }
                test.runOnMainSync{host.showSeedScanner()};ui.await{host.state.value.scanCameraRunning}
            }
            test.sendStatus(1,Bundle().apply{putString("resources","threads=$middleThreads->$threads; fd=$middleFds->$fds")})
            check(threads<=middleThreads+2 && fds<=middleFds+3){"camera resources grow after warmup"}
        }
        test.sendStatus(1,Bundle().apply{putString("lifecycle_checks","PASS: phase=$phase; real rotation, short background, lock/unlock, live identity; camera plateau where applicable")})
        if(phase==1)cameras.unregisterAvailabilityCallback(availability)
        try {
            ui.click("结束会话")
            ui.await{host.state.value.endConfirmation}
            ui.seek("结束会话并退出")
        } catch(failure:Exception) {
            test.sendStatus(1,Bundle().apply{putString("end_observation","foreground=${host.state.value.foreground}; page=${host.state.value.page}; endConfirmation=${host.state.value.endConfirmation}; focused=${current.get().hasWindowFocus()}; sameOwner=${current.get().session===host}; paused=${ui.find(test.uiAutomation.rootInActiveWindow,"会话已暂停")!=null}")})
            throw failure
        }
        application.unregisterActivityLifecycleCallbacks(callbacks)
        test.targetContext.unregisterReceiver(screenEvents)
        ready()
        ui.click("结束会话并退出")
    }
    SystemClock.sleep(if(operation=="timeout")45000 else 15000)
    error("lifecycle process survived expected shutdown")
}

/** Real Activity rotation while the product is holding a one-use card PIN handle. */
private fun checkCardPendingTapLifecycle(test: Instrumentation) {
    val context = test.targetContext
    val preferences = context.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
    val previousGuideComplete = preferences.getBoolean("deployment_camera_checked", false)
    check(preferences.edit().putBoolean("deployment_camera_checked", true).commit())
    var activity = test.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    try {
        check(host.state.value.page == HostPage.HOME)
        test.runOnMainSync {
            host.showCardIdentity()
            host.startCardIdentity("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798", bootstrapFirst = true)
        }
        ui.await { !host.state.value.busy && host.state.value.page == HostPage.CARD_BOOTSTRAP }
        val pin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
        test.runOnMainSync { check(host.submitCardPin(pin)) }
        check(pin.all { it == 0.toByte() })
        ui.await { host.state.value.cardWaitingForTap }
        val oldAttempt = host.state.value.cardAttemptToken
        val oldPinRevision = host.state.value.cardPinRevision
        val initialOrientation = activity.resources.configuration.orientation
        val targetOrientation = if (initialOrientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
        try {
            test.runOnMainSync { activity.requestedOrientation = targetOrientation }
            val rotated = checkNotNull(monitor.waitForActivityWithTimeout(15000)) as MainActivity
            ui.await { rotated.hasWindowFocus() && host.state.value.foreground && !host.state.value.busy }
            check(rotated.session === host) { "rotation must retain the live session owner" }
            activity = rotated
        } finally {
            test.removeMonitor(monitor)
        }
        check(host.state.value.page == HostPage.HOME)
        check(!host.state.value.cardWaitingForTap && host.state.value.cardPinRevision > oldPinRevision)
        val late = LateLifecycleCardChannel()
        test.runOnMainSync { host.bootstrapCardIdentity(late, oldAttempt) }
        check(late.transmits == 0 && late.closes == 1) {
            "rotation must erase the staged PIN and reject the old tap callback before APDU"
        }
        test.sendStatus(1, Bundle().apply {
            putInt("pid", android.os.Process.myPid())
            putString("ready", "lifecycle")
            putString("lifecycle_checks", "PASS: card PIN erased on real Activity rotation; stale tap callback closed before APDU; retained session owner")
        })
    } finally {
        preferences.edit().putBoolean("deployment_camera_checked", previousGuideComplete).commit()
    }
    test.runOnMainSync { host.endSession() }
    SystemClock.sleep(15000)
    error("card lifecycle process survived expected shutdown")
}

fun checkColdProduct(test: Instrumentation): String {
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui=UiActions(test);ui.await{activity.hasWindowFocus()}
    val state=activity.session.state.value
    check(state.wallet==null && state.review==null && state.signedPsbt==null && state.wordCount==0 && state.prefixLength==0)
    check(state.page==HostPage.GUIDE || state.page==HostPage.HOME)
    return "PASS: fresh process has no seed, wallet, review, export or input state"
}
