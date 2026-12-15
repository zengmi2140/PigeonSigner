package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardCredentialStage
import org.oms.signer.session.KeycardCredentialsFlow
import org.oms.signer.session.SessionController

@Composable internal fun KeycardCredentialsScreen(state: HostState, session: SessionController, nfc: NfcAvailability, words: List<String> = emptyList()) {
    val view = state.keycardCredentials ?: return
    val flow = session.keycardCredentials
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    when (view.stage) {
        KeycardCredentialStage.PIN, KeycardCredentialStage.PIN_CONFIRM, KeycardCredentialStage.VERIFY_PIN -> key(view.pinRevision) {
            val first = view.stage == KeycardCredentialStage.PIN
            val verifying = view.stage == KeycardCredentialStage.VERIFY_PIN
            val pinTitle = when {
                first -> CardText.get(R.string.card_manage_set_keycard_pin)
                verifying -> CardText.get(R.string.card_manage_reenter_pin)
                else -> CardText.get(R.string.card_manage_repeat_pin)
            }
            CardPinKeyboard(
                model = CardModel.KEYCARD4,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = session::leaveKeycardCredentials,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = pinTitle,
                submitLabel = if (first || verifying) CardText.get(R.string.card_manage_continue_action) else CardText.get(R.string.card_manage_show_puk),
                notice = {
                    KeycardSetupStepHint(2)
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    CardActionTitle(pinTitle, center = true)
                    Sub(
                        when {
                            first -> CardText.get(R.string.card_manage_pin_advice)
                            verifying -> CardText.get(R.string.card_manage_previous_cleared)
                            else -> CardText.get(R.string.card_manage_repeat_new_pin)
                        },
                        center = true,
                    )
                },
            )
        }
        else -> {
            val centerStages = setOf(
                KeycardCredentialStage.WAIT_WRITE,
                KeycardCredentialStage.WAIT_CHECK,
                KeycardCredentialStage.WAIT_VERIFY,
                KeycardCredentialStage.VERIFIED,
                KeycardCredentialStage.STOPPED,
            )
            Page(
                spacing = 12.dp,
                centerBody = view.stage in centerStages,
                head = if (view.stage in centerStages && view.stage != KeycardCredentialStage.STOPPED) ({ KeycardSetupStepHint(2) }) else null,
                foot = {
                    when (view.stage) {
                        KeycardCredentialStage.WARNING -> Primary(CardText.get(R.string.card_manage_start_pin), enabled = enabled, onClick = flow::confirmRisk)
                        KeycardCredentialStage.PUK -> {
                            Primary(CardText.get(R.string.card_manage_backup_done), enabled = enabled, onClick = flow::acknowledgePuk)
                            Quiet(CardText.get(R.string.card_manage_cancel), onClick = session::leaveKeycardCredentials)
                        }
                        KeycardCredentialStage.WAIT_CHECK -> {
                            if (!view.waitingForTap) Primary(CardText.get(R.string.card_manage_tap_verify), enabled = enabled, onClick = flow::retryTap)
                        }
                        KeycardCredentialStage.REVIEW -> {
                            if (view.status?.keysInitialized == false) {
                                Primary(CardText.get(R.string.card_manage_continue_keys), enabled = enabled) { session.continueKeycardEnrollment(words) }
                            }
                            if (!view.pinVerified && view.verifyAvailable) {
                                Ghost(CardText.get(R.string.card_manage_verify_pin_once), enabled = enabled, onClick = flow::startVerification)
                            }
                            Quiet(CardText.get(R.string.card_manage_back), onClick = session::leaveKeycardCredentials)
                        }
                        KeycardCredentialStage.WAIT_VERIFY -> {
                            if (!view.waitingForTap && view.verifyAvailable) {
                                Primary(CardText.get(R.string.card_manage_verify), enabled = enabled, onClick = flow::retryTap)
                            }
                        }
                        KeycardCredentialStage.VERIFIED -> {
                            if (view.pinVerified) {
                                if (view.status?.keysInitialized == false) {
                                    Primary(CardText.get(R.string.card_manage_continue_keys), enabled = enabled) { session.continueKeycardEnrollment(words) }
                                    Quiet(CardText.get(R.string.card_manage_back), onClick = session::leaveKeycardCredentials)
                                } else {
                                    Primary(CardText.get(R.string.card_manage_done), onClick = session::leaveKeycardCredentials)
                                }
                            } else {
                                Primary(CardText.get(R.string.card_manage_back_status), enabled = !state.busy, onClick = flow::returnToReview)
                                if (view.verifyBlocked) Quiet(CardText.get(R.string.card_manage_back), onClick = session::leaveKeycardCredentials)
                            }
                        }
                        else -> Unit
                    }
                },
            ) {
                if (view.stage !in centerStages && view.stage != KeycardCredentialStage.STOPPED) {
                    KeycardSetupStepHint(2)
                }
                when (view.stage) {
                    KeycardCredentialStage.WARNING -> {
                        Title(CardText.get(R.string.card_manage_set_card_pin), center = true)
                        Sub(CardText.get(R.string.card_manage_setup_keycard), center = true)
                        Disclosure(
                            CardText.get(R.string.card_manage_pin_help),
                            listOf(
                                CardText.get(R.string.card_manage_credential_channel),
                                CardText.get(R.string.card_manage_pin_exists),
                            ),
                        )
                    }
                    KeycardCredentialStage.PUK -> {
                        Title(CardText.get(R.string.card_manage_copy_puk), center = true)
                        Sub(CardText.get(R.string.card_manage_puk_once), center = true)
                        SubtleCard {
                            key(view.pukRevision, view.pukLength) { PukPanel(flow, view.pukLength) }
                        }
                    }
                    KeycardCredentialStage.WAIT_WRITE -> TapWaiting(
                        message = "",
                        title = CardText.get(R.string.card_manage_tap_set_pin),
                        instruction = CardText.get(R.string.card_manage_hold_back),
                        animate = state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.WAIT_CHECK -> TapWaiting(
                        message = "",
                        title = CardText.get(R.string.card_manage_checking_write),
                        instruction = CardText.get(R.string.card_manage_retap_to_verify),
                        placement = if (view.waitingForTap) CardTapPlacement.APPROACH else CardTapPlacement.READY,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.REVIEW -> {
                        Title(CardText.get(R.string.card_manage_credentials_set), center = true)
                        CardIdentityStatusCard(
                            name = "Keycard 4.0",
                            rows = buildList {
                                add(Triple(CardText.get(R.string.card_manage_pin_status), CardText.get(R.string.card_manage_configured_label), null))
                                view.status?.let { status ->
                                    add(Triple(CardText.get(R.string.card_manage_pin_remaining), CardText.quantity(R.plurals.card_manage_attempt_count, status.pinTries.toInt(), status.pinTries), null))
                                    add(Triple(CardText.get(R.string.card_manage_puk_attempts), CardText.quantity(R.plurals.card_manage_attempt_count, status.pukTries.toInt(), status.pukTries), null))
                                }
                            },
                        )
                        HintCard(CardText.get(R.string.card_manage_pin_not_readable), kind = HintKind.WARNING)
                    }
                    KeycardCredentialStage.WAIT_VERIFY -> TapWaiting(
                        message = "",
                        title = CardText.get(R.string.card_manage_verify_pin),
                        instruction = CardText.get(R.string.card_manage_retap_same),
                        placement = if (view.waitingForTap) CardTapPlacement.APPROACH else CardTapPlacement.READY,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.VERIFIED -> {
                        HeroBadge(
                            if (view.pinVerified) IconKind.CHECK else IconKind.WARNING,
                            if (view.pinVerified) HintKind.SUCCESS else HintKind.DANGER,
                        )
                        Title(if (view.pinVerified) CardText.get(R.string.card_manage_pin_verified) else CardText.get(R.string.card_manage_pin_rejected), center = true)
                        Sub(
                            when {
                                view.pinVerified -> CardText.get(R.string.card_manage_pin_accepted)
                                view.verifyBlocked -> CardText.get(R.string.card_manage_locked_puk)
                                else -> view.verifyRemaining?.let {
                                    CardText.quantity(R.plurals.card_manage_wrong_pin_check, it, it)
                                } ?: CardText.get(R.string.card_manage_attempts_unread)
                            },
                            center = true,
                        )
                    }
                    KeycardCredentialStage.STOPPED -> {
                        HeroBadge(IconKind.WARNING, HintKind.DANGER)
                        Title(CardText.get(R.string.card_manage_stopped), center = true)
                    }
                }
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }
    }
}

private val PUK_DIGITS = arrayOf("0", "1", "2", "3", "4", "5", "6", "7", "8", "9")

/** Draws the twelve PUK digits one scalar at a time on one line; no multi-digit buffer enters the Kotlin heap. */
@Composable private fun ColumnScope.PukPanel(flow: KeycardCredentialsFlow, length: Int) {
    Canvas(Modifier.fillMaxWidth().height(56.dp)
        .clearAndSetSemantics { contentDescription = CardText.get(R.string.card_manage_puk_length, length) }) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0x0f, 0x17, 0x2a)
            textSize = 24.sp.toPx()
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
        val groups = (length + 3) / 4
        var digitWidth = paint.measureText("0")
        var groupGap = 14.dp.toPx()
        val maxTotalWidth = size.width - 8.dp.toPx()
        val needed = length * digitWidth + (groups - 1).coerceAtLeast(0) * groupGap
        if (needed > maxTotalWidth && needed > 0f && maxTotalWidth > 0f) {
            val scale = maxTotalWidth / needed
            paint.textSize *= scale
            digitWidth *= scale
            groupGap *= scale
        }
        val groupWidth = 4 * digitWidth + groupGap
        val totalWidth = groups * 4 * digitWidth + (groups - 1).coerceAtLeast(0) * groupGap
        val start = ((size.width - totalWidth) / 2f).coerceAtLeast(0f)
        val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
        for (index in 0 until length) {
            val digit = flow.pukDigit(index)
            if (digit in 0..9) {
                val group = index / 4
                val offsetInGroup = index % 4
                val x = start + group * groupWidth + offsetInGroup * digitWidth
                drawContext.canvas.nativeCanvas.drawText(PUK_DIGITS[digit], x, y, paint)
            }
        }
    }
}
