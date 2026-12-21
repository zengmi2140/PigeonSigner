package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage

private fun walletHex(text: String): ByteArray = decodeTestHex(text)

/**
 * The Keycard wallet pages with real Rust backup entry and a scripted identity, so no seed
 * reaches a card. The write tap is refused before any PIN because the scripted certificate
 * is not the identified identity; the remaining result pages use public synthetic states.
 */
fun checkKeycardWalletUi(test: Instrumentation): String {
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_MANAGE, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_WALLET_STATUS, 600_000)
}

/** Session side: the identified card's no-wallet route to the wallet pages. */
internal fun keycardWalletSession(test: Instrumentation) {
    val certificate = walletHex(
        "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" +
            "ebbaed6f0203e3fe193538f047ecb28f68dcbb2aa31eadb8fa0db947d74fc87426" +
            "8dd2a2c9ba354c678e363ceebb1b09d4186c6e1d418c006efbf92589f734f900")
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    val host = activity.session
    val ui = UiActions(test)
    tapManageCard(test, ui, host, platform, pinSet = true, hasWallet = false)
    ui.click(R.string.card_manage_create_or_import)
    ui.await { host.state.value.cardInit?.stage == CardInitStage.SOURCE && !host.state.value.busy }
    ui.seek(R.string.card_init_choose_source)
    ui.await {
        ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_create_phrase) != null &&
            ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_import_backup) != null
    }
    UiSnapshots.capture(test, "keycard-wallet-source")

    // Choose backup import -> direct 12 words -> no passphrase -> fingerprint -> PIN -> tap write -> result.
    ui.click(R.string.card_init_import_backup)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.BACKUP_WORDS &&
        host.state.value.cardInit?.wordCount == 12 }
    val words = dictionary(test)
    // Public A-014 integration fixture; never fund it.
    val vector = intArrayOf(75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788)
    for (position in 0 until 12) {
        ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == position }
        typeWord(ui, words, vector[position], position)
    }
    ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == 12 }
    ui.click(R.string.card_init_continue_action)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.PASSPHRASE_CHOICE }
    ui.click(R.string.card_init_no_passphrase)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.FINGERPRINT }
    ui.seek(R.string.card_init_verify_fingerprint)
    UiSnapshots.capture(test, "keycard-wallet-fingerprint")
    ui.click(R.string.card_init_matches)
    ui.await { host.state.value.cardInit?.stage == CardInitStage.PIN }
    ui.seek(R.string.card_init_keycard_pin)
    for (digit in intArrayOf(2, 4, 6, 8, 1, 0)) ui.click(R.string.card_access_digit, digit)
    UiSnapshots.capture(test, "keycard-wallet-pin")
    ui.click(R.string.card_init_continue_action)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.WRITE &&
        host.state.value.cardInit?.waitingForTap == true }
    ui.seek(R.string.card_init_tap_write)
    UiSnapshots.capture(test, "keycard-wallet-write")

    // The scripted card is not the identified identity: refused after SELECT, no PIN or seed.
    val refused = KeycardCredentialUiChannel(certificate)
    test.runOnMainSync { platform.discover?.invoke(ResetTestTag(refused)) }
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.WRITE &&
        host.state.value.cardInit?.waitingForTap == false && host.state.value.cardInit?.notice != null }
    ui.seek(R.string.card_init_identity_failed)
    check(refused.closed && refused.instructions == java.util.Arrays.asList(0xa4))
    check(host.state.value.cardInit?.notice?.problem == CardInitProblem.IDENTITY_FAILED)
    UiSnapshots.capture(test, "keycard-wallet-refused")

    UiSnapshots.state(test, activity, host.state.value.copy(cardInit = CardInitView(
        stage = CardInitStage.VERIFY, model = CardModel.KEYCARD4, setupComplete = true, waitingForTap = true)), "keycard-wallet-verify") {
        ui.seek(R.string.card_init_verify_write)
        ui.seek(R.string.card_init_connection_lost)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(cardInit = CardInitView(
        stage = CardInitStage.STOPPED, model = CardModel.KEYCARD4, setupComplete = true,
        notice = CardInitNotice(CardInitProblem.WALLET_NOT_WRITTEN), outcome = CardInitOutcome.SEED_NOT_SENT)), "keycard-wallet-stopped") {
        ui.seek(R.string.card_init_wallet_not_written)
    }
    finishKeycardSuite(test, activity, KEYCARD_WALLET_STATUS, "keycardwallet",
        "PASS: manage no-wallet route, Keycard wallet source, backup entry, fingerprint, 6-digit PIN, write page and identity-mismatch refusal; no physical NFC")
}
