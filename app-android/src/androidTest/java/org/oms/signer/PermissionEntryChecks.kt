package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.session.HostPage

/** Real permission dialogs operate only on empty entry; no test-only product permission bypass. */
fun checkPermissionEntry(test: Instrumentation) {
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val ui = UiActions(test)
    val host = activity.session
    ui.await { activity.hasWindowFocus() }
    check(test.targetContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
    check(host.state.value.page == HostPage.HOME)
    ui.click("＋ 添加钱包")
    ui.click("扫码导入多签配置，扫描 BSMS、UR 或带校验和的描述符")
    check(host.state.value.wallet == null)
    fun deny(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if(node == null)return null
        when(node.viewIdResourceName) {
            "com.android.permissioncontroller:id/permission_deny_button",
            "com.google.android.permissioncontroller:id/permission_deny_button",
            "com.android.permissioncontroller:id/permission_deny_and_dont_ask_again_button",
            "com.google.android.permissioncontroller:id/permission_deny_and_dont_ask_again_button" -> return node
        }
        for(i in 0 until node.childCount)deny(node.getChild(i))?.let { return it }
        return null
    }
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }
    repeat(2) {
        ui.click("允许使用相机")
        ui.await { deny(test.uiAutomation.rootInActiveWindow) != null }
        check(deny(test.uiAutomation.rootInActiveWindow)!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.await { activity.hasWindowFocus() && host.state.value.foreground }
        check(host.state.value.page == HostPage.HOME && host.state.value.wallet == null)
    }
    ui.click("打开应用设置")
    ui.await { !host.state.value.foreground }
    // Grant via the OS while no secret exists; returning must refresh permission without leaving home.
    val applicationId = test.targetContext.packageName
    val grant=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(
        "pm grant $applicationId android.permission.CAMERA"))
    try { while(grant.read()!=-1) Unit } finally { grant.close() }
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    ui.await { activity.hasWindowFocus() && host.state.value.foreground }
    ui.click("返回")
    ui.click("返回")
    ui.click("卡片工具，我的卡片、初始化、PIN 管理、重置")
    ui.click("初始化新卡，贴卡自动识别 Satochip 或 Keycard，设置身份、PIN 并创建或导入钱包")
}

fun checkPermissionSession(test: Instrumentation) {
    val activity = awaitSessionActivity()
    val host = activity.session
    // Home already holds the instrumentation's single UiAutomation connection for OS dialogs, so
    // the session instance polls controller state directly instead of touching uiAutomation.
    val deadline = SystemClock.elapsedRealtime() + 15000
    while (host.state.value.busy || host.state.value.page != HostPage.CARD_INIT) {
        check(SystemClock.elapsedRealtime() < deadline) { "permission session card-init timeout: page=${host.state.value.page}" }
        SystemClock.sleep(80)
    }
    test.sendStatus(1, Bundle().apply {
        putInt("pid", android.os.Process.myPid());putString("ready", "lifecycle")
        putString("lifecycle_checks", "PASS: denied permission blocks scan; dialogs preserve empty state; settings grant permits card initialization")
    })
    // An external settings request after entering secrets must end, never show another dialog.
    test.runOnMainSync { check(!host.prepareExternalUi()) }
    SystemClock.sleep(15000)
    error("permission session survived shutdown")
}
