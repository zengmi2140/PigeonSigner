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
 * Card initialization runs in the app's `:session` process, so its UI checks run there too.
 *
 * The instrumentation declares `android:targetProcesses="*"`. The entry-process instance starts the
 * session with the same one-use handoff the home page uses; the session-process instance then drives
 * the real pages, writes its summary for the entry instance, and ends the session (which kills the
 * process, as in production). No card command or secret crosses the boundary.
 */
internal const val CARD_INIT_STATUS = "cardinit-status.txt"

private var sessionActivity: SessionActivity? = null
private val sessionStarted = java.util.concurrent.CountDownLatch(1)
private var entryHandoff: SessionHandoff? = null

/** Registered before any activity can be created, so the session copy never misses its own activity. */
internal fun watchSessionActivities(application: Application) {
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity is SessionActivity) {
                sessionActivity = activity
                sessionStarted.countDown()
            }
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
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

/** Entry side: hands the session its one-use credential, then reports what the session instance wrote. */
internal fun runCardInitFromEntry(test: Instrumentation, model: CardModel): String {
    val status = test.targetContext.filesDir.resolve(CARD_INIT_STATUS)
    status.delete()
    val handoff = SessionHandoff(Handler(Looper.getMainLooper()), onDeath = {})
    entryHandoff = handoff
    val extras = Bundle().apply {
        putBinder(HANDOFF_BINDER, handoff)
        putInt(HANDOFF_ACTION, SessionAction.CARD_INIT.ordinal)
        putInt(HANDOFF_MODEL, cardModelCode(model))
        putInt(HANDOFF_NETWORK, AppNetwork.SIGNET.ordinal)
    }
    // Mirror the public entry: the session starts from the home activity, in the same task.
    val home = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val deadline = SystemClock.elapsedRealtime() + 10_000
    while (!home.hasWindowFocus() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
    // The session reads the acknowledged-notice preference when its controller starts. The entry instance
    // writes it directly: a second UiAutomation connection would block the session instance's checks.
    test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
        .edit().putInt(org.oms.signer.session.STARTUP_NOTICE_PREFERENCE, org.oms.signer.session.STARTUP_NOTICE_REVISION)
        .commit()
    home.startActivity(Intent(home, SessionActivity::class.java).putExtras(extras))
    val reportDeadline = SystemClock.elapsedRealtime() + 240_000
    while (SystemClock.elapsedRealtime() < reportDeadline) {
        if (status.isFile) {
            val summary = status.readText()
            if (summary.isNotBlank()) return summary
        }
        SystemClock.sleep(200)
    }
    return "FAIL: the session process did not report a card-init result"
}

/** Session side: runs the card-init pages, then reports and lets the normal end path kill the process. */
internal fun runCardInitInSession(test: Instrumentation, backup: Boolean, scenario: Int) {
    try {
        if (scenario >= 2) checkCardV016Ui(test, scenario) else checkCardInitUi(test, backup)
    } catch (failure: Throwable) {
        writeCardInitStatus(test, "FAIL: " + failure.javaClass.simpleName + ": " + failure.message)
        val writer = java.io.StringWriter()
        failure.printStackTrace(java.io.PrintWriter(writer))
        test.sendStatus(1, Bundle().apply {
            putString("cardinit_checks", "FAIL: " + failure.javaClass.simpleName)
            putString("failure", writer.toString())
            putInt("pid", android.os.Process.myPid())
        })
        SystemClock.sleep(1000)
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

/** Written before the session ends; the entry instance reads it after the process dies. */
internal fun writeCardInitStatus(test: Instrumentation, summary: String) {
    runCatching { test.targetContext.filesDir.resolve(CARD_INIT_STATUS).writeText(summary) }
}
