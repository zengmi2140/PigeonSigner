package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage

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
    ui.click("应用设置")
    ui.seek("设置")
    ui.seek("安全与偏好")
    ui.seek("简体中文")
    UiSnapshots.capture(test, "settings-root")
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
    ui.seek("点选组件查看随应用提供的完整许可与声明。")
    ui.click("查看声明")
    ui.seek("收起声明")
    UiSnapshots.capture(test, "settings-licenses")
    ui.click("收起声明")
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
        ui.seek("卡片连接中断")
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
    UiSnapshots.state(test, activity, original.copy(page = HostPage.CARD_FINGERPRINT, fingerprint = "73c5da0a"), "refinement-fingerprint") {
        ui.seek("核对钱包指纹")
        ui.seek("73c5da0a")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "YOUR WALLET") == null)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "卡片身份") == null)
    }
    UiSnapshots.state(test, activity, original.copy(page = HostPage.CARD_ACTIONS), "refinement-card-entry-public-fixture") {
        test.runOnMainSync { host.beginCardInit(test.targetContext.assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }) }
        val firstInput = host.state.value.copy(page = HostPage.CARD_INIT,
            cardInit = org.oms.signer.session.CardInitView(
                stage = org.oms.signer.session.CardInitStage.PASSPHRASE,
                passphraseLength = 3,
                passphraseReviewing = true,
            ))
        UiSnapshots.state(test, activity, firstInput, "refinement-card-passphrase-first-public-fixture") {
            ui.click("显示明文核对")
            ui.seek("隐藏明文")
            UiSnapshots.state(
                test,
                activity,
                firstInput.copy(cardInit = firstInput.cardInit?.copy(passphraseLength = 0)),
                "refinement-card-passphrase-cleared-public-fixture",
            ) {
                UiSnapshots.state(
                    test,
                    activity,
                    firstInput.copy(cardInit = firstInput.cardInit?.copy(passphraseLength = 3)),
                    "refinement-card-passphrase-reentered-public-fixture",
                ) {
                    ui.seek("显示明文核对")
                    check(ui.find(test.uiAutomation.rootInActiveWindow, "隐藏明文") == null)
                }
            }
        }
    }
    return "PASS: settings navigation and language, status pages, blank passphrase modes, all keys reachable, fingerprint and unique titles; no secret entered"
}
