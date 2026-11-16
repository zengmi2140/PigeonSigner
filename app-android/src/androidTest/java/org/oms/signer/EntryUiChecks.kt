package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.session.HostPage

/** Exercise the prototype entry flow without entering secrets or touching a real card. */
fun checkEntryUi(test: Instrumentation, startupOnly: Boolean = false): String {
    val preferences = test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
    val editor = preferences.edit()
    editor.remove("startup_notice_revision")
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
    fun selected(label: String): Boolean {
        test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
        var node: android.view.accessibility.AccessibilityNodeInfo? = ui.find(test.uiAutomation.rootInActiveWindow, label)
        while (node != null) {
            if (node.isSelected || node.isChecked) return true
            node = node.parent
        }
        return false
    }
    fun checkSharedSelection() {
        ui.seek("选择地址类型")
        ui.onScreen("选择地址类型")
        ui.seek("原生隔离见证")
        ui.await { selected("原生隔离见证") }
        check(ui.find(test.uiAutomation.rootInActiveWindow, "派生路径") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "账户设置") == null)
    }
    ui.await { activity.hasWindowFocus() }
    check(host.state.value.page == HostPage.HOME || (startupOnly && host.state.value.page == HostPage.GUIDE))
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
    check(preferences.getInt("startup_notice_revision", 0) == 1)
    if (startupOnly) return "PASS: startup notice, centered title, same-row actions, scroll gate, back blocking, offline safety details and confirmation"
    val testNfc = isolateCardUiNfc(test, activity)
    if (UiSnapshots.enabled) {
        UiSnapshots.state(test, activity, host.state.value.copy(connectivity = org.oms.signer.session.Connectivity(true,true,false)), "01-offline-public-state-fixture")
        UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_FIRST_TAP), "10-card-pin-public-state-fixture")
    }
    ui.seek("测试网模式 · Signet")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "主网") == null)
    ui.onScreen("选择你的\n签名方式")
    check(ui.find(test.uiAutomation.rootInActiveWindow,"每一次签名，都从这里开始。") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow,"A LITTLE OFFLINE MESSENGER")==null)
    ui.click("应用设置")
    ui.seek("设置")
    ui.click("安全说明")
    ui.click("使用专用离线设备")
    ui.seek("1 · 使用专用离线设备")
    ui.click("返回")
    ui.seek("比特币网络")
    ui.await { selected("Signet") && !selected("主网") }
    ui.click("主网")
    ui.await { selected("主网") && !selected("Signet") }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, "测试网模式 · Signet") == null }
    ui.click("Signet")
    ui.await { selected("Signet") && !selected("主网") }
    ui.click("返回")
    UiSnapshots.capture(test,"02-home-signet")
    ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
    ui.await { host.state.value.page == HostPage.CARD_TYPES }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null)
    ui.seek("选择你的卡片钱包")
    UiSnapshots.capture(test,"03-card-types")
    ui.click("Keycard 4.0，先贴卡核验身份")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    ui.click("使用已登记卡，查看、备份或恢复本机卡片身份")
    ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
    ui.seek("从备份恢复")
    UiSnapshots.capture(test, "keycard-registry")
    ui.click("返回")
    ui.click("连接其他卡，贴卡核验身份并查看证书状态")
    ui.seek("首次贴卡")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "数字键 1") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "继续输入 PIN") == null)
    ui.await { testNfc.discover != null }
    val malformed = ResetUiChannel()
    test.runOnMainSync { testNfc.discover?.invoke(ResetTestTag(malformed)) }
    ui.seek("无法继续")
    check(malformed.closed && malformed.instructions == listOf(0xa4))
    check(ui.find(test.uiAutomation.rootInActiveWindow, "继续输入 PIN") == null)
    test.runOnMainSync { host.dismissError(); host.cancelCardIdentityFlow() }
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.CARD_TYPES }
    ui.click("Satochip，多种单签账户与卡内密钥隔离")
    ui.await { host.state.value.page == HostPage.CARD_VERSION }
    ui.click("Satochip 0.16，Applet 0.1 · ECDSA 与 Taproot 单签")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    val signingEntry = "签名交易，进入钱包，核对并签署交易"
    ui.click(signingEntry)
    ui.await { host.state.value.page == HostPage.ACCOUNT }
    checkSharedSelection()
    ui.seek("Taproot")
    UiSnapshots.capture(test, "card-016-address-type")
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.CARD_VERSION }
    UiSnapshots.capture(test,"03B-card-version")
    ui.click("Satochip 0.12，Applet 0.5 · 三种 ECDSA 单签账户")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "用前须知") == null)
    ui.seek("接下来做什么？")
    ui.seek("签名交易，进入钱包，核对并签署交易")
    ui.seek("初始化卡片")
    ui.seek("重置卡片")
    UiSnapshots.capture(test,"04-card-actions")
    ui.click(signingEntry)
    ui.await { host.state.value.page == HostPage.ACCOUNT && host.state.value.wallet == null }
    checkSharedSelection()
    check(ui.find(test.uiAutomation.rootInActiveWindow, "Taproot") == null)
    ui.click("多签")
    ui.seek("原生隔离见证 P2WSH")
    ui.click("账户编号加一")
    ui.onScreen("选择地址类型")
    ui.click("继续")
    ui.await { host.state.value.page == HostPage.CARD_FIRST_TAP && !host.state.value.cardWaitingForTap }
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS && host.state.value.wallet == null }
    repeat(3) { ui.click("返回") }
    ui.await { host.state.value.page == HostPage.HOME }
    ui.click("临时助记词，仅在当次会话载入手机内存，切出应用即结束会话")
    ui.await { host.state.value.page == HostPage.IMPORT }
    ui.seek("导入助记词")
    ui.seek("助记词仅用于本次会话。离开应用时，会话结束，并自动清除本次导入的数据。")
    ui.seek("扫描种子二维码")
    ui.seek("输入助记词")
    UiSnapshots.capture(test,"05-import")
    ui.click("扫描种子二维码")
    ui.await { host.state.value.page == HostPage.SEED_SCAN }
    val seed = SeedEntry()
    repeat(11) { seed.pushWord(0u) }
    seed.pushWord(3u)
    seed.finishWords()
    test.runOnMainSync { host.acceptScannedSeed(seed) }
    ui.click("不使用")
    ui.click("一致，继续")
    ui.await { host.state.value.page == HostPage.ACCOUNT && host.state.value.wallet == null }
    checkSharedSelection()
    ui.seek("Taproot")
    UiSnapshots.capture(test, "seed-address-type")
    ui.click("多签")
    ui.click("账户编号加一")
    ui.click("返回")
    ui.await { host.state.value.page == HostPage.FINGERPRINT }
    ui.click("一致，继续")
    checkSharedSelection()
    ui.click("多签")
    ui.await { selected("原生隔离见证 P2WSH") }
    ui.click("账户编号加一")
    ui.click("继续")
    ui.await {
        val state = host.state.value
        state.page == HostPage.WALLET && state.wallet?.accountType == AccountType.P2WSH &&
            state.wallet?.let { it.account.toLong() == 1L } == true
    }
    test.sendStatus(1, Bundle().apply { putString("entry_ui", "PASS: shared seed/card address type entry, back, PIN handoff and selected seed wallet") })
    return "PASS: prototype entry UI"
}

/** Blank 12/24 grids and a public test prefix, with no screenshots or mnemonic export. */
fun checkWordLayoutUi(test: Instrumentation): String {
    val ui=UiActions(test)
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val host=activity.session
    ui.await{activity.hasWindowFocus()}
    ui.click("临时助记词，仅在当次会话载入手机内存，切出应用即结束会话")
    ui.click("输入助记词")
    ui.await{host.state.value.page==HostPage.WORDS}
    UiSnapshots.capture(test,"07-word-entry-initial")
    ui.await{test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo;ui.find(test.uiAutomation.rootInActiveWindow,"字母 q")!=null}
    ui.onScreen("输入助记词");ui.onScreen("请在无人窥视的环境中操作。")
    val keys=ui.onScreen("字母 q")
    ui.onScreen("删除字母");ui.onScreen("12 词");ui.onScreen("24 词")
    UiSnapshots.capture(test,"07-words-12")
    ui.click("24 词")
    ui.await{host.state.value.targetWords==24}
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
    ui.seek("结束本次会话？")
    UiSnapshots.capture(test,"31-end-session")
    ui.click("结束并返回")
    android.os.SystemClock.sleep(15000)
    error("word layout process survived shutdown")
}
