package org.oms.signer.ui

import androidx.compose.runtime.Composable
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.SessionController

@Composable internal fun KeycardSetupScreen(state: HostState, session: SessionController, nfc: NfcAvailability, @Suppress("UNUSED_PARAMETER") words: List<String> = emptyList()) {
    val view = state.keycardSetup ?: return
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    Page {
        if (view.stage !in setOf(KeycardSetupStage.STOPPED, KeycardSetupStage.PENDING)) {
            KeycardSetupStepHint(1)
        }
        when (view.stage) {
            KeycardSetupStage.WARNING -> {
                Title("写入卡片身份")
                Sub("适用于尚未写入身份信息的空白 Keycard，写入后不可更改。")
                HintCard("请在私密、无人旁观的离线环境贴卡一次写入。写入前无法确定卡里是否已有 PIN 或钱包，请确认卡片来源可信。", kind = HintKind.WARNING)
                Disclosure(
                    "了解详情",
                    listOf(
                        "身份私钥通过 NFC 明文发送，附近设备或冒充对端可能复制它，且写后核对不能发现复制。",
                        "请确认卡片物理来源与刷写环境可信。",
                    ),
                    dropdown = true,
                )
                Primary("我已了解，贴卡写入", enabled = enabled, onClick = session.keycardSetup::confirmWrite)
            }
            KeycardSetupStage.WAIT_WRITE -> {
                Title("贴卡写入身份")
                Sub("请贴同一张已确认来源与刷写环境的卡。身份最多写入一次，完成前请保持贴卡。")
            }
            KeycardSetupStage.PENDING -> {
                Title("核对上次写入")
                Sub("卡片可能已经被修改。只能只读核对，不会重新写入身份。")
                Primary("贴卡只读核对", enabled = enabled, onClick = session.keycardSetup::checkPending)
            }
            KeycardSetupStage.WAIT_RECOVERY -> {
                Title("贴卡只读核对")
                Sub("请贴上次写入的卡。只有证书与新握手均匹配，才可以记住这张卡。")
            }
            KeycardSetupStage.REVIEW -> {
                Title("确认记住卡片")
                if (view.oldSettings) {
                    HintCard("卡片报告已有 PIN 或钱包。新身份已经写入；此步骤没有修改旧设置。请确认这是你的卡，并用独立备份核对钱包。")
                } else {
                    Sub("身份已读回并通过新握手。")
                }
                Primary("确认记住这张卡", enabled = !state.busy) {
                    session.keycardSetup.confirmRegistration()
                }
            }
            KeycardSetupStage.SUCCESS -> {
                Title("已记住这张卡")
                Sub("卡片身份已保存到本机「我的卡片」。")
                Primary("完成", onClick = session::leaveKeycardSetup)
            }
            KeycardSetupStage.STOPPED -> Title("本次操作已停止")
        }
        view.notice?.let { HintCard(it) }
    }
}
