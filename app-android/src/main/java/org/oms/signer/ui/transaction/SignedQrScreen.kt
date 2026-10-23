package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Action
import org.oms.signer.ui.Body
import org.oms.signer.ui.Heading

@Composable fun SignedQrScreen(state: HostState, session: SessionController, visible: Boolean, qrHeight: Dp) {
    val bytes=state.signedPsbt ?: return
    val payload=remember(bytes){cborBytes(bytes)}
    var density by remember(bytes){mutableStateOf(30)}
    var interval by remember(bytes){mutableStateOf(200L)}
    var paused by remember(bytes){mutableStateOf(false)}
    var frame by remember(bytes){mutableStateOf(0)}
    var failed by remember(bytes){mutableStateOf(false)}
    Heading("签名已完成")
    state.signProgress?.let {Body("已验证 ${it.completed} / ${it.total} 条签名")}
    Body("请用桌面钱包扫描并合并签名。本机只回传签名，不最终化或广播交易。")
    if(failed)Body("二维码生成失败。请尝试更高密度，或返回钱包重新处理交易。")
    else if(visible && state.foreground)QrPlayer("crypto-psbt",payload,null,density,paused,interval,
        onFrame={frame=it},onFailure={failed=true},description="签名交易二维码",height=qrHeight)
    Body("UR crypto-psbt · 已显示第 $frame 帧")
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        for((value,label)in listOf(10 to "低密度",30 to "中密度",120 to "高密度")) {
            OutlinedButton(onClick={density=value;frame=0;failed=false},modifier=Modifier.weight(1f)) {
                Text(if(density==value) "✓ $label" else label,fontSize=13.sp)
            }
        }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick={paused=!paused},modifier=Modifier.weight(1f)){Text(if(paused)"继续播放" else "暂停播放")}
        OutlinedButton(onClick={interval=if(interval==200L)500L else 200L},modifier=Modifier.weight(1f)){Text("${interval} ms")}
    }
    Action("完成，返回钱包",primary=false,onClick=session::finishTransaction)
}
