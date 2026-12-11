package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.HostPage
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.returnToSource
import java.io.DataInputStream

/** Creates one explicitly named public Signet fixture through the real authenticated registry. */
internal fun prepare160AuthFixture(test: Instrumentation): String {
    val activity = startEntryHome(test)
    val profiles = MainActivity::class.java.getDeclaredField("walletProfiles").apply { isAccessible = true }
        .get(activity) as WalletProfileHostCoordinator
    val ui = UiActions(test)
    ui.await { profiles.startup.state.value.stage != WalletProfileStage.Checking }
    check(profiles.startup.state.value.stage == WalletProfileStage.Open) {
        "a wallet registry already exists; refusing to create the fixture"
    }
    val account = PublicWalletAccount(AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null)
    val fixture = WalletEnrollmentResult(
        account,
        WalletSignerBinding("02" + "11".repeat(32), org.oms.signer.bindings.CardModel.SATOCHIP_V0_16),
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

/** Exercises only the changed card-init word-entry, review, and PIN-management controls with public fixtures. */
internal fun checkFocused160Ui(test: Instrumentation, scenario: String, statusFile: String) {
    if (scenario == "card") {
        val activity = awaitSessionActivity()
        isolateCardUiNfc(test, activity)
        val host = activity.session
        val ui = UiActions(test)
        ui.await { host.state.value.page == HostPage.CARD_PIN_MANAGE && host.state.value.cardPinManage != null }
        ui.seek("贴卡识别")
        ui.seek("将卡片贴在手机背面感应区，完成前请勿移开。这一步仅读取状态，不输入 PIN。")
        UiSnapshots.capture(test, "160-card-pin-management")
        if (UiSnapshots.enabled) {
            val probe = org.oms.signer.bindings.CardCredentialProbe(
                model = org.oms.signer.bindings.CardModel.KEYCARD4, initialized = true, seeded = true,
                pinBlocked = false, pinTriesRemaining = 3u, pukTriesRemaining = 5u, registered = true,
                identityPublicKey = null, identityFingerprint = null, issuer = null,
                supportsPukUnblock = true, requiresFirstUseRiskConfirmation = false,
                pinRules = org.oms.signer.bindings.CardPinRules(6u, 6u, true, 12u),
            )
            for ((stage, name) in listOf(
                org.oms.signer.session.CardPinManageStage.ENTER_OLD_PIN to "pin-manage-old-pin-public",
                org.oms.signer.session.CardPinManageStage.ENTER_PUK to "pin-manage-puk-public",
            )) {
                val view = org.oms.signer.session.CardPinManageView(stage = stage, probe = probe, expectedCardLabel = "Keycard #1")
                // Settling waitingForTap=false first ensures any in-flight NFC cancel callback fires before the snapshot.
                UiSnapshots.state(test, activity, host.state.value.copy(cardPinManage = view), name, inspect = {
                    val field = host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST")
                    val mutable = field.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
                    if (mutable.value.cardPinManage?.stage != stage) {
                        test.runOnMainSync { mutable.value = mutable.value.copy(cardPinManage = view) }
                        test.waitForIdleSync()
                        android.os.SystemClock.sleep(250)
                    }
                })
            }
        }
        writeSessionStatus(test, statusFile, "PASS: focused 160 card UI")
        SystemClock.sleep(500)
        test.runOnMainSync { host.endSession() }
        SystemClock.sleep(15_000)
        error("focused card UI session survived termination")
    }
    val ui = UiActions(test)
    val activity = if (scenario == "words") {
        val initActivity = openCardInit(test)
        val host = initActivity.session
        ui.click("导入已有助记词")
        ui.await { host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS && !host.state.value.busy }
        ui.click("24 词")
        ui.await { host.state.value.cardInit?.wordCount == 24 && !host.state.value.busy }
        ui.seek("第 24 词，未输入")
        ui.onScreen("字母 q")
        ui.click("12 词")
        ui.await { host.state.value.cardInit?.wordCount == 12 && !host.state.value.busy }
        ui.seek("第 12 词，未输入")
        repeat(12) { index ->
            ui.click("字母 a")
            ui.click("字母 b")
            ui.click("选择候选 1 · 第 ${index + 1} 词 · 2 个字母")
            ui.await { host.state.value.cardInit?.enteredWords == index + 1 && !host.state.value.busy }
        }
        ui.click("继续")
        ui.await { host.state.value.cardInit?.notice != null && host.state.value.cardInit?.enteredWords == 12 && !host.state.value.busy }
        ui.seek("助记词校验未通过。请对照纸质备份检查词和顺序，点按单词即可修改。")
        ui.click("第 12 词，已输入，点按修改")
        ui.await { host.state.value.cardInit?.editingPosition == 11 }
        for (letter in "abou") ui.click("字母 $letter")
        ui.click("选择候选 1 · 第 12 词 · 4 个字母")
        ui.await { host.state.value.cardInit?.editingPosition == null && host.state.value.cardInit?.enteredWords == 12 && !host.state.value.busy }
        ui.click("继续")
        ui.await { host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE && !host.state.value.busy }

        // Reset back to SOURCE and run generated-route 24-word REENTER double-column grid + inplace edit + explicit submit.
        test.runOnMainSync { host.cardInit.returnToSource() }
        ui.await { host.state.value.cardInit?.stage == CardInitStage.SOURCE && !host.state.value.busy }
        ui.click("创建新的助记词")
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
        ui.click("贴卡获取随机数")
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == true }
        val entropyToken = checkNotNull(host.state.value.cardInit).tapToken
        val entropyChannel = object : org.oms.signer.bindings.CardChannel {
            override fun transmit(apdu: ByteArray) = byteArrayOf(0x90.toByte(), 0x00)
            override fun isConnected() = true
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        test.runOnMainSync { host.cardInit.onChannel(entropyChannel, entropyToken) }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.COPY_GUIDE }
        ui.click("显示助记词")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.SHOW_WORD }
        val dict = dictionary(test)
        val shown = IntArray(24) { host.cardInit.displayedWord(it) }
        ui.click("已全部抄写，开始核对")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.REENTER }
        ui.seek("第 24 词，未输入")
        typeWord(ui, dict, shown[0], 0)
        ui.click("第 1 词，已输入，点按修改")
        ui.await { host.state.value.cardInit?.editingPosition == 0 }
        typeWord(ui, dict, shown[0], 0)
        ui.await { host.state.value.cardInit?.editingPosition == null && host.state.value.cardInit?.enteredWords == 1 }
        for (pos in 1 until 24) {
            ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == pos }
            typeWord(ui, dict, shown[pos], pos)
        }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == 24 }
        java.util.Arrays.fill(shown, 0)
        ui.click("继续")
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE }
        initActivity
    } else {
        val profileActivity = openCardProfileWallet(test)
        val host = profileActivity.session
        val payload = test.context.assets.open("review.psbt").use { it.readBytes() }
        test.runOnMainSync {
            host.showPsbtScanner()
            host.publicScanResult(PublicScanResult.Psbt(payload))
        }
        ui.await { host.state.value.page == HostPage.REVIEW && !host.state.value.busy }
        ui.seek("审核交易")
        UiSnapshots.capture(test, "160-review-at-entry")
        val lockedSlider = ui.seek("滑动确认交易")
        check(!lockedSlider.isEnabled) {
            "long review slider state: ${lockedSlider.stateDescription}; scroll hint visible: " +
                (ui.find(test.uiAutomation.rootInActiveWindow, "向下滚动查看完整内容后确认") != null)
        }
        ui.dragReviewSlider()
        check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed)
        ui.scrollToBottom()
        UiSnapshots.capture(test, "160-review-before-slide")
        for (fraction in listOf(0f, 0.45f, 0.85f)) {
            ui.dragReviewSlider(fraction)
            SystemClock.sleep(250)
            check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed) {
                "tap or a partial slide confirmed the transaction: $fraction"
            }
        }
        UiSnapshots.capture(test, "160-review-after-partial-slide")
        ui.dragReviewSlider()
        ui.await { host.state.value.page == HostPage.CARD_REAUTHORIZE && !host.state.value.busy }
        UiSnapshots.capture(test, "160-review-after-confirmation")
        profileActivity
    }
    val host = activity.session

    if (scenario == "review") {
        ui.click("返回")
        ui.await { host.state.value.page == HostPage.REVIEW && !host.state.value.busy }
        ui.click("放弃交易")
        ui.await { host.state.value.page == HostPage.WALLET && !host.state.value.busy }
        ui.click("返回")
    } else test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    val summary = "PASS: focused 160 $scenario UI"
    test.sendStatus(1, Bundle().apply { putString("focused_ui_checks", summary) })
    writeSessionStatus(test, statusFile, summary)
    ui.click(org.oms.signer.session.sessionExitCopy(host.state.value).confirmLabel)
    SystemClock.sleep(15_000)
    error("focused UI session survived termination")
}
