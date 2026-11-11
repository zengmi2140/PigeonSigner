package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.pinInputBufferFor
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardTrustDisclosure

/**
 * PIN-only keypad. It never creates a text field, String value, or saveable secret state. After
 * submission the same composable shows the tap view, so the pending PIN is not cancelled by disposal.
 */
@Composable internal fun CardPinKeyboard(
    model: CardModel,
    registerCleanup: (() -> Unit) -> (() -> Unit),
    onSubmit: (ByteArray) -> Boolean,
    onCancel: () -> Unit,
    onDisposeCancel: () -> Unit = onCancel,
    submitEnabled: Boolean = true,
    title: String = "输入卡片 PIN",
    submitLabel: String = "确认并贴卡",
    notice: @Composable ColumnScope.() -> Unit = {},
    waiting: @Composable ColumnScope.() -> Unit = {},
    inputPrompt: @Composable ColumnScope.() -> Unit = {},
) {
    val input = remember(model) { pinInputBufferFor(model) }
    var length by remember { mutableStateOf(0) }
    var submitted by remember { mutableStateOf(false) }
    val latestDisposeCancel by rememberUpdatedState(onDisposeCancel)
    DisposableEffect(input) {
        val unregister = registerCleanup { input.clear() }
        onDispose {
            unregister()
            input.close()
            latestDisposeCancel()
        }
    }
    LaunchedEffect(submitEnabled) {
        if (!submitEnabled) {
            input.clear()
            length = 0
            submitted = false
        }
    }
    if (submitted) {
        Page(centerBody = true, foot = {
            Ghost("取消") {
                input.close()
                length = 0
                onCancel()
            }
        }, body = waiting)
        return
    }
    Page(foot = {
        inputPrompt()
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 14.dp).semantics(mergeDescendants = true) { contentDescription = "PIN 长度 $length 位" },
            horizontalArrangement = Arrangement.Center) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                repeat(if (length > 8) 2 else 1) { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(if (length <= 4) 20.dp else 12.dp, Alignment.CenterHorizontally)) {
                        repeat(if (length > 8) 8 else maxOf(length, 4)) { column ->
                            val index = row * 8 + column
                            Box(Modifier.size(12.dp).clip(CircleShape).background(if (index < length) Ink else PaperWhite)
                                .border(1.5.dp, Ink, CircleShape))
                        }
                    }
                }
            }
        }
        val digitsEnabled = submitEnabled && length < input.lengths.last
        for (row in listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (digit in row) PinKey(Modifier.weight(1f), digit.toString(), "数字键 $digit", digitsEnabled) {
                    if (input.appendDigit(digit)) length = input.length
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PinKey(Modifier.weight(1f), "清空", "清空 PIN", submitEnabled && length > 0, function = true) {
                input.clear()
                length = input.length
            }
            PinKey(Modifier.weight(1f), "0", "数字键 0", digitsEnabled) {
                if (input.appendDigit(0)) length = input.length
            }
            PinKey(Modifier.weight(1f), "⌫", "删除 PIN 末位", submitEnabled && length > 0, function = true) {
                input.backspace()
                length = input.length
            }
        }
        Primary(submitLabel, enabled = submitEnabled && length in input.lengths) {
            val bytes = input.takeValidatedBytes() ?: return@Primary
            length = input.length
            try {
                submitted = onSubmit(bytes)
            } finally {
                bytes.fill(0)
            }
        }
    }) {
        notice()
    }
}

@Composable private fun PinKey(modifier: Modifier, label: String, description: String, enabled: Boolean,
    function: Boolean = false, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 56.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(13.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Line),
        colors = ButtonDefaults.buttonColors(containerColor = PaperWhite, contentColor = if (function) Mid else Ink,
            disabledContainerColor = PaperWhite, disabledContentColor = Line)) {
        Text(label, fontSize = if (function) 14.sp else 22.sp)
    }
}

/** Placement animation never changes the actual NFC state. */
@Composable internal fun ColumnScope.TapWaiting(
    message: String,
    title: String = "贴卡",
    instruction: String = "将卡片贴近手机背面，保持不动。",
    placement: CardTapPlacement = CardTapPlacement.APPROACH,
    animate: Boolean = true,
) {
    if (title.isNotEmpty()) CardActionTitle(title, center = true)
    CardTapScene(placement, animate)
    if (instruction.isNotEmpty()) CardInstruction(instruction, center = true)
    if (message.isNotEmpty()) HintCard(message, kind = HintKind.INFO, fontSize = 16.sp)
}

private fun networkName(network: AppNetwork?) = if (network == AppNetwork.BITCOIN) "比特币主网" else "signet"

@Composable internal fun CardTapScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    firstUse: Boolean,
) {
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    val tapMessage = state.cardMessage ?: if (!nfcReady) cardEntryMessage(nfcState.availability) ?: "" else cardNfcMessage(nfcState.status)
    val accountChange = state.cardMode && state.cardTargetAccount != null
    val details = if (firstUse) listOf(
        "本会话首次贴卡时，Applet 必须先校验 PIN 才能读取卡片身份（Authentikey），所以 PIN 会在尚未确认对端身份的通道中发送。",
        "附近如有中继设备冒充卡片，可能读到这次 PIN，并在贴卡期间让真卡签署交易。请只在可信环境中贴卡。",
        "PIN 通过后，Rust 用卡片身份补验本次握手并锁定这张卡，同一贴卡继续读取钱包主密钥指纹。之后本会话只接受同一张卡，换卡需要结束会话。",
    ) + cardTrustDisclosure else listOfNotNull(
        "将用本会话首次贴卡时锁定的卡片身份验证新握手。身份不一致时，Rust 会在发送 PIN 前拒绝并关闭通道。",
        "本会话已锁定卡片身份，仅用于内部核验，不替代 BIP32 主密钥指纹。",
        if (accountChange) "旧交易已清除；授权成功且账户读取通过后才会切换钱包。"
        else if (state.cardMode) "core 会再次核对当前钱包账户与已确认的签名计划。每次签名尝试后通道都会关闭；中断后必须再次贴卡并明确选择续签。" else null,
    )
    val summary = if (firstUse) "首次输入 PIN 前，卡片身份尚未验证，存在 PIN 被截获的风险。请在可信环境中操作。" else "新的贴卡会先核对本会话锁定的卡片身份"
    @Composable fun ColumnScope.Context() {
        if (accountChange) Sub("切换到 ${networkName(state.homeNetwork)} · 账户 ${state.cardTargetAccount}，需要重新贴卡。")
        state.cardMessage?.let { Sub(it) }
        if (!nfcReady) cardEntryMessage(nfcState.availability)?.let { Sub(it) }
        else if (nfcState.status in setOf(NfcReaderStatus.UNSUPPORTED_TAG, NfcReaderStatus.CONNECTION_FAILED)) Sub(cardNfcMessage(nfcState.status))
    }
    if (!firstUse && state.cardMode && state.cardSessionPin) {
        if (state.cardWaitingForTap) {
            Page(centerBody = true, foot = { Ghost("取消", enabled = !state.busy, onClick = session::cancelCardIdentityFlow) }) {
                TapWaiting(tapMessage, title = if (state.busy) "保持贴合" else "重新贴卡",
                    instruction = "贴回本会话已核对的同一张卡。",
                    animate = state.foreground && !state.endConfirmation)
            }
        } else {
            Page(centerBody = true, foot = {
                Primary("贴卡继续", enabled = !state.busy && nfcReady, onClick = session::waitForCardWithSessionPin)
                HintCard(summary,
                    details = details + "本会话已验证过 PIN：Rust 先用锁定的卡片身份验证新握手，通过后才自动发送一次 PIN；卡片拒绝时会清除并改为手动输入。",
                    fontSize = 16.sp)
            }) {
                TapWaiting("", title = "重新贴卡", placement = CardTapPlacement.READY,
                    instruction = "贴回已核对的同一张卡；身份通过后再发送 PIN。")
                Tiny("本会话已验证 PIN，无需重新输入。", center = true)
                Context()
            }
        }
        return
    }
    key(state.cardPinRevision) {
        CardPinKeyboard(
            model = session.selectedCardModel,
            registerCleanup = session::registerSecretCleanup,
            onSubmit = session::submitCardPin,
            onCancel = session::cancelCardIdentityFlow,
            onDisposeCancel = session::cancelPendingCardPin,
            submitEnabled = nfcReady,
            notice = {
                Context()
                if (!firstUse && !state.cardMode) Quiet("重新选择账户", enabled = !state.busy, onClick = session::reselectCardAccount)
                HintCard(summary, details = details,
                    kind = if (firstUse) HintKind.DANGER else HintKind.INFO, fontSize = 16.sp)
            },
            waiting = {
                TapWaiting(tapMessage, title = if (firstUse) "贴卡验证" else "重新贴卡",
                    instruction = if (firstUse) "贴回刚才识别的卡片，保持不动。"
                    else "贴回本会话已核对的同一张卡。",
                    animate = state.foreground && !state.endConfirmation)
            },
        )
    }
}

@Composable internal fun CardFingerprintScreen(state: HostState, session: SessionController) {
    Page(foot = {
        Primary("一致，建立钱包", enabled = !state.busy, onClick = session::confirmCardWalletFingerprint)
        Quiet("取消", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
    }) {
        Sub("请与备份记录或桌面钱包中的指纹核对。")
        Spacer(Modifier.height(24.dp))
        Fingerprint(state.cardFingerprintPreview ?: "")
        SubtleCard {
            KeyValue("网络", networkName(state.homeNetwork), mono = false)
            KeyValue("账户", (state.cardTargetAccount ?: 0u).toString(), mono = false)
        }
        Tiny("账户已读取，可以移开卡片。确认指纹一致后进入钱包。", center = true)
    }
}
