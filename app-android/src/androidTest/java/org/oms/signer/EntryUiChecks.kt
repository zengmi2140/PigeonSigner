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
    check(host.state.value.page == HostPage.HOME || host.state.value.page == HostPage.GUIDE) {
        "unexpected entry page: ${host.state.value.page}"
    }
    ui.seek("用前须知")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "当前为内部候选版") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "选择你的\n签名方式") == null)
    val titleBounds = ui.onScreen("用前须知")
    val exitBounds = ui.onScreen("退出")
    val continueBounds = ui.onScreen("我已了解，继续使用")
    val windowBounds = android.graphics.Rect()
    checkNotNull(test.uiAutomation.rootInActiveWindow).getBoundsInScreen(windowBounds)
    check(kotlin.math.abs(titleBounds.centerX() - windowBounds.centerX()) <= 3)
    check(kotlin.math.abs(exitBounds.centerY() - continueBounds.centerY()) <= 3)
    if (ui.find(test.uiAutomation.rootInActiveWindow, "请向下滑动，阅读完整内容") != null) {
        requireDisabled("我已了解，继续使用")
        ui.seek("1 · 使用专用离线手机")
    }
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    ui.seek("用前须知")
    ui.scrollToBottom("我已了解，继续使用")
    ui.click("查看完整使用风险与责任说明 →")
    ui.seek("使用风险与责任说明")
    ui.seek("1 · 使用专用离线设备")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "当前使用范围") == null)
    ui.seek("8 · 使用风险与责任")
    ui.click("返回用前须知")
    ui.seek("用前须知")
    ui.click("我已了解，继续使用")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null }
    check(preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) == STARTUP_NOTICE_REVISION)
    if (startupOnly) return "PASS: startup notice, centered title, same-row actions, scroll gate, back blocking, offline safety details and confirmation"
    if (ui.find(test.uiAutomation.rootInActiveWindow, "开始相机检查") != null) {
        ui.click("开始相机检查")
        ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "画面正常，开始使用") != null }
        ui.click("画面正常，开始使用")
        ui.await { host.state.value.page == HostPage.HOME }
    }
    if (UiSnapshots.enabled) {
        UiSnapshots.state(test, activity, host.state.value.copy(connectivity = org.oms.signer.session.Connectivity(true,true,false)), "01-offline-public-state-fixture")
        UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_FIRST_TAP), "10-card-pin-public-state-fixture")
        ui.await { host.state.value.page == HostPage.HOME && ui.find(test.uiAutomation.rootInActiveWindow, "我的钱包") != null }
    }
    ui.seek("我的钱包")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "扫一扫") == null)
    ui.seek("＋ 添加钱包")
    val cardToolsBounds = ui.onScreen("卡片工具，已登记卡片、初始化、PIN 管理、重置")
    val temporaryBounds = ui.onScreen("临时使用，助记词或贴卡")
    check(cardToolsBounds.bottom <= temporaryBounds.top && cardToolsBounds.left == temporaryBounds.left &&
        cardToolsBounds.right == temporaryBounds.right) { "home tools must be stacked at equal width" }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "测试网模式 · Signet") == null)
    UiSnapshots.capture(test, "02-home-workbench")
    fun visibleText(node: android.view.accessibility.AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val children = (0 until node.childCount).joinToString(" ") { visibleText(node.getChild(it)) }
        val own = if (node.isVisibleToUser) listOfNotNull(node.text?.toString(), node.contentDescription?.toString()) else emptyList()
        return (own + listOf(children)).filter { it.isNotBlank() }.joinToString(" | ")
    }
    ui.click("＋ 添加钱包")
    val addCard = "从硬件签名卡添加，可直接贴卡；支持已有钱包和空白卡"
    ui.seek(addCard)
    if (!test.targetContext.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)) {
        requireDisabled(addCard)
    }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "从助记词或 SeedQR 添加，核对公开账户后清理助记词") == null)
    ui.click("扫码导入多签配置，扫描 BSMS、UR 或带校验和的描述符")
    ui.seek("Signet 测试网")
    ui.seek("主网")
    ui.click("返回")
    ui.click("返回")
    ui.click("临时使用，助记词或贴卡")
    ui.seek("贴卡临时使用，使用卡片已有的钱包")
    ui.click("导入助记词或 SeedQR，使用内置词表或相机")
    ui.seek("选择钱包网络")
    ui.seek("Signet 测试网")
    ui.seek("主网")
    ui.click("返回")
    ui.click("返回")
    ui.seek("我的钱包")
    ui.click("卡片工具，已登记卡片、初始化、PIN 管理、重置")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null)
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
    settle("已登记卡片，查看、重命名、迁移备份、恢复或删除本机所有 Satochip / Keycard 记录，或核验其他卡")
    requireOrder(
        "已登记卡片，查看、重命名、迁移备份、恢复或删除本机所有 Satochip / Keycard 记录，或核验其他卡",
        "初始化新卡，贴卡自动识别 Satochip 或 Keycard，设置身份、PIN 码并创建或导入钱包",
        "修改 PIN / PUK 解锁，贴卡自动识别 Satochip 或 Keycard，修改卡片 PIN 或用 PUK 解锁被锁定的 Keycard",
        "重置卡片，贴卡自动识别卡片型号，清空卡内钱包与 PIN 码，恢复出厂设置（需已备好助记词）",
    )
    UiSnapshots.capture(test, "04-card-tools")
    test.runOnMainSync { host.backFromCardActions() }
    ui.await { host.state.value.page == HostPage.HOME }
    return "PASS: workbench, scan and three enrollment entries, network and temporary choices, card tools menu order and NFC-unavailable state"
}

/** Blank 12/24 grids and a public test prefix, with no screenshots or mnemonic export. */
fun checkWordLayoutUi(test: Instrumentation): String {
    val ui=UiActions(test)
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val host=activity.session
    ui.await{activity.hasWindowFocus()}
    ui.click("临时使用，助记词或贴卡")
    ui.click("导入助记词或 SeedQR，使用内置词表或相机")
    ui.click("Signet 测试网")
    ui.click("输入助记词")
    ui.await{host.state.value.page==HostPage.WORDS}
    UiSnapshots.capture(test,"07-word-entry-initial")
    ui.await{test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo;ui.find(test.uiAutomation.rootInActiveWindow,"字母 q")!=null}
    ui.onScreen("输入助记词");ui.onScreen("请在无人窥视的环境中操作。")
    val keys=ui.onScreen("字母 q")
    ui.onScreen("删除字母");ui.onScreen("12 词");ui.onScreen("24 词")
    UiSnapshots.capture(test,"07-words-12")
    ui.click("24 词")
    ui.await{host.state.value.seedDraft.targetWords==24}
    ui.seek("第 24 词，未输入")
    UiSnapshots.capture(test,"07-words-24")
    check(ui.onScreen("字母 q")==keys){"24-word grid moved the keyboard"}
    ui.onScreen("删除字母")
    ui.click("12 词")
    ui.click("字母 a");ui.click("字母 b")
    ui.seek("选择候选 1 · 第 1 词 · 2 个字母")
    check(ui.onScreen("字母 q")==keys){"candidate rows moved the keyboard"}
    check(ui.find(test.uiAutomation.rootInActiveWindow,"至少输入两个字母后显示候选词。")==null)
    test.sendStatus(1,Bundle().apply{putString("word_layout","PASS: 12/24 grid scroll, stable visible keyboard and candidates, no instructional text; no mnemonic entered")})
    test.runOnMainSync{host.requestEnd()}
    ui.seek("清空并离开？")
    UiSnapshots.capture(test,"31-end-session")
    ui.click("清空并离开")
    android.os.SystemClock.sleep(15000)
    error("word layout process survived shutdown")
}
