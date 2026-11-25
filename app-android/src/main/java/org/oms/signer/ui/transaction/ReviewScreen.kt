package org.oms.signer.ui.transaction

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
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
import org.oms.signer.ui.AirmailRed
import org.oms.signer.ui.AppText
import org.oms.signer.ui.DeepInk
import org.oms.signer.ui.Disabled
import org.oms.signer.ui.DisabledText
import org.oms.signer.ui.HintCard
import org.oms.signer.ui.HintKind
import org.oms.signer.ui.Icon
import org.oms.signer.ui.IconKind
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.GroupedAddress
import org.oms.signer.ui.Ink
import org.oms.signer.ui.Line
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.LocalReducedMotion
import org.oms.signer.ui.Mark
import org.oms.signer.ui.Mid
import org.oms.signer.ui.Page
import org.oms.signer.ui.PaperWhite
import org.oms.signer.ui.Primary
import org.oms.signer.ui.SuccessFg
import org.oms.signer.ui.TextPrimary
import org.oms.signer.ui.rememberAppHaptics
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.Soft
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.Sheet

internal const val SLIDE_CONFIRM_THRESHOLD = 0.85f

internal fun reviewReachedBottom(bodyLaidOut: Boolean, scrollValue: Int, maxValue: Int): Boolean =
    bodyLaidOut && (maxValue == 0 || (maxValue != Int.MAX_VALUE && scrollValue >= maxValue - 10))

internal fun reviewCanConfirm(busy: Boolean, hasScrolledToBottom: Boolean): Boolean =
    !busy && hasScrolledToBottom

internal fun reviewHasRiskWarning(review: ReviewSnapshot, unverifiedMultisig: Boolean): Boolean =
    !review.feeVerified || unverifiedMultisig || review.warnings.isNotEmpty()

/** Pure state tracker for slide-to-confirm gesture threshold and snap-back behavior. */
internal class SlideConfirmTracker(val threshold: Float = SLIDE_CONFIRM_THRESHOLD) {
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
        return if (progress >= threshold) {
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

/** Presentation only. Amounts, categories, warnings and fee formatting come from core. */
fun reviewFacts(review: ReviewSnapshot): List<Pair<String, String>> = buildList {
    add((if (review.feeVerified) "网络手续费" else "电脑申报手续费（未核验）") to "${review.feeSat} sat")
    add((if (review.feeVerified) "估算费率" else "估算费率（未核验）") to "${review.feeRate} sat/vB")
    add("输入 / 输出笔数" to "${review.inputCount} / ${review.outputCount}")
    add("网络" to if (review.network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网")
    if (review.lockTime != 0u) add("时间锁 (nLockTime)" to review.lockTime.toString())
}

@Composable fun ReviewScreen(state: HostState, session: SessionController) {
    val review = state.transaction.review ?: return
    val pageScroll = LocalPageScroll.current

    var hasScrolledToBottom by remember(review.transactionId) { mutableStateOf(false) }
    var bodyLaidOut by remember(review.transactionId) { mutableStateOf(false) }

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
    val sourceLabel = if (state.savedProfile) {
        val wName = state.walletName?.takeIf { it.isNotBlank() } ?: "已保存钱包"
        val cName = state.cardSession.matchedRecord?.displayName
            ?: org.oms.signer.session.cardSessionLabel(session.selectedCardModel)
        "付款钱包：$wName · 使用「$cName」签名"
    } else if (state.cardSession.cardMode) {
        val cName = state.cardSession.matchedRecord?.displayName
            ?: org.oms.signer.session.cardSessionLabel(session.selectedCardModel)
        "付款钱包：临时钱包（使用「$cName」，离开即清空）"
    } else {
        "付款钱包：临时钱包（离开即清空）"
    }
    val slideLabel = if (state.cardSession.cardMode) "向右滑动确认，下一步贴卡签名 ➔" else "向右滑动确认并生成签名 ➔"

    key(review.transactionId) {
    Page(bodyModifier = Modifier.onGloballyPositioned { bodyLaidOut = true }, head = {
        SubtleCard { Text(sourceLabel, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
        if (state.transaction.unverifiedMultisigScan) {
            HintCard("有限验证：尚未导入多签钱包配置，本机无法确认哪笔是找零。以下所有输出均按对外转出展示，请逐一核对。", kind = HintKind.WARNING)
        }
    }, foot = {
        SlideToConfirm(
            label = slideLabel,
            enabled = canConfirm,
            risky = risky,
            description = if (canConfirm) "确认并签名" else "请向下滚动查看完整内容后再确认并签名",
            onConfirm = { session.confirmAndSign(review.sessionId, review.transactionId) },
        )
        if (!hasScrolledToBottom && pageScroll.maxValue > 0) {
            Tiny("↓ 向下滚动查看完整内容后确认", center = true)
        }
        Quiet("放弃交易", enabled = !state.busy, onClick = session::discardTransaction)
    }) {
        Sub("请像核对银行转账单一样，确认每一笔转出地址、金额与手续费。")
        if (state.transaction.unverifiedMultisigScan) {
            for (index in 0u until review.inputCount) {
                Tiny("输入 ${index + 1u} · 钱包归属未验证")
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
        for (warning in review.warnings) {
            HintCard(
                if (state.transaction.unverifiedMultisigScan && warning.code == "foreign_inputs")
                    "部分输入不包含本机可验证的签名信息，钱包归属未验证，本机不会为它们签名。"
                else warning.message,
                kind = HintKind.WARNING,
            )
        }
        for ((number, payment) in review.payments.withIndex()) {
            OutputCard(isChange = false) {
                OutputHeading("转出给收款方 ${number + 1}", "输出 ${payment.output} · ${payment.kind}")
                if (payment.suspectedChange) Tiny("疑似找零（未验证，仍按对外转出展示）")
                Amount(payment.amountBtc, large = true)
                payment.ownReceiveIndex?.let { Tiny("注意：这是本钱包收款地址 #${it}（非找零，仍按付款展示）") }
                when (val destination = payment.destination) {
                    is PaymentDestination.Address -> {
                        GroupedAddress(destination.address, size = 14.sp)
                        CheckLink("逐字符核对付款输出 ${payment.output}") { session.showTransactionAddress(destination.address) }
                    }
                    is PaymentDestination.Data -> {
                        Tiny("链上备注数据 (OP_RETURN 十六进制)")
                        Text(
                            destination.bytes.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = Ink
                        )
                    }
                }
            }
        }
        for ((number, change) in review.change.withIndex()) {
            OutputCard(isChange = true) {
                OutputHeading("退回本钱包的找零 ${number + 1}", "输出 ${change.output} · 索引 ${change.index}")
                Tiny("已验证属于你的当前钱包，可放心保留")
                Amount(change.amountBtc, large = false)
                GroupedAddress(change.address, size = 14.sp)
                CheckLink("逐字符核对找零输出 ${change.output}") { session.showTransactionAddress(change.address) }
            }
        }
        Column {
            for ((label, value) in reviewFacts(review)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 11.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, fontSize = 14.sp, color = Mid)
                    Text(value, fontSize = 13.sp, color = Ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Tiny("请核对全部收款地址、金额与风险提示后再签名。")
    }
    }
}

@Composable private fun SlideToConfirm(
    label: String,
    enabled: Boolean,
    risky: Boolean,
    description: String,
    onConfirm: () -> Unit,
) {
    val tracker = remember { SlideConfirmTracker() }
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current
    val shape = RoundedCornerShape(14.dp)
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
        risky -> Color(0xfffbe9e7)
        else -> Soft
    }
    val trackBorder = when {
        !enabled -> Line
        risky -> AirmailRed
        else -> Line
    }
    val fillBg = when {
        !enabled -> Color.Transparent
        risky -> AirmailRed.copy(alpha = 0.22f)
        else -> DeepInk.copy(alpha = 0.14f)
    }
    val thumbBg = when {
        !enabled -> DisabledText.copy(alpha = 0.55f)
        risky -> AirmailRed
        else -> DeepInk
    }
    val labelColor = when {
        !enabled -> DisabledText
        risky -> AirmailRed
        else -> Ink
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(shape)
            .background(trackBg)
            .border(if (enabled && risky) 1.5.dp else 1.dp, trackBorder, shape)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (!enabled) disabled()
                onClick(label = description) {
                    if (!enabled || tracker.confirmed) false else {
                        tracker.onDrag(true, 1f)
                        if (tracker.onRelease(true)) {
                            scope.launch { progress.snapTo(1f) }
                            onConfirm()
                            true
                        } else false
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val density = LocalDensity.current
        val maxSlidePx = with(density) { (maxWidth - thumbSize - trackPadding * 2).toPx().coerceAtLeast(1f) }
        val dragState = rememberDraggableState { delta ->
            if (!enabled || tracker.confirmed) return@rememberDraggableState
            val next = tracker.onDrag(true, delta / maxSlidePx)
            scope.launch { progress.snapTo(next) }
        }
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
            label,
            modifier = Modifier.align(Alignment.Center).padding(start = 36.dp, end = 12.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = labelColor,
            maxLines = 1,
        )
        val haptics = rememberAppHaptics()
        Box(
            modifier = Modifier
                .padding(trackPadding)
                .offset { IntOffset((progress.value * maxSlidePx).roundToInt(), 0) }
                .size(thumbSize)
                .clip(RoundedCornerShape(10.dp))
                .background(thumbBg)
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled && !tracker.confirmed,
                    onDragStopped = {
                        if (tracker.onRelease(enabled)) {
                            haptics.confirm()
                            scope.launch { progress.snapTo(1f) }
                            onConfirm()
                        } else {
                            scope.launch {
                                if (reducedMotion) progress.snapTo(0f)
                                else progress.animateTo(0f, animationSpec = tween(durationMillis = 200))
                            }
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(IconKind.ARROW_RIGHT, PaperWhite, size = 18.dp)
        }
    }
}

@Composable private fun OutputCard(isChange: Boolean, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isChange) Color(0xffe6f0e8) else PaperWhite)
            .border(1.dp, if (isChange) Color(0xffd2e6d9) else Line, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        content()
    }
}

@Composable private fun OutputHeading(title: String, detail: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 14.sp, color = Ink, fontWeight = FontWeight.SemiBold)
        Text(detail, Modifier.weight(1f), fontSize = 12.sp, color = Mid, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

@Composable private fun Amount(btc: String, large: Boolean) {
    Text(androidx.compose.ui.text.buildAnnotatedString {
        append(btc)
        withStyle(androidx.compose.ui.text.SpanStyle(fontSize = 13.sp)) { append(" BTC") }
    }, fontFamily = FontFamily.SansSerif, fontSize = if (large) 27.sp else 23.sp,
        lineHeight = if (large) 34.sp else 30.sp, fontWeight = FontWeight.SemiBold, color = Ink)
}

@Composable private fun CheckLink(description: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
    ) {
        Text("核对完整地址（支持逐字比对）", fontSize = 13.sp, color = Ink, textDecoration = TextDecoration.Underline)
    }
}

@Composable fun AddressDetailScreen(address: String, onBack: () -> Unit) {
    var expanded by remember(address) { mutableStateOf(false) }
    Sheet(onDismiss = onBack) {
        Title("核对完整地址")
        GroupedAddress(address, size = 20.sp)
        Sub("依次与电脑钱包核对全部字符。")
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起逐字符视图" else "展开逐字符视图", fontSize = 13.sp, color = Ink)
        }
        if (expanded) for (start in address.indices step 4) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (index in start until minOf(start + 4, address.length)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(PaperWhite)
                            .border(1.dp, Line, RoundedCornerShape(8.dp))
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("第 ${index + 1} 位", fontSize = 12.sp, color = Mid)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                address[index].toString(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = Ink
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
    Page(foot = { Primary("返回钱包", enabled = !state.busy, onClick = session::discardTransaction) }) {
        BigMark(Mark.BAD)
        state.transaction.rejection?.let {
            Sub(it.reason)
            SubtleCard { Sub("请在电脑上检查钱包和账户，然后重新扫描交易。") }
            org.oms.signer.ui.Disclosure("查看详情", listOf("原因代码：${it.code}"), dropdown = true)
        }
    }
}
