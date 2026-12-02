package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.qr.formatQrFrameProgress
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AppText
import org.oms.signer.ui.BrandBlue
import org.oms.signer.ui.Chip
import org.oms.signer.ui.DeepInk
import org.oms.signer.ui.DisclosureChevron
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.Hairline
import org.oms.signer.ui.LocalViewport
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.QrFrame
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.TextSecondary
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title

internal const val SIGNED_QR_PRIMARY_BUTTON = "返回钱包"
internal const val SIGNED_QR_TEMP_EXIT_BUTTON = "清空并退出"

/** Summary hint on the signed QR screen: omits redundant (1/1) for single-sig, explains multisig progress in plain Chinese. */
internal fun signedQrSummaryText(review: ReviewSnapshot?, progress: SignProgress?): String {
    val threshold = review?.multisigThreshold
    if (review != null && threshold != null) {
        val met = review.thresholdMetAfterSigning
        val totalInputs = review.inputCount
        return if (met >= totalInputs && totalInputs > 0u) {
            "本笔交易已凑齐所需的 $threshold 个签名，用观察钱包扫码即可广播。"
        } else {
            val pendingInputs = totalInputs - met
            "本机已签署完成。仍有 $pendingInputs 笔输入还需其他共同签名者补签（每笔需 $threshold 个签名），请用观察钱包扫码合并。"
        }
    }
    if (review != null && progress != null && progress.total < review.inputCount) {
        return "本机已完成 ${progress.total} 笔输入的签名。请在观察钱包核对其余输入的签名状态。"
    }
    return if (progress != null && progress.total > 1u) {
        "全部 ${progress.total} 笔输入已签名，用观察钱包扫码即可广播。"
    } else {
        "用电脑或手机上的观察钱包扫码后，即可广播交易。"
    }
}

internal fun signedQrActionLabels(savedProfile: Boolean): List<String> =
    if (savedProfile) listOf(SIGNED_QR_PRIMARY_BUTTON)
    else listOf(SIGNED_QR_PRIMARY_BUTTON, SIGNED_QR_TEMP_EXIT_BUTTON)

@Composable fun SignedQrScreen(state: HostState, session: SessionController, visible: Boolean) {
    val bytes = state.transaction.signedPsbt ?: return
    val payload = remember(bytes) { cborBytes(bytes) }
    var density by remember(bytes) { mutableIntStateOf(30) }
    var interval by remember(bytes) { mutableStateOf(250L) }
    var paused by remember(bytes) { mutableStateOf(false) }
    var failed by remember(bytes) { mutableStateOf(false) }
    var showQrControls by remember(bytes) { mutableStateOf(false) }
    var frameCurrent by remember(bytes, density) { mutableIntStateOf(1) }
    var frameTotal by remember(bytes, density) { mutableIntStateOf(1) }
    val summaryText = remember(state.transaction.review, state.transaction.signProgress) {
        signedQrSummaryText(state.transaction.review, state.transaction.signProgress)
    }

    Page(spacing = 8.dp, foot = {
        Primary(SIGNED_QR_PRIMARY_BUTTON, onClick = session::finishTransaction)
        if (!state.savedProfile) {
            Ghost(SIGNED_QR_TEMP_EXIT_BUTTON, onClick = session::endSession)
        }
    }) {
        val height = minOf(232.dp, (LocalViewport.current - 12.dp).coerceAtLeast(120.dp))
        Title("请用观察钱包扫描此二维码", center = true)
        Sub(summaryText, center = true)
        multisigThresholdText(state.transaction.review, signingComplete = true)?.let { Tiny(it, center = true) }
        if (failed) {
            Sub("二维码生成失败。请尝试调整下方二维码密度，或返回钱包重试。", center = true)
        } else if (visible && state.foreground) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QrFrame(Modifier.width(height + 24.dp), innerPadding = PaddingValues(12.dp)) {
                    QrPlayer(
                        type = "crypto-psbt",
                        cbor = payload,
                        text = null,
                        density = density,
                        paused = paused,
                        interval = interval,
                        onFrame = {},
                        onFailure = { failed = true; showQrControls = true },
                        description = "签名交易二维码",
                        height = height,
                        onFrameProgress = { current, total ->
                            frameCurrent = current
                            frameTotal = total
                        },
                    )
                }
                Column(Modifier.width(height + 24.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("UR PSBT 动态码", style = AppText.Caption, color = TextSecondary)
                        Text(
                            if (frameTotal <= 1) formatQrFrameProgress(frameCurrent, frameTotal) else "第 $frameCurrent / $frameTotal 帧",
                            style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                            color = Color(0xff475569),
                        )
                    }
                    Progress(if (frameTotal > 1) frameCurrent.toFloat() / frameTotal else 1f, color = BrandBlue)
                }
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { showQrControls = !showQrControls }) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (showQrControls) "收起二维码调节" else "调节二维码密度与速度",
                        style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                        color = Color(0xff475569),
                    )
                    DisclosureChevron(showQrControls)
                }
            }
            if (showQrControls) {
                SubtleCard(spacing = 10.dp) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("单帧密度", style = AppText.Caption, color = TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip("低", selected = density == 10) { density = 10; failed = false }
                            Chip("中", selected = density == 30) { density = 30; failed = false }
                            Chip("高", selected = density == 120) { density = 120; failed = false }
                        }
                    }
                    Hairline()
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("切换速度", style = AppText.Caption, color = TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip("慢速", selected = interval == 500L) { interval = 500L }
                            Chip("标准", selected = interval == 250L) { interval = 250L }
                            Chip("快速", selected = interval == 150L) { interval = 150L }
                        }
                    }
                    Hairline()
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Chip(if (paused) "继续播放" else "暂停播放", selected = paused, onClick = { paused = !paused })
                    }
                }
            }
        }
    }
}
