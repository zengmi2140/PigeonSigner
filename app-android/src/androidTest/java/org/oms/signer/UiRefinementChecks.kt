package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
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
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages

/** Blank public UI states only; no secret values, product hooks, or backend operations. */
fun checkUiRefinement(test: Instrumentation, settingsOnly: Boolean = false): String {
    val ui = UiActions(test)
    // The chosen network is persisted across launches; start from mainnet so the banner assertions are stable.
    test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
        .edit().putString("preferred_bitcoin_network", "BITCOIN").commit()
    val language = AppLanguages.current(test.targetContext)
    if (settingsOnly) checkLanguagePreferenceUi(test, ui, language)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    check(host.state.value.page == HostPage.HOME)
    // Settings assertions run without screenshots on the non-debuggable test build.
    if (!settingsOnly) check(UiSnapshots.enabled) { "blank-state UI checks require Debug capture_ui=true" }
    val original = host.state.value
    ui.clickTag("chrome_SETTINGS", activity.getString(R.string.common_settings))
    if (settingsOnly) {
        ui.seek(activity.getString(R.string.settings_group_security))
        ui.seek(language.nativeName)
        ui.clickTag("settings_safety", activity.getString(R.string.settings_page_safety))
        ui.seek(activity.getString(R.string.help_safety_topic1_title))
        ui.seek(activity.getString(R.string.help_safety_topic8_title))
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.clickTag("settings_usage", activity.getString(R.string.settings_page_usage))
        checkUserGuide(test, ui)
        ui.seek(R.string.settings_group_help_about)
        ui.seek(R.string.settings_page_terms)
        ui.clickTag("settings_terms", activity.getString(R.string.settings_page_terms))
        ui.seek(R.string.help_terms_heading)
        ui.seek(R.string.help_privacy_heading)
        ui.seek(R.string.help_privacy_delete_title)
        ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
        ui.seek(R.string.settings_page_about)
        ui.clickTag("settings_about", activity.getString(R.string.settings_page_about))
        ui.seek(activity.getString(R.string.settings_certificate_fingerprint_title))
        // The same title also appears in a non-clickable row above the actual link.
        ui.seek(R.string.settings_license_summary)
        ui.clickTag("settings_licenses", activity.getString(R.string.settings_page_licenses))
        ui.seek(activity.getString(R.string.settings_mpl_source))
        return "PASS: localized settings, help, safety and licenses"
    }
    ui.seek(R.string.common_settings)
    ui.seek(R.string.settings_group_security)
    ui.seek(language.nativeName)
    val otherName = if (language == AppLanguage.ENGLISH) {
        AppLanguage.SIMPLIFIED_CHINESE.nativeName
    } else {
        AppLanguage.ENGLISH.nativeName
    }
    UiSnapshots.capture(test, "settings-root")
    ui.click(R.string.settings_language_title)
    UiSnapshots.capture(test, "settings-language-open")
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, otherName) != null } }
    check(activity.hasWindowFocus() && host.state.value.foreground) { "language menu must not hide the settings page" }
    val menu = checkNotNull(test.uiAutomation.windows.firstOrNull { ui.find(it.root, otherName) != null }?.root)
    val english = clickableLanguageOption(ui, menu, AppLanguage.ENGLISH.nativeName)
    val chinese = clickableLanguageOption(ui, menu, AppLanguage.SIMPLIFIED_CHINESE.nativeName)
    check(english.isEnabled && chinese.isEnabled) { "both supported language choices must be available" }
    val selected = if (language == AppLanguage.ENGLISH) english else chinese
    check(selected.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, otherName) != null } }
    ui.seek(R.string.settings_group_security)
    ui.click(R.string.settings_language_title)
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, otherName) != null } }
    test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, otherName) != null } }
    ui.seek(R.string.settings_group_security)
    ui.click(R.string.settings_language_title)
    ui.await { test.uiAutomation.windows.any { ui.find(it.root, otherName) != null } }
    val downTime = android.os.SystemClock.uptimeMillis()
    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
        val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, 8f, 300f, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
    }
    ui.await { test.uiAutomation.windows.none { ui.find(it.root, otherName) != null } }
    ui.seek(R.string.settings_group_security)
    ui.click(R.string.settings_network_signet)
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.SIGNET }
    ui.seek(R.string.common_signet)
    ui.click(R.string.settings_network_mainnet)
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.BITCOIN }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.common_signet) == null }
    ui.click(R.string.settings_page_safety)
    ui.seek(R.string.help_safety_topic1_title)
    UiSnapshots.capture(test, "settings-safety")
    ui.click(R.string.common_back)
    ui.click(R.string.settings_page_usage)
    ui.seek(R.string.help_usage_step1_title)
    UiSnapshots.capture(test, "settings-usage")
    ui.click(R.string.common_back)
    ui.click(R.string.settings_page_about)
    ui.seek(R.string.settings_certificate_fingerprint_title)
    UiSnapshots.capture(test, "settings-about")
    ui.click(R.string.settings_page_licenses)
    ui.seek(R.string.settings_mpl_source)
    ui.click(R.string.settings_mpl_source)
    ui.seek("https://github.com/mozilla/uniffi-rs/tree/v0.31.2")
    UiSnapshots.capture(test, "settings-licenses")
    ui.click(R.string.settings_mpl_source)
    ui.click(R.string.common_back)
    ui.seek(R.string.settings_page_licenses)
    ui.click(R.string.common_back)
    ui.click(R.string.common_back)
    ui.seek(R.string.common_my_wallets)
    UiSnapshots.state(test, activity, original.copy(connectivity = Connectivity(false, true, true)), "u2-offline-gate") {
        ui.seek(R.string.common_offline_check)
        ui.seek(R.string.common_enable)
        ui.seek(R.string.common_disable)
    }
    UiSnapshots.state(
        test,
        activity,
        original.copy(connectivity = Connectivity(true, false, false), error = HostError.CARD_CHANNEL_FAILED),
        "u2-error-page",
    ) {
        ui.seek(R.string.card_error_title_connection)
        ui.seek(R.string.card_error_action_tap)
        ui.seek(R.string.common_home)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "查看技术标识") == null) {
            "internal error codes must not reach the generic error page"
        }
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.ENDED, timedOut = true), "u2-ended-timeout") {
        ui.seek(R.string.common_timeout)
        ui.seek(R.string.common_timeout_detail)
    }
    UiSnapshots.state(
        test,
        activity,
        original.copy(page = HostPage.ENDED, externalConnection = true, connectivity = Connectivity(false, true, false)),
        "u2-ended-external",
    ) {
        ui.seek(R.string.common_connection)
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
        ui.seek(R.string.common_verify_fingerprint)
        ui.seek("73C5 DA0A")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "YOUR WALLET") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_identity_label) == null)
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
    ui.click(R.string.card_init_review_plaintext)
    ui.seek(R.string.card_init_hide_plaintext)
    UiSnapshots.capture(test, "refinement-card-passphrase-first-public-fixture")
    test.runOnMainSync { passphraseLength.intValue = 0; passphraseRevision.intValue++ }
    ui.seek(ui.quantity(R.plurals.card_init_total_characters, 0, 0))
    ui.seek(R.string.card_init_review_plaintext)
    UiSnapshots.capture(test, "refinement-card-passphrase-cleared-public-fixture")
    test.runOnMainSync { passphraseLength.intValue = 3; passphraseRevision.intValue++ }
    test.waitForIdleSync()
    ui.seek(R.string.card_init_review_plaintext)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_hide_plaintext) == null)
    UiSnapshots.capture(test, "refinement-card-passphrase-reentered-public-fixture")
    return "PASS: settings navigation and language, status pages, blank passphrase modes, all keys reachable, fingerprint and unique titles; no secret entered"
}

private fun checkLanguagePreferenceUi(test: Instrumentation, ui: UiActions, target: AppLanguage) {
    val context = test.targetContext
    val preference = TestLanguageState(context)
    preference.write(null)
    var activity = launchMainForLanguageCheck(test)
    ui.await { activity.hasWindowFocus() }
    val automaticLanguage = AppLanguages.current(activity)

    fun chooseAndVerify(language: AppLanguage) {
        val copy = AppLanguages.wrap(activity)
        ui.clickTag("chrome_SETTINGS", copy.getString(R.string.common_settings))
        ui.clickTag("settings_language", copy.getString(R.string.settings_language_title))
        test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        ui.await {
            test.uiAutomation.windows.any { window ->
                ui.find(window.root, AppLanguage.ENGLISH.nativeName) != null &&
                    ui.find(window.root, AppLanguage.SIMPLIFIED_CHINESE.nativeName) != null
            }
        }
        val menu = checkNotNull(test.uiAutomation.windows.firstOrNull { window ->
            ui.find(window.root, AppLanguage.ENGLISH.nativeName) != null &&
                ui.find(window.root, AppLanguage.SIMPLIFIED_CHINESE.nativeName) != null
        }?.root)
        val english = clickableLanguageOption(ui, menu, AppLanguage.ENGLISH.nativeName)
        val chinese = clickableLanguageOption(ui, menu, AppLanguage.SIMPLIFIED_CHINESE.nativeName)
        check(english.isEnabled && chinese.isEnabled) { "both supported language choices must be available" }
        val option = if (language == AppLanguage.ENGLISH) english else chinese
        check(option.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "could not select ${language.nativeName}" }
        test.waitForIdleSync()
        ui.await { preference.read() == language.localeTag }

        activity = launchMainForLanguageCheck(test)
        ui.await { activity.hasWindowFocus() }
        check(AppLanguages.current(activity) == language) { "selection did not survive a cold activity start" }
        val expectedTitle = AppLanguages.localizedContext(activity, language)
            .getString(R.string.settings_language_title)
        check(activity.getString(R.string.settings_language_title) == expectedTitle) {
            "activity resources did not follow ${language.nativeName}"
        }
    }

    // Choose the automatically displayed item first; this must turn an implicit default into an explicit choice.
    chooseAndVerify(automaticLanguage)
    val otherLanguage = if (automaticLanguage == AppLanguage.ENGLISH) {
        AppLanguage.SIMPLIFIED_CHINESE
    } else {
        AppLanguage.ENGLISH
    }
    chooseAndVerify(otherLanguage)
    chooseAndVerify(automaticLanguage)
    if (target != automaticLanguage) chooseAndVerify(target)
}

private fun launchMainForLanguageCheck(test: Instrumentation) =
    test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity

private fun clickableLanguageOption(ui: UiActions, menu: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo {
    var node = ui.find(menu, label)
    while (node != null && !node.isClickable) node = node.parent
    return checkNotNull(node) { "language option is not clickable: $label" }
}

private fun checkUserGuide(test: Instrumentation, ui: UiActions) {
    // Wait for the guide to reset its scroll before seeking the end of a long page.
    fun awaitStep(title: Int) {
        ui.await { ui.find(test.uiAutomation.rootInActiveWindow, title) != null }
        ui.centeredTitle(R.string.settings_page_usage)
    }
    val pages = listOf(
        R.string.help_usage_step1_title to R.string.help_usage_step1_card,
        R.string.help_usage_step2_title to R.string.help_usage_step2_save,
        R.string.help_usage_step3_title to R.string.help_usage_step3_import,
        R.string.help_usage_step4_title to R.string.help_usage_step4_warning,
        R.string.help_usage_step5_title to R.string.help_usage_step5_sign,
        R.string.help_usage_step6_title to R.string.help_usage_backup_body,
    )
    for ((index, page) in pages.withIndex()) {
        if (index > 0) ui.click(R.string.help_usage_next)
        awaitStep(page.first)
        UiSnapshots.capture(test, "guide-${index + 1}")
        ui.seek(page.second)
    }
    ui.click(R.string.help_usage_previous)
    awaitStep(R.string.help_usage_step5_title)
    ui.click(R.string.help_usage_backup)
    ui.seek(R.string.help_usage_backup_body)
    ui.click(R.string.settings_page_safety)
    ui.seek(R.string.help_safety_topic1_title)
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    ui.seek(R.string.help_usage_backup_title)
    ui.click(R.string.common_back)
    awaitStep(R.string.help_usage_step5_title)
    ui.clickTag("guide_step_2", R.string.help_usage_add)
    awaitStep(R.string.help_usage_step2_title)
    ui.click(R.string.settings_page_safety)
    ui.seek(R.string.help_safety_topic1_title)
    ui.click(R.string.common_back)
    awaitStep(R.string.help_usage_step2_title)
    ui.clickTag("guide_step_6", R.string.help_usage_return)
    awaitStep(R.string.help_usage_step6_title)
    ui.click(R.string.help_usage_finish)
}
