package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardInitNotice
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostPage

/** Keycard generation pages: the entropy tap, its failure notice and the mixed 24-word guide. */
fun checkKeycardEntropyUi(test: Instrumentation): String {
    check(UiSnapshots.enabled) { "Use capture_ui=true with this public fixture suite" }
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_MANAGE, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_ENTROPY_STATUS, 600_000)
}

/** Session side: the identified card's no-wallet route to the card-init pages. */
internal fun keycardEntropySession(test: Instrumentation) {
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    val host = activity.session
    val ui = UiActions(test)
    tapManageCard(test, ui, host, platform, pinSet = true, hasWallet = false)
    ui.click(R.string.card_manage_create_or_import)
    ui.await { host.state.value.page == HostPage.CARD_INIT }
    val entropy = CardInitView(stage = CardInitStage.CARD_ENTROPY, model = CardModel.KEYCARD4,
        source = CardInitSource.GENERATE, setupComplete = true)
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT, cardInit = entropy),
        "keycard-entropy") {
        ui.seek(R.string.card_init_collect_entropy)
        ui.seek(R.string.card_init_tap_entropy)
        ui.seek(R.string.card_init_phone)
        ui.seek(R.string.card_init_chip)
        ui.seek(R.string.card_init_combined)
        ui.seek(R.string.card_init_word_count)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = entropy.copy(notice = CardInitNotice(CardInitProblem.CHANNEL_LOST))), "keycard-entropy-failed") {
        ui.seek(R.string.card_init_retry_entropy)
        ui.seek(R.string.card_init_retry_keycard)
        check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_phone_only) == null) {
            "the Keycard entropy page must not offer a phone-only fallback"
        }
    }
    UiSnapshots.state(test, activity, host.state.value.copy(page = HostPage.CARD_INIT,
        cardInit = CardInitView(stage = CardInitStage.COPY_GUIDE, model = CardModel.KEYCARD4,
            source = CardInitSource.GENERATE, setupComplete = true, wordCount = 24)), "keycard-copy-guide") {
        ui.seek(R.string.card_init_prepare_paper)
        ui.seek(R.string.card_init_joint_phrase_ready)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "改选词数") == null) {
            "mixed generation is fixed at 24 words"
        }
    }
    finishKeycardSuite(test, activity, KEYCARD_ENTROPY_STATUS, "keycardentropy",
        "PASS: manage no-wallet route, Keycard entropy tap, failure notice and mixed 24-word guide")
}
