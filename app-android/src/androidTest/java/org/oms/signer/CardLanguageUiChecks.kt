package org.oms.signer

import android.app.Instrumentation
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.CardResetView
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.cardTrustDisclosure
import org.oms.signer.session.hostErrorMessage
import org.oms.signer.session.hostErrorTitle
import org.oms.signer.ui.CardInitScreen
import org.oms.signer.ui.CardResetScreen
import org.oms.signer.ui.Disclosure
import org.oms.signer.ui.ErrorPage
import org.oms.signer.ui.Page

/** Public navigation states only. No card connection, credentials, seed or screenshots. */
fun checkCardLanguageUi(test: Instrumentation): String {
    val activity = startEntryHome(test)
    val ui = UiActions(test)
    val scenario = mutableIntStateOf(0)
    val nfc = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.IDLE, 0)
    val session = activity.session
    val account = CardInitAccount(
        AppNetwork.SIGNET, 0u, "m/84h/1h/0h", byteArrayOf(0x12, 0x34, 0x56, 0x78), "", byteArrayOf(),
    )
    val risk = cardTrustDisclosure(CardModel.SATOCHIP_V0_12)
    val errorTitle = hostErrorTitle(HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN)
    val errorBody = hostErrorMessage(HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN, session.selectedCardModel)
    test.runOnMainSync {
        session.activeCardInit = org.oms.signer.session.CardInitFlow(
            org.oms.signer.session.FfiCardInitPorts(),
            session.cardInitHost,
            AppNetwork.SIGNET,
            CardModel.SATOCHIP_V0_12,
        )
        activity.setContent {
            Box(Modifier.semantics { testTagsAsResourceId = true }) {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    when (scenario.intValue) {
                        0 -> Page {
                            Disclosure(
                                activity.getString(R.string.common_card_tools),
                                risk, initiallyOpen = true,
                            )
                        }
                        1 -> CardInitScreen(
                            HostState(HostPage.CARD_INIT, cardInit = CardInitView(
                                stage = CardInitStage.FINGERPRINT, source = CardInitSource.BACKUP, account = account,
                            )),
                            session, nfc, true, emptyList(),
                        )
                        2 -> ErrorPage(HostState(HostPage.CARD_INIT, error = HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN), session)
                        3 -> CardResetScreen(
                            HostState(HostPage.CARD_RESET, cardReset = CardResetView(
                                stage = CardResetStage.CONFIRM, model = CardModel.KEYCARD4, totalSteps = 1,
                            )),
                            session, nfc, emptyList(),
                        )
                    }
                }
            }
        }
    }
    try {
        ui.seek(activity.getString(R.string.common_card_tools))
        ui.seek(risk.last())
        test.runOnMainSync { scenario.intValue = 1 }
        ui.seek(activity.getString(R.string.card_init_verify_fingerprint))
        ui.seek("12345678")
        ui.onScreen(activity.getString(R.string.card_init_matches))
        test.runOnMainSync { scenario.intValue = 2 }
        ui.seek(errorTitle)
        ui.seek(errorBody)
        test.runOnMainSync { scenario.intValue = 3 }
        // Read the full warning and assert confirmation stays disabled until backup acknowledgement.
        ui.seek(activity.getString(R.string.card_manage_keycard_reset_warning))
        val action = activity.getString(R.string.card_manage_start_reset)
        val backup = activity.getString(R.string.card_manage_backup_ack)
        ui.awaitTagEnabled("card_reset_confirm", action, false)
        ui.clickTag("card_reset_backup", backup)
        ui.awaitTagEnabled("card_reset_confirm", action, true)
        ui.clickTag("card_reset_backup", backup)
        ui.awaitTagEnabled("card_reset_confirm", action, false)
        return "PASS: public card risk, fingerprint review, unknown credential result and reset confirmation"
    } finally {
        test.runOnMainSync { activity.finish() }
    }
}
