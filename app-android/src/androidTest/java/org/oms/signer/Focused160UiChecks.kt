package org.oms.signer

import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.HostPage
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletSignerBinding
import java.io.DataInputStream

/** Creates one explicitly named public Signet fixture through the real authenticated registry. */
internal fun prepare160AuthFixture(test: Instrumentation): String {
    val activity = startEntryHome(test)
    val profiles = MainActivity::class.java.getDeclaredField("walletProfiles").apply { isAccessible = true }
        .get(activity) as WalletProfileHostCoordinator
    val ui = UiActions(test)
    ui.await { profiles.startup.state.value.stage != WalletProfileStage.Checking }
    check(profiles.startup.state.value.stage == WalletProfileStage.Disabled) {
        "a wallet registry already exists; refusing to create the fixture"
    }
    val account = PublicWalletAccount(AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null)
    val fixture = WalletEnrollmentResult(
        account,
        WalletSignerBinding.BoundCard("02" + "11".repeat(32), org.oms.signer.bindings.CardModel.SATOCHIP_V0_16),
    )
    check(fixture.validate(AppNetwork.SIGNET))
    test.runOnMainSync {
        profiles.acceptEnrollment(fixture)
        profiles.saveEnrollment("160-UI-TEST-Signet", "160-UI-TEST")
    }
    test.sendStatus(1, Bundle().apply { putString("auth_fixture", "Waiting for system authentication") })
    val deadline = SystemClock.elapsedRealtime() + 240_000
    while (SystemClock.elapsedRealtime() < deadline) {
        if (profiles.startup.state.value.profiles.any { it.name == "160-UI-TEST-Signet" }) {
            return "PASS: public Signet fixture saved with system authentication"
        }
        profiles.enrollmentSaveError?.let { error("fixture save failed: $it") }
        SystemClock.sleep(200)
    }
    error("system authentication did not complete")
}

/** Exercises only the changed seed-entry and review controls with public fixtures. */
internal fun checkFocused160Ui(test: Instrumentation, scenario: String, statusFile: String) {
    if (scenario == "card") {
        val activity = awaitSessionActivity()
        isolateCardUiNfc(test, activity)
        val host = activity.session
        val ui = UiActions(test)
        ui.await { host.state.value.page == HostPage.CARD_PIN_MANAGE && host.state.value.cardPinManage != null }
        ui.seek("贴卡识别卡片与 PIN 状态")
        ui.seek("自动识别 Satochip 0.12 / 0.16 或 Keycard 4.0，并匹配本机已登记卡片；不会发送任何 PIN 或 PUK。")
        UiSnapshots.capture(test, "160-card-pin-management")
        writeSessionStatus(test, statusFile, "PASS: focused 160 card UI")
        SystemClock.sleep(500)
        test.runOnMainSync { host.endSession() }
        SystemClock.sleep(15_000)
        error("focused card UI session survived termination")
    }
    val activity = openImportPage(test)
    val host = activity.session
    val ui = UiActions(test)
    ui.await { !host.state.value.busy }

    if (scenario == "words") {
        ui.click("输入助记词")
        ui.await { host.state.value.page == HostPage.WORDS && !host.state.value.busy }
        ui.click("24 词")
        ui.await { host.state.value.seedDraft.targetWords == 24 && !host.state.value.busy }
        ui.seek("第 24 词，未输入")
        ui.onScreen("字母 q")
        ui.click("12 词")
        ui.await { host.state.value.seedDraft.targetWords == 12 && !host.state.value.busy }
        ui.seek("第 12 词，未输入")
        repeat(12) { index ->
            ui.click("字母 a")
            ui.click("字母 b")
            ui.click("选择候选 1 · 第 ${index + 1} 词 · 2 个字母")
            ui.await { host.state.value.seedDraft.wordCount == index + 1 && !host.state.value.busy }
        }
        ui.click("确认并校验")
        ui.await { host.state.value.seedDraft.wordsRejected && host.state.value.seedDraft.wordCount == 12 && !host.state.value.busy }
        ui.seek("助记词校验和无效。请对照你的纸质备份检查，点击输错的单词即可直接修改。")
        ui.click("第 12 词，已输入，点按修改")
        ui.await { host.state.value.seedDraft.editingWord == 11 }
        for (letter in "abou") ui.click("字母 $letter")
        ui.click("选择候选 1 · 第 12 词 · 4 个字母")
        ui.await { host.state.value.seedDraft.editingWord == null && host.state.value.seedDraft.wordCount == 12 && !host.state.value.busy }
        ui.click("确认并校验")
        ui.await { host.state.value.page == HostPage.PASSPHRASE_CHOICE && !host.state.value.busy }
    } else {
        test.runOnMainSync { host.showSeedScanner() }
        val entry = SeedEntry()
        DataInputStream(test.context.assets.open("review-words.bin")).use { input ->
            repeat(12) { entry.pushWord(input.readUnsignedShort().toUShort()) }
        }
        entry.finishWords()
        test.runOnMainSync { host.acceptScannedSeed(entry) }
        ui.click("不使用密码短语（推荐大多数用户）")
        ui.await { host.state.value.page == HostPage.FINGERPRINT && !host.state.value.busy }
        ui.click("指纹一致，继续")
        ui.await { host.state.value.page == HostPage.ACCOUNT && !host.state.value.busy }
        ui.click("继续")
        ui.await { host.state.value.page == HostPage.WALLET && !host.state.value.busy }
        val payload = test.context.assets.open("review.psbt").use { it.readBytes() }
        test.runOnMainSync {
            host.showPsbtScanner()
            host.publicScanResult(PublicScanResult.Psbt(payload))
        }
        ui.await { host.state.value.page == HostPage.REVIEW && !host.state.value.busy }
        ui.seek("审核交易")
        check(ui.find(test.uiAutomation.rootInActiveWindow, "确认并签名") == null) {
            "the long review was confirmable before scrolling"
        }
        ui.scrollToBottom()
        val bounds = ui.onScreen("确认并签名")
        UiSnapshots.capture(test, "160-review-before-slide")
        dragReviewSlider(test, bounds, 0.45f)
        SystemClock.sleep(400)
        check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed) {
            "a partial slide confirmed the transaction"
        }
        UiSnapshots.capture(test, "160-review-after-partial-slide")
        dragReviewSlider(test, bounds, 0.98f)
        ui.await { host.state.value.page == HostPage.SIGNED_QR && !host.state.value.busy }
        ui.onScreen("签名交易二维码")
        UiSnapshots.capture(test, "160-review-after-confirmation")
    }

    ui.click("结束会话")
    ui.await { host.state.value.endConfirmation }
    val summary = "PASS: focused 160 $scenario UI"
    test.sendStatus(1, Bundle().apply { putString("focused_ui_checks", summary) })
    writeSessionStatus(test, statusFile, summary)
    ui.click("清空并离开")
    SystemClock.sleep(15_000)
    error("focused UI session survived termination")
}

private fun dragReviewSlider(test: Instrumentation, bounds: Rect, fraction: Float) {
    val density = test.targetContext.resources.displayMetrics.density
    val startX = bounds.left + 28f * density
    val endX = startX + (bounds.width() - 56f * density) * fraction
    val y = bounds.centerY().toFloat()
    val downTime = SystemClock.uptimeMillis()
    fun send(action: Int, x: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) }
        finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, startX)
    repeat(12) { index ->
        SystemClock.sleep(16)
        send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * (index + 1) / 12f)
    }
    send(MotionEvent.ACTION_UP, endX)
}
