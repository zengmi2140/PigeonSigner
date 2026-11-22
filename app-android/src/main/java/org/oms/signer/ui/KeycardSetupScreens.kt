package org.oms.signer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.qr.QrPlayer
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.SessionController
import org.oms.signer.session.normalizeCardLabel

@Composable internal fun KeycardSetupScreen(state: HostState, session: SessionController, nfc: NfcAvailability, words: List<String> = emptyList()) {
    val view = state.keycardSetup ?: return
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    Page {
        if (view.stage !in setOf(KeycardSetupStage.STOPPED, KeycardSetupStage.PENDING)) {
            KeycardSetupStepHint(1)
        }
        when (view.stage) {
            KeycardSetupStage.WARNING -> {
                Title("设置卡片识别码")
                Sub("适用于尚未写入识别信息的自刷 Keycard。写入后不可更改。")
                HintCard("请在私密、无人旁观的离线环境贴卡一次写入。身份私钥通过 NFC 明文发送，附近设备或冒充对端可能复制它，且写后核对不能发现复制。")
                HintCard("写入前无法确定卡里是否已有 PIN 或钱包。请确认卡片物理来源与刷写环境可信。")
                Primary("我已了解风险，继续", enabled = enabled, onClick = session.keycardSetup::confirmWrite)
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
                Sub("请贴上次写入的卡。只有证书与新握手均匹配，才可以登记。")
            }
            KeycardSetupStage.REVIEW -> {
                val defaultLabel = remember { session.nextDefaultCardLabel(CardModel.KEYCARD4) }
                var cardLabel by remember(defaultLabel) { mutableStateOf(defaultLabel) }
                Title("确认登记卡片")
                if (view.oldSettings) {
                    HintCard("卡片报告已有 PIN 或钱包。新身份已经写入；此步骤没有修改旧设置。请确认这是你的卡，并用独立备份核对钱包。")
                } else {
                    Sub("身份已读回并通过新握手。确认卡片名称并验证设备锁屏凭据后登记。")
                }
                CardLabelField(
                    value = cardLabel,
                    onValueChange = { cardLabel = it },
                    enabled = !state.busy,
                    placeholder = defaultLabel,
                )
                Primary("验证设备锁屏并登记卡片", enabled = !state.busy && normalizeCardLabel(cardLabel) != null) {
                    session.keycardSetup.confirmRegistration(cardLabel)
                }
            }
            KeycardSetupStage.SUCCESS -> {
                Title("备份卡片身份")
                Sub("登记已保存。这是公开身份，不含 PIN 或钱包。请通过独立可信渠道保存。")
                view.backupText?.let { text ->
                    var failed by remember(text) { mutableStateOf(false) }
                    if (failed) HintCard("无法生成二维码。可返回首页后，从已登记卡片的详情中导出备份。")
                    else QrPlayer("", null, text, 0, false, onFrame = {}, onFailure = { failed = true }, description = "卡片身份备份二维码")
                }
                if (state.enrollingWallet && !view.oldSettings) {
                    Primary("继续设置 PIN 并创建钱包", enabled = enabled) { session.continueKeycardEnrollment(words) }
                    Ghost("结束会话", onClick = session::leaveKeycardSetup)
                } else Primary("结束会话", onClick = session::leaveKeycardSetup)
            }
            KeycardSetupStage.STOPPED -> Title("本次操作已停止")
        }
        view.notice?.let { HintCard(it) }
    }
}
