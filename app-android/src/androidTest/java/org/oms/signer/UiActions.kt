package org.oms.signer

import android.app.Instrumentation
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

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
    fun scroll(node:AccessibilityNodeInfo?,action:Int):Boolean {
        if(node==null)return false
        if(node.isScrollable && node.performAction(action))return true
        for(i in 0 until node.childCount)if(scroll(node.getChild(i),action))return true
        return false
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
            scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(250)
        }
        error("review text not visible: $text")
    }
    fun click(text:String) {
        seek(text)
        val deadline=SystemClock.elapsedRealtime()+5000
        var lastState="missing"
        while(SystemClock.elapsedRealtime()<deadline) {
            test.waitForIdleSync()
            var node:AccessibilityNodeInfo?=find(test.uiAutomation.rootInActiveWindow,text)
            while(node!=null) {
                lastState="clickable=${node.isClickable}, enabled=${node.isEnabled}"
                if(node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    test.waitForIdleSync();return
                }
                node=node.parent
            }
            SystemClock.sleep(80)
        }
        error("review action not clickable: $text ($lastState)")
    }
}
