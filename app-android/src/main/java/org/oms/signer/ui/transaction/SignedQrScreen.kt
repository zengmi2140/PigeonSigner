package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.R
import org.oms.signer.i18n.CardText as TextResources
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
import org.oms.signer.ui.exportQrSize

private val signedQrReturnWalletLabel get() = TextResources.get(R.string.signed_qr_return_wallet)
private val signedQrClearAndExitLabel get() = TextResources.get(R.string.signed_qr_clear_exit)

/** Localized summary hint, with concise single-sig wording and explicit multisig progress. */
internal fun signedQrSummaryText(review: ReviewSnapshot?, progress: SignProgress?): String {
    val threshold = review?.multisigThreshold
    if (review != null && threshold != null) {
        val met = review.thresholdMetAfterSigning
        val totalInputs = review.inputCount
        return if (met >= totalInputs && totalInputs > 0u) {
            TextResources.get(R.string.signed_qr_summary_broadcast)
        } else {
            TextResources.get(R.string.signed_qr_summary_multisig)
        }
    }
    if (review != null && progress != null && progress.total < review.inputCount) {
        return TextResources.quantity(R.plurals.signed_qr_summary_partial, progress.total.toInt(), progress.total)
    }
    return TextResources.get(R.string.signed_qr_summary_broadcast)
}

internal fun signedQrActionLabels(savedProfile: Boolean): List<String> =
    if (savedProfile) listOf(signedQrReturnWalletLabel)
    else listOf(signedQrReturnWalletLabel, signedQrClearAndExitLabel)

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
        Primary(signedQrReturnWalletLabel, tag = "signed_qr_return_wallet", onClick = session::finishTransaction)
        if (!state.savedProfile) {
            Ghost(signedQrClearAndExitLabel, tag = "signed_qr_clear_exit", onClick = session::endSession)
        }
    }) {
        Title(TextResources.get(R.string.signed_qr_title), center = true)
        Sub(summaryText, center = true)
        multisigThresholdText(state.transaction.review, signingComplete = true)?.let { Tiny(it, center = true) }
        if (failed) {
            Sub(TextResources.get(R.string.signed_qr_failed), center = true)
        } else if (visible && state.foreground) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val qrSide = exportQrSize(maxWidth, LocalViewport.current)
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QrFrame(Modifier.width(qrSide), innerPadding = PaddingValues(0.dp)) {
                        QrPlayer(
                            type = "crypto-psbt",
                            cbor = payload,
                            text = null,
                            density = density,
                            paused = paused,
                            interval = interval,
                            onFrame = {},
                            onFailure = { failed = true; showQrControls = true },
                            description = TextResources.get(R.string.signed_qr_description),
                            height = qrSide,
                            onFrameProgress = { current, total ->
                                frameCurrent = current
                                frameTotal = total
                            },
                        )
                    }
                    Column(Modifier.width(qrSide), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(TextResources.get(R.string.signed_qr_animated_label), Modifier.weight(1f), style = AppText.Caption, color = TextSecondary)
                            Text(
                                if (frameTotal <= 1) formatQrFrameProgress(frameCurrent, frameTotal)
                                else TextResources.get(R.string.signed_qr_frame_progress, frameCurrent, frameTotal),
                                style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                                color = TextSecondary,
                            )
                        }
                        Progress(if (frameTotal > 1) frameCurrent.toFloat() / frameTotal else 1f, color = BrandBlue)
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                modifier = Modifier.testTag("signed_qr_settings_toggle"),
                onClick = { showQrControls = !showQrControls },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        TextResources.get(
                            if (showQrControls) R.string.signed_qr_settings_close
                            else R.string.signed_qr_settings_open,
                        ),
                        style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                        color = TextSecondary,
                    )
                    DisclosureChevron(showQrControls)
                }
            }
            if (showQrControls) {
                SubtleCard(spacing = 10.dp) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(TextResources.get(R.string.signed_qr_density_label), style = AppText.Caption, color = TextSecondary)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip(TextResources.get(R.string.signed_qr_density_low), modifier = Modifier.weight(1f).testTag("signed_qr_density_low"), selected = density == 10) { density = 10; failed = false }
                            Chip(TextResources.get(R.string.signed_qr_density_medium), modifier = Modifier.weight(1f).testTag("signed_qr_density_medium"), selected = density == 30) { density = 30; failed = false }
                            Chip(TextResources.get(R.string.signed_qr_density_high), modifier = Modifier.weight(1f).testTag("signed_qr_density_high"), selected = density == 120) { density = 120; failed = false }
                        }
                    }
                    Hairline()
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(TextResources.get(R.string.signed_qr_speed_label), style = AppText.Caption, color = TextSecondary)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip(TextResources.get(R.string.signed_qr_speed_slow), modifier = Modifier.weight(1f).testTag("signed_qr_speed_slow"), selected = interval == 500L) { interval = 500L }
                            Chip(TextResources.get(R.string.signed_qr_speed_standard), modifier = Modifier.weight(1f).testTag("signed_qr_speed_standard"), selected = interval == 250L) { interval = 250L }
                            Chip(TextResources.get(R.string.signed_qr_speed_fast), modifier = Modifier.weight(1f).testTag("signed_qr_speed_fast"), selected = interval == 150L) { interval = 150L }
                        }
                    }
                    Hairline()
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Chip(
                            TextResources.get(if (paused) R.string.signed_qr_resume_playback else R.string.signed_qr_pause_playback),
                            modifier = Modifier.testTag("signed_qr_playback_toggle"),
                            selected = paused,
                            onClick = { paused = !paused },
                        )
                    }
                }
            }
        }
    }
}
