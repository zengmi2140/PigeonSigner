package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.SessionController

@Composable internal fun KeycardSetupScreen(state: HostState, session: SessionController, nfc: NfcAvailability) {
    val view = state.keycardSetup ?: return
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    val centerStages = setOf(
        KeycardSetupStage.WAIT_WRITE,
        KeycardSetupStage.PENDING,
        KeycardSetupStage.WAIT_RECOVERY,
        KeycardSetupStage.SUCCESS,
        KeycardSetupStage.STOPPED,
    )
    Page(
        spacing = 12.dp,
        centerBody = view.stage in centerStages,
        head = if (view.stage in centerStages && view.stage != KeycardSetupStage.STOPPED) ({ KeycardSetupStepHint(1) }) else null,
        foot = {
            when (view.stage) {
                KeycardSetupStage.WARNING -> Primary(CardText.get(R.string.card_manage_tap_write), enabled = enabled, onClick = session.keycardSetup::confirmWrite)
                KeycardSetupStage.PENDING -> Primary(CardText.get(R.string.card_manage_tap_check), enabled = enabled, onClick = session.keycardSetup::checkPending)
                KeycardSetupStage.REVIEW -> Primary(CardText.get(R.string.card_manage_confirm_save_card), enabled = !state.busy) {
                    session.keycardSetup.confirmRegistration()
                }
                KeycardSetupStage.SUCCESS -> Primary(CardText.get(R.string.card_manage_continue_pin), onClick = session::leaveKeycardSetup)
                else -> Unit
            }
        },
    ) {
        if (view.stage !in centerStages && view.stage != KeycardSetupStage.STOPPED) {
            KeycardSetupStepHint(1)
        }
        when (view.stage) {
            KeycardSetupStage.WARNING -> {
                Title(CardText.get(R.string.card_manage_write_identity), center = true)
                Sub(CardText.get(R.string.card_manage_setup_blank), center = true)
                Disclosure(
                    CardText.get(R.string.card_manage_identity_transfer),
                    listOf(
                        CardText.get(R.string.card_manage_identity_risk),
                        CardText.get(R.string.card_manage_prewrite_uncertain),
                    ),
                )
            }
            KeycardSetupStage.WAIT_WRITE -> TapWaiting(
                message = "",
                title = CardText.get(R.string.card_manage_tap_identity),
                instruction = CardText.get(R.string.card_manage_hold_back),
                animate = state.foreground && !state.endConfirmation,
            )
            KeycardSetupStage.PENDING -> {
                HeroBadge(IconKind.WARNING, HintKind.WARNING)
                Title(CardText.get(R.string.card_manage_verify_previous), center = true)
                Sub(CardText.get(R.string.card_manage_write_interrupted), center = true)
            }
            KeycardSetupStage.WAIT_RECOVERY -> TapWaiting(
                message = "",
                title = CardText.get(R.string.card_manage_verify_previous),
                instruction = CardText.get(R.string.card_manage_write_interrupted),
                animate = state.foreground && !state.endConfirmation,
            )
            KeycardSetupStage.REVIEW -> {
                Title(CardText.get(R.string.card_manage_confirm_record), center = true)
                if (view.oldSettings) {
                    HintCard(CardText.get(R.string.card_manage_existing_pin), kind = HintKind.WARNING)
                } else {
                    Sub(CardText.get(R.string.card_manage_identity_verified), center = true)
                }
                CardIdentityStatusCard(
                    name = "Keycard 4.0",
                    rows = listOf(
                        Triple(CardText.get(R.string.card_manage_identity), CardText.get(R.string.card_manage_written), HintKind.SUCCESS),
                        Triple(CardText.get(R.string.card_manage_handshake), CardText.get(R.string.card_manage_passed), HintKind.SUCCESS),
                        Triple(CardText.get(R.string.card_manage_local_record), CardText.get(R.string.card_manage_save_after_confirm), null),
                    ),
                )
            }
            KeycardSetupStage.SUCCESS -> {
                HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title(CardText.get(R.string.card_manage_remembered), center = true)
                Sub(CardText.get(R.string.card_manage_identity_saved), center = true)
            }
            KeycardSetupStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title(CardText.get(R.string.card_manage_stopped), center = true)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
