package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardResetOutcome
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.CardResetView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardResetOutcomeMessage

private fun resetTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> CardText.get(R.string.card_manage_no_nfc)
    NfcReaderStatus.NFC_DISABLED -> CardText.get(R.string.card_manage_nfc_off)
    NfcReaderStatus.UNSUPPORTED_TAG -> CardText.get(R.string.card_manage_unsupported_tag)
    NfcReaderStatus.CONNECTION_FAILED -> CardText.get(R.string.card_manage_connection_failed)
    NfcReaderStatus.CONNECTING -> CardText.get(R.string.card_manage_connecting)
    NfcReaderStatus.CONNECTED -> CardText.get(R.string.card_manage_reading_card)
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> ""
}

internal fun cardResetPageTitle(view: CardResetView?): String? = when (view?.stage) {
    null -> null
    CardResetStage.CONFIRM -> CardText.get(R.string.card_manage_confirm_reset)
    else -> CardText.get(R.string.card_manage_reset)
}

@Composable internal fun CardResetScreen(state: HostState, session: SessionController, nfc: NfcReaderState, words: List<String>) {
    val flow = session.cardReset
    val view = state.cardReset ?: return
    val keycard = view.model == CardModel.KEYCARD4
    val enabled = !state.busy && state.foreground
    var backupChecked by remember(view.stage, view.model) { mutableStateOf(false) }
    Page(spacing = 12.dp, centerBody = view.stage != CardResetStage.CONFIRM, foot = {
        when (view.stage) {
            CardResetStage.IDENTIFY -> Primary(
                if (view.waitingForTap) CardText.get(R.string.card_manage_waiting_tap) else CardText.get(R.string.card_manage_tap_identify),
                enabled = enabled && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED,
                onClick = flow::waitForTap,
            )
            CardResetStage.CONFIRM -> DangerPrimary(
                CardText.get(R.string.card_manage_start_reset),
                enabled = enabled && backupChecked,
                tag = "card_reset_confirm",
            ) {
                flow.setBackupConfirmed(true)
                flow.confirm()
            }
            CardResetStage.ROUNDS, CardResetStage.VERIFY -> {
                if (view.stage == CardResetStage.ROUNDS && !view.waitingForTap && !view.removed && !state.busy) {
                    // 0.12 physical removal step waits for card removal event; keep no distracting tap button unless ready.
                    Primary(CardText.get(R.string.card_manage_waiting_removal), enabled = false, onClick = {})
                } else {
                    Primary(
                        when {
                            view.waitingForTap -> CardText.get(R.string.card_manage_waiting_tap)
                            !view.removed -> CardText.get(R.string.card_manage_waiting_removal)
                            view.stage == CardResetStage.VERIFY -> CardText.get(R.string.card_manage_check_result)
                            view.totalSteps == 1 -> CardText.get(R.string.card_manage_tap_reset)
                            else -> CardText.get(R.string.card_manage_next_round, view.rounds + 1)
                        },
                        enabled = enabled && view.removed && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED,
                        onClick = flow::waitForTap,
                    )
                }
            }
            CardResetStage.RESULT -> {
                if (keycard) {
                    Primary(CardText.get(R.string.card_manage_back_tools), enabled = enabled, onClick = session::cancelCardReset)
                } else {
                    if (!view.removed) Tiny(CardText.get(R.string.card_manage_remove_before_init), center = true)
                    Primary(CardText.get(R.string.card_manage_initialize_card), enabled = enabled && view.removed) { session.initializeAfterReset(words) }
                    Quiet(CardText.get(R.string.card_manage_back_tools), enabled = enabled, onClick = session::cancelCardReset)
                }
            }
            CardResetStage.STOPPED -> Primary(CardText.get(R.string.card_manage_back_tools), enabled = enabled, onClick = session::cancelCardReset)
        }
    }) {
        when (view.stage) {
            CardResetStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(
                        resetTapMessage(nfc),
                        title = CardText.get(R.string.card_manage_tap_identify),
                        instruction = CardText.get(R.string.card_manage_read_first),
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    TapWaiting(
                        "",
                        title = CardText.get(R.string.card_manage_tap_identify),
                        placement = CardTapPlacement.READY,
                        animate = false,
                        instruction = if (view.targetLabel != null) {
                            CardText.get(R.string.card_manage_check_named, view.targetLabel)
                        } else {
                            CardText.get(R.string.card_manage_single_card)
                        },
                    )
                }
                if (nfc.availability != NfcAvailability.ENABLED) cardEntryMessage(nfc.availability, view.model)?.let {
                    HintCard(it, kind = HintKind.WARNING)
                }
            }
            CardResetStage.CONFIRM -> {
                Title(CardText.get(R.string.card_manage_reset_title), center = true)
                view.targetLabel?.let { label ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        StatusBadge(CardText.get(R.string.card_manage_target, label), color = TextSecondary, backgroundColor = IconWellBg, icon = IconKind.CARD)
                    }
                }
                Sub(
                    when {
                        keycard -> CardText.get(R.string.card_manage_reset_keycard_steps)
                        view.model == CardModel.SATOCHIP_V0_12 -> CardText.get(R.string.card_manage_reset_legacy_steps)
                        else -> CardText.get(R.string.card_manage_reset_single_steps)
                    },
                    center = true,
                )
                HintCard(
                    if (keycard) CardText.get(R.string.card_manage_keycard_reset_warning)
                    else CardText.get(R.string.card_manage_satochip_reset_warning),
                    kind = HintKind.DANGER,
                )
                if (keycard) {
                    Disclosure(
                        CardText.get(R.string.card_manage_retained_after_reset),
                        listOf(CardText.get(R.string.card_manage_identity_retained)),
                    )
                }
                CheckRow(
                    checked = backupChecked,
                    tag = "card_reset_backup",
                    label = CardText.get(R.string.card_manage_backup_ack),
                    enabled = enabled,
                    onCheckedChange = { backupChecked = it },
                )
            }
            CardResetStage.ROUNDS -> {
                val awaitingRemoval = !view.waitingForTap && !view.removed && !state.busy
                val singleReset = view.totalSteps == 1
                if (awaitingRemoval) {
                    HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                    Title(CardText.get(R.string.card_manage_remove_first), center = true)
                    val removalCopy = when {
                        singleReset -> CardText.get(R.string.card_manage_remove_now)
                        view.rounds == 0 -> {
                            val totalText = if (view.totalSteps > 1) view.totalSteps else 5
                            CardText.get(R.string.card_manage_rounds_hint, totalText)
                        }
                        else -> {
                            val totalText = if (view.totalSteps > 1) view.totalSteps else 5
                            CardText.get(R.string.card_manage_round_complete, view.rounds, totalText)
                        }
                    }
                    Sub(removalCopy, center = true)
                } else {
                    val placement = when {
                        view.waitingForTap -> CardTapPlacement.APPROACH
                        state.busy -> CardTapPlacement.ATTACHED
                        else -> CardTapPlacement.READY
                    }
                    val tapTitle = when {
                        state.busy -> CardText.get(R.string.card_manage_resetting)
                        singleReset -> CardText.get(R.string.card_manage_tap_reset)
                        else -> CardText.get(R.string.card_manage_same_card)
                    }
                    val tapInstruction = when {
                        state.busy -> CardText.get(R.string.card_manage_hold_still)
                        singleReset -> CardText.get(R.string.card_manage_hold_identified)
                        else -> CardText.get(R.string.card_manage_hold_read)
                    }
                    TapWaiting(
                        if (view.waitingForTap) resetTapMessage(nfc) else "",
                        title = tapTitle,
                        instruction = tapInstruction,
                        placement = placement,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                }
                if (view.totalSteps > 1) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            repeat(view.totalSteps) { idx ->
                                Box(
                                    Modifier.size(10.dp).clip(CircleShape)
                                        .background(if (idx < view.rounds) DeepInk else Line),
                                )
                            }
                        }
                        Tiny(CardText.get(R.string.card_manage_progress, view.rounds, view.totalSteps), center = true)
                    }
                }
            }
            CardResetStage.VERIFY -> {
                if (view.waitingForTap || state.busy) {
                    TapWaiting(
                        resetTapMessage(nfc),
                        title = if (state.busy) CardText.get(R.string.card_manage_reading) else CardText.get(R.string.card_manage_same_card),
                        instruction = CardText.get(R.string.card_manage_reset_check_only),
                        placement = if (state.busy) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else if (!view.removed) {
                    HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                    Title(CardText.get(R.string.card_manage_remove_first), center = true)
                    Sub(CardText.get(R.string.card_manage_remove_before_next), center = true)
                } else {
                    TapWaiting(
                        "",
                        title = CardText.get(R.string.card_manage_check_result),
                        placement = CardTapPlacement.READY,
                        instruction = CardText.get(R.string.card_manage_hold_same),
                    )
                }
                if (view.outcome == CardResetOutcome.RESULT_UNKNOWN) {
                    HintCard(CardText.get(R.string.card_manage_reset_backup), kind = HintKind.DANGER)
                }
            }
            CardResetStage.RESULT -> {
                if (view.alreadyBlank) {
                    HeroBadge(IconKind.INFO, HintKind.NEUTRAL)
                    Title(CardText.get(R.string.card_manage_blank_no_reset), center = true)
                    Sub(CardText.get(R.string.card_manage_already_blank), center = true)
                } else {
                    HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                    Title(CardText.get(R.string.card_manage_reset_done), center = true)
                    Sub(
                        if (keycard) {
                            CardText.get(R.string.card_manage_reset_blank)
                        } else {
                            CardText.get(R.string.card_manage_reset_verified)
                        },
                        center = true,
                    )
                }
            }
            CardResetStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title(CardText.get(R.string.card_manage_reset_result_unknown), center = true)
                Sub(
                    if (view.outcome == CardResetOutcome.NOT_SENT) {
                        cardResetOutcomeMessage(view.outcome)
                    } else {
                        CardText.get(R.string.card_manage_reset_timeout)
                    },
                    center = true,
                )
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
