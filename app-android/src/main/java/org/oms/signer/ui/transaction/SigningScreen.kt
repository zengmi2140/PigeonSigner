package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import org.oms.signer.ui.Ink
import org.oms.signer.ui.Mid
import org.oms.signer.ui.PhaseSteps
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.HintCard
import org.oms.signer.ui.Kicker
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.RoundIllustration
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.Mark

@Composable fun SigningScreen(state: HostState, session: SessionController) {
    val interrupted = state.page == HostPage.INTERRUPTED
    val progress = state.signProgress
    Page(foot = {
        if (interrupted) state.review?.let { review ->
            Primary("继续签名", enabled = !state.busy) { session.resumeSigning(review.sessionId, review.transactionId) }
        }
    }) {
        Kicker(if (interrupted) "SIGNING PAUSED" else "SIGNING")
        if (interrupted) BigMark(Mark.PAUSE)
        Title(if (interrupted) "签名已暂停" else "正在签名")
        Sub(if (interrupted) "卡片连接中断。已验证的签名进度已保留在当前会话。" else if (state.cardMode) "请保持卡片贴合手机。" else "每条签名验证通过后才计入进度。")
        Spacer(Modifier.height(8.dp))
        if (!interrupted) RoundIllustration("▣")
        if (interrupted) SubtleCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                Text("签名进度", fontSize = 13.sp, color = Mid)
                Text(if (progress == null) "等待核对" else "${progress.completed} / ${progress.total}", fontSize = 14.sp, color = Ink)
            }
        } else {
            Text(if (progress != null) "已验证 ${progress.completed} / ${progress.total} 条签名" else "正在核对当前账户并等待已验证的签名…",
                Modifier.fillMaxWidth(), fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                color = Ink, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Tiny("请稍候，完成后会显示二维码。", center = true)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (progress != null && progress.total in 1u..8u) PhaseSteps(progress.completed.toInt(), progress.total.toInt())
                else Box(Modifier.width(96.dp)) {
                    Progress(if (progress == null || progress.total == 0u) 0f else progress.completed.toFloat() / progress.total.toFloat())
                }
            }
        }
        if (interrupted) {
            state.signReason?.let {
                Spacer(Modifier.height(8.dp))
                HintCard(it)
            }
            Spacer(Modifier.height(4.dp))
            Tiny("只能在当前会话中继续。重新授权时会核对当前账户，只签未完成的输入。")
        }
    }
}
