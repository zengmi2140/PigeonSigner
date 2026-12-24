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

internal fun publicSignetEnrollment(): WalletEnrollmentResult {
    val account = PublicWalletAccount(AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "64D6B690",
        "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null)
    val fixture = WalletEnrollmentResult(
        account,
        WalletSignerBinding(TEST_CARD_PUBKEY_HEX, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16),
    )
    check(fixture.validate(AppNetwork.SIGNET))
    return fixture
}

private const val TEST_WALLET = "160-UI-TEST-Signet"
private const val RENAMED_WALLET = "160-UI-TEST-Renamed"

/** Only the explicit create phase may add the public fixture to an empty, protected installation. */
internal fun prepare160AuthFixture(test: Instrumentation, args: Bundle): String {
    val phase = args.getString("phase")
    require(phase == "create" || phase == "rename" || phase == "verify")
    val expectedId = if (phase == "create") null else java.util.UUID.fromString(requireNotNull(args.getString("profile_id")))
    val fixture = publicSignetEnrollment()
    val activity = startEntryHome(test)
    val profiles = MainActivity::class.java.getDeclaredField("walletProfiles").apply { isAccessible = true }
        .get(activity) as WalletProfileHostCoordinator
    val cards = MainActivity::class.java.getDeclaredField("cardRegistry").apply { isAccessible = true }
        .get(activity) as org.oms.signer.session.CardIdentityRegistry
    test.sendStatus(1, Bundle().apply { putString("auth_fixture", "Waiting for protected home") })
    val deadline = SystemClock.elapsedRealtime() + 240_000
    while (true) {
        val state = profiles.startup.state.value
        check(state.stage != WalletProfileStage.Failed)
        if (state.stage == WalletProfileStage.Open && activity.hasWindowFocus()) break
        check(SystemClock.elapsedRealtime() < deadline) { "Protected home did not open" }
        SystemClock.sleep(200)
    }
    test.waitForIdleSync()
    val initial = profiles.startup.state.value
    check(initial.stage == WalletProfileStage.Open && initial.passwordProtectionEnabled)
    if (args.getString("suite") == "isolatedAuth") {
        return checkIsolatedAuth(test, phase, expectedId, fixture)
    }
    val records = cards.readAll()
    if (phase == "create") {
        check(initial.profiles.isEmpty() && records.isEmpty()) { "Refusing nonempty wallet or card registry" }
        test.runOnMainSync {
            check(profiles.startup.state.value === initial && activity.hasWindowFocus())
            profiles.acceptEnrollment(fixture)
            profiles.saveEnrollment(TEST_WALLET, "160-UI-TEST")
        }
    } else {
        val saved = initial.profiles.single()
        check(saved.profileId == expectedId && saved.account == fixture.account && saved.signerBinding == fixture.binding)
        check(saved.colorSlot == 0 && saved.name == if (phase == "rename") TEST_WALLET else RENAMED_WALLET)
        check(records.single().keyHex.equals(TEST_CARD_PUBKEY_HEX, ignoreCase = true))
        if (phase == "rename") test.runOnMainSync {
            check(profiles.startup.state.value === initial && activity.hasWindowFocus())
            profiles.editProfile(saved.profileId) { it.rename(saved.profileId, RENAMED_WALLET) }
        }
    }
    val wanted = if (phase == "create") TEST_WALLET else RENAMED_WALLET
    val end = SystemClock.elapsedRealtime() + 20_000
    while (SystemClock.elapsedRealtime() < end) {
        val state = profiles.startup.state.value
        check(state.stage == WalletProfileStage.Open && state.passwordProtectionEnabled)
        check(profiles.enrollmentSaveError == null && profiles.profileEditError == null)
        val saved = state.profiles.singleOrNull()
        if (saved?.name == wanted) {
            check(saved.account == fixture.account && saved.signerBinding == fixture.binding && saved.colorSlot == 0)
            check(expectedId == null || saved.profileId == expectedId)
            val record = cards.readAll().single()
            check(record.model == fixture.binding.cardModel && record.keyHex.equals(TEST_CARD_PUBKEY_HEX, ignoreCase = true))
            test.sendStatus(1, Bundle().apply { putString("fixture_id", saved.profileId.toString()) })
            return "PASS: protected public Signet fixture $phase, KEK=" + checkProfileWrappingKey()
        }
        SystemClock.sleep(100)
    }
    error("Fixture operation did not finish")
}

/** Exercises only the changed card-init word-entry, review, and PIN-management controls with public fixtures. */
internal fun checkFocused160Ui(test: Instrumentation, scenario: String, statusFile: String) {
    if (scenario == "card") {
        val activity = awaitSessionActivity()
        isolateCardUiNfc(test, activity)
        val host = activity.session
        val ui = UiActions(test)
        ui.await { host.state.value.page == HostPage.CARD_PIN_MANAGE && host.state.value.cardPinManage != null }
        ui.seek(R.string.card_manage_tap_identify)
        ui.seek(R.string.card_manage_read_target, ui.string(R.string.card_manage_card_placeholder))
        UiSnapshots.capture(test, "160-card-pin-management")
        if (UiSnapshots.enabled) {
            val probe = org.oms.signer.bindings.CardCredentialProbe(
                model = org.oms.signer.bindings.CardModel.KEYCARD4, initialized = true, seeded = true,
                pinBlocked = false, pinTriesRemaining = 3u, pukTriesRemaining = 5u, registered = true,
                identityPublicKey = null, identityFingerprint = null, issuer = null,
                supportsPukUnblock = true,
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
        ui.click(R.string.card_init_import_backup)
        ui.await { host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS && !host.state.value.busy }
        ui.click(R.string.card_init_words_24)
        ui.await { host.state.value.cardInit?.wordCount == 24 && !host.state.value.busy }
        ui.seek(R.string.card_init_word_status, 24, ui.string(R.string.card_init_empty))
        ui.onScreen(R.string.card_init_letter, "q")
        ui.click(R.string.card_init_words_12)
        ui.await { host.state.value.cardInit?.wordCount == 12 && !host.state.value.busy }
        ui.seek(R.string.card_init_word_status, 12, ui.string(R.string.card_init_empty))
        repeat(12) { index ->
            ui.click(R.string.card_init_letter, "a")
            ui.click(R.string.card_init_letter, "b")
            ui.click(ui.candidate(1, index + 1, 2))
            ui.await { host.state.value.cardInit?.enteredWords == index + 1 && !host.state.value.busy }
        }
        ui.click(R.string.card_init_continue_action)
        ui.await { host.state.value.cardInit?.notice != null && host.state.value.cardInit?.enteredWords == 12 && !host.state.value.busy }
        ui.seek(R.string.card_init_invalid_checksum)
        ui.click(R.string.card_init_word_status, 12, ui.string(R.string.card_init_filled))
        ui.await { host.state.value.cardInit?.editingPosition == 11 }
        for (letter in "abou") ui.click(R.string.card_init_letter, letter.toString())
        ui.click(ui.candidate(1, 12, 4))
        ui.await { host.state.value.cardInit?.editingPosition == null && host.state.value.cardInit?.enteredWords == 12 && !host.state.value.busy }
        ui.click(R.string.card_init_continue_action)
        ui.await { host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE && !host.state.value.busy }

        // Reset back to SOURCE and run generated-route 24-word REENTER double-column grid + inplace edit + explicit submit.
        test.runOnMainSync { host.cardInit.returnToSource() }
        ui.await { host.state.value.cardInit?.stage == CardInitStage.SOURCE && !host.state.value.busy }
        ui.click(R.string.card_init_create_phrase)
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
        ui.click(R.string.card_init_tap_entropy)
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
        ui.click(R.string.card_init_reveal_phrase)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.SHOW_WORD }
        val dict = dictionary(test)
        val shown = IntArray(24) { host.cardInit.displayedWord(it) }
        ui.click(R.string.card_init_start_verification)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.REENTER }
        ui.seek(R.string.card_init_word_status, 24, ui.string(R.string.card_init_empty))
        typeWord(ui, dict, shown[0], 0)
        ui.click(R.string.card_init_word_status, 1, ui.string(R.string.card_init_filled))
        ui.await { host.state.value.cardInit?.editingPosition == 0 }
        typeWord(ui, dict, shown[0], 0)
        ui.await { host.state.value.cardInit?.editingPosition == null && host.state.value.cardInit?.enteredWords == 1 }
        for (pos in 1 until 24) {
            ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == pos }
            typeWord(ui, dict, shown[pos], pos)
        }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == 24 }
        java.util.Arrays.fill(shown, 0)
        ui.click(R.string.card_init_continue_action)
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
        ui.seek(R.string.common_review_tx)
        UiSnapshots.capture(test, "160-review-at-entry")
        val lockedSlider = ui.seek(R.string.review_slide_to_sign)
        check(!lockedSlider.isEnabled) {
            "long review slider state: ${lockedSlider.stateDescription}; scroll hint visible: " +
                (ui.find(test.uiAutomation.rootInActiveWindow, R.string.review_scroll_full_transaction) != null)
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
        ui.click(R.string.common_back)
        ui.await { host.state.value.page == HostPage.REVIEW && !host.state.value.busy }
        ui.click(R.string.signing_abandon_confirm)
        ui.await { host.state.value.page == HostPage.WALLET && !host.state.value.busy }
        ui.click(R.string.common_back)
    } else test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    val summary = "PASS: focused 160 $scenario UI"
    test.sendStatus(1, Bundle().apply { putString("focused_ui_checks", summary) })
    writeSessionStatus(test, statusFile, summary)
    ui.click(org.oms.signer.session.sessionExitCopy(host.state.value).confirmLabel)
    SystemClock.sleep(15_000)
    error("focused UI session survived termination")
}
