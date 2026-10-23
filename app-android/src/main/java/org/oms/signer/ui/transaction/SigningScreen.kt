package org.oms.signer.ui.transaction

import androidx.compose.runtime.Composable
import org.oms.signer.session.HostState
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Action
import org.oms.signer.ui.Body
import org.oms.signer.ui.Heading

@Composable fun SigningScreen(state: HostState, session: SessionController) {
    val interrupted=state.page==HostPage.INTERRUPTED
    Heading(if(interrupted) "签名已中断" else "正在签名")
    Body("仅在 core 独立验签通过后计入进度。")
    val progress=state.signProgress
    if(progress!=null)Body("已验证 ${progress.completed} / ${progress.total} 条签名")
    else Body("正在核对当前账户并等待已验证的签名…")
    if(interrupted) {
        state.signReason?.let {Body(it)}
        Body("仅能在当前会话中继续。重新授权时会核对当前账户，只签未完成的输入。")
        state.review?.let {review ->
            Action("重新授权并继续签名",enabled=!state.busy,
                onClick={session.resumeSigning(review.sessionId,review.transactionId)})
        }
    }
    Action("取消签名并结束会话",primary=false,onClick={session.endSession()})
}
