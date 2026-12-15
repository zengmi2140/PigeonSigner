package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardCredentialAction
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIssuer
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.CardPinManageStage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardSessionLabel

private fun pinManageTapMessage(nfc: NfcReaderState): String =
    if (nfc.status == NfcReaderStatus.IDLE || nfc.status == NfcReaderStatus.SCANNING) ""
    else cardNfcMessage(nfc.status)

@Composable
private fun PinManagePrompt(title: String, guidance: String) {
    Text(title, Modifier.fillMaxWidth(), color = DeepInk, textAlign = TextAlign.Center,
        style = AppText.H1.copy(fontSize = 18.sp, lineHeight = 24.sp))
    Text(guidance, Modifier.fillMaxWidth(), color = TextSecondary, textAlign = TextAlign.Center,
        style = AppText.Body.copy(fontSize = 13.sp, lineHeight = 20.sp))
}

@Composable
internal fun CardPinManageScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String> = emptyList(),
) {
    val view = state.cardPinManage ?: return
    val flow = session.cardPinManage
    val enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED
    val probe = view.probe
    val cardCaption = view.matchedCardLabel ?: view.expectedCardLabel ?: cardSessionLabel(probe?.model ?: CardModel.KEYCARD4)
    val unblockFlow = view.selectedAction == CardCredentialAction.UNBLOCK_PIN

    when (view.stage) {
        CardPinManageStage.ENTER_OLD_PIN,
        CardPinManageStage.ENTER_NEW_PIN,
        CardPinManageStage.CONFIRM_NEW_PIN,
        CardPinManageStage.VERIFY_NEW_PIN_INPUT -> {
            val activeModel = probe?.model ?: CardModel.SATOCHIP_V0_16
            val rules = probe?.pinRules
            val range = if (rules != null) {
                rules.minLen.toInt()..rules.maxLen.toInt()
            } else {
                4..16
            }
            val pillText = when (view.stage) {
                CardPinManageStage.VERIFY_NEW_PIN_INPUT -> CardText.get(R.string.card_manage_verify_new_once)
                else -> if (unblockFlow) CardText.get(R.string.card_manage_puk_reset, cardCaption) else CardText.get(R.string.card_manage_change_named_pin, cardCaption)
            }
            val oldTriesText = probe?.pinTriesRemaining?.let { CardText.quantity(R.plurals.card_manage_attempts_remaining, it.toInt(), it) } ?: CardText.get(R.string.card_manage_attempts_unread)
            val headingText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> CardText.get(R.string.card_manage_enter_old_pin)
                CardPinManageStage.ENTER_NEW_PIN -> CardText.get(R.string.card_manage_set_new_card_pin)
                CardPinManageStage.CONFIRM_NEW_PIN -> CardText.get(R.string.card_manage_confirm_pin)
                else -> CardText.get(R.string.card_manage_enter_new_pin)
            }
            val guidanceText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> CardText.get(R.string.card_manage_current_pin, oldTriesText)
                CardPinManageStage.ENTER_NEW_PIN -> if (activeModel == CardModel.KEYCARD4) {
                    CardText.get(R.string.card_manage_new_pin_rule)
                } else {
                    CardText.get(R.string.card_manage_new_pin_length, range.first, range.last)
                }
                CardPinManageStage.CONFIRM_NEW_PIN -> CardText.get(R.string.card_manage_pin_repeat_hint)
                else -> CardText.get(R.string.card_manage_same_card_only)
            }
            val buttonText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> CardText.get(R.string.card_manage_set_new_pin)
                CardPinManageStage.ENTER_NEW_PIN -> CardText.get(R.string.card_manage_confirm_new_pin)
                CardPinManageStage.CONFIRM_NEW_PIN -> CardText.get(R.string.card_manage_tap_change)
                else -> CardText.get(R.string.card_manage_verify_new_pin)
            }
            val onSubmit: (ByteArray) -> Boolean = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> flow::submitOldPin
                CardPinManageStage.ENTER_NEW_PIN -> flow::submitNewPin
                CardPinManageStage.CONFIRM_NEW_PIN -> flow::submitConfirmNewPin
                else -> flow::submitVerifyNewPin
            }
            key(view.stage, view.pinRevision) {
                CardPinKeyboard(
                    model = activeModel,
                    registerCleanup = session::registerSecretCleanup,
                    onSubmit = onSubmit,
                    onCancel = {
                        if (!flow.back()) session.leaveCardPinManage()
                    },
                    onDisposeCancel = {},
                    submitEnabled = enabled,
                    title = headingText,
                    submitLabel = buttonText,
                    customRange = range,
                    credentialLabel = "PIN",
                    revision = view.pinRevision,
                    notice = {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            StatusBadge(pillText, color = TextSecondary, backgroundColor = Color(0xffe6ebf2))
                        }
                        val triesLeft = probe?.pinTriesRemaining
                        val triesLow = view.stage == CardPinManageStage.ENTER_OLD_PIN &&
                            triesLeft != null && triesLeft <= 2.toUByte() && triesLeft > 0.toUByte()
                        if (triesLow && view.notice == null) {
                            HintCard(CardText.quantity(R.plurals.card_manage_low_pin, triesLeft.toInt(), triesLeft), kind = HintKind.WARNING)
                        }
                        view.notice?.let {
                            val danger = view.stage == CardPinManageStage.ENTER_OLD_PIN ||
                                view.stage == CardPinManageStage.VERIFY_NEW_PIN_INPUT
                            HintCard(it, kind = if (danger) HintKind.DANGER else HintKind.WARNING)
                        }
                    },
                    inputPrompt = {
                        PinManagePrompt(headingText, guidanceText)
                    },
                )
            }
        }

        CardPinManageStage.ENTER_PUK -> key(view.pinRevision) {
            val triesLeft = probe?.pukTriesRemaining
            val triesLabel = triesLeft?.let { CardText.quantity(R.plurals.card_manage_attempt_count, it.toInt(), it) } ?: CardText.get(R.string.card_manage_attempts_unknown)
            val triesLow = triesLeft != null && triesLeft <= 2.toUByte() && triesLeft > 0.toUByte()
            CardPinKeyboard(
                model = CardModel.KEYCARD4,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPuk,
                onCancel = {
                    if (!flow.back()) session.leaveCardPinManage()
                },
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = CardText.get(R.string.card_manage_enter_puk),
                submitLabel = CardText.get(R.string.card_manage_continue_new_pin),
                customRange = 12..12,
                credentialLabel = "PUK",
                fixedSlots = 12,
                revision = view.pinRevision,
                notice = {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        StatusBadge(
                            CardText.get(R.string.card_manage_puk_remaining, cardCaption, triesLabel),
                            color = TextSecondary,
                            backgroundColor = Color(0xffe6ebf2),
                        )
                    }
                    if (triesLow && view.notice == null) {
                        HintCard(CardText.quantity(R.plurals.card_manage_low_puk, triesLeft.toInt(), triesLeft), kind = HintKind.WARNING)
                    }
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    PinManagePrompt(CardText.get(R.string.card_manage_enter_puk), CardText.get(R.string.card_manage_lockout_warning))
                },
            )
        }

        CardPinManageStage.TAP_IDENTIFY -> {
            val promptTarget = view.expectedCardLabel?.let { CardText.get(R.string.card_manage_named_target, it) } ?: CardText.get(R.string.card_manage_card_placeholder)
            Page(
                spacing = 12.dp,
                centerBody = true,
                foot = {
                    if (!view.waitingForTap) {
                        Primary(CardText.get(R.string.card_manage_retry_identify), enabled = enabled, onClick = flow::retryIdentifyTap)
                    }
                    Quiet(CardText.get(R.string.card_manage_cancel), enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = pinManageTapMessage(nfc),
                        title = CardText.get(R.string.card_manage_tap_identify),
                        instruction = CardText.get(R.string.card_manage_read_target, promptTarget),
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    HeroBadge(IconKind.CARD, HintKind.INFO)
                    Title(CardText.get(R.string.card_manage_identify), center = true)
                    Sub(CardText.get(R.string.card_manage_read_target, promptTarget), center = true)
                    view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }

        CardPinManageStage.FIRST_USE_RISK -> {
            Page(
                spacing = 12.dp,
                foot = {
                    Primary(CardText.get(R.string.card_manage_continue_change), enabled = enabled) {
                        flow.confirmFirstUseRisk(true)
                    }
                    Quiet(CardText.get(R.string.card_manage_cancel), enabled = !state.busy) {
                        flow.confirmFirstUseRisk(false)
                    }
                },
            ) {
                Title(CardText.get(R.string.card_manage_first_use), center = true)
                Sub(CardText.get(R.string.card_manage_not_saved), center = true)
                CardIdentityStatusCard(
                    name = "Satochip 0.12",
                    subtitle = CardText.get(R.string.card_manage_unsaved),
                    rows = listOf(
                        Triple(CardText.get(R.string.card_manage_certificate), CardText.get(R.string.card_manage_no_factory_chain), null),
                        Triple(CardText.get(R.string.card_manage_identity_read), CardText.get(R.string.card_manage_verify_pin_first), HintKind.WARNING),
                    ),
                )
                Disclosure(
                    CardText.get(R.string.card_manage_why_pin),
                    listOf(CardText.get(R.string.card_manage_legacy_pin_warning)),
                )
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }

        CardPinManageStage.CARD_OVERVIEW -> {
            val currentProbe = probe ?: return
            val label = view.matchedCardLabel
            val modelLabel = cardSessionLabel(currentProbe.model)
            val triesLeft = currentProbe.pinTriesRemaining
            val recoveryLeft = currentProbe.pukTriesRemaining
            val triesLow = triesLeft != null && triesLeft <= 2.toUByte()
            val recoveryLow = recoveryLeft != null && recoveryLeft <= 2.toUByte()
            val uninit = !currentProbe.initialized
            val noRecoveryLeft = currentProbe.pinBlocked && currentProbe.model == CardModel.KEYCARD4 && recoveryLeft == 0.toUByte()
            val satoBlocked = currentProbe.pinBlocked && currentProbe.model != CardModel.KEYCARD4
            val keycardBlocked = currentProbe.pinBlocked && currentProbe.model == CardModel.KEYCARD4 && !noRecoveryLeft
            val headingText = when {
                uninit -> CardText.get(R.string.card_manage_uninitialized)
                noRecoveryLeft -> CardText.get(R.string.card_manage_both_locked)
                currentProbe.pinBlocked -> CardText.get(R.string.card_manage_pin_invalid)
                else -> CardText.get(R.string.card_manage_status_ok)
            }
            val savedSubtitle = when {
                label != null -> CardText.get(R.string.card_manage_saved_model, modelLabel)
                view.identityVerified || currentProbe.registered -> CardText.get(R.string.card_manage_saved_model, modelLabel)
                else -> CardText.get(R.string.card_manage_unsaved_model, modelLabel)
            }
            Page(
                spacing = 12.dp,
                foot = {
                    when {
                        uninit -> Primary(CardText.get(R.string.card_manage_initialize), enabled = enabled) { session.startInitFromPinManage(words) }
                        keycardBlocked -> Primary(CardText.get(R.string.card_manage_unlock_puk), enabled = enabled, onClick = flow::startUnblockPin)
                        currentProbe.pinBlocked -> Primary(CardText.get(R.string.card_manage_reset_action), enabled = enabled, onClick = session::startResetFromPinManage)
                        else -> Primary(CardText.get(R.string.card_manage_change_card_pin), enabled = enabled, onClick = flow::startChangePin)
                    }
                    Quiet(CardText.get(R.string.card_manage_back), enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                Title(headingText, center = true)
                if (!uninit && !currentProbe.pinBlocked) {
                    Sub(CardText.get(R.string.card_manage_change_effect), center = true)
                }
                CardIdentityStatusCard(
                    name = label ?: modelLabel,
                    subtitle = savedSubtitle,
                    rows = buildList {
                        add(
                            Triple(
                                CardText.get(R.string.card_manage_status),
                                if (uninit) CardText.get(R.string.card_manage_not_initialized) else if (currentProbe.pinBlocked) CardText.get(R.string.card_manage_pin_locked) else CardText.get(R.string.card_manage_normal),
                                if (uninit) HintKind.WARNING else if (currentProbe.pinBlocked) HintKind.DANGER else HintKind.SUCCESS,
                            ),
                        )
                        add(
                            Triple(
                                CardText.get(R.string.card_manage_pin_remaining),
                                when {
                                    uninit -> CardText.get(R.string.card_manage_not_set)
                                    currentProbe.pinBlocked -> CardText.get(R.string.card_manage_zero_attempts)
                                    else -> triesLeft?.let { CardText.quantity(R.plurals.card_manage_attempt_count, it.toInt(), it) } ?: CardText.get(R.string.card_manage_attempts_unknown)
                                },
                                if (currentProbe.pinBlocked || triesLow) HintKind.DANGER else null,
                            ),
                        )
                        recoveryLeft?.let { rem ->
                            add(
                                Triple(
                                    CardText.get(R.string.card_manage_puk_attempts),
                                    CardText.quantity(R.plurals.card_manage_attempt_count, rem.toInt(), rem),
                                    when {
                                        rem == 0.toUByte() -> HintKind.DANGER
                                        rem <= 2.toUByte() -> HintKind.WARNING
                                        else -> null
                                    },
                                ),
                            )
                        }
                    },
                )
                when {
                    uninit -> HintCard(CardText.get(R.string.card_manage_pin_required), kind = HintKind.WARNING)
                    keycardBlocked -> HintCard(CardText.get(R.string.card_manage_locked_recovery), kind = HintKind.DANGER)
                    noRecoveryLeft -> HintCard(CardText.get(R.string.card_manage_both_locked_recovery), kind = HintKind.DANGER)
                    satoBlocked -> HintCard(CardText.get(R.string.card_manage_locked_without_puk), kind = HintKind.DANGER)
                    triesLow || recoveryLow -> HintCard(CardText.get(R.string.card_manage_low_attempts), kind = HintKind.WARNING)
                }
                currentProbe.identityFingerprint?.let { fp ->
                    val issuerText = when (currentProbe.issuer) {
                        KeycardIssuer.TEST -> CardText.get(R.string.card_manage_test_certificate)
                        KeycardIssuer.OTHER -> CardText.get(R.string.card_manage_unknown_issuer)
                        KeycardIssuer.PRODUCTION, null -> null
                    }
                    val matchLine = if (view.identityVerified || currentProbe.registered) CardText.get(R.string.card_manage_matched) else null
                    Disclosure(
                        CardText.get(R.string.card_manage_view_identity),
                        listOfNotNull(
                            CardText.get(R.string.card_manage_identity_value, fp),
                            issuerText?.let { CardText.get(R.string.card_manage_certificate_value, it) },
                            matchLine?.let { CardText.get(R.string.card_manage_identity_check, it) },
                        ),
                    )
                }
                view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
            }
        }

        CardPinManageStage.TAP_SUBMIT -> {
            Page(
                centerBody = true,
                foot = {
                    Quiet(CardText.get(R.string.card_manage_cancel), enabled = !state.busy, onClick = flow::onTapCancelled)
                },
            ) {
                TapWaiting(
                    message = pinManageTapMessage(nfc),
                    title = if (unblockFlow) CardText.get(R.string.card_manage_tap_puk) else CardText.get(R.string.card_manage_tap_new_pin),
                    instruction = CardText.get(R.string.card_manage_hold_named, cardCaption),
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.UNKNOWN_OUTCOME -> {
            val canVerify = view.canVerifyNewPin()
            val modelLabel = probe?.let { cardSessionLabel(it.model) } ?: cardSessionLabel(CardModel.KEYCARD4)
            Page(
                spacing = 12.dp,
                centerBody = view.waitingForTap,
                foot = {
                    if (view.waitingForTap) {
                        Quiet(CardText.get(R.string.card_manage_cancel), enabled = !state.busy, onClick = flow::onTapCancelled)
                    } else {
                        Primary(CardText.get(R.string.card_manage_check_status), enabled = enabled, onClick = flow::startUnknownCheckTap)
                        if (canVerify) {
                            Ghost(CardText.get(R.string.card_manage_verify_new_action), enabled = enabled, onClick = flow::startVerifyNewPinEntry)
                        }
                        Quiet(CardText.get(R.string.card_manage_exit_check), enabled = !state.busy, onClick = session::leaveCardPinManage)
                    }
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = pinManageTapMessage(nfc),
                        title = CardText.get(R.string.card_manage_tap_read),
                        instruction = CardText.get(R.string.card_manage_retap_for_check),
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title(CardText.get(R.string.card_manage_pin_result_pending), center = true)
                    Sub(CardText.get(R.string.card_manage_new_pin_optional), center = true)
                    CardIdentityStatusCard(
                        name = cardCaption,
                        subtitle = if (view.matchedCardLabel != null || probe?.registered == true)
                            CardText.get(R.string.card_manage_saved_model, modelLabel)
                        else CardText.get(R.string.card_manage_pending_model, modelLabel),
                        rows = listOf(
                            Triple(CardText.get(R.string.card_manage_new_pin), CardText.get(R.string.card_manage_result_pending), HintKind.WARNING),
                            Triple(CardText.get(R.string.card_manage_pin_remaining), view.unknownCheck?.pinTriesRemaining?.let { CardText.quantity(R.plurals.card_manage_attempt_count, it.toInt(), it) } ?: CardText.get(R.string.card_manage_unread), null),
                        ),
                    )
                    HintCard(CardText.get(R.string.card_manage_check_before_retry), kind = HintKind.WARNING)
                    view.notice?.let { HintCard(it, kind = HintKind.INFO) }
                    if (view.verifyAttempted) {
                        HintCard(CardText.get(R.string.card_manage_verification_used), kind = HintKind.INFO)
                    }
                }
            }
        }

        CardPinManageStage.TAP_VERIFY_NEW_PIN -> {
            Page(
                centerBody = true,
                foot = {
                    Quiet(CardText.get(R.string.card_manage_cancel), enabled = !state.busy, onClick = flow::onTapCancelled)
                },
            ) {
                TapWaiting(
                    message = pinManageTapMessage(nfc),
                    title = CardText.get(R.string.card_manage_verify_once),
                    instruction = CardText.get(R.string.card_manage_hold_named, cardCaption),
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.SUCCESS -> {
            val res = view.result
            val isUnblock = res?.action == CardCredentialAction.UNBLOCK_PIN
            Page(
                spacing = 12.dp,
                centerBody = true,
                foot = {
                    Primary(CardText.get(R.string.card_manage_done), enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title(if (isUnblock) CardText.get(R.string.card_manage_pin_reset) else CardText.get(R.string.card_manage_pin_label), center = true)
                Sub(CardText.get(R.string.card_manage_pin_changed), center = true)
            }
        }

        CardPinManageStage.STOPPED -> {
            Page(
                centerBody = true,
                foot = {
                    Primary(CardText.get(R.string.card_manage_back), enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title(CardText.get(R.string.card_manage_pin_complete), center = true)
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                    ?: Sub(CardText.get(R.string.card_manage_credentials_cleared), center = true)
            }
        }
    }
}
