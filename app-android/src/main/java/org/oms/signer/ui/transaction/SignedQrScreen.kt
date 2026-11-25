package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AirmailFrame
import org.oms.signer.ui.AppText
import org.oms.signer.ui.Icon
import org.oms.signer.ui.IconKind
import org.oms.signer.ui.Page
import org.oms.signer.ui.PigeonMessenger
import org.oms.signer.ui.Primary
import org.oms.signer.ui.QrControls
import org.oms.signer.ui.Sub
import org.oms.signer.ui.TextSecondary
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.qrSize

@Composable fun SignedQrScreen(state: HostState, session: SessionController, visible: Boolean) {
    val bytes = state.transaction.signedPsbt ?: return
    val payload = remember(bytes) { cborBytes(bytes) }
    var density by remember(bytes) { mutableStateOf(30) }
    var interval by remember(bytes) { mutableStateOf(200L) }
    var paused by remember(bytes) { mutableStateOf(false) }
    var failed by remember(bytes) { mutableStateOf(false) }
    var showQrControls by remember(bytes) { mutableStateOf(false) }
    Page(spacing = 6.dp, foot = { Primary("已在观察钱包扫码，返回钱包", onClick = session::finishTransaction) }) {
        val height = qrSize(300.dp * LocalDensity.current.fontScale)
        org.oms.signer.ui.CardActionTitle("请用观察钱包扫描此二维码", center = true)
        state.transaction.signProgress?.let {
            Tiny("签名已完成（${it.completed} / ${it.total}）", center = true)
        }
        state.transaction.review?.let { review ->
            if (review.multisigThreshold != null) {
                Tiny("已有 ${review.thresholdMetAfterSigning} / ${review.inputCount} 个输入满足门限。请用观察钱包扫码合并其他签名后广播。", center = true)
            } else {
                Tiny("用电脑或手机上的观察钱包扫码后，即可广播交易。", center = true)
            }
        } ?: Tiny("用电脑或手机上的观察钱包扫码后，即可广播交易。", center = true)
        PigeonMessenger("信鸽正在送信")
        if (failed) {
            Sub("二维码生成失败。请尝试调整下方二维码密度，或返回钱包重试。")
        } else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "crypto-psbt", payload, null, density, paused, interval,
                    onFrame = {}, onFailure = { failed = true; showQrControls = true },
                    description = "签名交易二维码", height = height
                )
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { showQrControls = !showQrControls }) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (showQrControls) "收起二维码调节" else "电脑扫不出？调节二维码密度与速度",
                        style = AppText.Secondary,
                        color = TextSecondary,
                    )
                    Icon(if (showQrControls) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, TextSecondary, size = 14.dp)
                }
            }
            if (showQrControls) {
                QrControls(
                    density, paused, interval,
                    onDensity = { density = it; failed = false },
                    onPause = { paused = !paused },
                    onInterval = { interval = if (interval == 200L) 500L else 200L }
                )
            }
        }
    }
}
