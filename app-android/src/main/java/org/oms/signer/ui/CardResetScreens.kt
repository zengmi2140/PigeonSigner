package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardResetOutcome
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.CardResetView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardResetOutcomeMessage

private fun resetTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭，请开启后重新开始。"
    NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是受支持的卡片。"
    NfcReaderStatus.CONNECTION_FAILED -> "连接失败，请移开卡片后重试。"
    NfcReaderStatus.CONNECTING -> "已发现卡片，正在连接。"
    NfcReaderStatus.CONNECTED -> "正在读取卡片状态。"
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> ""
}

internal fun cardResetPageTitle(view: CardResetView?): String? = when (view?.stage) {
    null -> null
    CardResetStage.CONFIRM -> "确认重置"
    else -> "重置卡片"
}

@Composable internal fun CardResetScreen(state: HostState, session: SessionController, nfc: NfcReaderState, words: List<String>) {
    val flow = session.cardReset
    val view = state.cardReset ?: return
    val keycard = view.model == CardModel.KEYCARD4
    val enabled = !state.busy && state.foreground
    var backupChecked by remember(view.stage, view.model) { mutableStateOf(false) }
    Page(spacing = 12.dp, centerBody = view.stage != CardResetStage.CONFIRM, foot = {
        when (view.stage) {
            CardResetStage.IDENTIFY -> Primary(
                if (view.waitingForTap) "等待贴卡" else "贴卡识别",
                enabled = enabled && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED,
                onClick = flow::waitForTap,
            )
            CardResetStage.CONFIRM -> DangerPrimary("开始重置卡片", enabled = enabled && backupChecked) {
                flow.setBackupConfirmed(true)
                flow.confirm()
            }
            CardResetStage.ROUNDS, CardResetStage.VERIFY -> {
                if (view.stage == CardResetStage.ROUNDS && !view.waitingForTap && !view.removed && !state.busy) {
                    // 0.12 physical removal step waits for card removal event; keep no distracting tap button unless ready.
                    Primary("等待移开卡片", enabled = false, onClick = {})
                } else {
                    Primary(
                        when {
                            view.waitingForTap -> "等待贴卡"
                            !view.removed -> "等待移开卡片"
                            view.stage == CardResetStage.VERIFY -> "贴卡检查结果"
                            view.totalSteps == 1 -> "贴卡重置"
                            else -> "继续第 ${view.rounds + 1} 次"
                        },
                        enabled = enabled && view.removed && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED,
                        onClick = flow::waitForTap,
                    )
                }
            }
            CardResetStage.RESULT -> {
                if (keycard) {
                    Primary("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
                } else {
                    if (!view.removed) Tiny("请先移开卡片，再进入初始化。", center = true)
                    Primary("初始化这张卡", enabled = enabled && view.removed) { session.initializeAfterReset(words) }
                    Quiet("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
                }
            }
            CardResetStage.STOPPED -> Primary("返回卡片工具", enabled = enabled, onClick = session::cancelCardReset)
        }
    }) {
        when (view.stage) {
            CardResetStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(
                        resetTapMessage(nfc),
                        title = "贴卡识别",
                        instruction = "先读取卡片状态；不清除内容，也不发送 PIN。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    TapWaiting(
                        "",
                        title = "贴卡识别",
                        placement = CardTapPlacement.READY,
                        animate = false,
                        instruction = if (view.targetLabel != null) {
                            "请将「${view.targetLabel}」贴在背面感应区。这一步仅核对身份与状态。"
                        } else {
                            "只贴一张卡。这一步仅读取状态。"
                        },
                    )
                }
                if (nfc.availability != NfcAvailability.ENABLED) cardEntryMessage(nfc.availability, view.model)?.let {
                    HintCard(it, kind = HintKind.WARNING)
                }
            }
            CardResetStage.CONFIRM -> {
                Title("确认重置卡片", center = true)
                view.targetLabel?.let { label ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        StatusBadge("目标卡片：$label", color = TextSecondary, backgroundColor = IconWellBg, icon = IconKind.CARD)
                    }
                }
                Sub(
                    when {
                        keycard -> "接下来需贴卡重置并只读核对结果，请使用刚才识别的同一张卡。"
                        view.model == CardModel.SATOCHIP_V0_12 -> "接下来需连续贴卡 5 次重置并核对状态，请使用刚才识别的同一张卡。"
                        else -> "接下来需贴卡重置并核对状态，请使用刚才识别的同一张卡。"
                    },
                    center = true,
                )
                HintCard(
                    if (keycard) "重置会清除卡内钱包密钥与 PIN / PUK，无法撤销。无可靠备份时，原钱包将无法恢复。"
                    else "重置会清除卡内钱包、PIN 与标签，无法撤销。恢复原钱包需助记词及原密码短语（如有）。",
                    kind = HintKind.DANGER,
                )
                if (keycard) {
                    Disclosure(
                        "重置后保留的内容",
                        listOf("卡片身份按设计会保留，结果以随后的只读核对为准。该型号重置命令不要求输入 PIN，此确认用于防止误操作。"),
                        dropdown = true,
                    )
                }
                CheckRow(
                    checked = backupChecked,
                    label = "我已备份助记词，了解重置无法撤销",
                    enabled = enabled,
                    onCheckedChange = { backupChecked = it },
                )
            }
            CardResetStage.ROUNDS -> {
                val awaitingRemoval = !view.waitingForTap && !view.removed && !state.busy
                val singleReset = view.totalSteps == 1
                if (awaitingRemoval) {
                    HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                    Title("请先将卡片移开手机", center = true)
                    val removalCopy = when {
                        singleReset -> "请先让卡片离开手机背面感应区，随后贴回同一张卡执行一次重置。"
                        view.rounds == 0 -> {
                            val totalText = if (view.totalSteps > 1) view.totalSteps else 5
                            "该型号须通过「拿开再贴回」完成 $totalText 次独立确认以防误触；请先让卡片离开背面感应区，准备第 1 次贴卡。"
                        }
                        else -> {
                            val totalText = if (view.totalSteps > 1) view.totalSteps else 5
                            "已完成第 ${view.rounds} 次（共 $totalText 次）。请先让卡片离开背面感应区，再继续下一次贴卡。"
                        }
                    }
                    Sub(removalCopy, center = true)
                } else {
                    val placement = when {
                        view.waitingForTap -> CardTapPlacement.APPROACH
                        state.busy -> CardTapPlacement.ATTACHED
                        else -> CardTapPlacement.READY
                    }
                    val tapTitle = when {
                        state.busy -> "正在重置卡片"
                        singleReset -> "贴卡重置"
                        else -> "贴回同一张卡"
                    }
                    val tapInstruction = when {
                        state.busy -> "完成前请勿移开。"
                        singleReset -> "请将刚才识别的卡片贴在手机背面感应区，完成前请勿移开。"
                        else -> "贴在手机背面感应区，提示移开前请勿拿开。"
                    }
                    TapWaiting(
                        if (view.waitingForTap) resetTapMessage(nfc) else "",
                        title = tapTitle,
                        instruction = tapInstruction,
                        placement = placement,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                }
                if (view.totalSteps > 1) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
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
                    TapWaiting(
                        resetTapMessage(nfc),
                        title = if (state.busy) "正在读取状态" else "贴回同一张卡",
                        instruction = "仅只读检查重置结果。",
                        placement = if (state.busy) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else if (!view.removed) {
                    HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                    Title("请先将卡片移开手机", center = true)
                    Sub("请先移开卡片，随后贴回同一张卡仅检查重置结果。", center = true)
                } else {
                    TapWaiting(
                        "",
                        title = "贴卡检查结果",
                        placement = CardTapPlacement.READY,
                        instruction = "请将刚才识别的同一张卡贴回背面感应区，仅检查状态。",
                    )
                }
                if (view.outcome == CardResetOutcome.RESULT_UNKNOWN) {
                    HintCard("重置结果未知，请保留助记词备份。", kind = HintKind.DANGER)
                }
            }
            CardResetStage.RESULT -> {
                if (view.alreadyBlank) {
                    HeroBadge(IconKind.INFO, HintKind.NEUTRAL)
                    Title("卡片原本未设置", center = true)
                    Sub("卡片原本已是未设置状态，本次未执行重置。", center = true)
                } else {
                    HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                    Title("卡片已重置", center = true)
                    Sub(
                        if (keycard) {
                            "卡片已恢复为未设置状态，卡片身份仍保留。返回卡片工具后可重新设置 PIN 并创建或导入钱包。"
                        } else {
                            "卡片已恢复为未设置状态，可重新设置 PIN 并创建或导入钱包。仅核对卡片返回状态，不代表硬件已物理擦除。"
                        },
                        center = true,
                    )
                }
            }
            CardResetStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title("重置结果未知", center = true)
                Sub(
                    if (view.outcome == CardResetOutcome.NOT_SENT) {
                        cardResetOutcomeMessage(view.outcome)
                    } else {
                        "重置中途连接中断，暂不确定卡内数据是否已清空。请保留原助记词备份，稍后重新贴卡识别状态；如未清空可重新发起重置。"
                    },
                    center = true,
                )
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
