package org.oms.signer.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.SessionController

@Composable internal fun KeycardSetupScreen(state: HostState, session: SessionController, nfc: NfcAvailability, @Suppress("UNUSED_PARAMETER") words: List<String> = emptyList()) {
    val view = state.keycardSetup ?: return
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    val centerStages = setOf(
        KeycardSetupStage.WAIT_WRITE,
        KeycardSetupStage.PENDING,
        KeycardSetupStage.WAIT_RECOVERY,
        KeycardSetupStage.SUCCESS,
        KeycardSetupStage.STOPPED,
    )
    Page(
        spacing = 12.dp,
        centerBody = view.stage in centerStages,
        head = if (view.stage in centerStages && view.stage != KeycardSetupStage.STOPPED) ({ KeycardSetupStepHint(1) }) else null,
        foot = {
            when (view.stage) {
                KeycardSetupStage.WARNING -> Primary("贴卡写入", enabled = enabled, onClick = session.keycardSetup::confirmWrite)
                KeycardSetupStage.PENDING -> Primary("贴卡只读核对", enabled = enabled, onClick = session.keycardSetup::checkPending)
                KeycardSetupStage.REVIEW -> Primary("确认记住这张卡", enabled = !state.busy) {
                    session.keycardSetup.confirmRegistration()
                }
                KeycardSetupStage.SUCCESS -> Primary("继续设置 PIN / PUK", onClick = session::leaveKeycardSetup)
                else -> Unit
            }
        },
    ) {
        if (view.stage !in centerStages && view.stage != KeycardSetupStage.STOPPED) {
            KeycardSetupStepHint(1)
        }
        when (view.stage) {
            KeycardSetupStage.WARNING -> {
                Title("写入卡片身份", center = true)
                Sub("为这张空白 Keycard 写入不可更改的身份信息，请在无人旁观的私密离线环境贴卡完成。", center = true)
                Disclosure(
                    "关于身份私钥传输",
                    listOf(
                        "身份私钥在首次写入时经 NFC 明文发送，请确认卡片物理来源与操作环境可信。",
                        "写入前无法确定卡里是否已有 PIN 或钱包，写后核对无法发现明文被窃听。",
                    ),
                    dropdown = true,
                )
            }
            KeycardSetupStage.WAIT_WRITE -> TapWaiting(
                message = "",
                title = "贴卡写入身份",
                instruction = "贴在手机背面感应区，完成前请勿移开。",
                animate = state.foreground && !state.endConfirmation,
            )
            KeycardSetupStage.PENDING -> {
                HeroBadge(IconKind.WARNING, HintKind.WARNING)
                Title("核对上次写入", center = true)
                Sub("写入途中连接中断，请贴回同一张卡只读核对状态，不会重复写入身份。", center = true)
            }
            KeycardSetupStage.WAIT_RECOVERY -> TapWaiting(
                message = "",
                title = "核对上次写入",
                instruction = "写入途中连接中断，请贴回同一张卡只读核对状态，不会重复写入身份。",
                animate = state.foreground && !state.endConfirmation,
            )
            KeycardSetupStage.REVIEW -> {
                Title("确认记住卡片", center = true)
                if (view.oldSettings) {
                    HintCard("卡片报告已有 PIN 或钱包。新身份已写入且未改动原有设置，请确认这是你的卡片。", kind = HintKind.WARNING)
                } else {
                    Sub("身份已写入并通过握手验证，确认后保存到「我的卡片」。", center = true)
                }
                CardIdentityStatusCard(
                    name = "Keycard 4.0",
                    rows = listOf(
                        Triple("卡片身份", "已写入", HintKind.SUCCESS),
                        Triple("握手验证", "通过", HintKind.SUCCESS),
                        Triple("本机记录", "确认后保存", null),
                    ),
                )
            }
            KeycardSetupStage.SUCCESS -> {
                HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title("已记住这张卡", center = true)
                Sub("卡片身份已保存到本机「我的卡片」。", center = true)
            }
            KeycardSetupStage.STOPPED -> {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title("本次操作已停止", center = true)
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
