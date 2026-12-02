package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import org.oms.signer.qr.formatQrFrameProgress
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AirmailFrame
import org.oms.signer.ui.AppText
import org.oms.signer.ui.Chip
import org.oms.signer.ui.DisclosureChevron
import org.oms.signer.ui.Ghost
import org.oms.signer.ui.LocalViewport
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.Segmented
import org.oms.signer.ui.Sub
import org.oms.signer.ui.TextSecondary
import org.oms.signer.ui.Tiny

internal const val SIGNED_QR_PRIMARY_BUTTON = "已扫码，返回钱包"
internal const val SIGNED_QR_TEMP_EXIT_BUTTON = "已扫码，清空并离开"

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
    var interval by remember(bytes) { mutableStateOf(200L) }
    var paused by remember(bytes) { mutableStateOf(false) }
    var failed by remember(bytes) { mutableStateOf(false) }
    var showQrControls by remember(bytes) { mutableStateOf(false) }
    var frameCurrent by remember(bytes, density) { mutableIntStateOf(1) }
    var frameTotal by remember(bytes, density) { mutableIntStateOf(1) }
    val summaryText = remember(state.transaction.review, state.transaction.signProgress) {
        signedQrSummaryText(state.transaction.review, state.transaction.signProgress)
    }

    Page(spacing = 6.dp, foot = {
        Primary(SIGNED_QR_PRIMARY_BUTTON, onClick = session::finishTransaction)
        if (!state.savedProfile) {
            Ghost(SIGNED_QR_TEMP_EXIT_BUTTON, onClick = session::endSession)
        }
    }) {
        val height = minOf(232.dp, (LocalViewport.current - 12.dp).coerceAtLeast(120.dp))
        org.oms.signer.ui.CardActionTitle("请用观察钱包扫描此二维码", center = true)
        Tiny(summaryText, center = true)
        multisigThresholdText(state.transaction.review, signingComplete = true)?.let { Tiny(it, center = true) }
        if (failed) {
            Sub("二维码生成失败。请尝试调整下方二维码密度，或返回钱包重试。", center = true)
        } else if (visible && state.foreground) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                AirmailFrame(Modifier.width(height + 12.dp), innerPadding = PaddingValues(0.dp)) {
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
                Row(
                    Modifier.width(height + 12.dp).padding(top = 8.dp),
                    horizontalArrangement = if (frameTotal > 1) Arrangement.spacedBy(8.dp) else Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (frameTotal > 1) {
                        Column(Modifier.weight(1f)) { Progress(frameCurrent.toFloat() / frameTotal) }
                    }
                    Tiny(formatQrFrameProgress(frameCurrent, frameTotal), center = true)
                }
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { showQrControls = !showQrControls }) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (showQrControls) "收起二维码调节" else "调节二维码密度与速度",
                        style = AppText.Secondary,
                        color = TextSecondary,
                    )
                    DisclosureChevron(showQrControls)
                }
            }
            if (showQrControls) {
                val densities = listOf(10, 30, 120)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Tiny("单帧密度")
                        Segmented(listOf("低", "中", "高"), densities.indexOf(density)) {
                            density = densities[it]
                            failed = false
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Tiny("切换速度")
                        Segmented(listOf("快", "慢"), if (interval == 200L) 0 else 1) {
                            interval = if (it == 0) 200L else 500L
                        }
                    }
                }
                Chip(if (paused) "继续播放" else "暂停播放", onClick = { paused = !paused })
            }
        }
    }
}
