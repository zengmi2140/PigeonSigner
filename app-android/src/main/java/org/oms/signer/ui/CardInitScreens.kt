package org.oms.signer.ui

import org.oms.signer.R
import org.oms.signer.i18n.CardText

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.session.CARD_INIT_CANCEL_NOTE
import org.oms.signer.session.CardInitFlow
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardInitNoticeMessage
import org.oms.signer.session.cardInitOutcomeMessage
import org.oms.signer.session.cardNfcMessage

/** Self-flashed card and first-PIN disclosure required by docs/02 section 5.1. */
internal val CARD_INIT_RISK: String get() = CardText.get(R.string.card_init_first_use_risk)

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02X".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String = when {
    view.stage in setOf(
        CardInitStage.PIN,
        CardInitStage.CONFIRM,
        CardInitStage.WRITE,
        CardInitStage.VERIFY,
    ) && view.setupComplete -> CardText.get(R.string.card_init_write_phrase)
    view.stage == CardInitStage.SOURCE -> CardText.get(R.string.card_init_prepare_keys)
    view.stage == CardInitStage.FINGERPRINT -> CardText.get(R.string.card_init_fingerprint)
    view.stage in setOf(CardInitStage.COPY_GUIDE, CardInitStage.SHOW_WORD) -> CardText.get(R.string.card_init_copy_phrase)
    view.stage == CardInitStage.REENTER -> CardText.get(R.string.card_init_verify_phrase)
    view.stage == CardInitStage.BACKUP_WORDS -> CardText.get(R.string.card_init_import_phrase)
    view.stage in setOf(CardInitStage.PASSPHRASE_CHOICE, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT) -> CardText.get(R.string.card_init_passphrase)
    else -> CardText.get(R.string.card_init_title)
}

@Composable internal fun CardInitScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    visible: Boolean,
    words: List<String>,
) {
    val view = state.cardInit ?: return
    val flow = session.cardInit
    val enabled = !state.busy
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    val verifyingExistingPin = !view.setupComplete && view.pinKind == CardInitPinKind.EXISTING
    val tapAction = when {
        view.setupComplete -> R.string.card_init_tap_write
        verifyingExistingPin -> R.string.card_init_tap_verify
        else -> R.string.card_init_tap_setup
    }
    @Composable fun InitPage(center: Boolean = false, foot: @Composable ColumnScope.() -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
        Page(spacing = 12.dp, centerBody = center, head = if (center) ({ CardInitProgress(view) }) else null, foot = foot) {
            if (!center) CardInitProgress(view)
            body()
        }
    }
    when (view.stage) {
        CardInitStage.SOURCE -> InitPage {
            Title(CardText.get(R.string.card_init_choose_source), center = true)
            Sub(CardText.get(R.string.card_init_source_hint), center = true)
            if (flow.restartingInterruptedSeed) HintCard(CardText.get(R.string.card_init_phrase_cleared),
                kind = HintKind.WARNING)
            if (view.backupShown) HintCard(CardText.get(R.string.card_init_phrase_replaced),
                kind = HintKind.WARNING)
            ModeCard(CardText.get(R.string.card_init_create_phrase), CardText.get(R.string.card_init_joint_entropy_hint), enabled = enabled, appIcon = IconKind.SEED, onClick = flow::chooseGenerate)
            ModeCard(CardText.get(R.string.card_init_import_backup), CardText.get(R.string.card_init_built_in_keyboard), enabled = enabled, appIcon = IconKind.EDIT, onClick = flow::chooseBackup)
        }
        CardInitStage.CARD_ENTROPY -> {
            val collecting = view.waitingForTap || view.writing
            InitPage(center = true, foot = {
                if (!collecting) {
                    Primary(
                        if (view.notice == null) CardText.get(R.string.card_init_tap_entropy) else CardText.get(R.string.card_init_retry_entropy),
                        enabled = enabled && nfcReady,
                        onClick = flow::waitForTap,
                    )
                } else if (view.waitingForTap && !view.writing) {
                    Quiet(CardText.get(R.string.card_init_cancel_tap), enabled = enabled, onClick = flow::stopWaiting)
                }
            }) {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (collecting) {
                    TapWaiting(
                        if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) CardText.get(R.string.card_init_keep_still) else CardText.get(R.string.card_init_tap_entropy),
                        instruction = if (view.writing) CardText.get(R.string.card_init_collecting_entropy) else CardText.get(R.string.card_init_hold_no_pin),
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title(CardText.get(R.string.card_init_collect_entropy), center = true)
                    Sub(CardText.get(R.string.card_init_entropy_explained), center = true)
                    CardEntropySources()
                    if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }
        CardInitStage.CARD_ENTROPY_NOTICE -> {
            val collecting = view.waitingForTap || view.writing
            val failed = view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED
            InitPage(center = true, foot = {
                if (collecting) {
                    if (view.waitingForTap && !view.writing) Quiet(CardText.get(R.string.card_init_cancel_tap), enabled = enabled, onClick = flow::stopWaiting)
                } else if (failed) {
                    Primary(CardText.get(R.string.card_init_retry_entropy), enabled = enabled && nfcReady, onClick = flow::retryCardRandom)
                    Ghost(CardText.get(R.string.card_init_phone_only), enabled = enabled, onClick = flow::confirmPhoneOnly)
                } else {
                    Primary(CardText.get(R.string.card_init_phone_only), enabled = enabled, onClick = flow::confirmPhoneOnly)
                }
            }) {
                if (collecting) {
                    TapWaiting(
                        if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) CardText.get(R.string.card_init_keep_still) else CardText.get(R.string.card_init_tap_entropy),
                        instruction = CardText.get(R.string.card_init_hold_no_pin),
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation,
                    )
                } else {
                    HeroBadge(IconKind.WARNING, HintKind.WARNING)
                    Title(CardText.get(R.string.card_init_entropy_unavailable), center = true)
                    val reason = when (view.cardRandom) {
                        org.oms.signer.bindings.CardRandomAvailability.DISABLED -> CardText.get(R.string.card_init_entropy_unsupported)
                        org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> CardText.get(R.string.card_init_entropy_failed)
                        org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> CardText.get(R.string.card_init_entropy_interrupted)
                        else -> CardText.get(R.string.card_init_entropy_retry_hint)
                    }
                    val message = if (failed) reason else CardText.get(R.string.card_init_phone_only_warning, reason)
                    Sub(message, center = true)
                }
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
            }
        }
        CardInitStage.COPY_GUIDE -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val sourceText = if (keycard || view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) {
                CardText.get(R.string.card_init_joint_phrase_ready)
            } else {
                CardText.get(R.string.card_init_phone_phrase_ready)
            }
            InitPage(foot = {
                Primary(CardText.get(R.string.card_init_reveal_phrase), enabled = enabled, onClick = flow::startDisplay)
            }) {
                Title(CardText.get(R.string.card_init_prepare_paper), center = true)
                Sub(sourceText, center = true)
                CardNumberedList(listOf(
                    CardText.get(R.string.card_init_copy_order),
                    CardText.get(R.string.card_init_verify_after_copy),
                ))
                HintCard(CardText.get(R.string.card_init_no_storage), kind = HintKind.WARNING)
            }
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary(if (view.reviewing) CardText.get(R.string.card_init_retry_verification) else CardText.get(R.string.card_init_start_verification),
                enabled = enabled, onClick = flow::nextWord)
        }) {
            CardInstruction(if (view.reviewing) CardText.get(R.string.card_init_review_words, view.wordCount) else CardText.get(R.string.card_init_copy_words, view.wordCount))
            key(view.wordRevision) { DisplayedWords(flow, words, view.wordCount) }
        }
        CardInitStage.REENTER -> {
            val mismatch = view.notice?.problem == CardInitProblem.BACKUP_MISMATCH
            if (mismatch) {
                InitPage(center = true, foot = {
                    Primary(CardText.get(R.string.card_init_show_all), enabled = enabled, onClick = flow::startDisplay)
                    Ghost(CardText.get(R.string.card_init_reenter), enabled = enabled, onClick = flow::restartVerification)
                }) {
                    HeroBadge(IconKind.WARNING, HintKind.DANGER)
                    CardActionTitle(CardText.get(R.string.card_init_verification_failed), center = true)
                    Sub(cardInitNoticeMessage(checkNotNull(view.notice), view.model), center = true)
                }
            } else {
                var confirmReturn by remember(view.stage) { mutableStateOf(false) }
                val hasInput = view.enteredWords > 0 || view.prefixLength > 0
                BackHandler(enabled = hasInput && view.editingPosition == null && !confirmReturn) {
                    confirmReturn = true
                }
                val controls = WordEntryControls(
                    view.wordCount, view.enteredWords, view.editingPosition, null, enabled,
                    requestTarget = {}, confirmTarget = {}, cancelTarget = {}, cancelEdit = flow::cancelReentryEdit,
                )
                WordEntryLayout(
                    controls = controls,
                    grid = WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::reentryWord, flow::editReentryWord),
                    keys = WordKeys(
                        view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                        view.enteredWords > 0 && view.editingPosition == null,
                        flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord,
                    ),
                    words = words,
                    notice = view.notice?.let { cardInitNoticeMessage(it, view.model) },
                    showWordCountSelector = false,
                    instruction = CardText.get(R.string.card_init_enter_in_order, view.wordCount),
                    header = { CardInitProgress(view) },
                    foot = {
                        Primary(CardText.get(R.string.card_init_continue_action), enabled = enabled && controls.complete, onClick = flow::confirmReentryWords)
                    },
                )
                if (confirmReturn && state.foreground) {
                    Sheet(onDismiss = { confirmReturn = false }) {
                        Title(CardText.get(R.string.card_init_review_original), center = true)
                        Sub(CardText.get(R.string.card_init_review_clears_answers), center = true)
                        DangerPrimary(CardText.get(R.string.card_init_clear_and_review)) {
                            confirmReturn = false
                            flow.back()
                        }
                        Quiet(CardText.get(R.string.card_init_continue_verification)) { confirmReturn = false }
                    }
                }
            }
        }
        CardInitStage.BACKUP_WORDS -> {
            var confirmDiscard by remember(view.stage) { mutableStateOf(false) }
            val hasInput = view.enteredWords > 0 || view.prefixLength > 0
            BackHandler(enabled = hasInput && view.editingPosition == null && view.pendingWordCount == null && !confirmDiscard) {
                confirmDiscard = true
            }
            val checksumErr = view.notice?.problem == CardInitProblem.INVALID_CHECKSUM && view.editingPosition == null
            val controls = WordEntryControls(view.wordCount, view.enteredWords, view.editingPosition, view.pendingWordCount,
                enabled, flow::requestBackupWordCount,
                flow::confirmBackupWordCount, flow::cancelBackupWordCount, flow::cancelBackupEdit)
            WordEntryLayout(
                controls = controls,
                grid = WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::backupWord, flow::editBackupWord),
                keys = WordKeys(view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                    view.enteredWords > 0 && view.editingPosition == null,
                    flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord),
                words = words,
                notice = view.notice?.let { cardInitNoticeMessage(it, view.model) },
                showWordCountSelector = true,
                header = { CardInitProgress(view) },
                foot = {
                    if (controls.pendingTarget == null) {
                        Primary(
                            if (checksumErr) CardText.get(R.string.card_init_verify_edits) else CardText.get(R.string.card_init_continue_action),
                            enabled = enabled && controls.complete,
                            onClick = flow::confirmBackupWords,
                        )
                    }
                },
            )
            if (confirmDiscard && state.foreground) {
                Sheet(onDismiss = { confirmDiscard = false }) {
                    Title(CardText.get(R.string.card_init_discard_words), center = true)
                    Sub(CardText.get(R.string.card_init_discard_words_warning), center = true)
                    DangerPrimary(CardText.get(R.string.card_init_clear_and_return)) {
                        confirmDiscard = false
                        flow.back()
                    }
                    Quiet(CardText.get(R.string.card_init_keep_typing)) { confirmDiscard = false }
                }
            }
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage {
            CardActionTitle(CardText.get(R.string.card_init_use_passphrase), center = true)
            HintCard(CardText.get(R.string.card_init_passphrase_risk), kind = HintKind.WARNING)
            val restoring = view.source == CardInitSource.BACKUP
            ModeCard(
                CardText.get(R.string.card_init_no_passphrase),
                if (restoring) CardText.get(R.string.card_init_restore_without_passphrase)
                else CardText.get(R.string.card_init_no_passphrase_hint, view.wordCount),
                enabled = enabled, appIcon = IconKind.CHECK, onClick = flow::skipPassphrase,
            )
            ModeCard(
                CardText.get(R.string.card_init_enable_passphrase),
                if (restoring) CardText.get(R.string.card_init_restore_with_passphrase)
                else CardText.get(R.string.card_init_passphrase_hint),
                enabled = enabled, appIcon = IconKind.KEY, onClick = flow::enterPassphrase,
            )
            Tiny(
                if (restoring) CardText.get(R.string.card_init_restored_passphrase)
                else CardText.get(R.string.card_init_new_passphrase),
            )
        }
        CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> {
            val repeat = view.stage == CardInitStage.PASSPHRASE_REPEAT
            if (!repeat && view.passphraseReviewing) {
                BackHandler(enabled = true) { flow.resumePassphraseEditing() }
                InitPage(foot = {
                    Primary(
                        CardText.get(R.string.card_init_confirm_and_reenter),
                        enabled = enabled,
                        onClick = flow::confirmPassphrase,
                    )
                    Quiet(CardText.get(R.string.card_init_edit_passphrase), enabled = enabled, onClick = flow::resumePassphraseEditing)
                }) {
                    CardActionTitle(CardText.get(R.string.card_init_review_passphrase), center = true)
                    Sub(CardText.get(R.string.card_init_verify_characters), center = true)
                    PassphraseReviewContent(view.passphraseLength, view.passphraseRevision, view.stage, flow::readPassphrase)
                }
            } else {
                var confirmDiscard by remember(view.stage) { mutableStateOf(false) }
                BackHandler(enabled = view.passphraseLength > 0 && !confirmDiscard) {
                    confirmDiscard = true
                }
                Page(compactHeight = 700.dp * LocalDensity.current.fontScale, centerBody = true, head = { CardInitProgress(view) }, foot = {
                    PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled,
                        flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                        flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase,
                        inputContext = view.stage, revision = view.passphraseRevision, read = flow::readPassphrase))
                    Primary(
                        if (repeat) CardText.get(R.string.card_init_confirm_continue) else CardText.get(R.string.card_init_review_passphrase),
                        enabled = enabled && view.passphraseLength > 0 && view.unicodeDigits == 0,
                        onClick = if (repeat) flow::submitAndConfirmRepeatPassphrase else flow::submitPassphrase,
                    )
                }) {
                    CardActionTitle(if (repeat) CardText.get(R.string.card_init_repeat_passphrase) else CardText.get(R.string.card_init_enter_passphrase), center = true)
                    Sub(
                        if (repeat) CardText.get(R.string.card_init_repeat_hint)
                        else CardText.get(R.string.card_init_case_sensitive),
                        center = true,
                    )
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                }
                if (confirmDiscard && state.foreground) {
                    Sheet(onDismiss = { confirmDiscard = false }) {
                        Title(CardText.get(R.string.card_init_discard_passphrase), center = true)
                        Sub(CardText.get(R.string.card_init_discard_passphrase_warning), center = true)
                        DangerPrimary(CardText.get(R.string.card_init_confirm_clear)) {
                            confirmDiscard = false
                            flow.backFromPassphrase()
                        }
                        Quiet(CardText.get(R.string.card_init_keep_typing)) { confirmDiscard = false }
                    }
                }
            }
        }
        CardInitStage.FINGERPRINT -> InitPage(foot = {
            val nextLabel = if (view.source == CardInitSource.GENERATE) CardText.get(R.string.card_init_recorded) else CardText.get(R.string.card_init_matches)
            Primary(nextLabel, enabled = enabled, onClick = flow::confirmFingerprint)
            if (view.source != CardInitSource.GENERATE) {
                Quiet(CardText.get(R.string.card_init_mismatch), enabled = enabled, onClick = flow::rejectFingerprint)
            }
        }) {
            Title(if (view.source == CardInitSource.GENERATE) CardText.get(R.string.card_init_record_fingerprint) else CardText.get(R.string.card_init_verify_fingerprint), center = true)
            FingerprintBadgeCard(
                fingerprintHex(view.account),
                sourceLabel = if (view.passphraseUsed) CardText.get(R.string.card_init_with_passphrase) else CardText.get(R.string.card_init_without_passphrase),
                light = true,
            )
            Sub(
                if (view.source == CardInitSource.GENERATE) {
                    CardText.get(R.string.card_init_record_hint)
                } else {
                    CardText.get(R.string.card_init_verify_hint)
                },
                center = true,
            )
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            InitPage(center = true, foot = {
                Primary(CardText.get(R.string.card_init_tap_identify), enabled = enabled && nfcReady, onClick = flow::waitForTap)
            }) {
                HeroBadge(IconKind.CARD, HintKind.INFO)
                Title(CardText.get(R.string.card_init_new_card), center = true)
                Sub(CardText.get(R.string.card_init_trusted_card), center = true)
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, kind = HintKind.WARNING) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, CardText.get(R.string.card_init_tap_identify), CardText.get(R.string.card_init_hold_card),
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.SEEDED -> InitPage(center = true, foot = {
            Primary(CardText.get(R.string.card_init_switch_card), enabled = enabled, onClick = flow::identifyAgain)
        }) {
            HeroBadge(IconKind.WARNING, HintKind.WARNING)
            Title(CardText.get(R.string.card_init_existing_wallet), center = true)
            Sub(CardText.get(R.string.card_init_use_blank), center = true)
        }
        CardInitStage.PIN -> key(view.pinRevision) {
            val newPin = view.pinKind == CardInitPinKind.NEW
            val pinTitle = when {
                !newPin -> CardText.get(R.string.card_init_enter_pin)
                view.pinConfirming -> CardText.get(R.string.card_init_repeat_pin)
                else -> CardText.get(R.string.card_init_set_pin)
            }
            CardPinKeyboard(
                model = view.model,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = flow::identifyAgain,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = pinTitle,
                submitLabel = CardText.get(R.string.card_init_continue_action),
                notice = { CardInitProgress(view) },
                inputPrompt = {
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                    CardActionTitle(pinTitle, center = true)
                    val instruction = when {
                        flow.checkingInterruptedWrite -> CardText.get(R.string.card_init_same_card_pin)
                        !newPin && view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> CardText.get(R.string.card_init_keycard_pin)
                        !newPin -> CardText.get(R.string.card_init_card_pin)
                        view.pinConfirming -> CardText.get(R.string.card_init_confirm_pin)
                        else -> CardText.get(R.string.card_init_pin_length)
                    }
                    Text(
                        instruction, Modifier.fillMaxWidth(),
                        style = AppText.Body.copy(lineBreak = LineBreak.Heading),
                        color = TextSecondary, textAlign = TextAlign.Center,
                    )
                },
            )
        }
        CardInitStage.CONFIRM -> InitPage(foot = {
            Primary(CardText.get(tapAction), enabled = enabled, onClick = flow::acceptRisk)
            Quiet(CardText.get(R.string.card_init_cancel), enabled = enabled, onClick = flow::declineRisk)
        }) {
            if (view.setupComplete) {
                Title(CardText.get(R.string.card_init_confirm_write), center = true)
                Sub(CardText.get(R.string.card_init_verify_before_write), center = true)
                SubtleCard {
                    KeyValue(CardText.get(R.string.card_init_fingerprint), fingerprintHex(view.account))
                    KeyValue(CardText.get(R.string.card_init_passphrase), if (view.passphraseUsed) CardText.get(R.string.card_init_required_for_recovery) else CardText.get(R.string.card_init_unused), mono = false)
                }
                Disclosure(CardText.get(R.string.card_init_no_readback), listOf(CardText.get(R.string.card_init_encrypted_write_warning), CARD_INIT_RISK))
            } else if (verifyingExistingPin) {
                Title(CardText.get(R.string.card_init_confirm_verification), center = true)
                Sub(CardText.get(R.string.card_init_existing_pin_hint), center = true)
                CardNumberedList(listOf(
                    CardText.get(R.string.card_init_verify_only),
                    CardText.get(R.string.card_init_wrong_pin_warning),
                ))
                Disclosure(CardText.get(R.string.card_init_why_verify), listOf(CardText.get(R.string.card_init_verify_reason), CARD_INIT_RISK))
            } else {
                Title(CardText.get(R.string.card_init_confirm_setup), center = true)
                Sub(CardText.get(R.string.card_init_unregistered_warning), center = true)
                CardNumberedList(listOf(
                    CardText.get(R.string.card_init_setup_only),
                    CardText.get(R.string.card_init_pin_loss),
                ))
                Disclosure(CardText.get(R.string.card_init_why_setup), listOf(CARD_INIT_RISK))
            }
        }
        CardInitStage.WRITE -> if (view.writing) InitPage(center = true) {
            val title = when {
                view.setupComplete -> R.string.card_init_writing_phrase
                verifyingExistingPin -> R.string.card_init_verifying_pin
                else -> R.string.card_init_setting_pin
            }
            TapWaiting("", title = CardText.get(title), placement = CardTapPlacement.ATTACHED,
                instruction = CardText.get(R.string.card_init_hold_no_pin))
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = TextPrimary, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady,
            CardText.get(tapAction),
            CardText.get(if (view.setupComplete || verifyingExistingPin) R.string.card_init_tap_same else R.string.card_init_setup_complete),
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.VERIFY -> if (view.writing) InitPage(center = true) {
            TapWaiting("", title = CardText.get(R.string.card_init_keep_still), placement = CardTapPlacement.ATTACHED,
                instruction = CardText.get(R.string.card_init_checking_status))
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = TextPrimary, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady, CardText.get(R.string.card_init_verify_write),
            CardText.get(R.string.card_init_connection_lost),
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.RESULT -> InitPage(center = true) { }
        CardInitStage.STOPPED -> InitPage {
            HeroBadge(IconKind.WARNING, if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) HintKind.DANGER else HintKind.WARNING)
            val isUnknownOutcome = view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP
            val summaryText = if (isUnknownOutcome) {
                CardText.get(R.string.card_init_pending_write)
            } else {
                view.notice?.let { cardInitNoticeMessage(it, view.model) } ?: cardInitOutcomeMessage(view.outcome, view.model)
            }
            HintCard(summaryText, kind = if (isUnknownOutcome) HintKind.DANGER else HintKind.WARNING)
            Tiny(CARD_INIT_CANCEL_NOTE)
            val details = listOfNotNull(
                view.notice?.let { cardInitNoticeMessage(it, view.model) },
                cardInitOutcomeMessage(view.outcome, view.model),
            ).distinct()
            if (details.isNotEmpty()) {
                Disclosure(CardText.get(R.string.card_init_details), details)
            }
        }
    }
}

@Composable private fun CardEntropySources() {
    Column(
        Modifier.fillMaxWidth().clip(AppShape.Large).background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            @Composable fun Source(label: String, description: String, background: Color, border: Color, foreground: Color, modifier: Modifier) {
                Column(modifier.clip(AppShape.Inset).background(background).border(1.dp, border, AppShape.Inset)
                    .padding(horizontal = 8.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, style = AppText.Caption, color = foreground, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Text("256-bit", style = AppText.H2, color = DeepInk, fontWeight = FontWeight.Bold)
                    Text(description, style = AppText.Caption, color = TextTertiary, textAlign = TextAlign.Center)
                }
            }
            Source(CardText.get(R.string.card_init_phone), CardText.get(R.string.card_init_phone_random), InfoBg, InfoOutline, BrandBlue, Modifier.weight(1f))
            Text("+", style = AppText.H1, color = BrandBlue)
            Source(CardText.get(R.string.card_init_chip), CardText.get(R.string.card_init_chip_random), SuccessBg, SuccessOutline, SuccessFg, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().clip(AppShape.Control).background(IconWellBg)
            .padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(CardText.get(R.string.card_init_combined), style = AppText.Caption, color = TextSecondary, fontWeight = FontWeight.SemiBold)
            Text(CardText.get(R.string.card_init_word_count), style = AppText.Caption, color = DeepInk, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable internal fun CardInitializationComplete(model: org.oms.signer.bindings.CardModel?, onHome: () -> Unit) {
    Page(centerBody = true, head = {
        if (model == org.oms.signer.bindings.CardModel.KEYCARD4) KeycardSetupStepHint(3)
        else CardWorkflowProgress(3)
    }, foot = { Primary(CardText.get(R.string.card_init_home), onClick = onHome) }) {
        Box(Modifier.size(54.dp).clip(CircleShape).background(SuccessBg).border(1.dp, SuccessOutline, CircleShape),
            contentAlignment = Alignment.Center) { Icon(IconKind.CHECK, OfflineGreen, size = 24.dp) }
        Title(CardText.get(R.string.card_init_cleanup_complete), center = true)
        Sub(CardText.get(R.string.card_init_write_verified), center = true)
        Column(Modifier.fillMaxWidth().clip(AppShape.Large).background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large).padding(horizontal = 16.dp, vertical = 4.dp)) {
            @Composable fun StatusRow(label: String, value: String, color: Color) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, style = AppText.Secondary, color = TextTertiary)
                    Text(value, style = AppText.Secondary, color = color, fontWeight = FontWeight.SemiBold)
                }
            }
            StatusRow(CardText.get(R.string.card_init_phrase_cache), CardText.get(R.string.card_init_cleared), OfflineGreen)
            Hairline()
            StatusRow(CardText.get(R.string.card_init_session), CardText.get(R.string.card_init_closed), OfflineGreen)
            Hairline()
            StatusRow(CardText.get(R.string.card_init_local_secrets), CardText.get(R.string.card_init_no_phrase_saved), DeepInk)
        }
    }
}

@Composable private fun TapStage(
    view: CardInitView, nfcState: NfcReaderState, flow: CardInitFlow, enabled: Boolean, nfcReady: Boolean,
    action: String, instruction: String, animate: Boolean,
) {
    val nfcHint = if (!nfcReady) cardEntryMessage(nfcState.availability, view.model) else null
    if (view.waitingForTap) {
        Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Quiet(CardText.get(R.string.card_init_cancel_tap), enabled = enabled, onClick = flow::stopWaiting) }) {
            val message = nfcHint ?: if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status)
            TapWaiting(message, title = action, instruction = instruction, animate = animate)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
        }
        return
    }
    Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Primary(action, enabled = enabled && nfcReady, onClick = flow::waitForTap) }) {
        view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
        nfcHint?.let { HintCard(it, kind = HintKind.WARNING) }
        TapWaiting("", title = action, placement = CardTapPlacement.READY, instruction = instruction, animate = animate)
    }
}

private fun cardInitProgressStep(view: CardInitView): Int? = when {
    view.model == org.oms.signer.bindings.CardModel.KEYCARD4 ->
        if (view.stage in setOf(CardInitStage.STOPPED, CardInitStage.SEEDED)) null else 3
    else -> when (view.stage) {
        CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE ->
            if (view.setupComplete) 3 else 1
        CardInitStage.VERIFY, CardInitStage.RESULT, CardInitStage.FINGERPRINT -> 3
        CardInitStage.SEEDED -> 1
        CardInitStage.STOPPED -> null
        else -> 2
    }
}

@Composable private fun CardInitProgress(view: CardInitView) {
    val step = cardInitProgressStep(view) ?: return
    if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) KeycardSetupStepHint(step)
    else CardWorkflowProgress(step)
}

/** Drawn on a canvas so no word text enters the semantics tree, saved state or a Kotlin String field. */
@Composable private fun DisplayedWords(flow: CardInitFlow, words: List<String>, count: Int) {
    val rows = count / 2
    val rowHeight = with(LocalDensity.current) { maxOf(44.dp, 32.sp.toDp()) }
    Canvas(Modifier.fillMaxWidth().height(rowHeight * rows)) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textAlign = android.graphics.Paint.Align.LEFT
        }
        val rowHeight = size.height / rows
        val columnWidth = size.width / 2
        val gap = 8.dp.toPx()
        for (position in 0 until count) {
            val index = flow.displayedWord(position)
            if (index !in words.indices) continue
            val x = (position % 2) * columnWidth
            val top = (position / 2) * rowHeight
            val cellSize = Size(columnWidth - gap, rowHeight - gap)
            val radius = CornerRadius(8.dp.toPx())
            drawRoundRect(SurfaceWhite, Offset(x, top), cellSize, radius)
            drawRoundRect(Line, Offset(x, top), cellSize, radius, style = Stroke(1.dp.toPx()))
            val canvas = drawContext.canvas.nativeCanvas
            paint.textSize = 12.sp.toPx()
            paint.color = TextTertiary.toArgb()
            paint.textScaleX = 1f
            val y = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText((position + 1).toString().padStart(2, '0'), x + 8.dp.toPx(), y, paint)
            paint.textSize = 16.sp.toPx()
            paint.color = TextPrimary.toArgb()
            val wordX = x + 32.dp.toPx()
            val available = cellSize.width - 36.dp.toPx()
            val width = paint.measureText(words[index])
            if (width > available && available > 0) paint.textScaleX = available / width
            val baseline = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText(words[index], wordX, baseline, paint)
        }
    }
}
