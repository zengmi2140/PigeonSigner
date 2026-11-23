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

private const val CAMERA_DEVICE_EXECUTOR_THREAD = "CameraDeviceExecutor"
private const val QR_SCAN_WORKER_THREAD = "oms-qr-scan"

private fun countThreadsNamed(snapshot: Map<Thread, Array<StackTraceElement>>, name: String): Int {
    var count=0
    for(thread in snapshot.keys)if(thread.name==name)count++
    return count
}

/** Platform lifecycle uses real Activity recreation and system events; no seed screenshots. */
fun checkProductLifecycle(test: Instrumentation, phase: Int, operation: String) {
    if(operation == "permissions") {
        checkPermissionSession(test)
        return
    }
    if(operation == "entry") {
        checkEmptyEntryLifecycle(test)
        return
    }
    if (phase == 7) {
        checkCardInitLifecycle(test, operation)
        return
    }
    if (phase == 6 || operation == "card-pending") {
        checkCardPendingTapLifecycle(test, operation)
        return
    }
    val ui=UiActions(test)
    var activity: MainActivity=openImportPage(test)
    val host=activity.session
    ui.await{!host.state.value.busy}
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
    if(phase==0) {
        val reader=java.io.BufferedReader(java.io.InputStreamReader(test.targetContext.assets.open("bip39-english.txt"),java.nio.charset.StandardCharsets.UTF_8))
        val words=java.util.ArrayList<String>()
        try {while(true){val line=reader.readLine() ?: break;words.add(line)}}finally{reader.close()}
        test.runOnMainSync{host.startWords(12,words);host.typeLetter('a')}
    } else if(phase==1) {
        test.runOnMainSync{host.showSeedScanner()}
        ui.await{host.state.value.scanCameraRunning}
        var scanStartThreads: Map<Thread, Array<StackTraceElement>> = java.util.HashMap()
        ui.await {
            scanStartThreads=Thread.getAllStackTraces()
            countThreadsNamed(scanStartThreads,QR_SCAN_WORKER_THREAD)>0
        }
        check(countThreadsNamed(scanStartThreads,QR_SCAN_WORKER_THREAD)==1) {
            "Expected one QR scan worker while the scanner is active"
        }
    } else if(phase==5) {
        val reader=test.targetContext.assets.open("bip39-english.txt").bufferedReader()
        val words=java.util.ArrayList<String>()
        try { while(true) { val word=reader.readLine() ?: break;words.add(word) } } finally { reader.close() }
        test.runOnMainSync { host.startWords(12, words) }
        repeat(11) { test.runOnMainSync { host.pushWord(0u) }; ui.await { !host.state.value.busy } }
        test.runOnMainSync { host.pushWord(3u) }; ui.await { !host.state.value.busy }
        test.runOnMainSync { host.finishWords() }; ui.await { !host.state.value.busy }
        test.runOnMainSync { host.showPassphraseEntry(); host.typeScalar(65) }
    } else {
        test.runOnMainSync{host.showSeedScanner()}
        val entry=SeedEntry();val input=java.io.DataInputStream(test.context.assets.open("review-words.bin"))
        try{repeat(12){entry.pushWord(input.readUnsignedShort().toUShort())}}finally{input.close()}
        entry.finishWords();test.runOnMainSync{host.acceptScannedSeed(entry)}
        ui.click("不使用密码短语（推荐大多数用户）");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
        ui.click("指纹一致，继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
        ui.click("继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        val source=test.context.assets.open("review.psbt");val bytes=ByteArray(source.available())
        try{java.io.DataInputStream(source).readFully(bytes)}finally{source.close()}
        test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes))}
        ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        val review=checkNotNull(host.state.value.transaction.review)
        if(phase==4) {
            test.runOnMainSync{host.confirmAndSign(review.sessionId,review.transactionId)}
            ui.await{!host.state.value.busy && host.state.value.page==HostPage.SIGNED_QR}
        }
    }
    val original=host.state.value.transaction.review
    val originalId=if(original!=null)original.transactionId.toLong() else -1L
    fun markReviewConfirmed() {
        val field=host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state=field.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
        state.value=state.value.copy(transaction=state.value.transaction.copy(reviewConfirmed=true))
    }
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
        val review=checkNotNull(host.state.value.transaction.review)
        ready()
        test.runOnMainSync {
            markReviewConfirmed()
            host.startSigning(review.sessionId,review.transactionId)
            check(host.state.value.page==HostPage.SIGNING)
            check(host.state.value.transaction.signedPsbt==null)
            if(operation=="sign-cancel")host.requestEnd()
        }
        if(operation=="sign-background")test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        else {
            ui.await{host.state.value.endConfirmation}
            ui.click("结束并返回")
        }
    } else if(operation=="kill") {
        if(phase==3) {
            val review=checkNotNull(host.state.value.transaction.review)
            test.runOnMainSync{markReviewConfirmed();host.startSigning(review.sessionId,review.transactionId);check(host.state.value.page==HostPage.SIGNING);ready()}
        } else ready() // The independent host kills this PID, then verifies a fresh process.
    } else if(operation == "quick-return") {
        // Losing the foreground must end the session and finish the tracked camera drain. Reopening the
        // home is a separate process, so the host script's cold-state check covers it.
        val drain = java.util.concurrent.CompletableFuture<Unit>()
        test.runOnMainSync { check(host.trackCameraDrain(drain)) }
        test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        ui.await { !host.state.value.foreground || host.state.value.page == HostPage.ENDED }
        ready()
        drain.complete(Unit)
    } else if(operation == "home" || operation == "shade" || operation == "recents" || operation == "screen-off" || operation == "recreate") {
        ready()
        when(operation) {
            "home" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            "shade" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "recents" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            "screen-off" -> shell("input keyevent 223")
            "recreate" -> test.runOnMainSync { activity.recreate() }
        }
    } else {
        check(operation=="retain")
        fun verifyPublicQr() {
            check(host.state.value.page==HostPage.SIGNED_QR)
            ui.click("电脑扫不出？调节二维码密度与速度 ⌄")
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
        check(activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        if(phase==3) {
            val review=checkNotNull(host.state.value.transaction.review)
            test.runOnMainSync { host.startSigning(review.sessionId,review.transactionId) }
            ui.await { !host.state.value.busy && host.state.value.page==HostPage.SIGNED_QR }
        }
        // Rotate the device display, not the Activity's declared orientation policy.
        try {
            test.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
            SystemClock.sleep(700)
            check(current.get() === activity && activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
            check(host.state.value.foreground && host.state.value.page != HostPage.ENDED)
            if(phase==4)verifyPublicQr()
        } finally { test.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE) }
        if(phase==1) {
            check(android.os.Build.MODEL=="Seeker" && android.os.Build.VERSION.SDK_INT==36) {
                "CameraDeviceExecutor classification is approved only for Seeker / Android 16"
            }
            ui.await{host.state.value.scanCameraRunning}
            val firstOpen=Thread.getAllStackTraces()
            val initialCameraExecutors=countThreadsNamed(firstOpen,CAMERA_DEVICE_EXECUTOR_THREAD)
            check(initialCameraExecutors>0) {"Camera2 executor thread was not found; update the device lifecycle classifier"}
            var middleNonDeviceExecutorThreads=0;var middleCameraExecutors=0;var middleFds=0
            var nonDeviceExecutorThreads=0;var cameraExecutors=0;var fds=0
            repeat(10) { round ->
                test.runOnMainSync{host.leaveScanner()}
                ui.await{host.state.value.page==HostPage.IMPORT && available[checkNotNull(backId)]==true}
                ui.await{countThreadsNamed(Thread.getAllStackTraces(),QR_SCAN_WORKER_THREAD)==0}
                test.waitForIdleSync()
                val closedSnapshot=Thread.getAllStackTraces()
                val closedCameraExecutors=countThreadsNamed(closedSnapshot,CAMERA_DEVICE_EXECUTOR_THREAD)
                check(closedCameraExecutors<=initialCameraExecutors+round) {
                    "Camera2 executor count exceeded one per reopen cycle: initial=$initialCameraExecutors; reopens=$round; closes=${round+1}; current=$closedCameraExecutors"
                }
                if(round==4 || round==9) {
                    System.gc();System.runFinalization();SystemClock.sleep(500)
                    val threadSnapshot=Thread.getAllStackTraces()
                    val countCameraExecutors=countThreadsNamed(threadSnapshot,CAMERA_DEVICE_EXECUTOR_THREAD)
                    val countNonDeviceExecutorThreads=threadSnapshot.size-countCameraExecutors
                    val countQrWorkers=countThreadsNamed(threadSnapshot,QR_SCAN_WORKER_THREAD)
                    val countFds=checkNotNull(java.io.File("/proc/self/fd").list()).size
                    test.sendStatus(1,Bundle().apply{putString("resource_sample",
                        "closed cycles=${round+1}; nonCameraDeviceExecutorThreads=$countNonDeviceExecutorThreads; camera2Executors=$countCameraExecutors; qrWorkers=$countQrWorkers; fd=$countFds")})
                    check(countQrWorkers==0) {"QR scan worker survived camera teardown: $countQrWorkers"}
                    if(round==4){middleNonDeviceExecutorThreads=countNonDeviceExecutorThreads;middleCameraExecutors=countCameraExecutors;middleFds=countFds}
                    else {nonDeviceExecutorThreads=countNonDeviceExecutorThreads;cameraExecutors=countCameraExecutors;fds=countFds}
                }
                test.runOnMainSync{host.showSeedScanner()};ui.await{host.state.value.scanCameraRunning}
            }
            test.sendStatus(1,Bundle().apply{putString("resources",
                "nonCameraDeviceExecutorThreads=$middleNonDeviceExecutorThreads->$nonDeviceExecutorThreads; camera2Executors=$middleCameraExecutors->$cameraExecutors; fd=$middleFds->$fds")})
            check(nonDeviceExecutorThreads<=middleNonDeviceExecutorThreads+2 && fds<=middleFds+3) {
                "Camera resources exceeded warmup limits: nonCameraDeviceExecutorThreads=$middleNonDeviceExecutorThreads->$nonDeviceExecutorThreads (limit +2); fileDescriptors=$middleFds->$fds (limit +3)"
            }
        }
        test.sendStatus(1,Bundle().apply{putString("lifecycle_checks","PASS: phase=$phase; portrait rotation retained; internal navigation and camera plateau where applicable")})
        if(phase==1)cameras.unregisterAvailabilityCallback(availability)
        try {
            ui.click("结束会话")
            ui.await{host.state.value.endConfirmation}
            ui.seek("结束并返回")
        } catch(failure:Exception) {
            test.sendStatus(1,Bundle().apply{putString("end_observation","foreground=${host.state.value.foreground}; page=${host.state.value.page}; endConfirmation=${host.state.value.endConfirmation}; focused=${current.get().hasWindowFocus()}; sameOwner=${current.get().session===host}; paused=${ui.find(test.uiAutomation.rootInActiveWindow,"会话已暂停")!=null}")})
            throw failure
        }
        application.unregisterActivityLifecycleCallbacks(callbacks)
        test.targetContext.unregisterReceiver(screenEvents)
        ui.click("继续使用")
        ui.await { !host.state.value.endConfirmation }
        check(host.state.value.page != HostPage.ENDED && host.state.value.foreground)
        ready()
        ui.click("结束会话")
        ui.await{host.state.value.endConfirmation}
        ui.click("结束并返回")
    }
    SystemClock.sleep(15000)
    error("lifecycle process survived expected shutdown")
}

private class ProbeV016Channel : CardChannel {
    override fun transmit(apdu: ByteArray): ByteArray = when (if (apdu.size > 1) apdu[1] else null) {
        0xa4.toByte() -> byteArrayOf(0, 16, 0, 1, 5, 5, 0, 0, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0, 0x90.toByte(), 0)
        0x81.toByte() -> SATOCHIP_V016_HANDSHAKE.copyOf()
        else -> byteArrayOf(0x6d.toByte(), 0x00)
    }
    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() = Unit
}

/** PIN input and staged PIN use real platform interruption; process death is checked by the host. */
private fun checkCardPendingTapLifecycle(test: Instrumentation, operation: String) {
    val activity = awaitSessionActivity()
    val ui = UiActions(test)
    val host = activity.session
    // Card account first enters the zero-PIN identity probe tap before enabling PIN entry.
    ui.await { host.state.value.foreground && host.state.value.page == HostPage.CARD_FIRST_TAP && host.state.value.cardSession.waitingForTap }
    test.runOnMainSync { host.authorizeCardFirstUse(ProbeV016Channel(), host.state.value.cardSession.attemptToken) }
    ui.await { !host.state.value.busy && !host.state.value.cardSession.waitingForTap }
    ui.click("确认是我的卡，继续")
    ui.await { host.state.value.page == HostPage.ACCOUNT }
    ui.click("继续")
    ui.await { host.state.value.page == HostPage.CARD_FIRST_TAP }
    ui.seek("数字键 1")
    if(operation == "card-pending") {
        val pin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
        test.runOnMainSync { check(host.submitCardPin(pin)) }
        check(pin.all { it == 0.toByte() })
    } else {
        ui.click("数字键 1"); ui.click("数字键 2")
    }
    test.sendStatus(1, Bundle().apply {
        putInt("pid", android.os.Process.myPid()); putString("ready", "lifecycle")
        putString("lifecycle_case", "card PIN; operation=$operation")
    })
    when(operation) {
        "card-pending", "recreate" -> test.runOnMainSync { activity.recreate() }
        "home" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        "shade" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        "recents" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
        "screen-off" -> {
            val input=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand("input keyevent 223"))
            try { while(input.read()!=-1) Unit } finally { input.close() }
        }
        else -> error("unsupported card lifecycle operation")
    }
    SystemClock.sleep(15000)
    error("card lifecycle process survived expected shutdown")
}

private fun checkEmptyEntryLifecycle(test: Instrumentation) {
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    val host = activity.session
    ui.await { activity.hasWindowFocus() }
    check(host.state.value.page == HostPage.HOME || host.state.value.page == HostPage.GUIDE)
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
    ui.await { !host.state.value.foreground }
    test.runOnMainSync { test.targetContext.startActivity(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
    ui.await { activity.hasWindowFocus() && host.state.value.foreground }
    // The empty entry holds no wallet and never starts a secret session process.
    check(host.state.value.wallet == null && host.state.value.page != HostPage.ENDED)
    check(!testSessionProcessRunning(test.targetContext)) { "the empty entry started a session process" }
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
    ui.await { !host.state.value.foreground }
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    ui.await { activity.hasWindowFocus() && host.state.value.foreground }
    test.sendStatus(1, Bundle().apply {
        putInt("pid", android.os.Process.myPid());putString("ready", "lifecycle")
        putString("lifecycle_checks", "PASS: empty entry survives Home and notification shade")
    })
    // The entry page holds no secret session, so leaving it does not have to kill the process; report
    // and let the instrumentation end, which is what the host script observes.
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    SystemClock.sleep(500)
    test.finish(android.app.Activity.RESULT_OK, Bundle().apply {
        putString("result", "PASS: empty entry survives Home and notification shade")
    })
}

fun checkColdProduct(test: Instrumentation): String {
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui=UiActions(test);ui.await{activity.hasWindowFocus()}
    val state=activity.session.state.value
    check(state.wallet==null && state.transaction.review==null && state.transaction.signedPsbt==null && state.seedDraft.wordCount==0 && state.seedDraft.prefixLength==0 && state.cardInit==null)
    check(state.page==HostPage.GUIDE || state.page==HostPage.HOME)
    return "PASS: fresh process has no seed, wallet, review, export, card init or input state"
}
