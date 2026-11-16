package org.oms.signer

import android.app.Instrumentation
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityNodeInfo
import android.view.MotionEvent

/** UI synchronization shared by independent review and signing acceptance. */
class UiActions(private val test: Instrumentation) {
    fun await(condition:()->Boolean) {
        val deadline=SystemClock.elapsedRealtime()+15000
        while(!condition()){check(SystemClock.elapsedRealtime()<deadline){"review UI timeout"};SystemClock.sleep(80)}
    }
    fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text))return node
        for(i in 0 until node.childCount){val found=find(node.getChild(i),text);if(found!=null)return found}
        return null
    }
    fun onScreen(text:String):android.graphics.Rect {
        val root=checkNotNull(test.uiAutomation.rootInActiveWindow)
        val node=checkNotNull(find(root,text)){"not visible without scrolling: $text"}
        val bounds=android.graphics.Rect();node.getBoundsInScreen(bounds)
        val window=android.graphics.Rect();root.getBoundsInScreen(window)
        check(!bounds.isEmpty && window.contains(bounds)){"partly outside the window: $text"}
        return bounds
    }
    fun centeredTitle(text:String) {
        val bounds=onScreen(text)
        val window=android.graphics.Rect()
        checkNotNull(test.uiAutomation.rootInActiveWindow).getBoundsInScreen(window)
        check(kotlin.math.abs(bounds.centerX()-window.centerX())<=3){"page title is not centered: $text"}
        val back=onScreen("返回")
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
    fun scrollToBottom(confirmText: String = "确认并签名") {
        val metrics=DisplayMetrics()
        @Suppress("DEPRECATION")
        test.targetContext.getSystemService(android.view.WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        var swipes=0
        // Small emulator screens need more swipes than a phone; the gate itself is unchanged.
        while(swipes++<60) {
            test.waitForIdleSync()
            var action=find(test.uiAutomation.rootInActiveWindow,confirmText)
            while(action!=null && !action.isClickable)action=action.parent
            if(action?.isEnabled==true)return
            val before=signature(test.uiAutomation.rootInActiveWindow)
            if (scroll(test.uiAutomation.rootInActiveWindow, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                SystemClock.sleep(180)
                // A scrollable can accept the action without moving; only real movement counts.
                if (signature(test.uiAutomation.rootInActiveWindow)!=before) continue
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
        error("review body did not reach its end; confirm=${find(test.uiAutomation.rootInActiveWindow,confirmText)?.parent?.isEnabled}")
    }
    fun acknowledgeStartup() {
        test.waitForIdleSync()
        if (find(test.uiAutomation.rootInActiveWindow, "用前须知") == null) return
        seek("用前须知")
        scrollToBottom("我已了解，继续使用")
        click("我已了解，继续使用")
        await { find(test.uiAutomation.rootInActiveWindow, "用前须知") == null }
    }
    fun seek(text:String):AccessibilityNodeInfo {
        test.waitForIdleSync()
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
        var backwards=0
        while(backwards++<35 && scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            SystemClock.sleep(250)
            find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
        }
        val deadline=SystemClock.elapsedRealtime()+20000
        while(SystemClock.elapsedRealtime()<deadline) {
            test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
            find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
            if (text != "我已了解，继续使用" && text != "用前须知") {
                clickableMatch(test.uiAutomation.rootInActiveWindow, "我已了解，继续使用")
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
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
    fun click(text:String) {
        seek(text)
        val deadline=SystemClock.elapsedRealtime()+5000
        var lastState="missing"
        while(SystemClock.elapsedRealtime()<deadline) {
            test.waitForIdleSync()
            val target=clickableMatch(test.uiAutomation.rootInActiveWindow,text) ?: find(test.uiAutomation.rootInActiveWindow,text)
            var node=target
            val chain=StringBuilder()
            while(node!=null) {
                if(chain.isNotEmpty())chain.append(" ^ ")
                chain.append("${node.className}(clickable=${node.isClickable}, enabled=${node.isEnabled}, actions=${node.actionList})")
                if(node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    test.waitForIdleSync();return
                }
                node=node.parent
            }
            lastState=chain.toString()
            SystemClock.sleep(80)
        }
        error("review action not clickable: $text (target=$lastState)")
    }
}
