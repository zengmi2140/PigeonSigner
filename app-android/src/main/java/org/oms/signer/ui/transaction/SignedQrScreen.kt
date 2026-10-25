package org.oms.signer.ui.transaction

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.QrControls
import org.oms.signer.ui.Sub
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.qrSize

@Composable fun SignedQrScreen(state: HostState, session: SessionController, visible: Boolean) {
    val bytes = state.signedPsbt ?: return
    val payload = remember(bytes) { cborBytes(bytes) }
    var density by remember(bytes) { mutableStateOf(30) }
    var interval by remember(bytes) { mutableStateOf(200L) }
    var paused by remember(bytes) { mutableStateOf(false) }
    var frame by remember(bytes) { mutableStateOf(0) }
    var failed by remember(bytes) { mutableStateOf(false) }
    val height = qrSize()
    Page(foot = { Primary("完成", onClick = session::finishTransaction) }) {
        Title("签名完成")
        Sub("用桌面钱包扫描此二维码并合并签名。本机不最终化或广播交易。")
        state.signProgress?.let { Tiny("已验证 ${it.completed} / ${it.total} 条签名") }
        if (failed) Sub("二维码生成失败。请尝试更高密度，或返回钱包重新处理交易。")
        else if (visible && state.foreground) QrPlayer("crypto-psbt", payload, null, density, paused, interval,
            onFrame = { frame = it }, onFailure = { failed = true }, description = "签名交易二维码", height = height)
        Tiny("UR crypto-psbt · 已显示第 $frame 帧", center = true)
        QrControls(density, paused, interval, onDensity = { density = it; frame = 0; failed = false },
            onPause = { paused = !paused }, onInterval = { interval = if (interval == 200L) 500L else 200L })
    }
}
