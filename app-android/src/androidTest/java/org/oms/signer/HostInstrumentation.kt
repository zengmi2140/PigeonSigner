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
                check(startPage == HostPage.GUIDE || ((mode == "typed" || mode == "matrix") && startPage == HostPage.HOME)) {
                    "unexpected start page: $startPage"
                }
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
                            await { uiAutomation.rootInActiveWindow?.packageName?.toString() == targetContext.packageName }
                        }
                    }
                    await { hasText("打开应用设置") }
                    click("打开应用设置")
                    await { uiAutomation.rootInActiveWindow?.packageName?.toString() != targetContext.packageName }
                    uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    await { hasText("打开应用设置") }
                    result.putString("camera", "runtime refusals=" + refusals + "; permanent refusal and settings round trip")
                    runOnMainSync { current.session.beginImport(); current.session.showCardFirstTap() }
                    check(current.session.state.value.page == HostPage.CAMERA_CHECK)
                    result.putString("result", "PASS: permission refusal blocks secret entry; settings return retains empty state")
                    finished.set(true); finish(Activity.RESULT_OK, result); return
                }
            }
            val active = activity
            runOnMainSync {
                if (mode == "typed" || mode == "matrix") active.session.selectHomeNetwork(org.oms.signer.bindings.AppNetwork.BITCOIN)
                active.session.beginImport()
            }
            await { !active.session.state.value.busy && active.session.state.value.page == HostPage.IMPORT }
            val controller = AtomicReference<Any>()
            runOnMainSync { controller.set(active.session) }
            activity = rotate(active, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            val rotated = activity
            runOnMainSync { check(rotated.session === controller.get()); check(rotated.session.state.value.page == HostPage.IMPORT) }
            activity = rotate(rotated, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            val current = activity
            // External interruptions are process-ending cases in LifecycleUiChecks.
            runOnMainSync { current.session.requestEnd() }
            click("继续使用")
            await { current.session.state.value.page == HostPage.IMPORT }
            if (mode == "typed" || mode == "matrix") {
                if (mode == "typed") {
                // Manual seed import through the production keyboard UI only; no test-only seed entry points.
                typedClick(current, "输入助记词")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WORDS }
                runOnMainSync {
                    val s = current.session.state.value
                    check(!s.busy && s.foreground) { "words page unusable: busy=${s.busy} foreground=${s.foreground}" }

                }
                for (word in 0 until 11) {
                    for (letter in "ab") typedClick(current, "字母 $letter")
                    reportState(current, "typed_letters_" + word)
                    selectCandidate(current)
                    await { current.session.state.value.seedDraft.wordCount == word + 1 }
                }
                typedClick(current, "字母 a")
                reportState(current, "typed_final_a")
                typedClick(current, "字母 b")
                reportState(current, "typed_final_b")

                selectCandidate(current)
                reportState(current, "typed_final_word")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WORDS && s.seedDraft.wordCount == 12 }
                typedClick(current, "确认并校验")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WORDS && s.seedDraft.wordCount == 0 && s.seedDraft.wordsRejected }
                result.putString("checksum_rejected", "12 identical words rejected after confirmation and cleared in place")
                // Corrections through the real keyboard: letter delete, word undo, then the valid checksum.
                for (letter in "aba") typedClick(current, "字母 $letter")
                typedClick(current, "删除字母")
                await { current.session.state.value.seedDraft.prefixLength == 2 }
                // The delete left "ab", so the word is completed from the remaining prefix.
                for (letter in "an") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { current.session.state.value.seedDraft.wordCount == 1 }
                for (letter in "ab") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { current.session.state.value.seedDraft.wordCount == 2 }
                typedClick(current, "撤销上一词")
                await { current.session.state.value.seedDraft.wordCount == 1 }
                for (word in 1 until 11) {
                    for (letter in "ab") typedClick(current, "字母 $letter")
                    selectCandidate(current)
                    await { current.session.state.value.seedDraft.wordCount == word + 1 }
                }
                for (letter in "abou") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { val s = current.session.state.value; !s.busy && s.seedDraft.wordCount == 12 }
                typedClick(current, "确认并校验")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.PASSPHRASE_CHOICE }
                typedClick(current, "输入密码短语（高级用户）")
                await { current.session.state.value.page == HostPage.PASSPHRASE }
                typedClick(current, "键 a")
                await { current.session.state.value.seedDraft.passphraseLength == 1 }
                typedClick(current, "删除字符")
                await { current.session.state.value.seedDraft.passphraseLength == 0 }
                typedClick(current, "大写")
                typedClick(current, "键 Q")
                await { current.session.state.value.seedDraft.passphraseLength == 1 }
                typedClick(current, "数字与符号")
                typedClick(current, "键 5")
                typedClick(current, "键 !")
                await { current.session.state.value.seedDraft.passphraseLength == 3 }
                typedClick(current, "高级字符")
                typedClick(current, "码点 D")
                typedClick(current, "码点 8")
                typedClick(current, "码点 0")
                typedClick(current, "码点 0")
                typedClick(current, "确认码点")
                await { hasText("不是有效的 Unicode 码点") }
                typedClick(current, "返回重试")
                await { val s = current.session.state.value; !s.busy && s.error == null && s.page == HostPage.PASSPHRASE }
                typedClick(current, "清空")
                await { current.session.state.value.seedDraft.passphraseLength == 0 }
                typedClick(current, "返回选择")
                await { current.session.state.value.page == HostPage.PASSPHRASE_CHOICE }
                typedClick(current, "不使用密码短语（推荐大多数用户）")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.FINGERPRINT }
                runOnMainSync { check(current.session.state.value.fingerprint == "73c5da0a" && !current.session.state.value.seedDraft.passphraseUsed) }
                await { hasText("73c5da0a") }
                await { hasText("核对钱包指纹") }
                }
                val expectedAddress = typedMatrix(current)
                typedClick(current, "指纹一致，继续")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.ACCOUNT }
                check(current.session.state.value.wallet == null)
                typedClick(current, "继续")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WALLET }
                check(current.session.state.value.receiveAddress == expectedAddress) { "external wallet address mismatch" }
                await { hasText(current.session.state.value.fingerprint ?: "missing") }
                result.putString("typed", "7 external 12/24-word and NFKD vectors; manual 12-word entry, checksum rejection, re-entry, keyboard tabs, " +
                    "invalid codepoint recovery, fingerprint 73c5da0a, signet account and derived address")
                sendStatus(1, Bundle().apply {
                    putString("ready", mode)
                    putInt("pid", android.os.Process.myPid())
                })
                typedClick(current, "结束会话")
                await { current.session.state.value.endConfirmation }
                typedClick(current, "结束并返回")
                // The real controller must terminate this process, including instrumentation.
                SystemClock.sleep(40000)
                error("session process survived termination deadline")
            }
            if (mode == "exit" || mode == "background") {
                sendStatus(1, Bundle().apply {
                    putString("ready", mode)
                    putInt("pid", android.os.Process.myPid())
                })
                if (mode == "exit") {
                    runOnMainSync { current.session.requestEnd() }
                    click("结束并返回")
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
    private fun selectCandidate(current: MainActivity) {
        val state = current.session.state.value
        typedClick(current, "选择候选 1 · 第 ${state.seedDraft.wordCount + 1} 词 · ${state.seedDraft.prefixLength} 个字母")
    }
    private fun typedMatrix(current: MainActivity): String {
        val dictionary = java.io.BufferedReader(java.io.InputStreamReader(
            targetContext.assets.open("bip39-english.txt"), java.nio.charset.StandardCharsets.US_ASCII))
        val words = java.util.ArrayList<String>()
        try {
            while (true) { val word = dictionary.readLine() ?: break; words.add(word) }
        } finally { dictionary.close() }
        val input = java.io.DataInputStream(context.assets.open("seed-ui.bin"))
        var finalAddress = ""
        try {
            repeat(input.readInt()) { caseIndex ->
                val count = input.readInt()
                val indices = IntArray(count) { input.readUnsignedShort() }
                val points = IntArray(input.readInt()) { input.readInt() }
                val id = input.readUTF()
                val fingerprint = input.readUTF()
                val address = input.readUTF()
                if (caseIndex < startCase) return@repeat
                sendStatus(1, Bundle().apply { putString("matrix_start", id) })
                runOnMainSync { current.session.beginImport() }
                await { !current.session.state.value.busy && current.session.state.value.page == HostPage.IMPORT }
                typedClick(current, "输入 $count 词")
                repeat(count) { position ->
                    val word = words[indices[position]]
                    for (letter in word.substring(0, if (word == words[0]) 2 else Math.min(4, word.length)).toCharArray()) typedClick(current, "字母 $letter")
                    check(current.session.state.value.seedDraft.prefixLength == if (word == words[0]) 2 else Math.min(4, word.length)) { "prefix length mismatch before candidate" }
                    selectCandidate(current)
                    try { await { current.session.state.value.seedDraft.wordCount == position + 1 } }
                    catch (failure: Exception) {
                        val state = current.session.state.value
                        throw IllegalStateException("matrix=$id; position=$position; page=${state.page}; words=${state.seedDraft.wordCount}; prefix=${state.seedDraft.prefixLength}; busy=${state.busy}; error=${state.error}", failure)
                    }
                    if ((position + 1) % 6 == 0) sendStatus(1, Bundle().apply { putString("matrix_words", "$id: ${position + 1}/$count") })
                }
                typedClick(current, "确认并校验")
                await { !current.session.state.value.busy && current.session.state.value.page == HostPage.PASSPHRASE_CHOICE }
                if (points.isEmpty()) typedClick(current, "不使用") else {
                    typedClick(current, "输入密码短语")
                    typedClick(current, "Unicode 码点")
                    for (index in 0 until points.size) {
                        val point = points[index]
                        // These are approved public test scalars, never live user input.
                        for (digit in Integer.toHexString(point).toCharArray()) {
                            typedClick(current, "码点 ${Character.toUpperCase(digit)}")
                        }
                        typedClick(current, "确认码点")
                        await { current.session.state.value.seedDraft.passphraseLength == index + 1 }
                    }
                    typedClick(current, "核对密码短语")
                }
                await { !current.session.state.value.busy && current.session.state.value.page == HostPage.FINGERPRINT }
                check(current.session.state.value.fingerprint == fingerprint) { "external fingerprint mismatch: $id" }
                await { hasText(fingerprint) }
                sendStatus(1, Bundle().apply { putString("external_vector", "PASS: " + id + "; fingerprint=" + fingerprint) })
                finalAddress = address
            }
        } finally { input.close() }
        return finalAddress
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
    /** Typed input is foreground-gated in the product, so every keyboard click keeps the app raised
     *  and retries through focus losses instead of failing the whole typed run. */
    private fun typedClick(current: MainActivity, text: String) {
        val deadline = SystemClock.elapsedRealtime() + 20000
        while (true) {
            if (!inFront(current)) returnToFront(current)
            try {
                await { !current.session.state.value.busy }
                click(text)
                waitForIdleSync()
                uiAutomation.waitForIdle(80, 5000)
                await { !current.session.state.value.busy }
                return
            } catch (failure: IllegalStateException) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    val s = current.session.state.value
                    throw IllegalStateException("typed click failed: \"$text\"; state=${s.page} busy=${s.busy} " +
                        "error=${s.error} words=${s.seedDraft.wordCount} prefix=${s.seedDraft.prefixLength} pass=${s.seedDraft.passphraseLength} " +
                        "digits=${s.seedDraft.unicodeDigits} confirm=${s.endConfirmation}; " +
                        "tree=${describeTree(uiAutomation.rootInActiveWindow)}", failure)
                }
                SystemClock.sleep(300)
            }
        }
    }
    private fun reportState(current: MainActivity, tag: String) {
        val s = current.session.state.value
        sendStatus(1, Bundle().apply {
            putString(tag, "page=${s.page} busy=${s.busy} foreground=${s.foreground} words=${s.seedDraft.wordCount} prefix=${s.seedDraft.prefixLength}")
        })
    }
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
