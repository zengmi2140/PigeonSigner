package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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

@Composable fun SigningScreen(state: HostState, session: SessionController) {
    val interrupted = state.page == HostPage.INTERRUPTED
    val progress = state.signProgress
    Page(foot = {
        if (interrupted) state.review?.let { review ->
            Primary("重新授权并继续签名", enabled = !state.busy) { session.resumeSigning(review.sessionId, review.transactionId) }
        }
        Ghost("取消并结束会话") { session.endSession() }
    }) {
        Kicker(if (interrupted) "SIGNING PAUSED" else "SIGNING")
        Title(if (interrupted) "签名已中断" else "正在签名")
        Sub(if (interrupted) "卡片连接中断。已验证的签名进度已保留在当前会话。" else "每条签名验证通过后才计入进度。")
        Spacer(Modifier.height(8.dp))
        SubtleCard {
            Progress(if (progress == null || progress.total == 0u) 0f else progress.completed.toFloat() / progress.total.toFloat())
            Spacer(Modifier.height(4.dp))
            Tiny(if (progress != null) "已验证 ${progress.completed} / ${progress.total} 条签名" else "正在核对当前账户并等待已验证的签名…", center = true)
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
