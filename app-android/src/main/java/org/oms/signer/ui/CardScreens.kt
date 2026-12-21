package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.session.cardPinWarning
import org.oms.signer.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.security.SecureRandom
import java.util.Random
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.cardTrustDisclosure
import org.oms.signer.session.keycardIdentityMessage
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.pinInputBufferFor
import org.oms.signer.session.satochipIdentityMessage

private val pinLayoutRandom = SecureRandom()

/** Returns every PIN digit exactly once in a layout-only random order. */
internal fun shuffledPinDigits(random: Random = pinLayoutRandom): List<Int> {
    val digits = (0..9).toMutableList()
    for (index in digits.lastIndex downTo 1) {
        val swapIndex = random.nextInt(index + 1)
        val digit = digits[index]
        digits[index] = digits[swapIndex]
        digits[swapIndex] = digit
    }
    return digits
}

/**
 * PIN-only keypad. It never creates a text field, String value, or saveable secret state. After
 * submission the same composable shows the tap view, so the pending PIN is not cancelled by disposal.
 */
@Composable internal fun CardPinKeyboard(
    model: CardModel,
    registerCleanup: (() -> Unit) -> (() -> Unit),
    onSubmit: (ByteArray) -> Boolean,
    onCancel: () -> Unit,
    onDisposeCancel: () -> Unit = onCancel,
    submitEnabled: Boolean = true,
    title: String = CardText.get(R.string.card_access_enter_card_pin),
    submitLabel: String = CardText.get(R.string.card_access_confirm_tap),
    customRange: IntRange? = null,
    credentialLabel: String = "PIN",
    fixedSlots: Int? = null,
    targetCard: String? = null,
    revision: Int = 0,
    head: (@Composable ColumnScope.() -> Unit)? = null,
    notice: @Composable ColumnScope.() -> Unit = {},
    waiting: @Composable ColumnScope.() -> Unit = {},
    inputPrompt: @Composable ColumnScope.() -> Unit = {},
) {
    val input = remember(model, customRange, revision) {
        customRange?.let { org.oms.signer.session.credentialInputBuffer(it.first, it.last) }
            ?: pinInputBufferFor(model)
    }
    val digitOrder = remember(model, customRange, revision) { shuffledPinDigits() }
    var length by remember(input) { mutableStateOf(0) }
    var submitted by remember(input) { mutableStateOf(false) }
    val latestDisposeCancel by rememberUpdatedState(onDisposeCancel)
    DisposableEffect(input) {
        val unregister = registerCleanup { input.clear() }
        onDispose {
            unregister()
            input.close()
            latestDisposeCancel()
        }
    }
    LaunchedEffect(submitEnabled) {
        if (!submitEnabled) {
            input.clear()
            length = 0
            submitted = false
        }
    }
    if (submitted) {
        Page(centerBody = true, head = head, foot = {
            Quiet(CardText.get(R.string.common_cancel)) {
                input.close()
                length = 0
                onCancel()
            }
        }, body = waiting)
        return
    }
    Page(
        centerBody = targetCard != null,
        head = head,
        foot = {
            inputPrompt()
            if (targetCard == null) {
                val dotRows = pinDotRows(length, fixedSlots)
                val largeDots = dotRows.size == 1 && dotRows.single() <= 6
                Canvas(
                    Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp)
                        .height(if (dotRows.size == 1) 16.dp else 30.dp)
                        .semantics { contentDescription = CardText.get(R.string.card_access_length, credentialLabel, length) },
                ) {
                    val radius = (if (largeDots) 6.5.dp else 5.5.dp).toPx()
                    val gap = (if (largeDots) 14.dp else 10.dp).toPx()
                    var index = 0
                    dotRows.forEachIndexed { row, count ->
                        val start = center.x - (count - 1) * (2 * radius + gap) / 2
                        val y = if (dotRows.size == 1) center.y else (7 + row * 16).dp.toPx()
                        repeat(count) { column ->
                            val dot = Offset(start + column * (2 * radius + gap), y)
                            if (index++ < length) drawCircle(DeepInk, radius, dot)
                            else drawCircle(DeepInk, radius - 0.75.dp.toPx(), dot, style = Stroke(1.5.dp.toPx()))
                        }
                    }
                }
                if (LocalViewport.current > 650.dp) {
                    Spacer(Modifier.height((LocalViewport.current - 650.dp).coerceAtMost(64.dp)))
                }
            }
            val digitsEnabled = submitEnabled && length < input.lengths.last
            val editingEnabled = submitEnabled && length > 0
            val addDigit: (Int) -> Unit = { digit ->
                if (input.appendDigit(digit)) length = input.length
            }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                for (rowDigits in digitOrder.take(9).chunked(3)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        for (digit in rowDigits) {
                            KeyboardKey(Modifier.weight(1f), digit.toString(), CardText.get(R.string.card_access_digit, digit), digitsEnabled, pinStyle = true) {
                                addDigit(digit)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    KeyboardKey(Modifier.weight(1f), CardText.get(R.string.common_clear), CardText.get(R.string.card_access_clear_credential, credentialLabel), editingEnabled, function = true, pinStyle = true) {
                        input.clear()
                        length = input.length
                    }
                    val lastDigit = digitOrder[9]
                    KeyboardKey(Modifier.weight(1f), lastDigit.toString(), CardText.get(R.string.card_access_digit, lastDigit), digitsEnabled, pinStyle = true) {
                        addDigit(lastDigit)
                    }
                    KeyboardKey(Modifier.weight(1f), "⌫", CardText.get(R.string.card_access_delete_digit, credentialLabel), editingEnabled, function = true, pinStyle = true) {
                        input.backspace()
                        length = input.length
                    }
                }
            }
            Primary(submitLabel, enabled = submitEnabled && length in input.lengths) {
                val bytes = input.takeValidatedBytes() ?: return@Primary
                length = input.length
                try {
                    submitted = onSubmit(bytes)
                } finally {
                    bytes.fill(0)
                }
            }
        },
    ) {
        if (targetCard != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                StatusBadge(CardText.get(R.string.card_access_target, targetCard), color = TextSecondary, backgroundColor = Color(0xffe6ebf2))
            }
            CardActionTitle(title, center = true)
            val lengths = input.lengths
            val lengthHint = if (lengths.first == lengths.last) "${lengths.first}" else "${lengths.first}–${lengths.last}"
            CardInstruction(CardText.get(R.string.card_access_pin_hint, lengthHint), center = true)
            val dotRows = pinDotRows(length, fixedSlots)
            val largeDots = dotRows.size == 1 && dotRows.single() <= 6
            Canvas(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
                    .height(if (dotRows.size == 1) 16.dp else 30.dp)
                    .semantics { contentDescription = CardText.get(R.string.card_access_length, credentialLabel, length) },
            ) {
                val radius = (if (largeDots) 6.5.dp else 5.5.dp).toPx()
                val gap = (if (largeDots) 14.dp else 10.dp).toPx()
                var index = 0
                dotRows.forEachIndexed { row, count ->
                    val start = center.x - (count - 1) * (2 * radius + gap) / 2
                    val y = if (dotRows.size == 1) center.y else (7 + row * 16).dp.toPx()
                    repeat(count) { column ->
                        val dot = Offset(start + column * (2 * radius + gap), y)
                        if (index++ < length) drawCircle(DeepInk, radius, dot)
                        else drawCircle(DeepInk, radius - 0.75.dp.toPx(), dot, style = Stroke(1.5.dp.toPx()))
                    }
                }
            }
        }
        notice()
    }
}

/** Display grouping is independent of the Rust-provided submission range. */
internal fun pinDotRows(length: Int, fixedSlots: Int? = null): List<Int> {
    val slots = fixedSlots ?: maxOf(6, length)
    return if (slots <= 10) listOf(slots) else {
        val firstRow = (slots + 1) / 2
        listOf(firstRow, slots - firstRow)
    }
}

/** Placement animation never changes the actual NFC state. */
@Composable internal fun ColumnScope.TapWaiting(
    message: String,
    title: String = CardText.get(R.string.card_access_tap),
    instruction: String = CardText.get(R.string.card_access_hold),
    placement: CardTapPlacement = CardTapPlacement.APPROACH,
    animate: Boolean = true,
) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CardTapScene(placement, animate)
        if (title.isNotEmpty()) CardActionTitle(title, center = true)
        if (instruction.isNotEmpty()) CardInstruction(instruction, center = true)
        if (message.isNotEmpty()) HintCard(message, kind = HintKind.INFO)
    }
}

private fun networkName(network: AppNetwork?) = if (network == AppNetwork.BITCOIN) CardText.get(R.string.account_network_bitcoin) else CardText.get(R.string.common_signet)

@Composable internal fun KeycardIdentityScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String> = emptyList(),
) {
    val blankGuide = state.cardSession.blankGuide
    if (blankGuide != null && !state.cardSession.verifyOnly) {
        val familyName = if (blankGuide.model == CardModel.KEYCARD4) "Keycard" else "Satochip"
        val stageSummary = when {
            blankGuide.model == CardModel.KEYCARD4 -> {
                val kc = blankGuide.keycardState
                when {
                    blankGuide.keycardPendingReset -> CardText.get(R.string.card_access_reset_pending)
                    kc == null || !kc.hasIdentity -> CardText.get(R.string.card_access_needs_identity)
                    !kc.pinSet -> CardText.get(R.string.card_access_needs_credentials)
                    else -> CardText.get(R.string.card_access_needs_wallet)
                }
            }
            blankGuide.satochipState == org.oms.signer.bindings.CardInitCardState.NEEDS_SEED ->
                CardText.get(R.string.card_access_needs_phrase)
            else -> CardText.get(R.string.card_access_needs_pin)
        }
        val canInitialize = state.accountSelection?.fixedAccount == null &&
            !session.hasImportedEnrollmentPolicy()
        Page(foot = {
            if (canInitialize) {
                Primary(
                    if (blankGuide.keycardPendingReset) CardText.get(R.string.card_access_check_read_only) else CardText.get(R.string.card_access_initialize),
                    enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                ) { session.startInitFromBlankCard(words) }
            }
            Ghost(if (canInitialize) CardText.get(R.string.common_cancel) else CardText.get(R.string.common_back), enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            val partiallyInitialized = blankGuide.keycardState?.hasIdentity == true ||
                blankGuide.satochipState == org.oms.signer.bindings.CardInitCardState.NEEDS_SEED
            Title(if (partiallyInitialized) CardText.get(R.string.card_access_incomplete) else CardText.get(R.string.card_access_blank_found), center = true)
            Sub(when {
                !canInitialize -> CardText.get(R.string.card_access_wallet_missing, familyName)
                state.enrollingWallet -> CardText.get(R.string.card_access_create_now, familyName)
                else -> CardText.get(R.string.card_access_initialize_now, familyName)
            })
            CardIdentityStatusCard(
                cardSessionLabel(blankGuide.model),
                rows = listOf(Triple(CardText.get(R.string.card_access_status), when {
                    blankGuide.keycardPendingReset -> CardText.get(R.string.card_access_pending)
                    partiallyInitialized -> CardText.get(R.string.card_access_partial)
                    else -> CardText.get(R.string.card_access_blank)
                }, if (blankGuide.keycardPendingReset) HintKind.WARNING else null)),
            )
            Sub(stageSummary, center = true)
            if (blankGuide.keycardPendingReset) {
                HintCard(CardText.get(R.string.card_access_reset_unknown), kind = HintKind.DANGER)
            } else {
                Tiny(CardText.get(R.string.card_access_read_only), center = true)
            }
        }
        return
    }
    val selectedFamily = state.cardSession.selectedFamily
    val canChooseVersion = !state.savedProfile && !state.cardSession.verifyOnly &&
        (selectedFamily == null || state.enrollingWallet)
    if (state.cardSession.probeFailed && !state.cardSession.waitingForTap) {
        Page(foot = {
            Primary(CardText.get(R.string.common_tap_again), enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                onClick = session::retryCardProbeTap)
            if (canChooseVersion) {
                Quiet(CardText.get(R.string.common_manual_select), enabled = !state.busy, onClick = session::showCardVersionFallback)
            }
            Ghost(if (selectedFamily == null) CardText.get(R.string.common_cancel) else CardText.get(R.string.card_access_back_family), enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
            Title(CardText.get(R.string.card_access_auto_failed), center = true)
            Sub(state.cardSession.message ?: CardText.get(R.string.card_access_no_supported), center = true)
            if (canChooseVersion) {
                Tiny(CardText.get(R.string.card_access_manual_hint), center = true)
            }
        }
        return
    }
    val model = session.selectedCardModel
    val keycard = model == CardModel.KEYCARD4
    val keycardStatus = state.cardSession.keycardIdentityStatus
    val satochipStatus = state.cardSession.satochipIdentityStatus
    val verifyOnly = state.cardSession.verifyOnly
    val registered = if (keycard) keycardStatus == KeycardIdentityStatus.REGISTERED else satochipStatus == SatochipIdentityStatus.REGISTERED
    val canConfirm = !verifyOnly && registered
    val satochip012Unregistered = !keycard && !verifyOnly &&
        satochipStatus == SatochipIdentityStatus.UNREGISTERED_V0_12
    val unregisteredWalletCard = !verifyOnly &&
        (state.cardSession.canAcceptRisk || satochip012Unregistered)
    val wizard = !verifyOnly
    Page(centerBody = state.cardSession.waitingForTap, head = if (wizard && !state.savedProfile) ({ CardTapStepProgress(1) }) else null, foot = {
        if (verifyOnly && !state.cardSession.waitingForTap) {
            Primary(CardText.get(R.string.common_done), enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        } else {
            if (canConfirm) {
                Primary(CardText.get(R.string.card_access_choose_account), enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::confirmCardIdentity)
            }
            if (!verifyOnly && state.cardSession.canAcceptRisk) {
                Primary(CardText.get(R.string.card_access_confirm_continue), enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::acceptUnknownCardRisk)
            }
            if (satochip012Unregistered) {
                Primary(CardText.get(R.string.card_access_continue_pin), enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::acceptUnregisteredSatochip012Fallback)
            }
            Ghost(if (!verifyOnly && (state.cardSession.waitingForTap || canConfirm || state.cardSession.canAcceptRisk || satochip012Unregistered)) CardText.get(R.string.common_cancel) else CardText.get(R.string.common_back),
                onClick = session::cancelCardIdentityFlow)
        }
    }) {
        if (state.cardSession.waitingForTap) {
            val prompt = CardText.get(R.string.card_access_hold_no_pin)
            TapWaiting(
                message = "",
                title = when (selectedFamily) {
                CardFamily.SATOCHIP -> CardText.get(R.string.card_access_identify_satochip)
                CardFamily.KEYCARD -> CardText.get(R.string.card_access_identify_keycard)
                null -> if (wizard) CardText.get(R.string.common_tap) else CardText.get(R.string.card_access_tap_verify)
            },
                instruction = prompt,
                animate = state.foreground && !state.endConfirmation,
            )
        } else {
            val matchedRecord = state.cardSession.matchedRecord
            val modelLabel = cardSessionLabel(model)
            if (verifyOnly) {
                val techDetails = buildList {
                    add(CardText.get(R.string.card_access_model, org.oms.signer.session.cardProtocolLabel(model) ?: modelLabel))
                    matchedRecord?.let { add(CardText.get(R.string.card_access_source, it.sourceLabel())) }
                    if (keycard) {
                        val certLabel = when (keycardStatus) {
                            KeycardIdentityStatus.TEST_CERTIFICATE -> CardText.get(R.string.card_access_test_certificate)
                            KeycardIdentityStatus.UNKNOWN_ISSUER -> CardText.get(R.string.card_access_issuer_unverified)
                            KeycardIdentityStatus.REGISTERED -> CardText.get(R.string.card_access_registered)
                            else -> CardText.get(R.string.card_access_unconfirmed)
                        }
                        add(CardText.get(R.string.card_access_certificate, certLabel))
                    } else {
                        add(CardText.get(R.string.card_access_certificate_absent))
                    }
                    state.cardSession.verifiedKey?.let { key ->
                        add(CardText.get(R.string.card_access_identity_value, key.chunked(22).joinToString("\n")))
                    }
                }
                if (registered) {
                    HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                    Title(CardText.get(R.string.card_access_recognized, matchedRecord?.displayName ?: modelLabel), center = true)
                    matchedRecord?.let { record ->
                        Sub("${cardSessionLabel(record.model)} · ${record.sourceLabel()}", center = true)
                    }
                } else {
                    HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                    Title(CardText.get(R.string.card_access_unrecorded), center = true)
                    HintCard(CardText.get(R.string.card_access_unsaved), kind = HintKind.WARNING)
                }
                Disclosure(CardText.get(R.string.card_access_view_identity), techDetails)
                Tiny(CardText.get(R.string.card_access_read_only_hint), center = true)
            } else {
                if (unregisteredWalletCard) {
                    Title(CardText.get(R.string.card_access_confirm_ownership), center = true)
                    Sub(CardText.get(R.string.card_access_confirm_prepared, modelLabel), center = true)
                    val certificate = when {
                        keycard && keycardStatus == KeycardIdentityStatus.TEST_CERTIFICATE -> CardText.get(R.string.card_access_test_certificate)
                        keycard -> CardText.get(R.string.card_access_unknown_issuer)
                        else -> CardText.get(R.string.card_access_no_chain)
                    }
                    val tone = if (satochip012Unregistered) HintKind.DANGER else HintKind.WARNING
                    val riskText = when {
                        satochip012Unregistered ->
                            CardText.get(R.string.card_access_pin_first)
                        keycard && keycardStatus == KeycardIdentityStatus.TEST_CERTIFICATE ->
                            CardText.get(R.string.card_access_test_warning)
                        keycard -> CardText.get(R.string.card_access_factory_warning)
                        else -> CardText.get(R.string.card_access_chain_warning, modelLabel)
                    }
                    HintCard(riskText, kind = tone)
                    val techDetails = buildList {
                        add(CardText.get(R.string.card_access_model, org.oms.signer.session.cardProtocolLabel(model) ?: modelLabel))
                        add(CardText.get(R.string.card_access_certificate, certificate))
                        add(CardText.get(R.string.card_access_not_saved))
                        state.cardSession.verifiedKey?.let { key ->
                            add(CardText.get(R.string.card_access_identity_value, key.chunked(22).joinToString("\n")))
                        } ?: if (satochip012Unregistered) {
                            add(CardText.get(R.string.card_access_identity_pin))
                        } else Unit
                    }
                    Disclosure(CardText.get(R.string.card_access_view_identity), techDetails)
                } else if (canConfirm) {
                    CardIdentityStatusCard(
                        matchedRecord?.displayName ?: modelLabel,
                        subtitle = modelLabel.takeIf { matchedRecord != null },
                        rows = buildList {
                            matchedRecord?.let { add(Triple(CardText.get(R.string.card_access_source_label), it.sourceLabel(), null)) }
                            val publicKey = state.cardSession.verifiedKey ?: matchedRecord?.keyHex
                            publicKey?.let {
                                add(Triple(CardText.get(R.string.card_access_identity_label), it.take(12).chunked(4).joinToString(" ") + "…", null))
                            }
                            add(Triple(CardText.get(R.string.card_access_local_record), CardText.get(R.string.card_access_saved), null))
                        },
                    )
                    Tiny(CardText.get(R.string.card_access_remove_for_now), center = true)
                } else {
                    Title(CardText.get(R.string.card_access_unrecorded), center = true)
                    Sub(state.cardSession.message ?: if (keycard) {
                        keycardStatus?.let(::keycardIdentityMessage) ?: CardText.get(R.string.card_access_unverified_identity)
                    } else {
                        satochipStatus?.let(::satochipIdentityMessage) ?: CardText.get(R.string.card_access_unverified_identity)
                    }, center = true)
                }
            }
        }
    }
}

@Composable internal fun CardIdentityStatusCard(
    name: String,
    rows: List<Triple<String, String, HintKind?>>,
    subtitle: String? = null,
    leadingIcon: IconKind? = IconKind.CARD,
) {
    SubtleCard(spacing = 9.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            leadingIcon?.let { icon ->
                Box(
                    Modifier.size(34.dp).clip(AppShape.Small).background(IconWellBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, DeepInk, size = 18.dp)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = AppText.H2.copy(fontSize = 15.sp, lineHeight = 21.sp), color = DeepInk)
                subtitle?.let { Text(it, style = AppText.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp), color = TextTertiary) }
            }
        }
        if (rows.isNotEmpty()) Hairline()
        rows.forEachIndexed { index, (label, value, alert) ->
            if (index > 0) Hairline()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, Modifier.weight(1f), style = AppText.Secondary.copy(fontSize = 12.sp, lineHeight = 18.sp), color = TextTertiary)
                CardStatusValue(value, alert)
            }
        }
    }
}

internal fun canReselectCardAccount(state: HostState, model: CardModel, firstUse: Boolean): Boolean =
    !firstUse && state.wallet == null && state.cardSession.identityKey != null && model != CardModel.KEYCARD4

@Composable internal fun CardTapScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    firstUse: Boolean,
) {
    val model = session.selectedCardModel
    LaunchedEffect(model, state.cardSession.pinAllowed, state.cardSession.satochipFirstUseFallback) {
        if (firstUse && state.cardSession.pinAllowed && !state.cardSession.satochipFirstUseFallback) {
            while (true) {
                session.checkCardProbeConfirmation()
                delay(1000)
            }
        }
    }
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    val boundCardName = state.cardSession.matchedRecord?.displayName
    val targetCard = boundCardName ?: cardSessionLabel(model)
    val holdCard = CardText.get(R.string.card_access_hold_target, targetCard)
    val tapMessage = if (!nfcReady) cardEntryMessage(nfcState.availability, model).orEmpty()
        else if (nfcState.status == NfcReaderStatus.IDLE || nfcState.status == NfcReaderStatus.SCANNING) ""
        else cardNfcMessage(nfcState.status)
    val hasWallet = state.wallet != null
    val accountChange = hasWallet && state.cardSession.targetAccount != null
    val signing = hasWallet && !accountChange
    if (!firstUse && state.cardSession.wrongCardRetry) {
        val cardLabel = boundCardName ?: cardSessionLabel(model)
        val walletLabel = state.walletName?.takeIf { it.isNotBlank() } ?: CardText.get(R.string.card_access_current_wallet)
        Page(centerBody = true, foot = {
            Primary(CardText.get(R.string.card_access_switch_card), enabled = !state.busy && nfcReady, onClick = session::retryWrongCardTap)
            Ghost(if (state.transaction.signProgress != null) CardText.get(R.string.common_back) else CardText.get(R.string.card_access_back_review),
                enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            BigMark(Mark.BAD)
            CardActionTitle(CardText.get(R.string.card_access_wrong_card, cardLabel), center = true)
            CardInstruction(CardText.get(R.string.card_access_wrong_wallet, walletLabel), center = true)
        }
        return
    }
    @Composable fun ColumnScope.Context() {
        state.cardSession.remainingPinTries?.let { rem ->
            HintCard(cardPinWarning(rem), kind = if (rem in 1..2) HintKind.WARNING else HintKind.DANGER)
        }
        if (accountChange) Sub(CardText.get(R.string.card_access_change_account, networkName(state.homeNetwork), state.cardSession.targetAccount))
        else if (!signing && !firstUse && state.savedProfile && boundCardName != null) {
            Sub(CardText.get(R.string.card_access_tap_named, boundCardName))
        }
        state.cardSession.message?.let { Sub(it) }
        if (!nfcReady) cardEntryMessage(nfcState.availability, model)?.let { Sub(it) }
        else if (nfcState.status in setOf(NfcReaderStatus.UNSUPPORTED_TAG, NfcReaderStatus.CONNECTION_FAILED)) Sub(cardNfcMessage(nfcState.status))
    }
    if (!firstUse && hasWallet && state.cardSession.sessionPin) {
        if (state.cardSession.waitingForTap) {
            Page(centerBody = true, foot = { Quiet(CardText.get(R.string.common_cancel), enabled = !state.busy, onClick = session::cancelCardIdentityFlow) }) {
                TapWaiting(
                    message = if (nfcReady) CardText.get(R.string.card_access_resume_pin) else tapMessage,
                    title = if (state.busy) CardText.get(R.string.card_access_checking) else CardText.get(R.string.card_access_same_card),
                    instruction = holdCard,
                    animate = state.foreground && !state.endConfirmation)
            }
        } else {
            Page(centerBody = true, foot = {
                Primary(CardText.get(R.string.card_access_tap_continue), enabled = !state.busy && nfcReady, onClick = session::waitForCardWithSessionPin)
            }) {
                TapWaiting("", title = CardText.get(R.string.card_access_same_card), placement = CardTapPlacement.READY, instruction = holdCard)
                Tiny(CardText.get(R.string.card_access_resume_pin), center = true)
                Context()
            }
        }
        return
    }
    key(state.cardSession.pinRevision) {
        CardPinKeyboard(
            model = session.selectedCardModel,
            registerCleanup = session::registerSecretCleanup,
            onSubmit = session::submitCardPin,
            onCancel = session::cancelCardIdentityFlow,
            onDisposeCancel = session::cancelPendingCardPin,
            submitEnabled = nfcReady,
            targetCard = targetCard,
            submitLabel = if (signing) CardText.get(R.string.card_access_tap_sign) else CardText.get(R.string.card_access_confirm_tap),
            head = if (firstUse && !state.savedProfile) ({ CardTapStepProgress(3) }) else null,
            notice = {
                Context()
                if (canReselectCardAccount(state, model, firstUse))
                    Quiet(CardText.get(R.string.card_access_reselect), enabled = !state.busy, onClick = session::reselectCardAccount)
                if (firstUse && model == CardModel.SATOCHIP_V0_12 && state.cardSession.satochipFirstUseFallback) {
                    HintCard(
                        CardText.get(R.string.card_access_private_pin),
                        details = cardTrustDisclosure(model),
                        kind = HintKind.DANGER,
                        detailsLabel = CardText.get(R.string.card_access_why_pin),
                    )
                }
            },
            waiting = {
                TapWaiting(
                    message = tapMessage,
                    title = if (state.busy) CardText.get(R.string.card_access_checking) else CardText.get(R.string.card_access_hold_named, targetCard),
                    instruction = CardText.get(R.string.card_access_keep_hold),
                    animate = state.foreground && !state.endConfirmation)
            },
        )
    }
}

@Composable internal fun CardFingerprintScreen(state: HostState, session: SessionController) {
    val reference = state.cardSession.walletReference
    val registered = state.cardSession.matchedRecord != null
    val pendingMultisig = state.enrollingWallet && reference?.accountType == AccountType.P2WSH
    val showUnverifiedReceiveAddress = state.enrollingWallet && !registered && reference?.firstReceiveAddress != null
    Page(foot = {
        Primary(
            when {
                pendingMultisig -> CardText.get(R.string.account_wallet_save_policy_and_continue)
                state.enrollingWallet -> CardText.get(R.string.account_wallet_save)
                else -> CardText.get(R.string.card_access_enter_temporary)
            },
            enabled = !state.busy,
            onClick = session::confirmCardWalletFingerprint,
        )
        if (state.enrollingWallet) {
            Ghost(
                CardText.get(R.string.account_wallet_temporary_use),
                enabled = !state.busy,
                onClick = session::confirmTemporaryCardWallet,
            )
        }
        Quiet(CardText.get(R.string.common_cancel), enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
    }) {
        FingerprintBadgeCard(state.cardSession.fingerprintPreview ?: "", sourceLabel = cardSessionLabel(session.selectedCardModel))
        SubtleCard(spacing = 0.dp) {
            KeyValue(CardText.get(R.string.account_network_label), networkName(state.homeNetwork), mono = false)
            if (pendingMultisig) {
                Hairline()
                KeyValue(CardText.get(R.string.account_address_type_label), accountTypeName(AccountType.P2WSH), mono = false)
            }
            Hairline()
            KeyValue(CardText.get(R.string.card_access_account), "#${state.cardSession.targetAccount ?: 0u}", mono = false)
            reference?.let {
                Hairline()
                KeyValue(CardText.get(R.string.account_derivation_path_label), it.path)
            }
        }
        reference?.let {
            SubtleCard(spacing = 8.dp) {
                StackedMonoValue(CardText.get(R.string.account_xpub_label), it.xpub)
                if (showUnverifiedReceiveAddress) {
                    it.firstReceiveAddress?.let { address ->
                        Hairline()
                        StackedMonoValue(CardText.get(R.string.account_receive_address_zero_label), address)
                    }
                }
            }
        }
        if (pendingMultisig) {
            Tiny(CardText.get(R.string.card_access_multisig_address), center = true)
        }
        if (!registered) {
            Tiny(CardText.get(R.string.card_access_ownership), center = true)
        }
        state.cardSession.message?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
