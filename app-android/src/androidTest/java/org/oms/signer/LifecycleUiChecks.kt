package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.HostPage

private const val CAMERA_DEVICE_EXECUTOR_THREAD = "CameraDeviceExecutor"
private const val QR_SCAN_WORKER_THREAD = "oms-qr-scan"

private fun countThreadsNamed(snapshot: Map<Thread, Array<StackTraceElement>>, name: String): Int {
    var count=0
    for(thread in snapshot.keys)if(thread.name==name)count++
    return count
}

/** Platform lifecycle uses real Activity recreation and system events; no seed screenshots. */
fun checkProductLifecycle(
    test: Instrumentation,
    phase: Int,
    operation: String,
    cardEndpoint: String? = null,
    cardIdentityHex: String? = null,
) {
    if (isRealLifecycleSigning(phase, operation)) {
        check(cardIdentityHex?.length == 66) { "real lifecycle signing requires a compressed card identity" }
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
        checkCardPendingTapLifecycle(test, phase, operation)
        return
    }
    val ui=UiActions(test)
    var activity: MainActivity = when (phase) {
        0, 5 -> openCardInit(test)
        else -> openCardProfileWallet(test)
    }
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
        ui.click(R.string.card_init_import_backup)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS }
        ui.click(R.string.card_init_letter, "a")
    } else if(phase==1) {
        test.runOnMainSync{host.showPsbtScanner()}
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
        ui.click(R.string.card_init_import_backup)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS }
        repeat(11) { ui.click(R.string.card_init_letter, "a"); ui.click(R.string.card_init_letter, "b"); ui.click(ui.candidate(1, it + 1, 2)) }
        for (letter in "abou") ui.click(R.string.card_init_letter, letter.toString())
        ui.click(ui.candidate(1, 12, 4))
        ui.click(R.string.card_init_continue_action)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE }
        ui.click(R.string.card_init_enable_passphrase)
        ui.await { host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE }
        ui.click(R.string.card_init_key, "a")
    } else {
        val fixture = if (isRealLifecycleSigning(phase, operation)) "multi.psbt" else "review.psbt"
        val bytes = readLifecyclePsbt(test, fixture)
        test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes))}
        ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        val review=checkNotNull(host.state.value.transaction.review)
        if(phase==4) {
            ui.scrollToBottom()
            ui.dragReviewSlider()
            ui.await{!host.state.value.busy && host.state.value.page==HostPage.CARD_REAUTHORIZE}
        }
    }
    val original=host.state.value.transaction.review
    fun ready()=test.sendStatus(1,Bundle().apply {
        putInt("pid",android.os.Process.myPid());putString("ready","lifecycle")
        putString("lifecycle_case","phase=$phase; operation=$operation")
    })
    fun shell(command:String) {
        val input=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command))
        try{while(input.read()!=-1)Unit}finally{input.close()}
    }
    if (operation == "permissions") {
        check(phase == 0 && host.state.value.page == HostPage.CARD_INIT &&
            host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS)
        test.sendStatus(1, Bundle().apply { putString("lifecycle_checks", "PASS: card backup entry blocks external UI") })
        ready()
        test.runOnMainSync { check(!host.prepareExternalUi()) }
    } else if (isRealLifecycleSigning(phase, operation)) {
        val review = checkNotNull(host.state.value.transaction.review)
        check(review.inputCount == 2u) { "lifecycle signing fixture must have two inputs" }
        val channel = startLifecycleSigning(test, ui, activity, review, requireNotNull(cardEndpoint) {
            "real lifecycle signing requires the AndroidExportCard endpoint"
        })
        awaitFirstLifecycleSignature(ui, host, review, channel)
        when (operation) {
            "kill" -> ready() // The independent host force-stops this real signing operation.
            "sign-cancel" -> {
                test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.await { host.state.value.transaction.confirmSigningAbandon }
                ui.seek(R.string.signing_abandon_title)
                // Keep the process alive just long enough to observe the app enter ENDED.
                val drain = java.util.concurrent.CompletableFuture<Unit>()
                test.runOnMainSync { check(host.trackCameraDrain(drain)) }
                ready()
                try {
                    ui.click(R.string.signing_abandon_confirm)
                    ui.await { host.state.value.page == HostPage.ENDED && channel.wasClosed() }
                    check(host.state.value.transaction.review == null && host.state.value.transaction.signedPsbt == null)
                    test.sendStatus(1, Bundle().apply {
                        putString("lifecycle_checks", "PASS: confirmed signing abandon closed the tap and discarded the transaction")
                    })
                } finally {
                    drain.complete(Unit)
                }
            }
            "sign-background", "sign-recreate" -> {
                if (operation == "sign-background") ready()
                test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                ui.await { !host.state.value.foreground }
                check(channel.wasClosed()) { "background did not close the active tap" }
                ui.await {
                    !host.state.value.busy && host.state.value.page == HostPage.INTERRUPTED &&
                        host.state.value.transaction.signProgress?.completed == 1u &&
                        !host.state.value.cardSession.sessionPin && !host.state.value.cardSession.waitingForTap
                }
                check(host.state.value.transaction.review?.transactionId == original?.transactionId)
                check(host.state.value.transaction.reviewConfirmed.not())
                returnSessionToFront(test, activity, current, ui)
                check(host.state.value.page == HostPage.INTERRUPTED)
                check(host.state.value.transaction.review?.transactionId == original?.transactionId)
                if (operation == "sign-recreate") {
                    test.sendStatus(1, Bundle().apply {
                        putString("lifecycle_checks", "PASS: interrupted signing retained one verified signature and cleared the PIN before recreation")
                    })
                    ready()
                    test.runOnMainSync { current.get().recreate() }
                    SystemClock.sleep(15000)
                    error("interrupted signing session survived Activity recreation")
                }
                cleanupLifecycleObservers(application, callbacks, test, screenEvents, phase, cameras, availability)
                reportRetainedLifecycle(test, phase, operation, android.os.Process.myPid(), "tap closed; one verified signature retained as INTERRUPTED; card PIN cleared")
                endRetainedLifecycle(test, ui, host)
                return
            }
        }
    } else if (operation == "kill") {
        ready() // The independent host kills this PID, then verifies a fresh process.
    } else if (operation == "quick-return" && !lifecycleOperationRetains(phase, operation)) {
        val drain = java.util.concurrent.CompletableFuture<Unit>()
        test.runOnMainSync { check(host.trackCameraDrain(drain)) }
        ready()
        test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        ui.await { !host.state.value.foreground || host.state.value.page == HostPage.ENDED }
        drain.complete(Unit)
    } else if (operation == "quick-return" || operation == "recreate" || isBackgroundEvent(operation)) {
        ready()
        val event = if (operation == "quick-return") "home" else operation
        when (event) {
            "home" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            "shade" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "recents" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            "screen-off" -> shell("input keyevent 223")
            "recreate" -> test.runOnMainSync { activity.recreate() }
        }
        if (lifecycleOperationRetains(phase, operation)) {
            if (event == "screen-off") {
                ui.await { !host.state.value.foreground &&
                    !test.targetContext.getSystemService(android.os.PowerManager::class.java).isInteractive }
                verifyBackgroundRetention(phase, host, original)
                test.sendStatus(1, Bundle().apply { putString("lifecycle_screen_off", "READY") })
                waitForScreenUnlock(test, host)
            } else {
                ui.await { !host.state.value.foreground }
                verifyBackgroundRetention(phase, host, original)
            }
            returnSessionToFront(test, activity, current, ui, event)
            verifyForegroundRetention(phase, host, original, ui)
            cleanupLifecycleObservers(application, callbacks, test, screenEvents, phase, cameras, availability)
            reportRetainedLifecycle(test, phase, operation, android.os.Process.myPid(), "same session restored with tier-specific state")
            endRetainedLifecycle(test, ui, host)
            return
        }
    } else {
        check(operation=="retain")
        fun verifyPublicQr() {
            check(host.state.value.page==HostPage.SIGNED_QR)
            ui.click(R.string.signed_qr_settings_open)
            ui.click(R.string.signed_qr_pause_playback);ui.seek(R.string.signed_qr_resume_playback)
            ui.seek(R.string.signed_qr_description).performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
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
            ui.click(R.string.signed_qr_resume_playback)
        }
        check(activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        if(phase==3) {
            val review=checkNotNull(host.state.value.transaction.review)
            test.runOnMainSync { host.confirmAndSign(review.sessionId,review.transactionId) }
            ui.await { !host.state.value.busy && host.state.value.page==HostPage.CARD_REAUTHORIZE }
        }
        // Rotate the device display, not the Activity's declared orientation policy.
        try {
            test.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
            SystemClock.sleep(700)
            check(current.get() === activity && activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
            check(host.state.value.foreground && host.state.value.page != HostPage.ENDED)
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
                ui.await{host.state.value.page==HostPage.WALLET && available[checkNotNull(backId)]==true}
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
                test.runOnMainSync{host.showPsbtScanner()};ui.await{host.state.value.scanCameraRunning}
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
            test.runOnMainSync { host.requestEnd() }
            ui.await{host.state.value.endConfirmation}
            ui.seek(org.oms.signer.session.sessionExitCopy(host.state.value).confirmLabel)
        } catch(failure:Exception) {
            test.sendStatus(1,Bundle().apply{putString("end_observation","foreground=${host.state.value.foreground}; page=${host.state.value.page}; endConfirmation=${host.state.value.endConfirmation}; focused=${current.get().hasWindowFocus()}; sameOwner=${current.get().session===host}")})
            throw failure
        }
        application.unregisterActivityLifecycleCallbacks(callbacks)
        test.targetContext.unregisterReceiver(screenEvents)
        ui.click(R.string.common_keep_using)
        ui.await { !host.state.value.endConfirmation }
        check(host.state.value.page != HostPage.ENDED && host.state.value.foreground)
        ready()
        test.runOnMainSync { host.requestEnd() }
        ui.await{host.state.value.endConfirmation}
        ui.click(org.oms.signer.session.sessionExitCopy(host.state.value).confirmLabel)
    }
    SystemClock.sleep(15000)
    error("lifecycle process survived expected shutdown")
}

internal fun isRealLifecycleSigning(phase: Int, operation: String) =
    phase == 3 && when (operation) {
        "kill", "sign-cancel", "sign-background", "sign-recreate" -> true
        else -> false
    }

private fun isBackgroundEvent(operation: String) = when (operation) {
    "home", "shade", "recents", "screen-off" -> true
    else -> false
}

private fun lifecycleOperationRetains(phase: Int, operation: String): Boolean {
    val retainsReviewOrScanner = phase == 1 || phase == 2 || phase == 4
    return when {
        operation == "sign-background" -> true
        operation == "quick-return" -> retainsReviewOrScanner
        isBackgroundEvent(operation) -> retainsReviewOrScanner || phase == 6
        else -> false
    }
}

private fun readLifecyclePsbt(test: Instrumentation, name: String): ByteArray {
    val source = java.io.DataInputStream(test.context.assets.open(name))
    return try {
        ByteArray(source.available()).also(source::readFully)
    } finally {
        source.close()
    }
}

private fun startLifecycleSigning(
    test: Instrumentation,
    ui: UiActions,
    activity: MainActivity,
    review: ReviewSnapshot,
    endpoint: String,
): InterruptibleExportCardChannel {
    val host = activity.session
    val platform = isolateCardUiNfc(test, activity)
    openLifecycleSigningPin(ui, host, review)
    for (digit in intArrayOf(1, 2, 3, 4)) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_access_tap_sign)
    ui.await { host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.waitingForTap }
    val channel = InterruptibleExportCardChannel(endpoint) {
        // Process the observer's queued main-thread update before the next card command.
        var verified = false
        test.runOnMainSync { verified = host.state.value.transaction.signProgress?.completed == 1u }
        verified
    }
    ui.await { platform.discover != null }
    test.runOnMainSync { checkNotNull(platform.discover)(ResetTestTag(channel)) }
    ui.await { host.state.value.page == HostPage.SIGNING }
    check(host.state.value.transaction.review?.transactionId == review.transactionId)
    return channel
}

private fun openLifecycleSigningPin(
    ui: UiActions,
    host: org.oms.signer.session.SessionController,
    review: ReviewSnapshot,
) {
    ui.scrollToBottom()
    ui.dragReviewSlider()
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.CARD_REAUTHORIZE }
    check(host.state.value.transaction.review?.transactionId == review.transactionId)
    check(!host.state.value.cardSession.waitingForTap)
}

private fun awaitFirstLifecycleSignature(
    ui: UiActions,
    host: org.oms.signer.session.SessionController,
    review: ReviewSnapshot,
    channel: InterruptibleExportCardChannel,
) {
    ui.await {
        val state = host.state.value
        check(state.page == HostPage.SIGNING) {
            "signing stopped before the first signature: ${state.page}, ${state.cardSession.message}, ${state.error}"
        }
        val progress = state.transaction.signProgress
        progress?.completed == 1u && progress.total == review.inputCount &&
            channel.isWaitingForNextCommand()
    }
    check(host.state.value.transaction.signedPsbt == null)
}

private fun returnSessionToFront(
    test: Instrumentation,
    activity: MainActivity,
    current: java.util.concurrent.atomic.AtomicReference<MainActivity>,
    ui: UiActions,
    event: String = "home",
) {
    if (event == "shade") {
        val input = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            test.uiAutomation.executeShellCommand("cmd statusbar collapse"),
        )
        try { while (input.read() != -1) Unit } finally { input.close() }
    }
    if (!activity.hasWindowFocus() || !activity.session.state.value.foreground) {
        test.runOnMainSync {
            test.targetContext.startActivity(
                Intent(test.targetContext, SessionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
    }
    ui.await { current.get() === activity && activity.hasWindowFocus() && activity.session.state.value.foreground }
    check(!activity.isDestroyed && current.get() === activity)
}

private fun waitForScreenUnlock(test: Instrumentation, host: org.oms.signer.session.SessionController) {
    val power = test.targetContext.getSystemService(android.os.PowerManager::class.java)
    val keyguard = test.targetContext.getSystemService(android.app.KeyguardManager::class.java)
    val deadline = SystemClock.elapsedRealtime() + 240_000
    while (!power.isInteractive || keyguard.isKeyguardLocked) {
        check(SystemClock.elapsedRealtime() < deadline) { "screen-off retention check needs the device unlocked" }
        SystemClock.sleep(100)
    }
    check(!host.state.value.foreground || power.isInteractive)
}

private fun verifyBackgroundRetention(phase: Int, host: org.oms.signer.session.SessionController, original: ReviewSnapshot?) {
    val state = host.state.value
    check(!state.foreground)
    check(!state.transaction.reviewConfirmed)
    check(!state.cardSession.sessionPin && !state.cardSession.waitingForTap)
    when (phase) {
        1 -> check(state.page == HostPage.PSBT_SCAN && !state.scanCameraRunning && state.transaction.review == null)
        2, 4 -> check(state.page == HostPage.REVIEW && state.transaction.review?.transactionId == original?.transactionId &&
            state.transaction.signedPsbt == null)
        else -> error("retained session matrix has no phase $phase")
    }
}

private fun verifyForegroundRetention(
    phase: Int,
    host: org.oms.signer.session.SessionController,
    original: ReviewSnapshot?,
    ui: UiActions,
) {
    when (phase) {
        1 -> {
            check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.transaction.review == null)
            ui.await { host.state.value.scanCameraRunning }
        }
        2 -> check(host.state.value.page == HostPage.REVIEW &&
            host.state.value.transaction.review?.transactionId == original?.transactionId &&
            !host.state.value.transaction.reviewConfirmed)
        4 -> check(host.state.value.page == HostPage.REVIEW &&
            host.state.value.transaction.review?.transactionId == original?.transactionId &&
            !host.state.value.transaction.reviewConfirmed && !host.state.value.cardSession.sessionPin)
        else -> error("retained session matrix has no phase $phase")
    }
}

private fun cleanupLifecycleObservers(
    application: android.app.Application,
    callbacks: android.app.Application.ActivityLifecycleCallbacks,
    test: Instrumentation,
    screenEvents: android.content.BroadcastReceiver,
    phase: Int,
    cameras: android.hardware.camera2.CameraManager,
    availability: android.hardware.camera2.CameraManager.AvailabilityCallback,
) {
    if (phase == 1) cameras.unregisterAvailabilityCallback(availability)
    application.unregisterActivityLifecycleCallbacks(callbacks)
    test.targetContext.unregisterReceiver(screenEvents)
}

private fun reportRetainedLifecycle(test: Instrumentation, phase: Int, operation: String, pid: Int, proof: String) {
    check(pid == android.os.Process.myPid()) { "retained session PID changed during $operation" }
    test.sendStatus(1, Bundle().apply {
        putInt("retained_pid", pid)
        putString("lifecycle_checks", "PASS: phase=$phase; operation=$operation; $proof")
    })
}

private fun endRetainedLifecycle(test: Instrumentation, ui: UiActions, host: org.oms.signer.session.SessionController) {
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    ui.click(org.oms.signer.session.sessionExitCopy(host.state.value).confirmLabel)
    SystemClock.sleep(15_000)
    error("retained lifecycle process survived explicit cleanup")
}

/** PIN input and staged PIN use real platform interruption; process death is checked by the host. */
private fun checkCardPendingTapLifecycle(test: Instrumentation, phase: Int, operation: String) {
    val activity = openCardProfileWallet(test)
    val ui = UiActions(test)
    val host = activity.session
    val bytes = readLifecyclePsbt(test, "review.psbt")
    test.runOnMainSync { host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(bytes)) }
    ui.await { !host.state.value.busy && host.state.value.page == HostPage.REVIEW }
    val review = checkNotNull(host.state.value.transaction.review)
    openLifecycleSigningPin(ui, host, review)
    val initialPinRevision = host.state.value.cardSession.pinRevision
    fun ready() = test.sendStatus(1, Bundle().apply {
        putInt("pid", android.os.Process.myPid()); putString("ready", "lifecycle")
        putString("lifecycle_case", "card PIN; operation=$operation")
    })
    if (operation != "card-pending") {
        ui.seek(R.string.card_access_digit, 1)
        ui.click(R.string.card_access_digit, 1); ui.click(R.string.card_access_digit, 2)
        ui.seek(R.string.card_access_length, "PIN", 2)
        ready()
    }
    when(operation) {
        "card-pending" -> test.runOnMainSync {
            // Recreate with a staged PIN, before a device without NFC can cancel the tap.
            val pin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
            check(host.submitCardPin(pin))
            check(pin.all { it == 0.toByte() })
            check(host.state.value.cardSession.waitingForTap)
            ready()
            activity.recreate()
        }
        "recreate" -> test.runOnMainSync { activity.recreate() }
        "home" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        "shade" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        "recents" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
        "screen-off" -> {
            val input=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand("input keyevent 223"))
            try { while(input.read()!=-1) Unit } finally { input.close() }
        }
        else -> error("unsupported card lifecycle operation")
    }
    if (lifecycleOperationRetains(phase, operation)) {
        if (operation == "screen-off") {
            ui.await { !host.state.value.foreground &&
                !test.targetContext.getSystemService(android.os.PowerManager::class.java).isInteractive }
            check(host.state.value.page == HostPage.REVIEW)
            check(!host.state.value.cardSession.waitingForTap && !host.state.value.cardSession.sessionPin)
            check(host.state.value.cardSession.pinRevision > initialPinRevision)
            test.sendStatus(1, Bundle().apply { putString("lifecycle_screen_off", "READY") })
            waitForScreenUnlock(test, host)
        } else {
            ui.await { !host.state.value.foreground }
            check(host.state.value.page == HostPage.REVIEW)
            check(!host.state.value.cardSession.waitingForTap && !host.state.value.cardSession.sessionPin)
            check(host.state.value.cardSession.pinRevision > initialPinRevision)
        }
        val application = test.targetContext.applicationContext as android.app.Application
        val current = java.util.concurrent.atomic.AtomicReference<MainActivity>(activity)
        val callbacks = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: android.app.Activity) {
                if (value is MainActivity) current.set(value)
            }
            override fun onActivityCreated(value: android.app.Activity, state: Bundle?) = Unit
            override fun onActivityStarted(value: android.app.Activity) = Unit
            override fun onActivityPaused(value: android.app.Activity) = Unit
            override fun onActivityStopped(value: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(value: android.app.Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(value: android.app.Activity) = Unit
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        returnSessionToFront(test, activity, current, ui, operation)
        ui.await { host.state.value.page == HostPage.REVIEW && !host.state.value.busy }
        check(host.state.value.transaction.review?.transactionId == review.transactionId)
        check(!host.state.value.transaction.reviewConfirmed)
        // The first PIN entry exercised the slider. Reopen via its owner action to inspect the fresh keypad.
        test.runOnMainSync { host.confirmAndSign(review.sessionId, review.transactionId) }
        ui.await { host.state.value.page == HostPage.CARD_REAUTHORIZE && !host.state.value.busy }
        ui.seek(R.string.card_access_length, "PIN", 0)
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE &&
            host.state.value.cardSession.pinRevision > initialPinRevision &&
            !host.state.value.cardSession.waitingForTap && !host.state.value.cardSession.sessionPin)
        application.unregisterActivityLifecycleCallbacks(callbacks)
        reportRetainedLifecycle(test, phase, operation, android.os.Process.myPid(), "partial PIN cleared and fresh keypad shown")
        endRetainedLifecycle(test, ui, host)
        return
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
    check(host.state.value.page == HostPage.HOME)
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
    check(state.wallet==null && state.transaction.review==null && state.transaction.signedPsbt==null && state.cardInit==null)
    check(state.page == HostPage.HOME)
    return "PASS: fresh process has no seed, wallet, review, export, card init or input state"
}
