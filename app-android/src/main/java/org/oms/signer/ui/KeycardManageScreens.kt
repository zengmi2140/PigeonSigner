package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardManageStage
import org.oms.signer.session.SessionController

private fun manageTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> CardText.get(R.string.card_manage_no_nfc)
    NfcReaderStatus.NFC_DISABLED -> CardText.get(R.string.card_manage_nfc_off)
    NfcReaderStatus.UNSUPPORTED_TAG -> CardText.get(R.string.card_manage_unsupported_tag)
    NfcReaderStatus.CONNECTION_FAILED -> CardText.get(R.string.card_manage_connection_failed)
    NfcReaderStatus.CONNECTING -> CardText.get(R.string.card_manage_connecting)
    NfcReaderStatus.CONNECTED -> CardText.get(R.string.card_manage_reading_card)
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> ""
}

@Composable internal fun KeycardManageScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String>,
) {
    val flow = session.keycardManage
    val view = state.keycardManage ?: return
    val card = view.card
    val enabled = !state.busy && state.foreground && nfc.availability == NfcAvailability.ENABLED
    Page(spacing = 12.dp, centerBody = view.stage == KeycardManageStage.IDENTIFY || (view.stage == KeycardManageStage.STATE && card == null) || view.stage == KeycardManageStage.STOPPED, foot = {
        when (view.stage) {
            KeycardManageStage.IDENTIFY -> {
                if (!view.waitingForTap) {
                    Primary(CardText.get(R.string.card_manage_tap_identify), enabled = enabled, onClick = flow::waitForTap)
                }
                Quiet(CardText.get(R.string.card_manage_back_tools), enabled = !state.busy, onClick = session::leaveKeycardManage)
            }
            KeycardManageStage.STATE -> {
                if (state.keycardResetIntent) {
                    if (card?.hasIdentity == true) {
                        if (view.pendingReset) {
                            Primary(CardText.get(R.string.card_manage_tap_inspect), enabled = enabled && !view.waitingForTap,
                                onClick = flow::verifyPendingReset)
                        } else if (card.factoryReset) {
                            Primary(CardText.get(R.string.card_manage_reset_title), enabled = enabled, onClick = session::manageKeycardReset)
                        }
                    }
                    Quiet(CardText.get(R.string.card_manage_back_tools), enabled = !state.busy && !view.waitingForTap, onClick = session::leaveKeycardManage)
                    return@Page
                }
                if (card?.hasIdentity == false) {
                    Primary(CardText.get(R.string.card_manage_write_identity), enabled = enabled, onClick = session::manageKeycardInitializeIdentity)
                }
                if (card?.hasIdentity == true) {
                    if (view.pendingReset) {
                        Primary(CardText.get(R.string.card_manage_tap_inspect), enabled = enabled && !view.waitingForTap,
                            onClick = flow::verifyPendingReset)
                    } else {
                        when {
                            !card.pinSet -> Primary(CardText.get(R.string.card_manage_set_credentials), enabled = enabled,
                                onClick = session::manageKeycardCredentials)
                            !card.hasWallet -> Primary(CardText.get(R.string.card_manage_create_or_import), enabled = enabled,
                                onClick = { session.manageKeycardWallet(words) })
                            else -> Primary(CardText.get(R.string.card_manage_existing_wallet), enabled = enabled,
                                onClick = session::manageKeycardUseWallet)
                        }
                    }
                }
                Quiet(CardText.get(R.string.card_manage_back_tools), enabled = !state.busy && !view.waitingForTap, onClick = session::leaveKeycardManage)
            }
            KeycardManageStage.STOPPED -> Primary(CardText.get(R.string.card_manage_back_tools), enabled = !state.busy,
                onClick = session::leaveKeycardManage)
        }
    }) {
        when (view.stage) {
            KeycardManageStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(manageTapMessage(nfc), title = CardText.get(R.string.card_manage_tap_identify),
                        instruction = CardText.get(R.string.card_manage_read_status),
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = CardText.get(R.string.card_manage_tap_identify), placement = CardTapPlacement.READY, animate = false,
                        instruction = CardText.get(R.string.card_manage_read_status))
                }
                if (nfc.availability != NfcAvailability.ENABLED) {
                    org.oms.signer.session.cardEntryMessage(nfc.availability, null)?.let {
                        HintCard(it, kind = HintKind.WARNING)
                    }
                }
            }
            KeycardManageStage.STATE -> {
                if (card == null) {
                    HeroBadge(IconKind.WARNING, HintKind.DANGER)
                    CardInstruction(CardText.get(R.string.card_manage_status_missing), center = true)
                } else {
                    val step = when {
                        !card.hasIdentity -> 1
                        view.pendingReset || !card.pinSet -> 2
                        else -> 3
                    }
                    KeycardSetupStepHint(step)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when {
                            view.pendingReset && card.hasIdentity -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = CardText.get(R.string.card_manage_identity_caption, identityHint(card.identityPublicKey)),
                                    rows = listOf(
                                        Triple(CardText.get(R.string.card_manage_last_reset), CardText.get(R.string.card_manage_result_unknown), HintKind.DANGER),
                                        Triple(CardText.get(R.string.card_manage_action), CardText.get(R.string.card_manage_pending_check), HintKind.WARNING),
                                    ),
                                )
                                HintCard(CardText.get(R.string.card_manage_reset_interrupted), kind = HintKind.DANGER)
                            }
                            !card.hasIdentity -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = CardText.get(R.string.card_manage_blank),
                                    rows = listOf(
                                        Triple(CardText.get(R.string.card_manage_identity), CardText.get(R.string.card_manage_not_written), HintKind.WARNING),
                                        Triple("PIN", CardText.get(R.string.card_manage_not_set), null),
                                        Triple(CardText.get(R.string.card_manage_wallet), CardText.get(R.string.card_manage_not_created), null),
                                    ),
                                )
                            }
                            else -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = CardText.get(R.string.card_manage_identity_caption, identityHint(card.identityPublicKey)),
                                    rows = listOf(
                                        Triple(CardText.get(R.string.card_manage_identity), CardText.get(R.string.card_manage_written), HintKind.SUCCESS),
                                        Triple("PIN", if (card.pinSet) CardText.get(R.string.card_manage_configured_label) else CardText.get(R.string.card_manage_not_set), if (card.pinSet) HintKind.SUCCESS else null),
                                        Triple(CardText.get(R.string.card_manage_wallet), if (card.hasWallet) CardText.get(R.string.card_manage_exists) else CardText.get(R.string.card_manage_not_created), if (card.hasWallet) HintKind.SUCCESS else null),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            KeycardManageStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title(CardText.get(R.string.card_manage_identification_stopped), center = true)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}

/** Six bytes of SHA-256 over the public key, only to tell two cards apart on screen. */
internal fun identityHint(key: ByteArray): String {
    if (key.size != 33) return "—"
    return java.security.MessageDigest.getInstance("SHA-256").digest(key).take(6)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
