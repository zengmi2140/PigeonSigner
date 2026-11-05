package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AirmailFrame
import org.oms.signer.ui.Kicker
import org.oms.signer.ui.Page
import org.oms.signer.ui.PigeonMessenger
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
    var failed by remember(bytes) { mutableStateOf(false) }
    Page(spacing = 6.dp, foot = { Primary("完成", onClick = session::finishTransaction) }) {
        val height = qrSize(260.dp * LocalDensity.current.fontScale)
        state.signProgress?.let {
            Tiny("已验证 ${it.completed} / ${it.total} 条签名", center = true)
        }
        state.review?.let { review ->
            if (review.multisigThreshold != null) {
                Tiny("已核验 ${review.thresholdMetAfterSigning} / ${review.inputCount} 个输入满足多签门限。", center = true)
                Tiny("请在 Sparrow 合并并最终化。", center = true)
            }
        }
        PigeonMessenger("信鸽正在送信")
        if (failed) {
            Sub("二维码生成失败。请尝试更高密度，或返回钱包重新处理交易。")
        } else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "crypto-psbt", payload, null, density, paused, interval,
                    onFrame = {}, onFailure = { failed = true },
                    description = "签名交易二维码", height = height
                )
            }
        }
        Tiny("${if (paused) "已暂停" else "正在播放"} · UR crypto-psbt", center = true)
        QrControls(
            density, paused, interval,
            onDensity = { density = it; failed = false },
            onPause = { paused = !paused },
            onInterval = { interval = if (interval == 200L) 500L else 200L }
        )
        Tiny("用电脑扫描已签交易；扫码困难可调整密度或速度。", center = true)
    }
}
