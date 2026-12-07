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

internal fun signingProgressText(completed: UInt, total: UInt) = "已完成 $completed / $total 条签名"

internal fun multisigThresholdText(review: ReviewSnapshot?, signingComplete: Boolean): String? =
    review?.takeIf { it.multisigThreshold != null }?.let {
        val count = "${it.thresholdMetAfterSigning} / ${it.inputCount} 笔输入"
        if (signingComplete) "${count}已达到多签门限"
        else "本机签完后，预计 ${count}达到多签门限"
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
                    Primary("继续签名", enabled = !state.busy) { session.resumeSigning(review.sessionId, review.transactionId) }
                    Quiet("放弃交易", enabled = !state.busy, onClick = session::showSigningAbandon)
                }
            },
        ) {
            if (interrupted) {
                HeroBadge(IconKind.PAUSE, HintKind.WARNING)
                Title("签名已暂停", center = true)
                val reason = when (state.transaction.signReason) {
                    "Disconnected" -> "卡片已移开。"
                    "Timeout" -> "与卡片通信超时。"
                    "AuthorizationRequired" -> "需要重新授权卡片。"
                    else -> ""
                }
                val remaining = if (total > completed) total - completed else 0u
                Sub(
                    if (remaining > 0u) "${reason}还差 $remaining 条签名。已完成进度仍保留，贴回同一张卡即可继续。"
                    else "${reason}已完成进度仍保留，贴回同一张卡即可继续。",
                    center = true,
                )
            } else {
                TapWaiting(
                    message = "",
                    title = "正在签名，请勿移开卡片",
                    instruction = "每条签名经本机独立核验后写入交易。",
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
                            KeyValue("已完成签名", "$completed / $total")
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
                Title("放弃这笔未签完的交易？", center = true)
                Sub(
                    if (interrupted) "将丢弃当前交易审核与已生成的部分签名，不会改变卡片内的钱包。"
                    else "将结束本次会话，清除当前交易审核与已生成的部分签名。",
                    center = true,
                )
                DangerPrimary("放弃交易", onClick = session::confirmSigningAbandon)
                Quiet("继续签名", onClick = session::keepSigning)
            }
        }
    }
}
