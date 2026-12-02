package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.AppText
import org.oms.signer.ui.BigMark
import org.oms.signer.ui.CardTapPlacement
import org.oms.signer.ui.DangerPrimary
import org.oms.signer.ui.TextPrimary
import org.oms.signer.ui.Mark
import org.oms.signer.ui.Page
import org.oms.signer.ui.PhaseSteps
import org.oms.signer.ui.Primary
import org.oms.signer.ui.Progress
import org.oms.signer.ui.Quiet
import org.oms.signer.ui.Sheet
import org.oms.signer.ui.Sub
import org.oms.signer.ui.SuccessFg
import org.oms.signer.ui.TapWaiting
import org.oms.signer.ui.Tiny
import org.oms.signer.ui.Title
import org.oms.signer.ui.rememberAppHaptics

internal fun signingProgressText(completed: UInt, total: UInt) = "本机已验签 $completed / $total 条"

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
                BigMark(Mark.PAUSE)
                Title("签名已暂停", center = true)
                val reason = when (state.transaction.signReason) {
                    "Disconnected" -> "卡片连接中断。"
                    "Timeout" -> "与卡片通信超时。"
                    "AuthorizationRequired" -> "需要重新授权卡片。"
                    else -> ""
                }
                Sub("${reason}已完成的签名仍保留。贴回同一张卡可从断点继续。", center = true)
            } else {
                TapWaiting(
                    message = "",
                    title = "正在签名，请勿移开卡片",
                    instruction = "将卡片贴在手机背面感应区，完成前请勿移开。",
                    placement = CardTapPlacement.ATTACHED,
                    animate = state.foreground && !confirmAbandon,
                )
                Sub("每条签名经本机独立核验后写入交易。", center = true)
            }
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (total > 0u) {
                    Text(signingProgressText(completed, total), style = AppText.BodyStrong, color = TextPrimary, textAlign = TextAlign.Center)
                    if (total <= 8u) {
                        PhaseSteps(completed.toInt(), total.toInt())
                    } else {
                        Box(Modifier.width(160.dp)) {
                            Progress(completed.toFloat() / total.toFloat(), color = SuccessFg)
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
                    if (interrupted) "将丢弃当前交易审核与已生成的部分签名。"
                    else "将结束本次会话，清除当前交易审核与已生成的部分签名。",
                    center = true,
                )
                DangerPrimary("放弃交易", onClick = session::confirmSigningAbandon)
                Quiet("继续签名", onClick = session::keepSigning)
            }
        }
    }
}
