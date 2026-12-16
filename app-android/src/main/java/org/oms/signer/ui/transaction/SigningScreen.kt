package org.oms.signer.ui.transaction

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.R
import org.oms.signer.i18n.CardText as TextResources
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AppShape
import org.oms.signer.ui.AppText
import org.oms.signer.ui.CardTapPlacement
import org.oms.signer.ui.DangerPrimary
import org.oms.signer.ui.HeroBadge
import org.oms.signer.ui.HintKind
import org.oms.signer.ui.IconKind
import org.oms.signer.ui.KeyValue
import org.oms.signer.ui.OfflineGreen
import org.oms.signer.ui.Page
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.Sheet
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SubtleCard
import org.oms.signer.ui.SuccessFg
import org.oms.signer.ui.TapWaiting
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.rememberAppHaptics

internal fun signingProgressText(completed: UInt, total: UInt) =
    TextResources.get(R.string.signing_progress, completed, total)

internal fun multisigThresholdText(review: ReviewSnapshot?, signingComplete: Boolean): String? =
    review?.takeIf { it.multisigThreshold != null }?.let {
        val count = TextResources.quantity(
            R.plurals.signing_threshold_count, it.inputCount.toInt(), it.thresholdMetAfterSigning, it.inputCount,
        )
        if (signingComplete) TextResources.get(R.string.signing_threshold_reached, count)
        else TextResources.get(R.string.signing_threshold_expected, count)
    }

internal fun signingInterruptedText(signReason: String?, remaining: UInt): String {
    val reason = when (signReason) {
        "Disconnected" -> TextResources.get(R.string.signing_reason_disconnected)
        "Timeout" -> TextResources.get(R.string.signing_reason_timeout)
        "AuthorizationRequired" -> TextResources.get(R.string.signing_reason_authorization)
        else -> TextResources.get(R.string.signing_reason_unknown)
    }
    return if (remaining > 0u) TextResources.quantity(
        R.plurals.signing_interrupted_remaining, remaining.toInt(), reason, remaining,
    ) else TextResources.get(R.string.signing_interrupted_saved, reason)
}

@Composable fun SigningScreen(state: HostState, session: SessionController) {
    val interrupted = state.page == HostPage.INTERRUPTED
    val progress = state.transaction.signProgress
    val review = state.transaction.review
    val total = progress?.total ?: review?.signedInputs?.size?.toUInt() ?: 0u
    val completed = progress?.completed ?: 0u
    val confirmAbandon = state.transaction.confirmSigningAbandon && state.foreground && state.connectivity.offline
    val haptics = rememberAppHaptics()

    LaunchedEffect(interrupted, completed, total) {
        if (!interrupted && total > 0u && completed >= total) haptics.success()
    }

    Box(Modifier.fillMaxSize()) {
        Page(
            modifier = if (confirmAbandon) Modifier.clearAndSetSemantics {} else Modifier,
            centerBody = true,
            foot = {
                if (interrupted && review != null) {
                    Primary(TextResources.get(R.string.signing_resume), enabled = !state.busy, tag = "signing_resume") {
                        session.resumeSigning(review.sessionId, review.transactionId)
                    }
                    Quiet(
                        TextResources.get(R.string.signing_discard), enabled = !state.busy,
                        tag = "signing_discard", onClick = session::showSigningAbandon,
                    )
                }
            },
        ) {
            if (interrupted) {
                HeroBadge(IconKind.PAUSE, HintKind.WARNING)
                Title(TextResources.get(R.string.signing_paused_title), center = true)
                val remaining = if (total > completed) total - completed else 0u
                Sub(
                    signingInterruptedText(state.transaction.signReason, remaining),
                    center = true,
                )
            } else {
                TapWaiting(
                    message = "",
                    title = TextResources.get(R.string.signing_busy_title),
                    instruction = TextResources.get(R.string.signing_busy_instruction),
                    placement = CardTapPlacement.ATTACHED,
                    animate = state.foreground && !confirmAbandon,
                )
            }
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (total > 0u) {
                    if (interrupted) {
                        SubtleCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                            KeyValue(TextResources.get(R.string.signing_progress_label), "$completed / $total")
                        }
                    } else {
                        Text(
                            signingProgressText(completed, total),
                            style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold),
                            color = OfflineGreen,
                            textAlign = TextAlign.Center,
                        )
                        if (total <= 8u) {
                            Row(Modifier.width(210.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                repeat(total.toInt()) { index ->
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .height(8.dp)
                                            .clip(AppShape.Pill)
                                            .background(if (index < completed.toInt()) OfflineGreen else Color(0xffcbd5e1)),
                                    )
                                }
                            }
                        } else {
                            Box(Modifier.width(210.dp)) {
                                Progress(completed.toFloat() / total.toFloat(), color = SuccessFg)
                            }
                        }
                    }
                }
                multisigThresholdText(review, signingComplete = false)?.let { Tiny(it, center = true) }
            }
        }
        if (confirmAbandon) {
            Sheet(onDismiss = session::keepSigning) {
                Title(TextResources.get(R.string.signing_abandon_title), center = true)
                Sub(
                    if (interrupted) TextResources.get(R.string.signing_abandon_interrupted)
                    else TextResources.get(R.string.signing_abandon_active),
                    center = true,
                )
                DangerPrimary(
                    TextResources.get(R.string.signing_abandon_confirm),
                    tag = "signing_abandon_confirm", onClick = session::confirmSigningAbandon,
                )
                Quiet(
                    TextResources.get(R.string.signing_abandon_cancel),
                    tag = "signing_abandon_cancel", onClick = session::keepSigning,
                )
            }
        }
    }
}
