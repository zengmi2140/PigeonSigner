package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AppText
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.HintCard
import org.oms.signer.ui.HintKind
import org.oms.signer.ui.Ink
import org.oms.signer.ui.Mark
import org.oms.signer.ui.Mid
import org.oms.signer.ui.Page
import org.oms.signer.ui.PhaseSteps
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.RoundIllustration
import org.oms.signer.ui.Sheet
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title

@Composable fun SigningScreen(state: HostState, session: SessionController) {
    val interrupted = state.page == HostPage.INTERRUPTED
    val progress = state.transaction.signProgress
    var confirmAbandon by remember(interrupted, state.transaction.review?.transactionId) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Page(foot = {
            if (interrupted) state.transaction.review?.let { review ->
                Primary("继续签名", enabled = !state.busy) { session.resumeSigning(review.sessionId, review.transactionId) }
                Ghost("放弃这笔未签完的交易", enabled = !state.busy) { confirmAbandon = true }
            }
        }) {
            if (interrupted) BigMark(Mark.PAUSE)
            Sub(if (interrupted) "卡片移开太快或连接中断，已完成的签名进度已安全保留。" else if (state.cardSession.cardMode) "请保持卡片稳稳贴在手机背面，不要移动。" else "正在逐条验证并安全生成签名。")
            Spacer(Modifier.height(8.dp))
            if (!interrupted) RoundIllustration("▣")
            if (interrupted) SubtleCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("已签名进度", style = AppText.Secondary, color = Mid)
                    Text(if (progress == null) "等待核对" else "${progress.completed} / ${progress.total}", style = AppText.Body, color = Ink)
                }
            } else {
                Text(if (progress != null) "已完成 ${progress.completed} / ${progress.total} 条签名" else "正在核对钱包账户并安全生成签名…",
                    Modifier.fillMaxWidth(), style = AppText.BodyStrong,
                    color = Ink, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Tiny("请稍候，完成后将出示已签交易二维码。", center = true)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (progress != null && progress.total in 1u..8u) PhaseSteps(progress.completed.toInt(), progress.total.toInt())
                    else Box(Modifier.width(96.dp)) {
                        Progress(if (progress == null || progress.total == 0u) 0f else progress.completed.toFloat() / progress.total.toFloat())
                    }
                }
            }
            if (interrupted) {
                state.transaction.signReason?.let {
                    Spacer(Modifier.height(8.dp))
                    HintCard(it, kind = HintKind.WARNING)
                }
                Spacer(Modifier.height(4.dp))
                Tiny("点击下方按钮重新贴卡，只会继续签署未完成的条目。", center = true)
            }
        }
        if (confirmAbandon && interrupted && state.foreground) {
            Sheet(onDismiss = { confirmAbandon = false }) {
                Title("放弃这笔未签完的交易？")
                Sub("将丢弃当前交易审核与已生成的部分签名，不会改变卡片内的钱包。")
                Primary("放弃并返回", enabled = !state.busy) {
                    confirmAbandon = false
                    session.abandonInterruptedTransaction()
                }
                Quiet("继续签名", onClick = { confirmAbandon = false })
            }
        }
    }
}
