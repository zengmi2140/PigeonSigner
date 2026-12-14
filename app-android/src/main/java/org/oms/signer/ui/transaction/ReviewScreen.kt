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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import org.oms.signer.ui.Quiet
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

internal const val REVIEW_SLIDE_LABEL = "滑动确认交易"
internal const val REVIEW_SCROLL_HINT = "向下滚动查看完整内容后确认"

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
    val paymentSummary = if (review.payments.isEmpty()) "0 笔对外转出（仅找零）" else "${review.payments.size} 笔对外转出"
    val changeSummary = when {
        unverifiedMultisig -> "多签未导入配置，无法验证找零"
        review.change.isNotEmpty() -> "含 ${review.change.size} 笔已验证找零"
        else -> "无找零输出"
    }
    val breakdown = "$paymentSummary · $changeSummary"
    val verifiedSpendBtc = review.totalSpendBtc
    val verifiedSpendSats = review.totalSpendSatFormatted
    return if (review.feeVerified && verifiedSpendBtc != null && verifiedSpendSats != null) {
        val inputBtc = review.inputSat.toString().padStart(9, '0')
            .let { "${it.dropLast(8)}.${it.takeLast(8)}" }
        ReviewSummaryCardModel(
            title = "本次总转出（含手续费）",
            primaryBtc = verifiedSpendBtc,
            primarySatsText = "$verifiedSpendSats sats",
            feeSummaryText = "${review.feeSatFormatted} sats · ${review.feeRate} sat/vB",
            unverifiedFeeWarning = null,
            breakdownText = breakdown,
            consumedInputsText = "${review.inputCount} 笔 · 共 $inputBtc BTC",
        )
    } else {
        ReviewSummaryCardModel(
            title = "对外付款合计（不含手续费）",
            primaryBtc = review.totalPaymentBtc,
            primarySatsText = "${review.totalPaymentSatFormatted} sats",
            feeSummaryText = null,
            unverifiedFeeWarning = "申报矿工费：${review.feeSatFormatted} sats · ${review.feeRate} sat/vB",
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
    review.lockTime.takeIf { it != 0u }?.let { "时间锁 (nLockTime)：$it" }

internal fun reviewWarningText(review: ReviewSnapshot, code: String, message: String): String =
    if (review.feeVerified && (code == "high_fee" || code == "high_fee_rate") && review.feePercent != null) {
        "$message。手续费占已核验总支出的 ${review.feePercent}。"
    } else message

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
        val wName = state.walletName?.takeIf { it.isNotBlank() } ?: "已保存钱包"
        "付款：$wName"
    } else {
        "付款：临时钱包"
    }
    val walletPillRight = if (state.savedProfile) "使用「$cardName」" else "「$cardName」· 离开即清空"
    val networkName = if (review.network == AppNetwork.SIGNET) "Signet" else "主网"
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
                Text(walletPillLeft, color = DeepInk, style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold))
                Text(walletPillRight, color = TextSecondary, style = AppText.Caption)
            }
        },
        foot = {
            if (!hasScrolledToBottom && pageScroll.maxValue > 0) {
                Tiny(REVIEW_SCROLL_HINT, center = true)
            }
            SlideToConfirm(
                enabled = canConfirm,
                risky = risky,
                onConfirm = { session.confirmAndSign(review.sessionId, review.transactionId) },
            )
            Spacer(Modifier.height(4.dp))
            Quiet("放弃交易", enabled = !state.busy, onClick = session::discardTransaction)
        },
    ) {
        ReviewTotalCard(summary, networkName)
        if (state.transaction.unverifiedMultisigScan) {
            SubtleCard {
                ReviewNotice(
                    "有限验证：尚未导入多签配置，本机无法确认哪笔是找零。所有输出均按对外付款展示，请逐一核对。",
                    "关于未导入多签配置",
                    "多签地址需要全部共同签名者的公钥才能派生，本机当前只有本卡的公开账户。\n\n在多签钱包详情页导入多签配置后，即可自动识别找零并核验输入。如现在继续签名，请在观察钱包上确认哪笔是找零，并与独立可信的信息核对。",
                )
            }
        } else if (review.multisigThreshold != null) {
            SubtleCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(IconKind.CHECK, SuccessFg, size = 14.dp)
                    Text("多签钱包策略已验证", color = TextPrimary, style = AppText.Secondary)
                }
            }
        }
        review.multisigThreshold?.let { threshold ->
            Tiny("本机将签署 ${review.signedInputs.size} 个输入，每笔需要 $threshold 个有效签名。")
        }
        reviewLockTimeText(review)?.let { HintCard(it, kind = HintKind.WARNING) }
        for (warning in review.warnings) {
            if (warning.code == "unverified_input_amounts" && summary.unverifiedFeeWarning != null) continue
            val message = when (warning.code) {
                "foreign_inputs" -> if (state.transaction.unverifiedMultisigScan) {
                    "部分输入的归属未经验证，本机只签署可核对的输入。合并多方输入时，请核对整笔交易。"
                } else {
                    "${warning.message}。合并多方输入时，请核对整笔交易。"
                }
                else -> reviewWarningText(review, warning.code, warning.message)
            }
            HintCard(message, kind = HintKind.WARNING)
        }
        for ((number, payment) in review.payments.withIndex()) {
            OutputCard(isChange = false) {
                OutputHeading("收款方 ${number + 1}", "外部地址 · ${payment.kind}")
                if (payment.suspectedChange) Tiny("疑似找零（未验证，仍按对外转出展示）")
                Amount(payment.amountBtc, payment.amountSatFormatted, large = true)
                payment.ownReceiveIndex?.let { Tiny("注意：这是本钱包收款地址 #$it（非找零，仍按付款展示）") }
                when (val destination = payment.destination) {
                    is PaymentDestination.Address -> {
                        GroupedAddress(destination.address, size = 14.sp)
                        CheckLink(
                            description = "逐字符核对付款输出 ${payment.output}",
                            color = BrandBlue,
                        ) { session.showTransactionAddress(destination.address) }
                    }
                    is PaymentDestination.Data -> {
                        Tiny("附加数据（OP_RETURN）")
                        Tiny("金额为 0，不会转走比特币。数据上链后公开且无法撤回。若普通转账出现附加数据，请核对来源。")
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
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "找零 · 退回本钱包",
                        style = AppText.BodyStrong,
                        color = SuccessFg,
                    )
                    Text(
                        listOfNotNull("索引 ${change.index}", state.wallet?.accountType?.let { accountScriptLabel(it) }).joinToString(" · "),
                        Modifier.weight(1f),
                        style = AppText.Caption,
                        color = OfflineGreen,
                        textAlign = TextAlign.End,
                    )
                }
                Amount(change.amountBtc, change.amountSatFormatted, large = false)
                GroupedAddress(change.address, size = 14.sp)
                CheckLink(
                    description = "逐字符核对找零输出 ${change.output}",
                    color = OfflineGreen,
                ) { session.showTransactionAddress(change.address, isChange = true) }
            }
        }
    }
}

@Composable private fun ReviewTotalCard(summary: ReviewSummaryCardModel, networkName: String) {
    SubtleCard(spacing = 8.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(summary.title, style = AppText.Secondary, color = TextSecondary)
            Text(networkName, style = AppText.Caption, color = TextSecondary)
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
                    Text("消耗输入", style = AppText.Secondary, color = TextSecondary)
                    Text(
                        summary.consumedInputsText,
                        style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                        color = DeepInk,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("网络手续费", style = AppText.Secondary, color = TextSecondary)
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
                headline = "手续费未核验 · 请勿重复签名",
                message = warning,
                question = "关于未核验手续费",
                detail = "部分观察钱包为缩小二维码体积，在多输入隔离见证交易中未附带前序交易原文。\n\n缺少它时，本机只能显示观察钱包申报的矿工费，无法独立重算。请核对收款地址与手续费；若观察钱包要求对同一笔交易再次签名，请拒绝。\n\n如需每次强制核验，可在「设置」开启「严格手续费核验」，或改用 Taproot 账户。",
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
        DisclosureChevron(expanded)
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
            .height(56.dp)
            .clip(shape)
            .background(trackBg)
            .border(if (enabled && risky) 1.5.dp else 1.dp, trackBorder, shape)
            .clearAndSetSemantics {
                contentDescription = REVIEW_SLIDE_LABEL
                if (!enabled) {
                    disabled()
                    stateDescription = REVIEW_SCROLL_HINT
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val density = LocalDensity.current
        val maxSlidePx = with(density) { (maxWidth - thumbSize - trackPadding * 2).toPx().coerceAtLeast(1f) }
        val fillWidth = with(density) { ((progress.value * maxSlidePx) + thumbSize.toPx() + trackPadding.toPx() * 2).toDp() }
        if (progress.value > 0f) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .clip(shape)
                    .background(fillBg)
                    .fillMaxWidth(fraction = (fillWidth / maxWidth).coerceIn(0f, 1f)),
            )
        }
        Text(
            REVIEW_SLIDE_LABEL,
            modifier = Modifier.align(Alignment.Center).padding(start = 52.dp, end = 12.dp),
            style = AppText.BodyStrong,
            color = labelColor,
            maxLines = 1,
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

@Composable private fun OutputHeading(title: String, detail: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = AppText.BodyStrong, color = DeepInk)
        Text(detail, Modifier.weight(1f), style = AppText.Caption, color = TextTertiary, textAlign = TextAlign.End)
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
            style = AppText.Caption.copy(fontFamily = FontFamily.Monospace),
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
        Text("核对完整地址 →", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = color)
    }
}

@Composable fun AddressDetailScreen(address: String, isChange: Boolean, onBack: () -> Unit) {
    var expanded by remember(address) { mutableStateOf(false) }
    Sheet(onDismiss = onBack) {
        Title(if (isChange) "核对找零完整地址" else "核对完整地址", center = true)
        GroupedAddress(address, size = 16.sp, center = true)
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起逐字符视图" else "展开逐字符视图", style = AppText.Secondary, color = DeepInk)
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
                            Text("第 ${index + 1} 位", style = AppText.Caption, color = TextSecondary)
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
        Ghost("返回交易审核", onClick = onBack)
    }
}

@Composable fun RejectionScreen(state: HostState, session: SessionController) {
    Page(centerBody = true, foot = {
        Primary("返回钱包", enabled = !state.busy, onClick = session::discardTransaction)
    }) {
        HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
        Title("交易未签名", center = true)
        state.transaction.rejection?.let {
            Sub(it.reason, center = true)
            Sub("请在观察钱包中核对所选账户后重新扫描。", center = true)
        }
    }
}
