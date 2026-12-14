package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.Page
import org.oms.signer.ui.PassphraseReviewContent

/** Blank public UI states only; no secret values, product hooks, or backend operations. */
fun checkUiRefinement(test: Instrumentation, settingsOnly: Boolean = false): String {
    val ui = UiActions(test)
    // The chosen network is persisted across launches; start from mainnet so the banner assertions are stable.
    test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
        .edit().putString("preferred_bitcoin_network", "BITCOIN").commit()
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    check(host.state.value.page == HostPage.HOME)
    check(UiSnapshots.enabled) { "blank-state UI checks require Debug capture_ui=true" }
    val original = host.state.value
    ui.clickTag("chrome_SETTINGS", activity.getString(R.string.common_settings))
    if (settingsOnly && org.oms.signer.i18n.AppLanguages.enabled) {
        ui.seek(activity.getString(R.string.settings_group_security))
        ui.seek(org.oms.signer.i18n.AppLanguages.current(activity).nativeName)
        ui.clickTag("settings_safety", activity.getString(R.string.settings_page_safety))
        ui.seek(activity.getString(R.string.help_safety_topic1_title))
        ui.seek(activity.getString(R.string.help_safety_topic8_title))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("settings_usage", activity.getString(R.string.settings_page_usage))
        ui.seek(activity.getString(R.string.help_usage_step1_title))
        ui.seek(activity.getString(R.string.help_usage_step4_body))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("settings_about", activity.getString(R.string.settings_page_about))
        ui.seek(activity.getString(R.string.settings_certificate_fingerprint_title))
        ui.clickTag("settings_licenses", activity.getString(R.string.settings_page_licenses))
        ui.seek(activity.getString(R.string.settings_mpl_source))
        return "PASS: localized settings, help, safety and licenses"
    }
    ui.seek("设置")
    ui.seek("安全与偏好")
    ui.seek("简体中文")
    UiSnapshots.capture(test, "settings-root")
    ui.click("界面语言")
    UiSnapshots.capture(test, "settings-language-open")
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, "English") != null } }
    check(activity.hasWindowFocus() && host.state.value.foreground) { "language menu must not hide the settings page" }
    val menu = checkNotNull(test.uiAutomation.windows.firstOrNull { ui.find(it.root, "English") != null }?.root)
    val english = checkNotNull(ui.find(menu, "English"))
    check(!english.isEnabled || english.parent?.isEnabled == false) { "English must remain unavailable" }
    var selected = ui.find(menu, "简体中文")
    while (selected != null && !selected.isClickable) selected = selected.parent
    check(selected?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true)
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, "English") != null } }
    ui.seek("安全与偏好")
    ui.click("界面语言")
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, "English") != null } }
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, "English") != null } }
    ui.seek("安全与偏好")
    ui.click("界面语言")
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, "English") != null } }
    val downTime = android.os.SystemClock.uptimeMillis()
    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
        val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, 8f, 300f, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
    }
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, "English") != null } }
    ui.seek("安全与偏好")
    ui.click("Signet")
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.SIGNET }
    ui.seek("Signet 测试网")
    ui.click("主网")
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.BITCOIN }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "Signet 测试网") == null }
    ui.click("安全说明")
    ui.seek("1 · 使用专用离线设备")
    UiSnapshots.capture(test, "settings-safety")
    ui.click("返回")
    ui.click("使用指南")
    ui.seek("准备专用离线手机与硬件卡")
    UiSnapshots.capture(test, "settings-usage")
    ui.click("返回")
    ui.click("关于 Pigeon Signer")
    ui.seek("安装包签名证书指纹（SHA-256）")
    UiSnapshots.capture(test, "settings-about")
    ui.click("开源许可")
    ui.seek("MPL 对应源码")
    ui.click("MPL 对应源码")
    ui.seek("https://github.com/mozilla/uniffi-rs/tree/v0.31.2")
    UiSnapshots.capture(test, "settings-licenses")
    ui.click("MPL 对应源码")
    ui.click("返回")
    ui.seek("开源许可")
    ui.click("返回")
    ui.click("返回")
    ui.seek("我的钱包")
    if (settingsOnly) return "PASS: settings root, safety directory, usage, about, license navigation and return"
    UiSnapshots.state(test, activity, original.copy(connectivity = Connectivity(false, true, true)), "u2-offline-gate") {
        ui.seek("离线环境检查")
        ui.seek("请开启")
        ui.seek("请关闭")
    }
    UiSnapshots.state(
        test,
        activity,
        original.copy(connectivity = Connectivity(true, false, false), error = HostError.CARD_CHANNEL_FAILED),
        "u2-error-page",
    ) {
        ui.seek("卡片连接已中断")
        ui.seek("确认卡片后重新贴卡")
        ui.seek("返回首页")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "查看技术标识") == null) {
            "internal error codes must not reach the generic error page"
        }
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.ENDED, timedOut = true), "u2-ended-timeout") {
        ui.seek("已超时退出")
        ui.seek("因长时间未操作已自动退出。内存中的临时钱包与未完成交易均已清空，卡片与已保存钱包不受影响。")
    }
    UiSnapshots.state(
        test,
        activity,
        original.copy(page = HostPage.ENDED, externalConnection = true, connectivity = Connectivity(false, true, false)),
        "u2-ended-external",
    ) {
        ui.seek("检测到外部连接")
    }
    UiSnapshots.state(
        test,
        activity,
        original.copy(
            page = HostPage.CARD_FINGERPRINT,
            fingerprint = "73c5da0a",
            cardSession = original.cardSession.copy(fingerprintPreview = "73c5da0a"),
        ),
        "refinement-fingerprint",
    ) {
        ui.seek("核对钱包指纹")
        ui.seek("73C5 DA0A")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "YOUR WALLET") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "卡片身份") == null)
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.CARD_ACTIONS), "refinement-card-entry-public-fixture")
    val passphraseLength = mutableIntStateOf(3)
    val passphraseRevision = mutableIntStateOf(1)
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                Page {
                    PassphraseReviewContent(
                        length = passphraseLength.intValue,
                        revision = passphraseRevision.intValue.toULong(),
                        inputContext = CardInitStage.PASSPHRASE,
                        read = { index, _ -> 'a'.code + index },
                    )
                }
            }
        }
    }
    test.waitForIdleSync()
    ui.click("显示明文核对")
    ui.seek("隐藏明文")
    UiSnapshots.capture(test, "refinement-card-passphrase-first-public-fixture")
    test.runOnMainSync { passphraseLength.intValue = 0; passphraseRevision.intValue++ }
    ui.seek("共 0 个字符")
    ui.seek("显示明文核对")
    UiSnapshots.capture(test, "refinement-card-passphrase-cleared-public-fixture")
    test.runOnMainSync { passphraseLength.intValue = 3; passphraseRevision.intValue++ }
    test.waitForIdleSync()
    ui.seek("显示明文核对")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "隐藏明文") == null)
    UiSnapshots.capture(test, "refinement-card-passphrase-reentered-public-fixture")
    return "PASS: settings navigation and language, status pages, blank passphrase modes, all keys reachable, fingerprint and unique titles; no secret entered"
}
