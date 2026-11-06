package org.oms.signer.ui

import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.cardResetOutcomeMessage
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.CardResetView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.bindings.CardResetOutcome

private fun resetTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭，请开启后重新开始。"
    NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是受支持的卡片。"
    NfcReaderStatus.CONNECTION_FAILED -> "连接失败，请移开卡片后重试。"
    NfcReaderStatus.CONNECTING -> "已发现卡片，正在连接。"
    NfcReaderStatus.CONNECTED -> "正在读取卡片状态。"
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> "等待卡片。"
}

internal fun cardResetPageTitle(view: CardResetView?): String? = view?.let {
    if (it.stage != CardResetStage.RESULT) "重置卡片"
    else if (it.alreadyBlank) "卡片尚未设置" else "卡片已重置"
}

@Composable internal fun CardResetScreen(state: HostState, session: SessionController, nfc: NfcReaderState, words: List<String>) {
    val flow = session.cardReset
    val view = state.cardReset ?: return
    val enabled = !state.busy && state.foreground
    Page(spacing = 12.dp, centerBody = view.stage in setOf(CardResetStage.IDENTIFY, CardResetStage.ROUNDS, CardResetStage.VERIFY), foot = {
        when (view.stage) {
            CardResetStage.IDENTIFY -> Primary(if (view.waitingForTap) "等待贴卡" else "贴卡识别",
                enabled = enabled && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.CONFIRM -> Primary("我已备份，继续", enabled = enabled) {
                flow.setBackupConfirmed(true)
                flow.confirm()
            }
            CardResetStage.ROUNDS, CardResetStage.VERIFY -> Primary(
                when { view.waitingForTap -> "等待贴卡"; !view.removed -> "请先移开卡片"; view.stage == CardResetStage.VERIFY -> "贴卡检查结果"; view.totalSteps == 1 -> "贴卡重置"; else -> "继续第 ${view.rounds + 1} 次" },
                enabled = enabled && view.removed && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.RESULT -> Primary("初始化这张卡", enabled = enabled && view.removed) { session.initializeAfterReset(words) }
            CardResetStage.STOPPED -> Unit
        }
    }) {
        when (view.stage) {
            CardResetStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(resetTapMessage(nfc), title = "贴卡识别",
                        instruction = "先读取卡片状态；不清除内容，也不发送 PIN。",
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    CardActionTitle("先识别卡片")
                    CardTapScene(CardTapPlacement.APPROACH, animate = false)
                    CardInstruction("读取状态，不会清除卡片或发送 PIN。")
                    CardInstruction("只贴一张卡，移开其他卡片。")
                }
                if (nfc.availability != NfcAvailability.ENABLED) cardEntryMessage(nfc.availability)?.let {
                    HintCard(it, fontSize = 16.sp)
                }
            }
            CardResetStage.CONFIRM -> {
                CardActionTitle("操作须知")
                CardNumberedList(listOf(
                    "无法撤销，会清除钱包、PIN 和标签。",
                    "恢复原钱包需要助记词和原密码短语（如使用）。",
                    "请使用刚才识别的同一张卡。",
                    if (view.totalSteps == 1) "0.16：先移开，再贴回一次。"
                    else "0.12：移开并贴回五次，最后贴卡检查状态。",
                ))
            }
            CardResetStage.ROUNDS -> {
                val placement = when {
                    view.waitingForTap -> CardTapPlacement.APPROACH
                    state.busy -> CardTapPlacement.ATTACHED
                    !view.removed -> CardTapPlacement.AWAY
                    else -> CardTapPlacement.READY
                }
                val action = when {
                    state.busy -> "保持贴合"
                    view.waitingForTap -> "贴回同一张卡"
                    !view.removed -> "请移开卡片"
                    else -> "可以继续"
                }
                if (view.waitingForTap) {
                    TapWaiting(resetTapMessage(nfc), title = action,
                        instruction = "将刚才识别的同一张卡贴近手机背面，保持不动。", placement = placement,
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    CardActionTitle(action)
                    CardTapScene(placement)
                    CardInstruction(when {
                        state.busy -> "正在重置，请保持卡片贴合。"
                        !view.removed -> "将卡片完全移开手机背面，等待确认。"
                        else -> "点击下方继续，再贴回同一张卡。"
                    })
                }
                if (view.totalSteps > 1) Text("已完成 ${view.rounds} / ${view.totalSteps} 次",
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            }
            CardResetStage.VERIFY -> {
                if (view.waitingForTap || state.busy) {
                    TapWaiting(resetTapMessage(nfc), title = if (state.busy) "正在读取状态" else "贴卡检查结果",
                        instruction = "只读取卡片状态，不会再次执行重置。",
                        placement = if (state.busy) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = state.foreground && !state.endConfirmation)
                } else if (!view.removed) {
                    CardActionTitle("请移开卡片")
                    CardTapScene(CardTapPlacement.AWAY)
                    CardInstruction("移开后贴回同一张卡，检查重置状态。不会再次重置。")
                } else {
                    CardActionTitle("贴卡检查结果")
                    CardTapScene(CardTapPlacement.READY)
                    CardInstruction("点击下方按钮，再贴回同一张卡。只读取状态。")
                }
                HintCard(if (view.outcome == CardResetOutcome.RESET_REPORTED)
                    "重置命令已返回完成；还需检查卡片状态。"
                    else "结果未知，重置可能已执行，也可能尚未完成。请保留备份；重新贴卡只检查状态，不会重发重置命令。",
                    kind = if (view.outcome == CardResetOutcome.RESET_REPORTED) HintKind.INFO else HintKind.DANGER,
                    fontSize = 16.sp)
            }
            CardResetStage.RESULT -> {
                CardResultLine(if (view.alreadyBlank) "卡片原本已是未设置状态，本次没有执行重置。"
                    else "卡片返回未设置状态。", IconKind.CHECK)
                CardResultLine("可以重新设置 PIN，再创建或导入备份。", IconKind.CHEVRON, AirmailBlue)
                Text("只核对卡片返回状态，不代表硬件已物理擦除。", fontSize = 16.sp, lineHeight = 24.sp, color = Mid)
                if (!view.removed) CardInstruction("请先移开卡片，再进入初始化。")
            }
            CardResetStage.STOPPED -> {
                BigMark(Mark.ALERT)
                HintCard(cardResetOutcomeMessage(view.outcome), fontSize = 16.sp)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER, fontSize = 16.sp) }
    }
}
