package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import org.oms.signer.session.HostPage

/** Blank public UI states only; no secret values, product hooks, or backend operations. */
fun checkUiRefinement(test: Instrumentation, settingsOnly: Boolean = false): String {
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    check(host.state.value.page == HostPage.HOME)
    check(UiSnapshots.enabled) { "blank-state UI checks require Debug capture_ui=true" }
    val original = host.state.value
    ui.click("应用设置")
    ui.seek("设置")
    ui.seek("简体中文")
    ui.click("Signet 测试网")
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.SIGNET }
    ui.seek("测试网模式 (Signet)")
    ui.click("比特币主网（默认）")
    ui.await { host.state.value.homeNetwork == org.oms.signer.bindings.AppNetwork.BITCOIN }
    check(ui.find(test.uiAutomation.rootInActiveWindow, "测试网模式 (Signet)") == null)
    ui.click("安全说明")
    ui.click("使用专用离线设备")
    ui.seek("1 · 使用专用离线设备")
    ui.click("返回")
    ui.click("使用指南")
    ui.seek("1 · 准备专用离线手机")
    ui.click("返回")
    ui.click("关于 Pigeon Signer")
    ui.click("开源许可")
    ui.seek("点选组件查看随应用提供的完整许可与声明。")
    ui.click("查看声明")
    ui.seek("收起声明")
    ui.click("收起声明")
    ui.click("返回")
    ui.seek("开源许可")
    UiSnapshots.capture(test, "settings-about")
    ui.click("返回")
    UiSnapshots.capture(test, "settings-root")
    ui.click("返回")
    ui.seek("我的钱包")
    if (settingsOnly) return "PASS: settings root, safety directory, usage, about, license navigation and return"
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE), "refinement-passphrase-blank") {
        ui.seek("输入密码短语")
        val bounds = ui.onScreen("输入密码短语")
        val window = android.graphics.Rect()
        checkNotNull(test.uiAutomation.rootInActiveWindow).getBoundsInScreen(window)
        check(kotlin.math.abs(bounds.centerX() - window.centerX()) <= 3) { "passphrase title is not centered" }
        ui.seek("核对密码短语")
        ui.seek("键 z")
        ui.click("数字与符号")
        ui.seek("键 ~")
        ui.seek("核对密码短语")
        UiSnapshots.capture(test, "refinement-passphrase-symbols")
        ui.click("高级字符")
        ui.seek("码点 F")
        ui.seek("删除一位码点")
        ui.seek("确认码点")
        UiSnapshots.capture(test, "refinement-passphrase-unicode")
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.FINGERPRINT, fingerprint = "73c5da0a"), "refinement-fingerprint") {
        ui.seek("核对钱包指纹")
        ui.seek("指纹一致，继续")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "YOUR WALLET") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "卡片身份") == null)
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE_CHOICE), "refinement-passphrase-choice") {
        ui.seek("不使用密码短语（推荐大多数用户）")
        ui.seek("输入密码短语（高级用户）")
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE, seedDraft = original.seedDraft.copy(passphraseLength = 3, passphraseReviewing = true)), "refinement-passphrase-review") {
        ui.seek("确认并继续")
        ui.seek("返回修改")
        ui.seek("密码短语已显示，请在屏幕上核对")
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.PASSPHRASE_CHOICE), "refinement-passphrase-reviewed-public-fixture") {
        test.runOnMainSync {
            host.showPassphraseEntry()
            for (point in intArrayOf(0x41, 0x20, 0x4e2d, 0x1f642, 0x301)) host.typeScalar(point)
        }
        try {
            ui.seek("显示密码短语")
            ui.click("显示密码短语")
            ui.seek("隐藏密码短语")
            check(ui.find(test.uiAutomation.rootInActiveWindow, "A 中") == null) { "secret input entered semantics" }
            UiSnapshots.capture(test, "refinement-passphrase-visible-public-fixture")
            ui.click("核对密码短语")
            ui.seek("确认并继续")
            ui.seek("返回修改")
            UiSnapshots.capture(test, "refinement-passphrase-confirm-public-fixture")
            ui.click("返回修改")
            test.runOnMainSync { check(!host.state.value.seedDraft.passphraseReviewing && host.state.value.seedDraft.passphraseLength == 5) }
            ui.click("清空")
            ui.seek("显示密码短语")
            test.runOnMainSync { host.typeScalar(0x42) }
            ui.seek("显示密码短语")
            check(ui.find(test.uiAutomation.rootInActiveWindow, "隐藏密码短语") == null)
        } finally { test.runOnMainSync { host.backToPassphraseChoice() } }
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.CARD_ACTIONS), "refinement-card-entry-public-fixture") {
        test.runOnMainSync { host.beginCardInit(test.targetContext.assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }) }
        val firstInput = host.state.value.copy(page = HostPage.CARD_INIT,
            cardInit = org.oms.signer.session.CardInitView(stage = org.oms.signer.session.CardInitStage.PASSPHRASE, passphraseLength = 3))
        UiSnapshots.state(test, activity, firstInput, "refinement-card-passphrase-first-public-fixture") {
            ui.click("显示密码短语")
            ui.seek("隐藏密码短语")
            UiSnapshots.state(test, activity, firstInput.copy(cardInit = firstInput.cardInit?.copy(stage = org.oms.signer.session.CardInitStage.PASSPHRASE_REPEAT)),
                "refinement-card-passphrase-repeat-public-fixture") {
                ui.seek("显示密码短语")
                check(ui.find(test.uiAutomation.rootInActiveWindow, "隐藏密码短语") == null)
            }
        }
    }
    return "PASS: settings navigation and language, blank passphrase modes, all keys reachable, fingerprint and unique titles; no secret entered"
}
