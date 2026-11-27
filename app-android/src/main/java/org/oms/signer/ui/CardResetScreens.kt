package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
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
    when (it.stage) {
        CardResetStage.CONFIRM -> "确认重置"
        CardResetStage.VERIFY -> "检查重置结果"
        CardResetStage.RESULT -> if (it.alreadyBlank) "卡片原本未设置" else "卡片已重置"
        else -> "重置卡片"
    }
}

@Composable internal fun CardResetScreen(state: HostState, session: SessionController, nfc: NfcReaderState, words: List<String>) {
    val flow = session.cardReset
    val view = state.cardReset ?: return
    val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
    val enabled = !state.busy && state.foreground
    var backupChecked by remember(view.stage, view.model) { mutableStateOf(false) }
    Page(spacing = 12.dp, centerBody = view.stage != CardResetStage.STOPPED, foot = {
        when (view.stage) {
            CardResetStage.IDENTIFY -> Primary(if (view.waitingForTap) "等待贴卡" else "贴卡识别",
                enabled = enabled && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.CONFIRM -> DangerPrimary("开始重置卡片", enabled = enabled && backupChecked) {
                flow.setBackupConfirmed(true)
                flow.confirm()
            }
            CardResetStage.ROUNDS, CardResetStage.VERIFY -> Primary(
                when { view.waitingForTap -> "等待贴卡"; !view.removed -> "等待移卡"; view.stage == CardResetStage.VERIFY -> "贴卡检查结果"; view.totalSteps == 1 -> "贴卡重置"; else -> "继续第 ${view.rounds + 1} 次" },
                enabled = enabled && view.removed && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.RESULT -> {
                if (keycard) {
                    Primary("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
                } else {
                    if (!view.removed) Tiny("请先移开卡片，再进入初始化。", center = true)
                    Primary("初始化这张卡", enabled = enabled && view.removed) { session.initializeAfterReset(words) }
                    Ghost("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
                }
            }
            CardResetStage.STOPPED -> Primary("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
        }
    }) {
        when (view.stage) {
            CardResetStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(resetTapMessage(nfc), title = "贴卡识别",
                        instruction = "先读取卡片状态；不清除内容，也不发送 PIN。",
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = "贴卡识别", placement = CardTapPlacement.READY, animate = false,
                        instruction = "只贴一张卡。这一步仅读取状态。")
                }
                if (nfc.availability != NfcAvailability.ENABLED) cardEntryMessage(nfc.availability, view.model)?.let {
                    HintCard(it, kind = HintKind.WARNING)
                }
            }
            CardResetStage.CONFIRM -> {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (keycard) {
                        HintCard("重置会清除卡内钱包密钥与 PIN／PUK，无法撤销。没有可靠备份时，原钱包将无法恢复。", kind = HintKind.DANGER)
                        CardInstruction("接下来需要贴卡执行重置并再次只读核对结果。请使用刚才识别的同一张卡。")
                        Disclosure(
                            "了解详情",
                            listOf(
                                "卡片身份信息按设计会被保留，具体结果以随后的只读核对为准。",
                                "该型号卡片的重置命令不要求输入 PIN；此确认用于防止误操作。",
                            ),
                            dropdown = true,
                        )
                    } else {
                        HintCard("重置会清除卡内钱包、PIN 和标签，无法撤销。恢复原钱包需要助记词和原密码短语（如使用）。", kind = HintKind.DANGER)
                        CardInstruction(
                            if (view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_12) {
                                "接下来需要连续贴卡 5 次重置并核对状态，请使用刚才识别的同一张卡。"
                            } else {
                                "接下来需要贴卡执行重置并核对结果，请使用刚才识别的同一张卡。"
                            },
                        )
                    }
                    CheckRow(
                        checked = backupChecked,
                        label = "我确认已拿好助记词备份，了解重置后无法撤销",
                        enabled = enabled,
                        onCheckedChange = { backupChecked = it },
                    )
                }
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
                    !view.waitingForTap && !view.removed -> "移开卡片"
                    else -> "贴回同一张卡"
                }
                if (view.waitingForTap) {
                    TapWaiting(resetTapMessage(nfc), title = action,
                        instruction = "将刚才识别的同一张卡贴近手机背面，保持不动。", placement = placement,
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = action, placement = placement, instruction = when {
                        state.busy -> "正在重置卡片。"
                        !view.removed -> ""
                        else -> "点击下方继续，再贴回同一张卡。"
                    })
                }
                if (view.totalSteps > 1) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            repeat(view.totalSteps) { idx ->
                                Box(
                                    Modifier.size(10.dp).clip(CircleShape)
                                        .background(if (idx < view.rounds) DeepInk else Line),
                                )
                            }
                        }
                        Tiny("已完成 ${view.rounds} / ${view.totalSteps} 次", center = true)
                    }
                }
            }
            CardResetStage.VERIFY -> {
                if (view.waitingForTap || state.busy) {
                    TapWaiting(resetTapMessage(nfc), title = if (state.busy) "正在读取状态" else "贴回同一张卡",
                        instruction = "仅检查状态。",
                        placement = if (state.busy) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = state.foreground && !state.endConfirmation)
                } else if (!view.removed) {
                    TapWaiting("", title = "移开卡片", placement = CardTapPlacement.AWAY,
                        instruction = "移开后贴回同一张卡，仅检查状态。")
                } else {
                    TapWaiting("", title = "", placement = CardTapPlacement.READY,
                        instruction = "贴回同一张卡，仅检查状态。")
                }
                if (view.outcome == CardResetOutcome.RESULT_UNKNOWN) {
                    HintCard("重置结果未知，请保留备份。", kind = HintKind.DANGER)
                }
            }
            CardResetStage.RESULT -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigMark(Mark.OK)
                    CardActionTitle(if (view.alreadyBlank) "卡片原本未设置" else "卡片已重置", center = true)
                    CardInstruction(if (view.alreadyBlank) "卡片原本已是未设置状态，本次没有执行重置。"
                        else "卡片已恢复为未设置状态。", center = true)
                    if (keycard) {
                        Tiny("卡片身份信息仍保留。返回卡片工具后可重新设置 PIN，再创建或导入钱包。", center = true)
                    } else {
                        Tiny("可以重新设置 PIN，再创建或导入备份。", center = true)
                    }
                    Tiny("只核对卡片返回状态，不代表硬件已物理擦除。", center = true)
                }
            }
            CardResetStage.STOPPED -> {
                BigMark(Mark.ALERT)
                HintCard(cardResetOutcomeMessage(view.outcome), kind = HintKind.WARNING)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
