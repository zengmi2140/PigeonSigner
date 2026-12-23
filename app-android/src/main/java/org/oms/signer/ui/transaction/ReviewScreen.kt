package org.oms.signer.ui.transaction

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.oms.signer.R
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.PaymentDestination
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AppShape
import org.oms.signer.ui.AppText
import org.oms.signer.ui.BrandBlue
import org.oms.signer.ui.DangerAccent
import org.oms.signer.ui.DangerOutline
import org.oms.signer.ui.DeepInk
import org.oms.signer.ui.Disabled
import org.oms.signer.ui.DisclosureChevron
import org.oms.signer.ui.DisabledText
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.GroupedAddress
import org.oms.signer.ui.Hair
import org.oms.signer.ui.Hairline
import org.oms.signer.ui.HeroBadge
import org.oms.signer.ui.HintCard
import org.oms.signer.ui.HintKind
import org.oms.signer.ui.Icon
import org.oms.signer.ui.IconKind
import org.oms.signer.ui.IconWellBg
import org.oms.signer.ui.TextPrimary
import org.oms.signer.ui.Line
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.LocalReducedMotion
import org.oms.signer.ui.OfflineGreen
import org.oms.signer.ui.TextSecondary
import org.oms.signer.ui.TextTertiary
import org.oms.signer.ui.Page
import org.oms.signer.ui.SurfaceWhite
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Sheet
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.SuccessBg
import org.oms.signer.ui.SuccessFg
import org.oms.signer.ui.SuccessOutline
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.WarningAccent
import org.oms.signer.ui.WarningBg
import org.oms.signer.ui.WarningOutline
import org.oms.signer.ui.rememberAppHaptics
import org.oms.signer.ui.accountScriptLabel
import org.oms.signer.i18n.CardText

internal const val REVIEW_SLIDE_TAG = "review_slide_to_sign"

/** Pinned here so list and caption tuning elsewhere cannot shift the reviewed transaction layout. */
private val ReviewCaption = AppText.Caption.copy(fontSize = 12.5.sp)

internal fun reviewReachedBottom(bodyLaidOut: Boolean, scrollValue: Int, maxValue: Int): Boolean =
    bodyLaidOut && maxValue != Int.MAX_VALUE && scrollValue == maxValue

internal fun reviewCanConfirm(busy: Boolean, hasScrolledToBottom: Boolean): Boolean =
    !busy && hasScrolledToBottom

internal fun reviewHasRiskWarning(review: ReviewSnapshot, unverifiedMultisig: Boolean): Boolean =
    !review.feeVerified || unverifiedMultisig || review.warnings.isNotEmpty()

/** Pure read-only view model for the top review total card; all amounts come from core. */
internal data class ReviewSummaryCardModel(
    val title: String,
    val primaryBtc: String,
    val primarySatsText: String,
    val feeSummaryText: String?,
    val unverifiedFeeWarning: String?,
    val breakdownText: String,
    val consumedInputsText: String?,
)

internal fun buildReviewSummaryCard(
    review: ReviewSnapshot,
    unverifiedMultisig: Boolean,
): ReviewSummaryCardModel {
    val paymentSummary = if (review.payments.isEmpty()) {
        CardText.get(R.string.review_zero_payments_change_only)
    } else {
        CardText.quantity(R.plurals.review_outgoing_payments_count, review.payments.size, review.payments.size)
    }
    val changeSummary = when {
        unverifiedMultisig -> CardText.get(R.string.review_unverified_multisig_change)
        review.change.isNotEmpty() -> CardText.quantity(
            R.plurals.review_verified_change_count_plural,
            review.change.size,
            review.change.size,
        )
        else -> CardText.get(R.string.review_no_change)
    }
    val breakdown = "$paymentSummary · $changeSummary"
    val verifiedSpendBtc = review.totalSpendBtc
    val verifiedSpendSats = review.totalSpendSatFormatted
    return if (review.feeVerified && verifiedSpendBtc != null && verifiedSpendSats != null) {
        val inputBtc = review.inputSat.toString().padStart(9, '0')
            .let { "${it.dropLast(8)}.${it.takeLast(8)}" }
        ReviewSummaryCardModel(
            title = CardText.get(R.string.review_total_outflow_including_fee),
            primaryBtc = verifiedSpendBtc,
            primarySatsText = "$verifiedSpendSats sats",
            feeSummaryText = CardText.get(R.string.review_fee_summary, review.feeSatFormatted, review.feeRate),
            unverifiedFeeWarning = null,
            breakdownText = breakdown,
            consumedInputsText = CardText.get(
                R.string.review_inputs_summary,
                CardText.quantity(R.plurals.review_summary_input_count, review.inputCount.toInt(), review.inputCount.toInt()),
                inputBtc,
            ),
        )
    } else {
        ReviewSummaryCardModel(
            title = CardText.get(R.string.review_total_payments_excluding_fee),
            primaryBtc = review.totalPaymentBtc,
            primarySatsText = "${review.totalPaymentSatFormatted} sats",
            feeSummaryText = null,
            unverifiedFeeWarning = CardText.get(R.string.review_fee_reported, review.feeSatFormatted, review.feeRate),
            breakdownText = breakdown,
            consumedInputsText = null,
        )
    }
}

/** Pure state tracker for slide-to-confirm gesture threshold and snap-back behavior. */
internal class SlideConfirmTracker {
    var progress: Float = 0f
        private set
    var confirmed: Boolean = false
        private set

    fun onDrag(enabled: Boolean, deltaFraction: Float): Float {
        if (!enabled || confirmed) return progress
        progress = (progress + deltaFraction).coerceIn(0f, 1f)
        return progress
    }

    fun onRelease(enabled: Boolean): Boolean {
        if (!enabled || confirmed) {
            if (!confirmed) progress = 0f
            return false
        }
        return if (progress == 1f) {
            confirmed = true
            progress = 1f
            true
        } else {
            progress = 0f
            false
        }
    }

    fun reset() {
        progress = 0f
        confirmed = false
    }
}

internal fun reviewLockTimeText(review: ReviewSnapshot): String? =
    review.lockTime.takeIf { it != 0u }?.let { CardText.get(R.string.review_time_lock, it) }

internal fun reviewSigningThresholdText(inputCount: Int, threshold: UInt): String =
    CardText.get(
        R.string.review_signing_input_threshold,
        CardText.quantity(R.plurals.review_inputs_count, inputCount, inputCount),
        CardText.quantity(R.plurals.review_signatures_count, threshold.toInt(), threshold),
    )

// WarningView carries a stable code, but the public count, index or threshold is
// only present in its message. These values never influence the signing decision.
internal fun reviewWarningText(
    review: ReviewSnapshot,
    code: String,
    message: String,
    unverifiedMultisig: Boolean = false,
): String {
    fun number(pattern: String) = Regex(pattern).find(message)?.groupValues?.get(1)
    val feePercent = review.feePercent
    return when (code) {
        "unverified_input_amounts" -> CardText.get(R.string.review_warning_unverified_inputs)
        "foreign_inputs" -> {
            val count = number("([0-9]+)")?.toIntOrNull()
            if (count == null) CardText.get(R.string.review_warning_generic)
            else CardText.quantity(
                if (unverifiedMultisig) R.plurals.review_foreign_inputs_multisig_warning
                else R.plurals.review_foreign_inputs_warning,
                count,
                count,
            )
        }
        "high_fee", "high_fee_rate" -> {
            val isRate = code == "high_fee_rate"
            val threshold = number(if (isRate) "([0-9]+[.]?[0-9]*) sat/vB" else "([0-9]+[.]?[0-9]*)%")
            val warning = when {
                threshold == null && isRate -> CardText.get(R.string.review_warning_high_fee_rate_generic)
                threshold == null -> CardText.get(R.string.review_warning_high_fee_generic)
                isRate -> CardText.get(R.string.review_warning_high_fee_rate, threshold)
                else -> CardText.get(R.string.review_warning_high_fee, threshold)
            }
            if (review.feeVerified && feePercent != null) {
                CardText.get(
                    R.string.review_warning_fee_with_share,
                    warning,
                    CardText.get(R.string.review_fee_percent_of_verified_spend, feePercent),
                )
            } else warning
        }
        "change_index_far" -> number("#([0-9]+)")?.toIntOrNull()?.let {
            CardText.get(R.string.review_warning_change_index_far, it)
        } ?: CardText.get(R.string.review_warning_generic)
        else -> CardText.get(R.string.review_warning_generic)
    }
}

@Composable fun ReviewScreen(state: HostState, session: SessionController) {
    val review = state.transaction.review ?: return
    key(review.sessionId, review.transactionId) {
        val scroll = rememberScrollState()
        CompositionLocalProvider(LocalPageScroll provides scroll) {
            TransactionReviewContent(state, session, review)
        }
    }
}

@Composable private fun TransactionReviewContent(state: HostState, session: SessionController, review: ReviewSnapshot) {
    val pageScroll = LocalPageScroll.current
    var hasScrolledToBottom by remember { mutableStateOf(false) }
    var bodyLaidOut by remember { mutableStateOf(false) }

    LaunchedEffect(review.transactionId, pageScroll) {
        snapshotFlow {
            reviewReachedBottom(bodyLaidOut, pageScroll.value, pageScroll.maxValue)
        }.collect { reachedBottom ->
            if (reachedBottom) {
                hasScrolledToBottom = true
            }
        }
    }

    val canConfirm = reviewCanConfirm(state.busy, hasScrolledToBottom)
    val risky = reviewHasRiskWarning(review, state.transaction.unverifiedMultisigScan)
    val summary = remember(review, state.transaction.unverifiedMultisigScan) {
        buildReviewSummaryCard(review, state.transaction.unverifiedMultisigScan)
    }
    val cardName = state.cardSession.matchedRecord?.displayName
        ?: org.oms.signer.session.cardSessionLabel(session.selectedCardModel)
    val walletPillLeft = if (state.savedProfile) {
        val wName = state.walletName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.review_saved_wallet_fallback)
        stringResource(R.string.review_wallet_payment_saved, wName)
    } else {
        stringResource(R.string.review_wallet_payment_temporary)
    }
    val walletPillRight = if (state.savedProfile) stringResource(R.string.review_signing_with_card, cardName)
    else stringResource(R.string.review_card_cleared_when_leaving, cardName)
    val networkName = if (review.network == AppNetwork.SIGNET) stringResource(R.string.settings_network_signet)
    else stringResource(R.string.account_network_bitcoin)
    Page(
        bodyModifier = Modifier.onGloballyPositioned { bodyLaidOut = true },
        head = {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(AppShape.Pill)
                    .background(SurfaceWhite)
                    .border(1.dp, Hair, AppShape.Pill)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(walletPillLeft, Modifier.weight(1f), color = DeepInk, style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold))
                Text(walletPillRight, Modifier.weight(1f), textAlign = TextAlign.End, color = TextSecondary, style = ReviewCaption)
            }
        },
        foot = {
            if (!hasScrolledToBottom && pageScroll.maxValue > 0) {
                Tiny(
                    stringResource(R.string.review_scroll_full_transaction),
                    modifier = Modifier.testTag("review_scroll_full_transaction"),
                    center = true,
                )
            }
            SlideToConfirm(
                enabled = canConfirm,
                risky = risky,
                onConfirm = { session.confirmAndSign(review.sessionId, review.transactionId) },
            )
        },
    ) {
        ReviewTotalCard(summary, networkName)
        if (state.transaction.unverifiedMultisigScan) {
            SubtleCard {
                ReviewNotice(
                    stringResource(R.string.review_multisig_limited_notice),
                    stringResource(R.string.review_multisig_notice_title),
                    stringResource(R.string.review_multisig_notice_detail),
                )
            }
        } else if (review.multisigThreshold != null) {
            SubtleCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(IconKind.CHECK, SuccessFg, size = 14.dp)
                    Text(stringResource(R.string.review_multisig_policy_verified), color = TextPrimary, style = AppText.Secondary)
                }
            }
        }
        review.multisigThreshold?.let { threshold ->
            Tiny(reviewSigningThresholdText(review.signedInputs.size, threshold))
        }
        reviewLockTimeText(review)?.let { HintCard(it, kind = HintKind.WARNING) }
        for (warning in review.warnings) {
            if (warning.code == "unverified_input_amounts" && summary.unverifiedFeeWarning != null) continue
            val message = reviewWarningText(
                review,
                warning.code,
                warning.message,
                unverifiedMultisig = state.transaction.unverifiedMultisigScan,
            )
            HintCard(message, kind = HintKind.WARNING)
        }
        for (payment in review.payments) {
            OutputCard(isChange = false) {
                val output = payment.output.toLong()
                when (payment.destination) {
                    is PaymentDestination.Address -> OutputHeading(
                        stringResource(R.string.review_payment_heading, output),
                        stringResource(R.string.review_external_address_kind, payment.kind),
                    )
                    is PaymentDestination.Data -> OutputHeading(
                        stringResource(R.string.review_data_output, output),
                        payment.kind,
                    )
                }
                if (payment.suspectedChange) Tiny(stringResource(R.string.review_suspected_change_unverified))
                Amount(payment.amountBtc, payment.amountSatFormatted, large = true)
                payment.ownReceiveIndex?.let { Tiny(stringResource(R.string.review_own_receive_not_change, it.toLong())) }
                when (val destination = payment.destination) {
                    is PaymentDestination.Address -> {
                        GroupedAddress(destination.address, size = 14.sp)
                        CheckLink(
                            description = stringResource(R.string.review_verify_payment_output, output),
                            color = BrandBlue,
                        ) { session.showTransactionAddress(destination.address) }
                    }
                    is PaymentDestination.Data -> {
                        Tiny(stringResource(R.string.review_op_return_notice))
                        Text(
                            destination.bytes.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = TextPrimary,
                        )
                    }
                }
            }
        }
        for (change in review.change) {
            OutputCard(isChange = true) {
                Text(
                    stringResource(R.string.review_change_heading, change.output.toLong()),
                    style = AppText.BodyStrong,
                    color = SuccessFg,
                )
                Text(stringResource(R.string.review_change_verified), style = ReviewCaption, color = OfflineGreen)
                ChangeDetails(change.index.toLong(), state.wallet?.accountType?.let { accountScriptLabel(it) })
                Amount(change.amountBtc, change.amountSatFormatted, large = false)
                GroupedAddress(change.address, size = 14.sp)
                CheckLink(
                    description = stringResource(R.string.review_verify_change_output, change.output.toLong()),
                    color = OfflineGreen,
                ) { session.showTransactionAddress(change.address, isChange = true) }
            }
        }
    }
}

@Composable private fun ReviewTotalCard(summary: ReviewSummaryCardModel, networkName: String) {
    SubtleCard(spacing = 8.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(summary.title, Modifier.weight(1f), style = AppText.Secondary, color = TextSecondary)
            Text(networkName, style = ReviewCaption, color = TextSecondary)
        }
        Text(
            buildAnnotatedString {
                append(summary.primaryBtc)
                withStyle(SpanStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium, color = TextSecondary)) {
                    append(" BTC")
                }
            },
            style = AppText.Display,
            color = DeepInk,
        )
        Text(
            summary.primarySatsText,
            style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace),
            color = TextSecondary,
        )
        Tiny(summary.breakdownText)
        if (summary.consumedInputsText != null && summary.feeSummaryText != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(AppShape.Inset)
                    .background(IconWellBg)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.review_inputs_consumed), style = AppText.Secondary, color = TextSecondary)
                    Text(
                        summary.consumedInputsText,
                        style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                        color = DeepInk,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.review_network_fee), style = AppText.Secondary, color = TextSecondary)
                    Text(
                        summary.feeSummaryText,
                        style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                        color = DeepInk,
                    )
                }
            }
        }
        summary.unverifiedFeeWarning?.let { warning ->
            ReviewNotice(
                headline = stringResource(R.string.review_fee_unverified_title),
                message = warning,
                question = stringResource(R.string.review_unverified_fee_details_title),
                detail = stringResource(R.string.review_unverified_fee_details),
            )
        }
    }
}

@Composable private fun ReviewNotice(
    message: String,
    question: String,
    detail: String,
    headline: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Inset)
            .background(WarningBg)
            .border(1.dp, WarningOutline, AppShape.Inset)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (headline != null) {
            Text(headline, style = AppText.Secondary.copy(fontWeight = FontWeight.Bold), color = WarningAccent)
        }
        Text(
            message,
            style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
            color = WarningAccent,
        )
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.padding(top = 6.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(question, Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
        DisclosureChevron(expanded, TextSecondary, size = 16.dp)
    }
    if (expanded) Sub(detail)
}

@Composable private fun SlideToConfirm(
    enabled: Boolean,
    risky: Boolean,
    onConfirm: () -> Unit,
) {
    val tracker = remember { SlideConfirmTracker() }
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberAppHaptics()
    val latestConfirm by rememberUpdatedState(onConfirm)
    val slideLabel = stringResource(R.string.review_slide_to_sign)
    val scrollHint = stringResource(R.string.review_scroll_full_transaction)
    val shape = AppShape.Pill
    val thumbSize = 48.dp
    val trackPadding = 4.dp

    LaunchedEffect(enabled) {
        if (!enabled && !tracker.confirmed) {
            tracker.reset()
            progress.snapTo(0f)
        }
    }

    val trackBg = when {
        !enabled -> Disabled
        risky -> SurfaceWhite
        else -> IconWellBg
    }
    val trackBorder = when {
        !enabled -> Line
        risky -> DangerOutline
        else -> Line
    }
    val fillBg = when {
        !enabled -> Color.Transparent
        risky -> DangerAccent.copy(alpha = 0.14f)
        else -> DeepInk.copy(alpha = 0.10f)
    }
    val thumbBg = when {
        !enabled -> DisabledText.copy(alpha = 0.55f)
        risky -> DangerAccent
        else -> DeepInk
    }
    val labelColor = when {
        !enabled -> DisabledText
        risky -> DangerAccent
        else -> DeepInk
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(trackBg)
            .border(if (enabled && risky) 1.5.dp else 1.dp, trackBorder, shape)
            .testTag(REVIEW_SLIDE_TAG)
            .clearAndSetSemantics {
                contentDescription = slideLabel
                if (!enabled) {
                    disabled()
                    stateDescription = scrollHint
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val density = LocalDensity.current
        val maxSlidePx = with(density) { (maxWidth - thumbSize - trackPadding * 2).toPx().coerceAtLeast(1f) }
        val fillWidth = with(density) { ((progress.value * maxSlidePx) + thumbSize.toPx() + trackPadding.toPx() * 2).toDp() }
        val fillFraction = (fillWidth / maxWidth).coerceIn(0f, 1f)
        if (progress.value > 0f) {
            // The track has no maximum height, so the fill must not take part in measuring it.
            Box(Modifier.matchParentSize()) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .clip(shape)
                        .background(fillBg)
                        .fillMaxWidth(fillFraction),
                )
            }
        }
        Text(
            slideLabel,
            modifier = Modifier.align(Alignment.Center).padding(start = 52.dp, end = 12.dp),
            style = AppText.BodyStrong,
            color = labelColor,
            maxLines = 2,
            textAlign = TextAlign.Center,
        )
        Box(
            modifier = Modifier
                .padding(trackPadding)
                .offset { IntOffset((progress.value * maxSlidePx).roundToInt(), 0) }
                .size(thumbSize)
                .clip(AppShape.Pill)
                .background(thumbBg)
                .pointerInput(enabled, maxSlidePx, reducedMotion) {
                    if (!enabled) return@pointerInput
                    fun snapBack() {
                        tracker.reset()
                        scope.launch {
                            if (reducedMotion) progress.snapTo(0f)
                            else progress.animateTo(0f, animationSpec = tween(durationMillis = 200))
                        }
                    }
                    detectHorizontalDragGestures(
                        onDragCancel = { if (!tracker.confirmed) snapBack() },
                        onDragEnd = {
                            if (tracker.onRelease(true)) {
                                haptics.confirm()
                                latestConfirm()
                            } else if (!tracker.confirmed) {
                                snapBack()
                            }
                        },
                    ) { change, delta ->
                        change.consume()
                        val next = tracker.onDrag(true, delta / maxSlidePx)
                        scope.launch { progress.snapTo(next) }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(IconKind.ARROW_RIGHT, SurfaceWhite, size = 18.dp)
        }
    }
}

@Composable private fun OutputCard(isChange: Boolean, content: @Composable () -> Unit) {
    val shape = AppShape.Large
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isChange) SuccessBg else SurfaceWhite)
            .border(1.dp, if (isChange) SuccessOutline else Hair, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ChangeDetails(index: Long, script: String?) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.review_change_index, index), style = ReviewCaption, color = OfflineGreen)
        if (script != null) Text(script, style = ReviewCaption, color = OfflineGreen)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun OutputHeading(title: String, detail: String) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = AppText.BodyStrong, color = DeepInk)
        Text(detail, Modifier.align(Alignment.CenterVertically), style = ReviewCaption, color = TextTertiary)
    }
}

@Composable private fun Amount(btc: String, satsFormatted: String, large: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            buildAnnotatedString {
                append(btc)
                withStyle(SpanStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = TextSecondary)) {
                    append(" BTC")
                }
            },
            style = if (large) AppText.H1.copy(fontFeatureSettings = "tnum") else AppText.H2.copy(fontFeatureSettings = "tnum"),
            color = DeepInk,
        )
        Text(
            "$satsFormatted sats",
            style = ReviewCaption.copy(fontFamily = FontFamily.Monospace),
            color = TextSecondary,
        )
    }
}

@Composable private fun CheckLink(description: String, color: Color = BrandBlue, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
    ) {
        Text(stringResource(R.string.review_verify_full_address), style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = color)
    }
}

@Composable fun AddressDetailScreen(address: String, isChange: Boolean, onBack: () -> Unit) {
    var expanded by remember(address) { mutableStateOf(false) }
    Sheet(onDismiss = onBack) {
        Title(
            stringResource(if (isChange) R.string.review_verify_change_address_title else R.string.review_verify_address_title),
            center = true,
        )
        GroupedAddress(address, size = 16.sp, center = true)
        TextButton(onClick = { expanded = !expanded }) {
            Text(
                stringResource(if (expanded) R.string.review_collapse_character_view else R.string.review_expand_character_view),
                style = AppText.Secondary,
                color = DeepInk,
            )
        }
        if (expanded) for (start in address.indices step 4) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (index in start until minOf(start + 4, address.length)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(SurfaceWhite)
                            .border(1.dp, Line, RoundedCornerShape(8.dp))
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.review_address_character_index, index + 1), style = ReviewCaption, color = TextSecondary)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                address[index].toString(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                            )
                        }
                    }
                }
                for (empty in (minOf(start + 4, address.length) until start + 4)) {
                    Spacer(Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Ghost(stringResource(R.string.review_back_to_transaction_review), onClick = onBack)
    }
}

@Composable fun RejectionScreen(state: HostState, session: SessionController) {
    Page(centerBody = true, foot = {
        Primary(stringResource(R.string.review_back_to_wallet), enabled = !state.busy, onClick = session::discardTransaction)
    }) {
        HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
        Title(stringResource(R.string.review_transaction_not_signed), center = true)
        state.transaction.rejection?.let {
            Sub(it.reason, center = true)
            Sub(stringResource(R.string.review_rescan_account_hint), center = true)
        }
    }
}
