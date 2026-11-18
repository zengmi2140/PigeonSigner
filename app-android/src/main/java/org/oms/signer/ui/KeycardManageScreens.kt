package org.oms.signer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardManageStage
import org.oms.signer.session.KeycardManageView
import org.oms.signer.session.SessionController

private fun manageTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭，请开启后重新开始。"
    NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是受支持的卡片。"
    NfcReaderStatus.CONNECTION_FAILED -> "连接失败，请移开卡片后重试。"
    NfcReaderStatus.CONNECTING -> "已发现卡片，正在连接。"
    NfcReaderStatus.CONNECTED -> "正在读取卡片状态。"
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> "等待卡片。"
}

internal fun keycardManagePageTitle(view: KeycardManageView?): String? = view?.let {
    when {
        it.stage == KeycardManageStage.IDENTIFY -> "识别卡片"
        it.card?.hasIdentity == false -> "未发现卡片身份"
        it.card != null -> "卡片状态"
        else -> "管理卡片"
    }
}

@Composable internal fun KeycardManageScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String>,
) {
    val flow = session.keycardManage
    val view = state.keycardManage ?: return
    val card = view.card
    val enabled = !state.busy && state.foreground && nfc.availability == NfcAvailability.ENABLED
    Page(spacing = 12.dp, centerBody = view.stage == KeycardManageStage.IDENTIFY, foot = {
        when (view.stage) {
            KeycardManageStage.IDENTIFY -> Primary(
                if (view.waitingForTap) "等待贴卡" else "贴卡识别",
                enabled = enabled && !view.waitingForTap,
                onClick = flow::waitForTap,
            )
            KeycardManageStage.STATE -> {
                if (state.keycardResetIntent) {
                    if (card?.hasIdentity == true) {
                        if (view.pendingReset) {
                            Primary("贴卡只读核查", enabled = enabled && !view.waitingForTap,
                                onClick = flow::verifyPendingReset)
                        } else if (card.factoryReset) {
                            Primary("确认恢复出厂", enabled = enabled, onClick = session::manageKeycardReset)
                        }
                    }
                    Ghost("返回卡片操作", enabled = enabled && !view.waitingForTap, onClick = session::leaveKeycardManage)
                    return@Page
                }
                if (card?.hasIdentity == false) {
                    Primary("初始化身份", enabled = enabled, onClick = session::manageKeycardInitializeIdentity)
                }
                if (card?.hasIdentity == true) {
                    if (view.pendingReset) {
                        Primary("贴卡只读核查", enabled = enabled && !view.waitingForTap,
                            onClick = flow::verifyPendingReset)
                    } else {
                        when {
                            !card.pinSet -> Primary("设置 PIN／PUK", enabled = enabled,
                                onClick = session::manageKeycardCredentials)
                            !card.hasWallet -> Primary("生成或导入钱包", enabled = enabled,
                                onClick = { session.manageKeycardWallet(words) })
                            else -> Primary("使用已有钱包", enabled = enabled,
                                onClick = session::manageKeycardUseWallet)
                        }
                    }
                }
                Ghost("返回卡片操作", enabled = enabled && !view.waitingForTap, onClick = session::leaveKeycardManage)
            }
            KeycardManageStage.STOPPED -> Primary("返回卡片操作", enabled = enabled,
                onClick = session::leaveKeycardManage)
        }
    }) {
        when (view.stage) {
            KeycardManageStage.IDENTIFY -> {
                if (view.waitingForTap) {
                    TapWaiting(manageTapMessage(nfc), title = "贴卡识别",
                        instruction = "先读取卡片状态；不输入 PIN，也不修改卡片。",
                        animate = state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = "贴卡识别", animate = false,
                        instruction = "只贴一张卡。这一步只读取状态。")
                }
                if (nfc.availability != NfcAvailability.ENABLED) {
                    org.oms.signer.session.cardEntryMessage(nfc.availability, null)?.let {
                        HintCard(it, fontSize = 16.sp)
                    }
                }
            }
            KeycardManageStage.STATE -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!state.keycardResetIntent && card != null && !card.hasWallet) {
                        val step = when {
                            !card.hasIdentity -> 1
                            !card.pinSet -> 2
                            else -> 3
                        }
                        KeycardSetupStepHint(step)
                    }
                    if (card == null) {
                        BigMark(Mark.ALERT)
                        CardInstruction("没有读到卡片状态。", center = true)
                    } else if (!card.hasIdentity) {
                        BigMark(Mark.ALERT)
                        CardInstruction("这张卡片还没有写入卡片识别码，暂时无法判断 PIN 和钱包状态。", center = true)
                        HintCard("请先点击下方「初始化身份」，为卡片生成专属卡片识别码，随后再设置 PIN 码和钱包。",
                            details = listOf("仅当这是一张全新的空白卡片、尚未写入过卡片识别信息时，才可以写入一次。"),
                            fontSize = 15.sp)
                    } else {
                        BigMark(Mark.OK)
                        CardInstruction("已识别的卡片", center = true)
                        Tiny("卡片识别码 ${identityHint(card.identityPublicKey)}，仅用于辨认实体卡", center = true)
                        Tiny("PIN 码：${if (card.pinSet) "已设置" else "未设置"}　钱包：${if (card.hasWallet) "已有" else "未创建"}", center = true)
                        Tiny("恢复出厂：${if (card.factoryReset) "支持" else "卡片声明不支持"}", center = true)
                        if (view.pendingReset) {
                            HintCard("上次恢复出厂的结果未知。请先贴同一张卡只读核查，再决定是否使用这张卡。",
                                kind = HintKind.DANGER, fontSize = 15.sp)
                        }
                    }
                }
            }
            KeycardManageStage.STOPPED -> {
                BigMark(Mark.ALERT)
                CardInstruction("本次识别已停止。", center = true)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER, fontSize = 16.sp) }
    }
}

/** Six bytes of SHA-256 over the public key, only to tell two cards apart on screen. */
internal fun identityHint(key: ByteArray): String {
    if (key.size != 33) return "—"
    return java.security.MessageDigest.getInstance("SHA-256").digest(key).take(6)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
