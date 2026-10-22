package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.session.HostPage
import java.util.concurrent.atomic.AtomicReference

open class HostInstrumentation : Instrumentation() {
    private var mode = "navigation"
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode") ?: "navigation"
        start()
    }
    override fun onStart() {
        val result = Bundle()
        Thread {
            SystemClock.sleep(60000)
            if (!finished.get()) {
                val trace = StringBuilder()
                for ((thread, stack) in Thread.getAllStackTraces()) {
                    if (containsText(thread.name, "Instr:")) {
                        trace.append(thread.name).append("\n")
                        for (frame in stack) trace.append(frame.toString()).append("\n")
                    }
                }
                finish(Activity.RESULT_CANCELED, Bundle().apply { putString("failure", "host watchdog: " + trace) })
            }
        }.apply { isDaemon = true; start() }
        try {
            sendStatus(1, Bundle().apply { putString("stage", "connect automation") })
            val service = uiAutomation.serviceInfo
            service.flags = service.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            uiAutomation.serviceInfo = service
            sendStatus(1, Bundle().apply { putString("stage", "launch activity") })
            var activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            sendStatus(1, Bundle().apply { putString("stage", "await activity focus") })
            await { activity.hasWindowFocus() }
            runOnMainSync {
                check(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                check(activity.session.state.value.page == HostPage.GUIDE)
                check(activity.session.state.value.wallet == null)
            }
            if (mode == "navigation") {
                // Only the public deployment page is drawn; never capture a seed/wallet surface.
                runOnMainSync {
                    check(activity.session.state.value.page == HostPage.GUIDE)
                    val view = activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    val file = java.io.File(targetContext.getExternalFilesDir(null), "host-guide.png")
                    val output = java.io.FileOutputStream(file)
                    try { bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { output.close() }
                    bitmap.recycle()
                    result.putString("public_render", file.absolutePath)
                }
                click("开始相机检查")
                val initial = activity
                val retained = AtomicReference<Any>()
                runOnMainSync { retained.set(initial.session) }
                activity = rotate(activity, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                val rotated = activity
                runOnMainSync { check(rotated.session === retained.get()) }
                activity = rotate(activity, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                val current = activity
                runOnMainSync { check(current.session === retained.get()) }
                val granted = targetContext.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (granted) {
                    await { hasText("相机预览已开启") }
                    result.putString("camera", "streaming")
                } else {
                    var refusals = 0
                    for (attempt in 0 until 2) {
                        if (hasText("打开应用设置")) break
                        click("允许使用相机")
                        await { denyButton() != null || hasText("打开应用设置") }
                        val deny = denyButton()
                        if (deny != null) {
                            check(deny.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                            refusals++
                            await { uiAutomation.rootInActiveWindow?.packageName?.toString() == "org.oms.signer" }
                        }
                    }
                    await { hasText("打开应用设置") }
                    click("打开应用设置")
                    await { uiAutomation.rootInActiveWindow?.packageName?.toString() != "org.oms.signer" }
                    uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    await { hasText("打开应用设置") }
                    result.putString("camera", "runtime refusals=" + refusals + "; permanent refusal and settings round trip")
                }
            }
            val active = activity
            runOnMainSync { active.session.beginImport() }
            await { !active.session.state.value.busy && active.session.state.value.page == HostPage.IMPORT }
            val controller = AtomicReference<Any>()
            runOnMainSync { controller.set(active.session) }
            activity = rotate(active, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            val rotated = activity
            runOnMainSync { check(rotated.session === controller.get()); check(rotated.session.state.value.page == HostPage.IMPORT) }
            activity = rotate(rotated, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            val current = activity
            runOnMainSync { check(current.session === controller.get()); current.session.requestEnd() }
            click("继续当前会话")
            await { current.session.state.value.page == HostPage.IMPORT }
            uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            await { !current.session.state.value.foreground }
            runOnMainSync {
                targetContext.startActivity(Intent(targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            await { current.hasWindowFocus() && current.session.state.value.foreground }
            runOnMainSync { check(current.session === controller.get()); check(current.session.state.value.page == HostPage.IMPORT) }
            if (mode == "lock") {
                val keyguard = targetContext.getSystemService(android.app.KeyguardManager::class.java)
                check(!keyguard.isDeviceSecure) { "secure lock requires owner-assisted unlock; not attempted" }
                shellKey(KeyEvent.KEYCODE_SLEEP)
                await { !current.session.state.value.foreground }
                shellKey(KeyEvent.KEYCODE_WAKEUP)
                runOnMainSync { keyguard.requestDismissKeyguard(current, null) }
                await { current.hasWindowFocus() && current.session.state.value.foreground }
                runOnMainSync { check(current.session === controller.get()); check(current.session.state.value.page == HostPage.IMPORT) }
                result.putString("lock", "screen off/on; nonsecure keyguard dismissed by system; same session")
            }
            if (mode == "exit" || mode == "timeout") {
                sendStatus(1, Bundle().apply {
                    putString("ready", mode)
                    putInt("pid", android.os.Process.myPid())
                })
                if (mode == "exit") {
                    runOnMainSync { current.session.requestEnd() }
                    click("结束会话并退出")
                } else {
                    uiAutomation.injectInputEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME), true)
                    uiAutomation.injectInputEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME), true)
                }
                // The real controller must terminate this process, including instrumentation.
                SystemClock.sleep(40000)
                error("session process survived termination deadline")
            }
            runOnMainSync { current.session.cancelEmptyImport() }
            await { current.session.state.value.page == HostPage.HOME }
            result.putString("result", "PASS: host navigation, secure window, permissions, retained ViewModel and empty-import cancellation")
            finished.set(true)
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            val writer = java.io.StringWriter()
            failure.printStackTrace(java.io.PrintWriter(writer))
            result.putString("failure", writer.toString())
            result.putString("result", "FAIL: host " + failure.javaClass.simpleName)
            finished.set(true)
            finish(Activity.RESULT_CANCELED, result)
        }
    }
    private fun shellKey(code: Int) {
        val input = android.os.ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand("input keyevent " + code))
        try { while (input.read() != -1) { } } finally { input.close() }
    }
    private fun rotate(activity: MainActivity, orientation: Int): MainActivity {
        val monitor = addMonitor(MainActivity::class.java.name, null, false)
        try {
            runOnMainSync { activity.requestedOrientation = orientation }
            val next = monitor.waitForActivityWithTimeout(10000) as? MainActivity ?: error("rotation did not recreate Activity")
            await { next.hasWindowFocus() }
            return next
        } finally { removeMonitor(monitor) }
    }
    private fun containsText(value: CharSequence?, text: String): Boolean =
        value != null && java.util.regex.Pattern.compile(text, java.util.regex.Pattern.LITERAL).matcher(value).find()
    private fun hasText(text: String): Boolean = findText(uiAutomation.rootInActiveWindow, text) != null
    private fun findText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (containsText(node.text, text) || containsText(node.contentDescription, text)) return node
        for (index in 0 until node.childCount) {
            val found = findText(node.getChild(index), text)
            if (found != null) return found
        }
        return null
    }
    private fun denyButton(): AccessibilityNodeInfo? {
        val root = uiAutomation.rootInActiveWindow ?: return null
        val provider = root.packageName?.toString() ?: return null
        if (provider != "com.android.permissioncontroller" && provider != "com.google.android.permissioncontroller") return null
        return findResource(root, "id/permission_deny_button")
            ?: findResource(root, "id/permission_deny_and_dont_ask_again_button")
    }
    private fun findResource(node: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        if (node.viewIdResourceName?.let { java.util.regex.Pattern.compile("^[^:]+:" + java.util.regex.Pattern.quote(id) + "$").matcher(it).matches() } == true) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findResource(child, id)
            if (found != null) return found
        }
        return null
    }
    private fun click(text: String) {
        for (attempt in 0 until 8) {
            if (hasText(text)) break
            val root = uiAutomation.rootInActiveWindow
            if (root?.packageName?.toString() == "org.oms.signer") scrollForward(root)
            SystemClock.sleep(150)
        }
        await { hasText(text) }
        var node = findText(uiAutomation.rootInActiveWindow, text)
        while (node != null) {
            if (node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            node = node.parent
        }
        error("no enabled action: $text")
    }
    private fun scrollForward(node: AccessibilityNodeInfo): Boolean {
        if (node.isScrollable && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (scrollForward(child)) return true
        }
        return false
    }
    private fun describePermission(node: AccessibilityNodeInfo): String {
        val out = StringBuilder()
        out.append(node.viewIdResourceName).append(" | ").append(node.text).append("\n")
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            out.append(describePermission(child))
        }
        return out.toString()
    }
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        val root = uiAutomation.rootInActiveWindow
        val provider = root?.packageName?.toString()
        if (root != null && (provider == "com.android.permissioncontroller" || provider == "com.google.android.permissioncontroller")) {
            sendStatus(2, Bundle().apply { putString("permission_nodes", describePermission(root)) })
        }
        error("host condition timed out; root=" + provider)
    }
}
