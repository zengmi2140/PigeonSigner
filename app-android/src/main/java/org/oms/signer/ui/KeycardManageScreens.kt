package org.oms.signer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardManageStage
import org.oms.signer.session.SessionController

private fun manageTapMessage(nfc: NfcReaderState): String = when (nfc.status) {
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭，请开启后重新开始。"
    NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是受支持的卡片。"
    NfcReaderStatus.CONNECTION_FAILED -> "连接失败，请移开卡片后重试。"
    NfcReaderStatus.CONNECTING -> "已发现卡片，正在连接。"
    NfcReaderStatus.CONNECTED -> "正在读取卡片状态。"
    NfcReaderStatus.IDLE, NfcReaderStatus.SCANNING -> ""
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
    Page(spacing = 12.dp, centerBody = view.stage == KeycardManageStage.IDENTIFY || (view.stage == KeycardManageStage.STATE && card == null) || view.stage == KeycardManageStage.STOPPED, foot = {
        when (view.stage) {
            KeycardManageStage.IDENTIFY -> {
                if (!view.waitingForTap) {
                    Primary("贴卡识别", enabled = enabled, onClick = flow::waitForTap)
                }
                Quiet("返回卡片工具", enabled = !state.busy, onClick = session::leaveKeycardManage)
            }
            KeycardManageStage.STATE -> {
                if (state.keycardResetIntent) {
                    if (card?.hasIdentity == true) {
                        if (view.pendingReset) {
                            Primary("贴卡只读核查", enabled = enabled && !view.waitingForTap,
                                onClick = flow::verifyPendingReset)
                        } else if (card.factoryReset) {
                            Primary("确认重置卡片", enabled = enabled, onClick = session::manageKeycardReset)
                        }
                    }
                    Quiet("返回卡片工具", enabled = !state.busy && !view.waitingForTap, onClick = session::leaveKeycardManage)
                    return@Page
                }
                if (card?.hasIdentity == false) {
                    Primary("写入卡片身份", enabled = enabled, onClick = session::manageKeycardInitializeIdentity)
                }
                if (card?.hasIdentity == true) {
                    if (view.pendingReset) {
                        Primary("贴卡只读核查", enabled = enabled && !view.waitingForTap,
                            onClick = flow::verifyPendingReset)
                    } else {
                        when {
                            !card.pinSet -> Primary("设置 PIN / PUK", enabled = enabled,
                                onClick = session::manageKeycardCredentials)
                            !card.hasWallet -> Primary("创建或导入钱包", enabled = enabled,
                                onClick = { session.manageKeycardWallet(words) })
                            else -> Primary("使用已有钱包", enabled = enabled,
                                onClick = session::manageKeycardUseWallet)
                        }
                    }
                }
                Quiet("返回卡片工具", enabled = !state.busy && !view.waitingForTap, onClick = session::leaveKeycardManage)
            }
            KeycardManageStage.STOPPED -> Primary("返回卡片工具", enabled = !state.busy,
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
                    TapWaiting("", title = "贴卡识别", placement = CardTapPlacement.READY, animate = false,
                        instruction = "先读取卡片状态；不输入 PIN，也不修改卡片。")
                }
                if (nfc.availability != NfcAvailability.ENABLED) {
                    org.oms.signer.session.cardEntryMessage(nfc.availability, null)?.let {
                        HintCard(it, kind = HintKind.WARNING)
                    }
                }
            }
            KeycardManageStage.STATE -> {
                if (card == null) {
                    HeroBadge(IconKind.WARNING, HintKind.DANGER)
                    CardInstruction("没有读到卡片状态。", center = true)
                } else {
                    val step = when {
                        !card.hasIdentity -> 1
                        view.pendingReset || !card.pinSet -> 2
                        else -> 3
                    }
                    KeycardSetupStepHint(step)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when {
                            view.pendingReset && card.hasIdentity -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = "身份 ${identityHint(card.identityPublicKey)}",
                                    rows = listOf(
                                        Triple("上次重置", "结果未知", HintKind.DANGER),
                                        Triple("当前操作", "待只读核查", HintKind.WARNING),
                                    ),
                                )
                                HintCard("上次重置卡片中途中断，请先贴回同一张卡只读核查状态。", kind = HintKind.DANGER)
                            }
                            !card.hasIdentity -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = "空白卡 · 无身份信息",
                                    rows = listOf(
                                        Triple("卡片身份", "未写入", HintKind.WARNING),
                                        Triple("PIN", "未设置", null),
                                        Triple("钱包", "未创建", null),
                                    ),
                                )
                            }
                            else -> {
                                CardIdentityStatusCard(
                                    name = "Keycard 4.0",
                                    subtitle = "身份 ${identityHint(card.identityPublicKey)}",
                                    rows = listOf(
                                        Triple("卡片身份", "已写入", HintKind.SUCCESS),
                                        Triple("PIN", if (card.pinSet) "已设置" else "未设置", if (card.pinSet) HintKind.SUCCESS else null),
                                        Triple("钱包", if (card.hasWallet) "已有" else "未创建", if (card.hasWallet) HintKind.SUCCESS else null),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            KeycardManageStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title("本次识别已停止", center = true)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}

/** Six bytes of SHA-256 over the public key, only to tell two cards apart on screen. */
internal fun identityHint(key: ByteArray): String {
    if (key.size != 33) return "—"
    return java.security.MessageDigest.getInstance("SHA-256").digest(key).take(6)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
