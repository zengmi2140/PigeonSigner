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
    private var startCase = 0
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode") ?: "navigation"
        startCase = Integer.parseInt(arguments?.getString("start_case") ?: "0")
        require(startCase in 0..6)
        start()
    }
    override fun onStart() {
        val result = Bundle()
        Thread {
            // The typed keyboard path drives every word through the real UI and takes minutes, not seconds.
            SystemClock.sleep(if (mode == "typed" || mode == "matrix") 1800000L else 60000L)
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
                val debuggable = activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
                check((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) == !debuggable)
                val startPage = activity.session.state.value.page
                check(startPage == HostPage.HOME) {
                    "unexpected start page: $startPage"
                }
                check(activity.session.state.value.wallet == null)
            }
            if (mode == "navigation") {
                // Only the public home/workbench page is drawn; never capture a seed/wallet surface.
                runOnMainSync {
                    check(activity.session.state.value.page == HostPage.HOME)
                    val view = activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    val file = java.io.File(targetContext.getExternalFilesDir(null), "host-guide.png")
                    val output = java.io.FileOutputStream(file)
                    try { bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { output.close() }
                    bitmap.recycle()
                    result.putString("public_render", file.absolutePath)
                }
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
                    result.putString("camera", "granted")
                } else {
                    click("＋ 添加钱包")
                    click("扫码导入多签配置，扫描 BSMS、UR 或带校验和的描述符")
                    var refusals = 0
                    for (attempt in 0 until 2) {
                        if (hasText("打开应用设置")) break
                        click("允许使用相机")
                        await { denyButton() != null || hasText("打开应用设置") }
                        val deny = denyButton()
                        if (deny != null) {
                            check(deny.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                            refusals++
                            await { uiAutomation.rootInActiveWindow?.packageName?.toString() == targetContext.packageName }
                        }
                    }
                    await { hasText("打开应用设置") }
                    click("打开应用设置")
                    await { uiAutomation.rootInActiveWindow?.packageName?.toString() != targetContext.packageName }
                    uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    await { hasText("打开应用设置") }
                    result.putString("camera", "runtime refusals=" + refusals + "; permanent refusal and settings round trip")
                    check(current.session.state.value.page == HostPage.HOME && current.session.state.value.wallet == null)
                    result.putString("result", "PASS: permission refusal preserves empty state on on-demand scan page; settings return retains empty state")
                    finished.set(true); finish(Activity.RESULT_OK, result); return
                }
            }
            val active = activity
            runOnMainSync { active.session.showCardTools() }
            await { !active.session.state.value.busy && active.session.state.value.page == HostPage.CARD_ACTIONS }
            val controller = AtomicReference<Any>()
            runOnMainSync { controller.set(active.session) }
            activity = rotate(active, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            val rotated = activity
            runOnMainSync { check(rotated.session === controller.get()); check(rotated.session.state.value.page == HostPage.CARD_ACTIONS) }
            activity = rotate(rotated, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            val current = activity
            if (mode == "exit" || mode == "background") {
                sendStatus(1, Bundle().apply {
                    putString("ready", mode)
                    putInt("pid", android.os.Process.myPid())
                })
                if (mode == "exit") {
                    runOnMainSync { current.session.requestEnd() }
                    click("退出")
                } else {
                    uiAutomation.injectInputEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME), true)
                    uiAutomation.injectInputEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME), true)
                }
                // The real controller must terminate this process, including instrumentation.
                SystemClock.sleep(40000)
                error("session process survived termination deadline")
            }
            runOnMainSync { current.session.backFromCardActions() }
            await { current.session.state.value.page == HostPage.HOME }
            result.putString("result", "PASS: host navigation, secure window, permissions, retained ViewModel and card-tools return")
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
    /** The activity can win focus transiently and then lose it to the settling launcher; require stability. */
    private fun returnToFront(current: MainActivity) {
        for (attempt in 0 until 12) {
            if (inFront(current)) {
                var stable = true
                for (probe in 0 until 5) {
                    SystemClock.sleep(500)
                    if (!inFront(current)) { stable = false; break }
                }
                if (stable) return
            }
            // The instrumentation launches from the app uid, which Android can demote behind the
            // launcher; the shell uid start is a privileged foreground launch and stays on top.
            raiseToFront()
            SystemClock.sleep(400)
        }
        error("activity did not return to the front")
    }
    private fun raiseToFront() {
        val output = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            uiAutomation.executeShellCommand("am start -W -n ${targetContext.packageName}/org.oms.signer.MainActivity"))
        try { while (output.read() != -1) { } } finally { output.close() }
    }
    private fun inFront(current: MainActivity): Boolean =
        uiAutomation.rootInActiveWindow?.packageName?.toString() == targetContext.packageName && current.hasWindowFocus()
    private fun rotate(activity: MainActivity, orientation: Int): MainActivity {
        try {
            uiAutomation.setRotation(if(orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                android.app.UiAutomation.ROTATION_FREEZE_90 else android.app.UiAutomation.ROTATION_FREEZE_0)
            SystemClock.sleep(500)
            check(activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            check(activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
            check(!activity.isDestroyed && activity.hasWindowFocus())
            return activity
        } finally { uiAutomation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE) }
    }
    private fun containsText(value: CharSequence?, text: String): Boolean =
        value != null && java.util.regex.Pattern.compile(text, java.util.regex.Pattern.LITERAL).matcher(value).find()
    private fun freshRoot(): AccessibilityNodeInfo? {
        // Re-applying the same test-service configuration clears UiAutomation's node cache.
        uiAutomation.serviceInfo = uiAutomation.serviceInfo
        return uiAutomation.rootInActiveWindow
    }
    private fun hasText(text: String): Boolean = findText(freshRoot(), text) != null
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
            if (root?.packageName?.toString() == targetContext.packageName) scroll(root, if (attempt < 4) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            SystemClock.sleep(150)
        }
        await { hasText(text) }
        // Compose may still be recomposing the enabled state of the target, so retry bounded.
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            var node = findText(freshRoot(), text)
            while (node != null) {
                if (node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return
                }
                node = node.parent
            }
            SystemClock.sleep(100)
        }
        error("no enabled action: $text; node=${describeNode(findText(freshRoot(), text))}")
    }
    private fun describeNode(node: AccessibilityNodeInfo?): String {
        if (node == null) return "none"
        val chain = StringBuilder("text=${node.text} desc=${node.contentDescription} clickable=${node.isClickable} enabled=${node.isEnabled} actions=${node.actionList}")
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 4) {
            chain.append(" ^ [${parent.className}] clickable=${parent.isClickable} enabled=${parent.isEnabled}")
            parent = parent.parent
            depth++
        }
        return chain.toString()
    }
    private fun scroll(node: AccessibilityNodeInfo, action: Int): Boolean {
        if (node.isScrollable && node.performAction(action)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (scroll(child, action)) return true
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
        error("host condition timed out; root=" + provider + "; tree=" + describeTree(root))
    }
    /** Bounded dump of visible semantics: which screen a timeout was actually looking at. */
    private fun describeTree(node: AccessibilityNodeInfo?): String {
        val out = StringBuilder()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.length > 4000) return
            if (node.text != null || node.contentDescription != null) {
                out.append("[").append(node.className).append(" t=").append(node.text)
                    .append(" d=").append(node.contentDescription)
                    .append(" cl=").append(node.isClickable).append(" en=").append(node.isEnabled).append("] ")
            }
            for (index in 0 until node.childCount) walk(node.getChild(index), depth + 1)
        }
        walk(node, 0)
        return out.toString()
    }
}
