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
import kotlinx.coroutines.delay
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.pinInputBufferFor
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardFirstTapDetails
import org.oms.signer.session.cardFirstTapSummary
import org.oms.signer.session.cardIdentityFingerprintFromHex
import org.oms.signer.session.cardLockedTapDetails
import org.oms.signer.session.cardLockedTapSummary
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.keycardIdentityMessage
import org.oms.signer.session.satochipIdentityMessage
import org.oms.signer.session.satochipProbeTapDetails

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

@Composable internal fun KeycardIdentityScreen(state: HostState, session: SessionController, nfc: NfcReaderState) {
    val model = session.selectedCardModel
    val keycard = model == CardModel.KEYCARD4
    val keycardStatus = state.keycardIdentityStatus
    val satochipStatus = state.satochipIdentityStatus
    val verifyOnly = state.keycardVerifyOnly
    val registered = if (keycard) keycardStatus == KeycardIdentityStatus.REGISTERED else satochipStatus == SatochipIdentityStatus.REGISTERED
    val canConfirm = !verifyOnly && registered && !state.keycardRecovering
    val satochip012Unregistered = !keycard && !verifyOnly && !state.keycardRecovering &&
        satochipStatus == SatochipIdentityStatus.UNREGISTERED_V0_12
    val canScanBackup = !keycard && !verifyOnly && !state.keycardRecovering &&
        satochipStatus in setOf(SatochipIdentityStatus.UNREGISTERED_V0_16, SatochipIdentityStatus.UNREGISTERED_V0_12)
    Page(centerBody = state.cardWaitingForTap, foot = {
        if (canConfirm) {
            Primary("继续选择账户", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                onClick = session::confirmCardIdentity)
        }
        if (!verifyOnly && state.keycardCanAcceptRisk) {
            Primary("接受风险并选择账户", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                onClick = session::acceptUnknownCardRisk)
        }
        if (satochip012Unregistered) {
            Primary("从 PIGEON-SC1 备份导入登记", enabled = !state.busy, onClick = session::scanBackupFromProbe)
            Ghost("高风险：确认在安全环境，直接输入 PIN 试探", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                onClick = session::acceptUnregisteredSatochip012Fallback)
        } else if (canScanBackup) {
            Ghost("扫描 PIGEON-SC1 备份导入", enabled = !state.busy, onClick = session::scanBackupFromProbe)
        }
        Ghost(if (!verifyOnly && (state.cardWaitingForTap || canConfirm || state.keycardCanAcceptRisk || satochip012Unregistered)) "取消" else "返回",
            onClick = session::cancelCardIdentityFlow)
    }) {
        if (state.cardWaitingForTap) {
            val prompt = when {
                state.keycardRecovering -> "核对备份中的完整公钥，不会读取或发送 PIN。"
                keycard -> "这次贴卡只核验卡片身份，不会读取或发送 PIN。"
                else -> "这次贴卡只识别卡片版本并核对身份，不会读取或发送 PIN。"
            }
            TapWaiting(prompt, title = "首次贴卡",
                animate = state.foreground && !state.endConfirmation)
            if (!keycard && !state.keycardRecovering && !verifyOnly) {
                HintCard("零 PIN 身份探测", details = satochipProbeTapDetails(), fontSize = 15.sp)
            }
        } else {
            Title(if (verifyOnly) "卡片身份核验" else if (keycard) "Keycard 身份核验" else "Satochip 身份核验")
            if (!keycard && !state.keycardRecovering && (satochipStatus != null || verifyOnly)) {
                cardProtocolLabel(model)?.let { Tiny("识别版本：$it") }
            }
            if (keycard) {
                val issuer = when (keycardStatus) {
                    KeycardIdentityStatus.TEST_CERTIFICATE -> "证书匹配测试签发者。"
                    KeycardIdentityStatus.UNKNOWN_ISSUER -> "签发者未经本机验证。"
                    else -> null
                }
                Sub(state.cardMessage ?: (if (verifyOnly) issuer else keycardStatus?.let(::keycardIdentityMessage))
                    ?: "本次未取得可验证的卡片身份。")
            } else {
                Sub(state.cardMessage ?: satochipStatus?.let(::satochipIdentityMessage) ?: "本次未取得可验证的卡片身份。")
            }
            if (verifyOnly || (!keycard && satochipStatus == SatochipIdentityStatus.UNREGISTERED_V0_16)) {
                state.keycardVerifiedKey?.let { key ->
                    Tiny("完整身份公钥")
                    Tiny(key.chunked(22).joinToString("\n"), mono = true)
                }
            }
            state.keycardMatchedRecord?.let { record ->
                Tiny("卡片标识 ${record.fingerprint}，登记来源：${record.sourceLabel()}。身份标识不同于钱包指纹。")
            }
            if (verifyOnly) {
                Tiny("只读核验：不会读取或发送 PIN，也不会修改卡片。")
            } else if (canConfirm) {
                Tiny("请先移开卡片，选择账户后再输入 PIN 并贴回同一张卡。")
            }
            if (!verifyOnly && state.keycardCanAcceptRisk) {
                HintCard("如果这张卡是冒充的，对方可能读到 PIN，或提供由对方控制的钱包。", kind = HintKind.DANGER)
                Sub(if (keycard) "仅临时读取卡内已有钱包（不会自动登记，也不会在本会话保留 PIN）；进入下一页核对指纹与 xpub 无误后，再决定是否登记到本机。"
                    else "尚未启用官方 CA 验证；自刷卡如无备份，请先核对钱包再决定是否登记到本机。本会话未登记时不保留 PIN。")
                Tiny("请先移开卡片，选择账户后再输入 PIN 并贴回同一张卡。")
            } else if (!verifyOnly && satochip012Unregistered) {
                HintCard("按 Satochip 0.12 协议限制，发送 PIN 前无法得知 Authentikey。若存在中继/假卡，输入 PIN 可能直接暴露 PIN 或误信假钱包。",
                    kind = HintKind.DANGER)
                Sub("仅推荐先从独立可信 PIGEON-SC1 备份导入登记；只有确认处于绝对安全环境且没有备份时才使用 PIN 试探。手机不会自动登记，也不会在贴卡间保留 PIN。")
            } else if (keycard && !verifyOnly && (keycardStatus == KeycardIdentityStatus.TEST_CERTIFICATE || keycardStatus == KeycardIdentityStatus.UNKNOWN_ISSUER)) {
                Tiny("卡片须已设置 PIN 且有已有钱包，才能在本次会话使用。")
            }
        }
    }
}

@Composable internal fun CardTapScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    firstUse: Boolean,
) {
    val model = session.selectedCardModel
    LaunchedEffect(model, state.keycardPinAllowed, state.satochipFirstUseFallback) {
        if (firstUse && state.keycardPinAllowed && !state.satochipFirstUseFallback) {
            while (true) {
                session.checkCardProbeConfirmation()
                delay(1000)
            }
        }
    }
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    val tapMessage = state.cardMessage ?: if (!nfcReady) cardEntryMessage(nfcState.availability, model) ?: "" else cardNfcMessage(nfcState.status)
    val accountChange = state.cardMode && state.cardTargetAccount != null
    val details = if (firstUse) cardFirstTapDetails(model)
        else cardLockedTapDetails(model, accountChange, state.cardMode)
    val summary = if (firstUse) cardFirstTapSummary(model) else cardLockedTapSummary(model)
    @Composable fun ColumnScope.Context() {
        if (accountChange) Sub("切换到 ${networkName(state.homeNetwork)} · 账户 ${state.cardTargetAccount}，需要重新贴卡。")
        state.cardMessage?.let { Sub(it) }
        if (!nfcReady) cardEntryMessage(nfcState.availability, model)?.let { Sub(it) }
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
                if (!firstUse && !state.cardMode && model != CardModel.KEYCARD4)
                    Quiet("重新选择账户", enabled = !state.busy, onClick = session::reselectCardAccount)
                HintCard(summary, details = details,
                    kind = if (firstUse && model == CardModel.SATOCHIP_V0_12 && state.satochipFirstUseFallback) HintKind.DANGER else HintKind.INFO, fontSize = 16.sp)
            },
            waiting = {
                TapWaiting(tapMessage, title = if (firstUse && state.satochipFirstUseFallback) "贴卡验证" else "重新贴卡",
                    instruction = when {
                        model == CardModel.KEYCARD4 -> "贴回同一张 Keycard，保持不动。手机会再次核对卡片公钥。"
                        firstUse && !state.satochipFirstUseFallback -> "贴回刚才核对过的同一张 Satochip，保持不动。手机会再次核对卡片公钥。"
                        firstUse -> "贴回刚才识别的卡片，保持不动。"
                        else -> "贴回本会话已核对的同一张卡。"
                    },
                    animate = state.foreground && !state.endConfirmation)
            },
        )
    }
}

@Composable internal fun CardFingerprintScreen(state: HostState, session: SessionController) {
    val reference = state.cardWalletReference
    val unknown = reference?.unknownIdentity == true
    Page(foot = {
        Primary(if (!unknown) "一致，建立钱包" else "继续使用此钱包",
            enabled = !state.busy, onClick = session::confirmCardWalletFingerprint)
        if (state.canRegisterCardOnFingerprint && !state.cardRegisteredNotice) {
            Ghost("确认指纹无误，登记为本机可信卡", enabled = !state.busy,
                onClick = session::registerCurrentCardIdentity)
            state.cardIdentityKey?.let(::cardIdentityFingerprintFromHex)?.let { id ->
                Tiny("将把卡片标识 $id 记入本机（不同于上方钱包主指纹）", center = true)
            }
        }
        Quiet("取消", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
    }) {
        when {
            !unknown -> Sub("请与备份记录或桌面钱包中的主指纹及账户资料核对。")
            reference.firstReceiveAddress == null -> Sub("请核对 Sparrow 中相同网络及派生路径的本方账户 xpub。如不一致，请取消。")
            else -> Sub("请核对 Sparrow 中相同网络及派生路径的账户 xpub，或独立保存的第 0 个收款地址。如不一致，请取消。")
        }
        Spacer(Modifier.height(24.dp))
        Fingerprint(state.cardFingerprintPreview ?: "")
        SubtleCard {
            KeyValue("网络", networkName(state.homeNetwork), mono = false)
            KeyValue("账户", (state.cardTargetAccount ?: 0u).toString(), mono = false)
            reference?.let {
                KeyValue("派生路径", it.path)
                KeyValue("账户 xpub", it.xpub)
                if (unknown) {
                    it.firstReceiveAddress?.let { address -> KeyValue("收款地址 0", address) }
                }
            }
        }
        if (state.cardRegisteredNotice) {
            val nextHint = if (session.selectedCardModel == CardModel.KEYCARD4) {
                "已将该 Keycard 登记为本机可信卡（来源：首次核对确认）。下次起可自动匹配身份；跨手机备份请到「身份管理」导出。"
            } else {
                "已将该 Satochip 登记为本机可信卡（来源：首次核对确认）。下次起可先零 PIN 核验身份；跨手机备份请到「身份管理」导出。"
            }
            HintCard(nextHint, kind = HintKind.INFO)
        }
        state.cardMessage?.let { HintCard(it, kind = HintKind.DANGER) }
        if (!unknown) Tiny("账户已读取，可以移开卡片。确认主指纹与账户资料一致后进入钱包。", center = true)
        else Tiny("可以移开卡片。没有独立参照也可继续，应用不会将此钱包标为已核验。", center = true)
    }
}
