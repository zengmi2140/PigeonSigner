package org.oms.signer

import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import java.io.File

/** Opt-in screenshots of public UI fixtures only, confined to the test APK. */
internal object UiSnapshots {
    var enabled = false

    /** java.util.regex, not kotlin.text.Regex: the shrunken release app keeps the platform class only. */
    fun safeName(name: String): String =
        java.util.regex.Pattern.compile("[^a-zA-Z0-9_-]").matcher(name).replaceAll("_")

    fun state(test: Instrumentation, activity: MainActivity, value: org.oms.signer.session.HostState, name: String, inspect: () -> Unit = {}) {
        if (!enabled) return
        val host = activity.session
        val field = host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = field.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
        val original = state.value
        try {
            test.runOnMainSync { state.value = value }
            test.waitForIdleSync()
            SystemClock.sleep(250)
            inspect()
            if (test.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                capture(test, name)
            }
        } finally { test.runOnMainSync { state.value = original } }
    }
    fun capture(test: Instrumentation, name: String) {
        if (!enabled) return
        check(test.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        // java.util.regex, not kotlin.text.Regex: the shrunken release app keeps the platform class only.
        check(java.util.regex.Pattern.matches("[a-zA-Z0-9_-]+", name))
        test.waitForIdleSync()
        SystemClock.sleep(250)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            val directory = File(checkNotNull(test.targetContext.externalCacheDir), "ui-snapshots")
            check(directory.isDirectory || directory.mkdirs())
            // try/finally close, not kotlin .use{}: the shrunken release app does not keep kotlin.io.CloseableKt.
            val output = File(directory, "$name.png").outputStream()
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { output.close() }
        } finally { bitmap.recycle() }
        test.sendStatus(1, Bundle().apply { putString("ui_snapshot", name) })
    }
}
