package org.oms.signer

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel

/**
 * Shared plumbing for device suites whose pages live in the app's `:session` process.
 *
 * The instrumentation declares `android:targetProcesses="*"`, so it starts one instance in the entry
 * process and another in `:session`. The entry instance starts the session the way the home does; the
 * session instance drives the real pages, writes its summary for the entry instance, and ends the
 * session through the product path (which kills the process). No card command or secret crosses over.
 */
internal const val CARD_INIT_STATUS = "cardinit-status.txt"
internal const val CARD_RESET_STATUS = "cardreset-status.txt"
internal const val SIGNING_STATUS = "signing-status.txt"
internal const val REVIEW_STATUS = "review-status.txt"
internal const val CAMERA_STATUS = "camera-status.txt"
internal const val SINGLESIG_STATUS = "singlesig-status.txt"
internal const val MULTISIG_STATUS = "multisig-status.txt"
internal const val KEYCARD_REGISTRY_STATUS = "keycardregistry-status.txt"
internal const val KEYCARD_SETUP_STATUS = "keycardsetup-status.txt"
internal const val KEYCARD_CREDENTIALS_STATUS = "keycardcredentials-status.txt"
internal const val KEYCARD_WALLET_STATUS = "keycardwallet-status.txt"
internal const val KEYCARD_UNKNOWN_STATUS = "keycardunknown-status.txt"
internal const val KEYCARD_MANAGE_STATUS = "keycardmanage-status.txt"
internal const val KEYCARD_ENTROPY_STATUS = "keycardentropy-status.txt"

private var sessionActivity: SessionActivity? = null
private val sessionStarted = java.util.concurrent.CountDownLatch(1)
private var entryHandoff: android.os.Binder? = null

/** Registered before any activity can be created, so the session copy never misses its own activity. */
internal fun watchSessionActivities(application: Application) {
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        // Resumed, not created: the controller and its window are ready by then.
        override fun onActivityResumed(activity: Activity) {
            if (activity is SessionActivity) {
                sessionActivity = activity
                sessionStarted.countDown()
            }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}

internal fun awaitSessionActivity(): SessionActivity {
    check(sessionStarted.await(90, java.util.concurrent.TimeUnit.SECONDS)) { "the session activity did not start" }
    return checkNotNull(sessionActivity)
}

/** Entry side: opens the home page the suites drive, with the startup notice already acknowledged. */
internal fun startEntryHome(test: Instrumentation): MainActivity {
    // Both the entry activity and the session controller read the acknowledged-notice preference at
    // startup, so write it first. The entry instance writes it directly: a second UiAutomation
    // connection would block the session instance's checks.
    test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
        .edit().putInt(org.oms.signer.session.STARTUP_NOTICE_PREFERENCE, org.oms.signer.session.STARTUP_NOTICE_REVISION)
        .commit()
    val home = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val deadline = SystemClock.elapsedRealtime() + 10_000
    while (!home.hasWindowFocus() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
    return home
}

/** Entry side: hands the session its one-use credential, as the home does for a card action. */
internal fun launchSessionFromHome(home: MainActivity, action: SessionAction, model: CardModel?,
    network: AppNetwork = AppNetwork.SIGNET) {
    val handoff = object : android.os.Binder() {
        private var registered = false
        private var initialPsbtRead = false
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean =
            when (code) {
                android.os.IBinder.FIRST_CALL_TRANSACTION -> {
                    val child = data.readStrongBinder()
                    if (!registered && child != null) {
                        registered = true
                        reply?.writeNoException()
                        true
                    } else false
                }
                android.os.IBinder.FIRST_CALL_TRANSACTION + 1,
                android.os.IBinder.FIRST_CALL_TRANSACTION + 2 -> true
                android.os.IBinder.FIRST_CALL_TRANSACTION + 6 -> {
                    if (!registered || initialPsbtRead || reply == null) false else {
                        initialPsbtRead = true
                        reply.writeNoException()
                        reply.writeInt(-1)
                        true
                    }
                }
                else -> super.onTransact(code, data, reply, flags)
            }
    }
    entryHandoff = handoff
    val extras = Bundle().apply {
        putBinder(HANDOFF_BINDER, handoff)
        putInt(HANDOFF_ACTION, action.ordinal)
        putInt(HANDOFF_MODEL, when (model) {
            CardModel.SATOCHIP_V0_12 -> 0
            CardModel.SATOCHIP_V0_16 -> 1
            CardModel.KEYCARD4 -> 2
            null -> -1
        })
        putInt(HANDOFF_NETWORK, network.ordinal)
    }
    home.startActivity(Intent(home, SessionActivity::class.java).putExtras(extras))
}

/** Entry side: waits for the session instance's summary file. */
internal fun awaitSessionStatus(test: Instrumentation, statusFile: String, timeoutMs: Long = 240_000): String {
    val status = java.io.File(test.targetContext.filesDir, statusFile)
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    while (SystemClock.elapsedRealtime() < deadline) {
        if (status.isFile) {
            val summary = String(java.nio.file.Files.readAllBytes(status.toPath()), java.nio.charset.StandardCharsets.UTF_8)
            if (summary.length > 0) return summary
        }
        SystemClock.sleep(200)
    }
    return "FAIL: the session process did not report a result"
}

/** Clears the previous summary so a stale file cannot be read as this run's result. */
internal fun clearSessionStatus(test: Instrumentation, statusFile: String) {
    java.io.File(test.targetContext.filesDir, statusFile).delete()
}

internal fun testSessionProcessRunning(context: android.content.Context): Boolean {
    val manager = context.getSystemService(android.app.ActivityManager::class.java)
    return manager.runningAppProcesses?.any {
        it.uid == android.os.Process.myUid() && it.processName == "${context.packageName}:session"
    } ?: true
}

/**
 * Entry side: keeps the one-use handoff alive while the session runs, then exits so the package has no
 * surviving process once the session ends.
 */
internal fun holdForSessionDeath(context: android.content.Context): Nothing {
    val started = SystemClock.elapsedRealtime()
    while (!testSessionProcessRunning(context)) {
        check(SystemClock.elapsedRealtime() - started < 10_000) { "the session process did not start" }
        SystemClock.sleep(100)
    }
    while (testSessionProcessRunning(context)) SystemClock.sleep(200)
    SystemClock.sleep(500)
    android.os.Process.killProcess(android.os.Process.myPid())
    error("entry process survived session death")
}

/** Written before the session ends; the entry instance reads it after the process dies. */
internal fun writeSessionStatus(test: Instrumentation, statusFile: String, summary: String) {
    try {
        java.io.FileOutputStream(java.io.File(test.targetContext.filesDir, statusFile)).use { out ->
            out.write(summary.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        }
    } catch (_: Throwable) {
    }
}

/** Session side: runs [work]; a failure is reported, then the process exits so the entry instance returns. */
internal fun runInSession(test: Instrumentation, statusFile: String, work: () -> Unit) {
    try {
        work()
    } catch (failure: Throwable) {
        writeSessionStatus(test, statusFile, "FAIL: " + failure.javaClass.simpleName + ": " + failure.message)
        val writer = java.io.StringWriter()
        failure.printStackTrace(java.io.PrintWriter(writer))
        test.sendStatus(1, Bundle().apply {
            putString("session_checks", "FAIL: " + failure.javaClass.simpleName)
            putString("failure", writer.toString())
            putInt("pid", android.os.Process.myPid())
        })
        SystemClock.sleep(1000)
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

internal fun concatBytes(vararg parts: ByteArray): ByteArray {
    var total = 0
    for (part in parts) total += part.size
    val merged = ByteArray(total)
    var offset = 0
    for (part in parts) {
        System.arraycopy(part, 0, merged, offset, part.size)
        offset += part.size
    }
    return merged
}

internal fun decodeTestHex(text: String): ByteArray =
    ByteArray(text.length / 2) { index ->
        val offset = index * 2
        val hi = Character.digit(text[offset], 16)
        val lo = Character.digit(text[offset + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex at $offset" }
        ((hi shl 4) or lo).toByte()
    }

internal class KeycardPageSession(private val rawActivity: Any, val platform: ResetTestPlatform) {
    operator fun component1() = rawActivity as MainActivity
    operator fun component2() = platform
}

/**
 * Session side: waits for the session activity, replaces its NFC platform with the scripted stub and
 * waits for the page the entry instance's handoff opens.
 */
internal fun openKeycardPage(test: Instrumentation, expected: org.oms.signer.session.HostPage): KeycardPageSession {
    val activity = awaitSessionActivity()
    val platform = isolateCardUiNfc(test, activity)
    // A cold session process may take longer than the generic UI timeout to reach its first page.
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var page = activity.session.state.value.page
    while (SystemClock.elapsedRealtime() < deadline) {
        page = activity.session.state.value.page
        if (page == expected) return KeycardPageSession(activity, platform)
        SystemClock.sleep(200)
    }
    error("session did not open $expected: page=$page")
}


/** Session side: publishes the summary without ending; the suite's own last click must end the session. */
internal fun publishKeycardSuite(test: Instrumentation, statusFile: String, ready: String, summary: String) {
    writeSessionStatus(test, statusFile, summary)
    test.sendStatus(1, Bundle().apply {
        putString("session_checks", summary)
        putInt("pid", android.os.Process.myPid())
        putString("ready", ready)
    })
}

/**
 * Session side: publishes the summary, then leaves through the product's own end-session button so the
 * process exits the way a user ends it. A surviving process is a failure, not a pass.
 */
internal fun finishKeycardSuite(test: Instrumentation, activity: MainActivity, statusFile: String,
    ready: String, summary: String) {
    publishKeycardSuite(test, statusFile, ready, summary)
    val ui = UiActions(test)
    ui.click("退出本次使用")
    ui.await { activity.session.state.value.endConfirmation }
    ui.click(org.oms.signer.session.sessionExitCopy(activity.session.state.value).confirmLabel)
    SystemClock.sleep(15000)
    error("$ready session process survived shutdown")
}
