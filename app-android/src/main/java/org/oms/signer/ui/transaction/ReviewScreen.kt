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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.withStyle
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
import org.oms.signer.ui.HintCard
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.GroupedAddress
import org.oms.signer.ui.Ink
import org.oms.signer.ui.Line
import org.oms.signer.ui.LocalPageScroll
import org.oms.signer.ui.Mark
import org.oms.signer.ui.Mid
import org.oms.signer.ui.Page
import org.oms.signer.ui.PaperWhite
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.Sheet

/** Presentation only. Amounts, categories, warnings and fee formatting come from core. */
fun reviewFacts(review: ReviewSnapshot): List<Pair<String, String>> = buildList {
    add((if (review.feeVerified) "网络手续费" else "电脑申报手续费（未核验）") to "${review.feeSat} sat")
    add((if (review.feeVerified) "估算费率" else "估算费率（未核验）") to "${review.feeRate} sat/vB")
    add("输入 / 输出笔数" to "${review.inputCount} / ${review.outputCount}")
    add("网络" to if (review.network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网")
    if (review.lockTime != 0u) add("时间锁 (nLockTime)" to review.lockTime.toString())
}

@Composable fun ReviewScreen(state: HostState, session: SessionController) {
    val review = state.review ?: return
    val pageScroll = LocalPageScroll.current

    var hasScrolledToBottom by remember(review.transactionId) { mutableStateOf(false) }
    var bodyLaidOut by remember(review.transactionId) { mutableStateOf(false) }

    LaunchedEffect(review.transactionId, pageScroll) {
        snapshotFlow {
            bodyLaidOut && (pageScroll.maxValue == 0 || (pageScroll.maxValue != Int.MAX_VALUE &&
                pageScroll.value >= pageScroll.maxValue - 10))
        }.collect { reachedBottom ->
            if (reachedBottom) {
                hasScrolledToBottom = true
            }
        }
    }

    val canConfirm = !state.busy && hasScrolledToBottom

    key(review.transactionId) {
    Page(bodyModifier = Modifier.onGloballyPositioned { bodyLaidOut = true }, head = if (state.unverifiedMultisigScan) {{
        HintCard("有限验证：尚未导入多签钱包配置，本机无法确认哪笔是找零。以下所有输出均按对外转出展示，请逐一核对。")
    }} else null, foot = {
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
        Sub("请像核对银行转账单一样，确认每一笔转出地址、金额与手续费。")
        if (state.unverifiedMultisigScan) {
            for (index in 0u until review.inputCount) {
                Tiny("输入 ${index + 1u} · 钱包归属未验证")
            }
        } else if (review.multisigThreshold != null) {
            SubtleCard { Text("✓ 多签钱包策略已验证", color = Ink, fontSize = 13.sp) }
        }
        review.multisigThreshold?.let { threshold ->
            Tiny("本机将签署 ${review.signedInputs.size} 个输入，每笔需要 $threshold 个有效签名。")
        }
        for (warning in review.warnings) {
            HintCard(if (state.unverifiedMultisigScan && warning.code == "foreign_inputs")
                "部分输入不包含本机可验证的签名信息，钱包归属未验证，本机不会为它们签名。"
            else warning.message)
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
                OutputHeading("退回本钱包的找零 ${number + 1} ✓", "输出 ${change.output} · 索引 ${change.index}")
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
        state.rejection?.let {
            Sub(it.reason)
            SubtleCard { Sub("请在电脑上检查钱包和账户，然后重新扫描交易。") }
            org.oms.signer.ui.Disclosure("查看详情", listOf("原因代码：${it.code}"), dropdown = true)
        }
    }
}
