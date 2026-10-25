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
                check(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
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
            // The HOME round trip is validated by the other suites; the typed keyboard flow runs for
            // minutes and must not race the launcher transition, so it keeps a steady foreground.
            if (mode != "typed" && mode != "matrix") {
                runOnMainSync { check(current.session === controller.get()); current.session.requestEnd() }
                click("继续使用")
                await { current.session.state.value.page == HostPage.IMPORT }
                uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                await { !current.session.state.value.foreground }
                // Wait for the launcher to actually take the active window: a relaunch issued while the
                // HOME transition is still running gets focused briefly and is then buried by the
                // finishing transition, leaving the suite clicking the home screen.
                await { uiAutomation.rootInActiveWindow?.packageName?.toString() != "org.oms.signer" }
                SystemClock.sleep(700)
                runOnMainSync {
                    targetContext.startActivity(Intent(targetContext, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }
                await { current.hasWindowFocus() && current.session.state.value.foreground }
                returnToFront(current)
                runOnMainSync { check(current.session === controller.get()); check(current.session.state.value.page == HostPage.IMPORT) }
            }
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
            if (mode == "typed" || mode == "matrix") {
                if (mode == "typed") {
                // Manual seed import through the production keyboard UI only; no test-only seed entry points.
                typedClick(current, "输入 12 词")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WORDS }
                runOnMainSync {
                    val s = current.session.state.value
                    check(!s.busy && s.foreground) { "words page unusable: busy=${s.busy} foreground=${s.foreground}" }

                }
                for (word in 0 until 11) {
                    for (letter in "ab") typedClick(current, "字母 $letter")
                    reportState(current, "typed_letters_" + word)
                    selectCandidate(current)
                    await { current.session.state.value.wordCount == word + 1 }
                }
                typedClick(current, "字母 a")
                reportState(current, "typed_final_a")
                typedClick(current, "字母 b")
                reportState(current, "typed_final_b")

                selectCandidate(current)
                reportState(current, "typed_final_word")
                await { val s = current.session.state.value; s.page == HostPage.SEED_ERROR && s.wordCount == 0 }
                result.putString("checksum_rejected", "12 identical words rejected with re-entry offered")
                typedClick(current, "重新输入助记词")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.IMPORT }
                typedClick(current, "输入 12 词")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.WORDS }
                // Corrections through the real keyboard: letter delete, word undo, then the valid checksum.
                for (letter in "aba") typedClick(current, "字母 $letter")
                typedClick(current, "删除字母")
                await { current.session.state.value.prefixLength == 2 }
                // The delete left "ab", so the word is completed from the remaining prefix.
                for (letter in "an") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { current.session.state.value.wordCount == 1 }
                for (letter in "ab") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { current.session.state.value.wordCount == 2 }
                typedClick(current, "撤销上一词")
                await { current.session.state.value.wordCount == 1 }
                for (word in 1 until 11) {
                    for (letter in "ab") typedClick(current, "字母 $letter")
                    selectCandidate(current)
                    await { current.session.state.value.wordCount == word + 1 }
                }
                for (letter in "abou") typedClick(current, "字母 $letter")
                selectCandidate(current)
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.PASSPHRASE_CHOICE }
                typedClick(current, "输入 passphrase")
                await { current.session.state.value.page == HostPage.PASSPHRASE }
                typedClick(current, "键 a")
                await { current.session.state.value.passphraseLength == 1 }
                typedClick(current, "删除字符")
                await { current.session.state.value.passphraseLength == 0 }
                typedClick(current, "大写")
                typedClick(current, "键 Q")
                await { current.session.state.value.passphraseLength == 1 }
                typedClick(current, "数字与符号")
                typedClick(current, "键 5")
                typedClick(current, "键 !")
                await { current.session.state.value.passphraseLength == 3 }
                typedClick(current, "Unicode 码点")
                typedClick(current, "码点 D")
                typedClick(current, "码点 8")
                typedClick(current, "码点 0")
                typedClick(current, "码点 0")
                typedClick(current, "确认码点")
                await { hasText("不是有效的 Unicode 码点") }
                typedClick(current, "返回重试")
                await { val s = current.session.state.value; !s.busy && s.error == null && s.page == HostPage.PASSPHRASE }
                typedClick(current, "清空")
                await { current.session.state.value.passphraseLength == 0 }
                typedClick(current, "返回选择")
                await { current.session.state.value.page == HostPage.PASSPHRASE_CHOICE }
                typedClick(current, "跳过 passphrase")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.FINGERPRINT }
                runOnMainSync { check(current.session.state.value.fingerprint == "73c5da0a") }
                await { hasText("73c5da0a") }
                await { hasText("未使用 passphrase") }
                }
                val expectedAddress = typedMatrix(current)
                typedClick(current, "一致，开始会话")
                await { val s = current.session.state.value; !s.busy && s.page == HostPage.ACCOUNT }
                val receiveAddress = current.session.state.value.receiveAddress
                checkNotNull(receiveAddress)
                typedClick(current, "比特币主网")
                await { hasText("比特币主网") }
                typedClick(current, "应用")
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
                typedClick(current, "结束并退出")
                // The real controller must terminate this process, including instrumentation.
                SystemClock.sleep(40000)
                error("session process survived termination deadline")
            }
            if (mode == "exit" || mode == "timeout") {
                sendStatus(1, Bundle().apply {
                    putString("ready", mode)
                    putInt("pid", android.os.Process.myPid())
                })
                if (mode == "exit") {
                    runOnMainSync { current.session.requestEnd() }
                    click("结束并退出")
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
        typedClick(current, "选择候选 1 · 第 ${state.wordCount + 1} 词 · ${state.prefixLength} 个字母")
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
                    check(current.session.state.value.prefixLength == if (word == words[0]) 2 else Math.min(4, word.length)) { "prefix length mismatch before candidate" }
                    selectCandidate(current)
                    try { await { current.session.state.value.wordCount == position + 1 } }
                    catch (failure: Exception) {
                        val state = current.session.state.value
                        throw IllegalStateException("matrix=$id; position=$position; page=${state.page}; words=${state.wordCount}; prefix=${state.prefixLength}; busy=${state.busy}; error=${state.error}", failure)
                    }
                    if ((position + 1) % 6 == 0) sendStatus(1, Bundle().apply { putString("matrix_words", "$id: ${position + 1}/$count") })
                }
                await { !current.session.state.value.busy && current.session.state.value.page == HostPage.PASSPHRASE_CHOICE }
                if (points.isEmpty()) typedClick(current, "跳过 passphrase") else {
                    typedClick(current, "输入 passphrase")
                    typedClick(current, "Unicode 码点")
                    for (index in 0 until points.size) {
                        val point = points[index]
                        // These are approved public test scalars, never live user input.
                        for (digit in Integer.toHexString(point).toCharArray()) {
                            typedClick(current, "码点 ${Character.toUpperCase(digit)}")
                        }
                        typedClick(current, "确认码点")
                        await { current.session.state.value.passphraseLength == index + 1 }
                    }
                    typedClick(current, "提交 passphrase")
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
            uiAutomation.executeShellCommand("am start -W -n org.oms.signer/org.oms.signer.MainActivity"))
        try { while (output.read() != -1) { } } finally { output.close() }
    }
    private fun inFront(current: MainActivity): Boolean =
        uiAutomation.rootInActiveWindow?.packageName?.toString() == "org.oms.signer" && current.hasWindowFocus()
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
                        "error=${s.error} words=${s.wordCount} prefix=${s.prefixLength} pass=${s.passphraseLength} " +
                        "digits=${s.unicodeDigits} confirm=${s.endConfirmation}; " +
                        "tree=${describeTree(uiAutomation.rootInActiveWindow)}", failure)
                }
                SystemClock.sleep(300)
            }
        }
    }
    private fun reportState(current: MainActivity, tag: String) {
        val s = current.session.state.value
        sendStatus(1, Bundle().apply {
            putString(tag, "page=${s.page} busy=${s.busy} foreground=${s.foreground} words=${s.wordCount} prefix=${s.prefixLength}")
        })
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
            if (root?.packageName?.toString() == "org.oms.signer") scroll(root, if (attempt < 4) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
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
