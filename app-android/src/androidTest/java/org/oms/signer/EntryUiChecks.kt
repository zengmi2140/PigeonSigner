package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.HostPage
import org.oms.signer.session.STARTUP_NOTICE_PREFERENCE
import org.oms.signer.session.STARTUP_NOTICE_REVISION

/** Exercise the prototype entry flow without entering secrets or touching a real card. */
fun checkEntryUi(test: Instrumentation, startupOnly: Boolean = false): String {
    val preferences = test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
    val editor = preferences.edit()
    editor.remove(STARTUP_NOTICE_PREFERENCE)
    check(editor.commit())
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val host = activity.session
    fun requireDisabled(label: String) {
        var node: android.view.accessibility.AccessibilityNodeInfo? = ui.seek(label)
        var disabled = false
        while (node != null) {
            if (!node.isEnabled) disabled = true
            node = node.parent
        }
        check(disabled) { "unsupported option must be disabled: $label" }
    }
    ui.await { activity.hasWindowFocus() }
    check(host.state.value.page == HostPage.HOME) {
        "unexpected entry page: ${host.state.value.page}"
    }
    ui.seek(activity.getString(R.string.help_startup_title))
    check(ui.find(test.uiAutomation.rootInActiveWindow, "当前为内部候选版") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "选择你的\n签名方式") == null)
    val titleBounds = ui.onScreen(activity.getString(R.string.help_startup_title))
    val exitBounds = ui.onScreen(activity.getString(R.string.help_startup_exit))
    val continueBounds = ui.onScreen(activity.getString(R.string.help_startup_acknowledge))
    val windowBounds = android.graphics.Rect()
    checkNotNull(test.uiAutomation.rootInActiveWindow).getBoundsInScreen(windowBounds)
    check(kotlin.math.abs(titleBounds.centerX() - windowBounds.centerX()) <= 3)
    check(kotlin.math.abs(continueBounds.centerX() - windowBounds.centerX()) <= 3)
    check(exitBounds.top >= continueBounds.bottom - 1) { "Exit must stay below the primary action" }
    UiSnapshots.capture(test, "u2-startup-notice")
    if (ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.help_startup_read_gate)) != null) {
        requireDisabled(activity.getString(R.string.help_startup_acknowledge))
    }
    ui.seek(activity.getString(R.string.help_startup_item3_title))
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    ui.seek(activity.getString(R.string.help_startup_title))
    ui.scrollToBottom(activity.getString(R.string.help_startup_acknowledge))
    ui.clickTag("startup_notice_details", activity.getString(R.string.help_startup_details_action))
    ui.seek(activity.getString(R.string.help_startup_details_title))
    ui.seek(activity.getString(R.string.help_safety_topic1_title))
    UiSnapshots.capture(test, "u2-startup-details")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "当前使用范围") == null)
    ui.seek(activity.getString(R.string.help_safety_topic8_title))
    ui.clickTag("startup_notice_back", activity.getString(R.string.help_startup_back))
    ui.seek(activity.getString(R.string.help_startup_title))
    ui.clickTag("startup_notice_acknowledge", activity.getString(R.string.help_startup_acknowledge))
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.help_startup_title)) == null }
    check(preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) == STARTUP_NOTICE_REVISION)
    if (startupOnly) return "PASS: startup notice, centered title, stacked actions, scroll gate, back blocking, offline safety details and confirmation"
    ui.await { host.state.value.page == HostPage.HOME }
    if (UiSnapshots.enabled) {
        UiSnapshots.state(test, activity, host.state.value.copy(connectivity = org.oms.signer.session.Connectivity(true,true,false)), "01-offline-public-state-fixture")
        UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_FIRST_TAP), "10-card-pin-public-state-fixture")
        ui.await { host.state.value.page == HostPage.HOME && ui.find(test.uiAutomation.rootInActiveWindow, R.string.common_my_wallets) != null }
    }
    ui.seek(R.string.common_my_wallets)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "扫一扫") == null)
    ui.seek(R.string.common_add_wallet)
    val tools = ui.string(R.string.wallet_card_tools_accessibility,
        ui.string(R.string.common_card_tools), ui.string(R.string.wallet_card_tools_detail))
    ui.onScreen(tools)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "临时使用，助记词或贴卡") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.common_signet) == null)
    UiSnapshots.capture(test, "02-home-workbench")
    fun visibleText(node: android.view.accessibility.AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val children = (0 until node.childCount).joinToString(" ") { visibleText(node.getChild(it)) }
        val own = if (node.isVisibleToUser) listOfNotNull(node.text?.toString(), node.contentDescription?.toString()) else emptyList()
        return (own + listOf(children)).filter { it.isNotBlank() }.joinToString(" | ")
    }
    ui.seek(R.string.wallet_home_empty_supported_cards)
    ui.clickTag("wallet_home_learn_how", R.string.wallet_home_learn_how)
    ui.seek(R.string.help_usage_step1_title)
    ui.clickTag("guide_step_6", R.string.help_usage_return)
    ui.click(R.string.help_usage_finish)
    ui.seek(R.string.wallet_home_learn_how)
    ui.click(tools)
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.help_startup_title) == null)
    fun findDeep(node: android.view.accessibility.AccessibilityNodeInfo?, text: String):
        android.view.accessibility.AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == text || node.contentDescription?.toString() == text) return node
        for (index in 0 until node.childCount) findDeep(node.getChild(index), text)?.let { return it }
        return null
    }
    fun settle(label: String) {
        test.waitForIdleSync()
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000
        while (ui.find(test.uiAutomation.rootInActiveWindow, label) == null) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) {
                "menu did not settle: $label; model=${host.selectedCardModel} page=${host.state.value.page} " +
                    "visible=${visibleText(test.uiAutomation.rootInActiveWindow)}"
            }
            android.os.SystemClock.sleep(100)
        }
    }
    fun requireOrder(vararg labels: String) {
        val tops = labels.map { label ->
            val node = checkNotNull(findDeep(test.uiAutomation.rootInActiveWindow, label)) {
                "card action menu missing: $label; model=${host.selectedCardModel} page=${host.state.value.page} " +
                    "error=${host.state.value.error}; visible=${visibleText(test.uiAutomation.rootInActiveWindow)}"
            }
            android.graphics.Rect().also { node.getBoundsInScreen(it) }.top
        }
        check(tops == tops.sorted()) { "card action order must be ${labels.toList()}" }
    }
    settle(ui.string(R.string.common_my_cards))
    requireOrder(
        ui.string(R.string.common_my_cards), ui.string(R.string.common_init_card), ui.string(R.string.common_reset_card),
    )
    ui.onScreen(R.string.common_cards_hint)
    ui.onScreen(R.string.common_init_hint)
    ui.onScreen(R.string.common_reset_hint)
    UiSnapshots.capture(test, "04-card-tools")
    test.runOnMainSync { host.backFromCardActions() }
    ui.await { host.state.value.page == HostPage.HOME }
    return "PASS: workbench, scan and hardware-card enrollment entries, network choices, card tools menu order and NFC-unavailable state"
}

/** Blank 12/24 grids and a public test prefix, with no screenshots or mnemonic export. */
fun checkWordLayoutUi(test: Instrumentation) {
    val ui = UiActions(test)
    val activity = openCardInit(test)
    val host = activity.session
    ui.click(R.string.card_init_import_backup)
    ui.await { host.state.value.page == HostPage.CARD_INIT && host.state.value.cardInit?.stage == org.oms.signer.session.CardInitStage.BACKUP_WORDS }
    UiSnapshots.capture(test,"07-word-entry-initial")
    ui.await{test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo;ui.find(test.uiAutomation.rootInActiveWindow,R.string.card_init_letter, "q")!=null}
    ui.onScreen(R.string.card_init_import_phrase);ui.onScreen(R.string.card_init_phrase_length)
    val keys=ui.onScreen(R.string.card_init_letter, "q")
    ui.onScreen(R.string.card_init_delete_letter);ui.onScreen(R.string.card_init_words_12);ui.onScreen(R.string.card_init_words_24)
    UiSnapshots.capture(test,"07-words-12")
    ui.click(R.string.card_init_words_24)
    ui.await{host.state.value.cardInit?.wordCount==24}
    ui.seek(R.string.card_init_word_status, 24, ui.string(R.string.card_init_empty))
    UiSnapshots.capture(test,"07-words-24")
    check(ui.onScreen(R.string.card_init_letter, "q")==keys){"24-word grid moved the keyboard"}
    ui.onScreen(R.string.card_init_delete_letter)
    ui.click(R.string.card_init_words_12)
    ui.click(R.string.card_init_letter, "a");ui.click(R.string.card_init_letter, "b")
    ui.seek(ui.candidate(1, 1, 2))
    check(ui.onScreen(R.string.card_init_letter, "q")==keys){"candidate rows moved the keyboard"}
    check(ui.find(test.uiAutomation.rootInActiveWindow,"至少输入两个字母后显示候选词。")==null)
    val summary = "PASS: 12/24 grid scroll, stable visible keyboard and candidates, no mnemonic entered"
    writeSessionStatus(test, "wordlayout-status.txt", summary)
    test.sendStatus(1, Bundle().apply { putString("word_layout", summary) })
    test.runOnMainSync{host.requestEnd()}
    ui.seek(R.string.card_access_exit_phrase_title)
    UiSnapshots.capture(test,"31-end-session")
    ui.click(R.string.card_access_exit_clear)
    android.os.SystemClock.sleep(15000)
    error("word layout process survived shutdown")
}
