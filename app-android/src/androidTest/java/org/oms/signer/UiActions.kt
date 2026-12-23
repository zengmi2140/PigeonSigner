package org.oms.signer

import android.app.Instrumentation
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityNodeInfo
import android.view.MotionEvent
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import org.oms.signer.i18n.AppLanguages

/** UI synchronization shared by independent review and signing acceptance. */
private val reviewSlider get() = org.oms.signer.i18n.CardText.get(R.string.review_slide_to_sign)

class UiActions(private val test: Instrumentation) {
    fun string(@StringRes id: Int, vararg args: Any): String {
        val context = AppLanguages.wrap(test.targetContext)
        return if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    }

    fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        AppLanguages.wrap(test.targetContext).resources.getQuantityString(id, count, *args)

    fun find(node: AccessibilityNodeInfo?, @StringRes id: Int, vararg args: Any) = find(node, string(id, *args))
    fun clickTag(tag: String, @StringRes id: Int) = clickTag(tag, string(id))
    fun centeredTitle(@StringRes id: Int) = centeredTitle(string(id))
    fun onScreen(@StringRes id: Int, vararg args: Any) = onScreen(string(id, *args))
    fun scrollToBottom(@StringRes id: Int) = scrollToBottom(string(id))
    fun seek(@StringRes id: Int, vararg args: Any) = seek(string(id, *args))
    fun hasEnabledAction(@StringRes id: Int, vararg args: Any) = hasEnabledAction(string(id, *args))
    fun click(@StringRes id: Int, vararg args: Any) = click(string(id, *args))

    fun candidate(ordinal: Int, position: Int, letters: Int) =
        quantity(R.plurals.card_init_candidate, letters, ordinal, position, letters)

    fun cardProgress(step: Int, @StringRes title: Int, @StringRes second: Int, @StringRes third: Int): String {
        val separator = string(R.string.common_list_separator)
        val steps = string(R.string.common_identify) + separator + string(second) + separator + string(third)
        return string(R.string.card_access_steps, string(title), step, 3, steps)
    }

    fun initProgress(step: Int) = cardProgress(
        step, R.string.card_access_setup_progress, R.string.card_access_prepare, R.string.card_access_write,
    )

    private fun root(): AccessibilityNodeInfo? {
        test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        return test.uiAutomation.rootInActiveWindow
    }
    fun await(condition:()->Boolean) {
        val deadline=SystemClock.elapsedRealtime()+15000
        while(true) {
            test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
            if(condition())return
            check(SystemClock.elapsedRealtime()<deadline){"review UI timeout"}
            SystemClock.sleep(80)
        }
    }
    fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text))return node
        for(i in 0 until node.childCount){val found=find(node.getChild(i),text);if(found!=null)return found}
        return null
    }
    private fun tagged(node: AccessibilityNodeInfo?, tag: String, expected: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && node.viewIdResourceName == tag && find(node, expected) != null) return node
        for (index in 0 until node.childCount) tagged(node.getChild(index), tag, expected)?.let { return it }
        return null
    }

    fun awaitTagEnabled(tag: String, expected: String, enabled: Boolean) {
        seek(expected)
        await { tagged(root(), tag, expected)?.isEnabled == enabled }
    }

    fun clickTag(tag: String, expected: String) {
        seek(expected)
        await { tagged(root(), tag, expected) != null }
        // Wait out the product action cooldown, then re-read the current node.
        SystemClock.sleep(380)
        val node = checkNotNull(tagged(root(), tag, expected))
        check(find(node, expected) != null) { "unexpected copy on $tag" }
        check(node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "cannot click $tag" }
        test.waitForIdleSync()
    }

    fun onScreen(text:String):android.graphics.Rect {
        val rootNode=checkNotNull(root())
        val node=checkNotNull(find(rootNode,text)){"not visible without scrolling: $text"}
        val bounds=android.graphics.Rect();node.getBoundsInScreen(bounds)
        val window=android.graphics.Rect();rootNode.getBoundsInScreen(window)
        check(!bounds.isEmpty && window.contains(bounds)){"partly outside the window: $text"}
        return bounds
    }
    fun centeredTitle(text:String) {
        val bounds=onScreen(text)
        val window=android.graphics.Rect()
        checkNotNull(root()).getBoundsInScreen(window)
        check(kotlin.math.abs(bounds.centerX()-window.centerX())<=3){"page title is not centered: $text"}
        val back=onScreen(R.string.common_back)
        check(!android.graphics.Rect.intersects(bounds,back)){"page title overlaps the back button: $text"}
    }
    fun scroll(node:AccessibilityNodeInfo?,action:Int):Boolean {
        if(node==null)return false
        if(node.isScrollable && node.performAction(action))return true
        for(i in 0 until node.childCount)if(scroll(node.getChild(i),action))return true
        return false
    }
    /** Visible text of the current screen; scrolling changes it, a swallowed gesture does not. */
    private fun signature(node:AccessibilityNodeInfo?):String {
        val text=StringBuilder()
        fun walk(current:AccessibilityNodeInfo?) {
            if(current==null)return
            if(current.isVisibleToUser){text.append(current.text).append(current.contentDescription)}
            for(i in 0 until current.childCount)walk(current.getChild(i))
        }
        walk(node)
        return text.toString()
    }
    fun scrollToBottom(confirmText: String = reviewSlider) {
        val metrics=DisplayMetrics()
        @Suppress("DEPRECATION")
        test.targetContext.getSystemService(android.view.WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        var swipes=0
        // Small emulator screens need more swipes than a phone; the gate itself is unchanged.
        while(swipes++<60) {
            test.waitForIdleSync()
            val windowRoot=root()
            var action=find(windowRoot,confirmText)
            while(confirmText != reviewSlider && action!=null && !action.isClickable)action=action.parent
            if(action?.isEnabled==true)return
            val before=signature(windowRoot)
            if (scroll(windowRoot, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                SystemClock.sleep(180)
                // A scrollable can accept the action without moving; only real movement counts.
                if (signature(root())!=before) continue
            }
            val x=metrics.widthPixels/2f
            val fromY=metrics.heightPixels*if(swipes%2==0).78f else .58f
            val toY=metrics.heightPixels*.22f
            val downTime=SystemClock.uptimeMillis()
            fun inject(eventTime:Long,kind:Int,y:Float) {
                val event=MotionEvent.obtain(downTime,eventTime,kind,x,y,0)
                try{check(test.uiAutomation.injectInputEvent(event,true)){"review swipe was rejected"}}
                finally{event.recycle()}
            }
            inject(downTime,MotionEvent.ACTION_DOWN,fromY)
            repeat(8){index->
                val fraction=(index+1)/8f
                inject(downTime+(index+1)*8L,MotionEvent.ACTION_MOVE,fromY+(toY-fromY)*fraction)
            }
            inject(downTime+80L,MotionEvent.ACTION_UP,toY)
            SystemClock.sleep(240)
        }
        error("review body did not reach its end; confirm=${find(root(),confirmText)?.parent?.isEnabled}")
    }
    fun dragReviewSlider(fraction: Float = 1f, whileHeld: () -> Unit = {}) {
        val bounds = onScreen(reviewSlider)
        val density = test.targetContext.resources.displayMetrics.density
        val startX = bounds.left + 28f * density
        val endX = startX + (bounds.right - 2f - startX) * fraction
        val y = bounds.centerY().toFloat()
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            try { check(test.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, startX)
        if (fraction > 0) repeat(12) { index ->
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * (index + 1) / 12f)
        }
        try { whileHeld() } finally { send(MotionEvent.ACTION_UP, endX) }
        test.waitForIdleSync()
    }

    fun acknowledgeStartup() {
        test.waitForIdleSync()
        val context = AppLanguages.wrap(test.targetContext)
        val title = context.getString(R.string.help_startup_title)
        val action = context.getString(R.string.help_startup_acknowledge)
        if (find(root(), title) == null) return
        seek(title)
        scrollToBottom(action)
        clickTag("startup_notice_acknowledge", action)
        await { find(root(), title) == null }
    }
    fun seek(text:String):AccessibilityNodeInfo {
        test.waitForIdleSync()
        find(root(),text)?.let{return it}
        val acknowledge = string(R.string.help_startup_acknowledge)
        val notice = string(R.string.help_startup_title)
        var backwards=0
        while(backwards++<35 && scroll(root(),AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            SystemClock.sleep(250)
            find(root(),text)?.let{return it}
        }
        val deadline=SystemClock.elapsedRealtime()+20000
        while(SystemClock.elapsedRealtime()<deadline) {
            val currentRoot=root()
            find(currentRoot,text)?.let{return it}
            if (text != acknowledge && text != notice) {
                clickableMatch(currentRoot, acknowledge)
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            scroll(currentRoot,AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(250)
        }
        error("review text not visible: $text")
    }
    private fun clickableMatch(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        if (node.text?.toString() == text || node.contentDescription?.toString() == text) {
            var candidate: AccessibilityNodeInfo? = node
            while (candidate != null) {
                if (candidate.isClickable && candidate.isEnabled) return candidate
                candidate = candidate.parent
            }
        }
        for (i in 0 until node.childCount) clickableMatch(node.getChild(i), text)?.let { return it }
        return null
    }
    fun hasEnabledAction(text: String): Boolean {
        seek(text)
        return clickableMatch(root(), text) != null
    }

    fun click(text:String) {
        seek(text)
        var clickableStarted = 0L
        val deadline=SystemClock.elapsedRealtime()+5000
        var lastState="missing"
        while(SystemClock.elapsedRealtime()<deadline) {
            test.waitForIdleSync()
            val currentRoot=root()
            var candidate=clickableMatch(currentRoot,text) ?: find(currentRoot,text)
            while(candidate!=null && !(candidate.isClickable && candidate.isEnabled)) {
                candidate=candidate.parent
            }
            if(candidate!=null) {
                val now = SystemClock.elapsedRealtime()
                if (clickableStarted == 0L) clickableStarted = now
                // Product action buttons drop clicks within 300ms of first composition (ACTION_COOLDOWN_NS).
                val remaining = 380L - (now - clickableStarted)
                if (remaining > 0) {
                    SystemClock.sleep(remaining)
                    continue
                }
                if (candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    test.waitForIdleSync(); return
                }
            }
            var node=find(currentRoot,text)
            val chain=StringBuilder()
            while(node!=null) {
                if(chain.isNotEmpty())chain.append(" ^ ")
                chain.append("${node.className}(clickable=${node.isClickable}, enabled=${node.isEnabled}, actions=${node.actionList})")
                node=node.parent
            }
            lastState=chain.toString()
            SystemClock.sleep(80)
        }
        error("review action not clickable: $text (target=$lastState)")
    }
}
