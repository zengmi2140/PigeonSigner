package org.oms.signer.ui.transaction

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.PaymentDestination
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Bar
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.Faint
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.GroupedAddress
import org.oms.signer.ui.Hair
import org.oms.signer.ui.Ink
import org.oms.signer.ui.Kicker
import org.oms.signer.ui.Line
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.Mark
import org.oms.signer.ui.Mid
import org.oms.signer.ui.Page
import org.oms.signer.ui.PaperWhite
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.Soft
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title

/** Presentation only. Amounts, categories, warnings and fee formatting come from core. */
fun reviewFacts(review: ReviewSnapshot): List<Pair<String, String>> = buildList {
    add("手续费" to "${review.feeSat} sat")
    add("估算费率" to "${review.feeRate} sat/vB")
    add("输入 / 输出" to "${review.inputCount} / ${review.outputCount}")
    add("网络" to if (review.network == AppNetwork.SIGNET) "signet" else "比特币主网")
    if (review.lockTime != 0u) add("nLockTime" to review.lockTime.toString())
}

@Composable fun ReviewScreen(state: HostState, session: SessionController) {
    val review = state.review ?: return
    val pageScroll = LocalPageScroll.current

    var hasScrolledToBottom by remember(review.transactionId) { mutableStateOf(false) }

    LaunchedEffect(review.transactionId, pageScroll) {
        if (pageScroll.maxValue == 0) {
            hasScrolledToBottom = true
        }
        snapshotFlow {
            pageScroll.maxValue == 0 || (pageScroll.maxValue > 0 && pageScroll.value >= pageScroll.maxValue - 10)
        }.collect { reachedBottom ->
            if (reachedBottom) {
                hasScrolledToBottom = true
            }
        }
    }

    val canConfirm = !state.busy && hasScrolledToBottom

    Page(foot = {
        Primary(
            "确认并签名",
            enabled = canConfirm,
            description = if (canConfirm) "确认并签名" else "请向下滚动查看完整内容后再确认并签名"
        ) {
            session.confirmAndSign(review.sessionId, review.transactionId)
        }
        if (!hasScrolledToBottom && pageScroll.maxValue > 0) {
            Tiny("↓ 向下滚动查看完整内容后确认", center = true)
        }
        Quiet("放弃交易", enabled = !state.busy, onClick = session::discardTransaction)
    }) {
        Kicker("REVIEW THE LETTER")
        Title("审核交易")
        Sub("请核对每一笔付款和全部警告。")
        for (warning in review.warnings) {
            Bar(warning.message)
        }
        for (payment in review.payments) {
            OutputCard(isChange = false) {
                Caption("付款 · 输出 ${payment.output} · ${payment.kind}")
                Amount(payment.amountBtc, large = true)
                payment.ownReceiveIndex?.let { Tiny("本钱包收款地址 · 索引 $it；此输出按付款展示") }
                when (val destination = payment.destination) {
                    is PaymentDestination.Address -> {
                        GroupedAddress(destination.address)
                        CheckLink("逐字符核对付款输出 ${payment.output}") { session.showTransactionAddress(destination.address) }
                    }
                    is PaymentDestination.Data -> {
                        Tiny("OP_RETURN 数据（十六进制，保留全部字节）")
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
        for (change in review.change) {
            OutputCard(isChange = true) {
                Caption("找零 · 输出 ${change.output} · 索引 ${change.index}")
                Tiny("已由本钱包描述符验证")
                Amount(change.amountBtc, large = false)
                GroupedAddress(change.address)
                CheckLink("逐字符核对找零输出 ${change.output}") { session.showTransactionAddress(change.address) }
            }
        }
        SubtleCard {
            for ((label, value) in reviewFacts(review)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, fontSize = 14.sp, color = Mid)
                    Text(value, fontSize = 14.sp, color = Ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                }
            }
        }
        Tiny("请核对每个付款输出的完整地址、金额及全部警告后再确认。")
    }
}

@Composable private fun OutputCard(isChange: Boolean, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isChange) Soft else PaperWhite)
            .border(1.dp, if (isChange) Hair else Line, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        content()
    }
}

@Composable private fun Caption(text: String) {
    Text(text, fontSize = 12.sp, color = Faint, fontWeight = FontWeight.SemiBold)
}

@Composable private fun Amount(btc: String, large: Boolean) {
    Text(
        "$btc BTC",
        fontFamily = FontFamily.Monospace,
        fontSize = if (large) 24.sp else 18.sp,
        fontWeight = FontWeight.Bold,
        color = Ink
    )
}

@Composable private fun CheckLink(description: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
    ) {
        Text("逐字核对地址 ↗", fontSize = 13.sp, color = Ink, textDecoration = TextDecoration.Underline)
    }
}

@Composable fun AddressDetailScreen(address: String, onBack: () -> Unit) {
    Page(foot = { Ghost("返回交易审核", onClick = onBack) }) {
        Kicker("CHECK THE ADDRESS")
        Title("逐字核对地址")
        Sub("从第 1 个字符开始，依次与桌面钱包核对。")
        Spacer(Modifier.height(8.dp))
        SubtleCard {
            GroupedAddress(address, size = 15.sp, center = true)
        }
        Spacer(Modifier.height(12.dp))
        for (start in address.indices step 4) {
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
                            Text("第 ${index + 1} 位", fontSize = 11.sp, color = Faint)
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
    }
}

@Composable fun RejectionScreen(state: HostState, session: SessionController) {
    Page(foot = { Primary("返回钱包", enabled = !state.busy, onClick = session::discardTransaction) }) {
        Kicker("TRANSACTION NOT SIGNED")
        BigMark(Mark.BAD)
        Title("拒绝这笔交易")
        state.rejection?.let {
            SubtleCard {
                Sub(it.reason)
                Tiny("原因代码：${it.code}")
            }
        }
        Sub("交易未签名。请在桌面钱包检查后重新扫描。")
    }
}
