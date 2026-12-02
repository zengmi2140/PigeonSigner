package org.oms.signer.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardFirstTapDetails
import org.oms.signer.session.cardFirstTapSummary
import org.oms.signer.session.cardLockedTapDetails
import org.oms.signer.session.cardLockedTapSummary
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.keycardIdentityMessage
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.pinInputBufferFor
import org.oms.signer.session.satochipIdentityMessage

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
    customRange: IntRange? = null,
    credentialLabel: String = "PIN",
    fixedSlots: Int? = null,
    targetCard: String? = null,
    revision: Int = 0,
    head: (@Composable ColumnScope.() -> Unit)? = null,
    notice: @Composable ColumnScope.() -> Unit = {},
    waiting: @Composable ColumnScope.() -> Unit = {},
    inputPrompt: @Composable ColumnScope.() -> Unit = {},
) {
    val input = remember(model, customRange, revision) {
        customRange?.let { org.oms.signer.session.credentialInputBuffer(it.first, it.last) }
            ?: pinInputBufferFor(model)
    }
    var length by remember(input) { mutableStateOf(0) }
    var submitted by remember(input) { mutableStateOf(false) }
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
        Page(centerBody = true, head = head, foot = {
            Quiet("取消") {
                input.close()
                length = 0
                onCancel()
            }
        }, body = waiting)
        return
    }
    Page(
        centerBody = targetCard != null,
        head = head,
        foot = {
            inputPrompt()
            if (targetCard == null) {
                val dotRows = pinDotRows(length, fixedSlots)
                val largeDots = dotRows.size == 1 && dotRows.single() <= 6
                Canvas(
                    Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp)
                        .height(if (dotRows.size == 1) 16.dp else 30.dp)
                        .semantics { contentDescription = "$credentialLabel 长度 $length 位" },
                ) {
                    val radius = (if (largeDots) 6.5.dp else 5.5.dp).toPx()
                    val gap = (if (largeDots) 14.dp else 10.dp).toPx()
                    var index = 0
                    dotRows.forEachIndexed { row, count ->
                        val start = center.x - (count - 1) * (2 * radius + gap) / 2
                        val y = if (dotRows.size == 1) center.y else (7 + row * 16).dp.toPx()
                        repeat(count) { column ->
                            val dot = Offset(start + column * (2 * radius + gap), y)
                            if (index++ < length) drawCircle(DeepInk, radius, dot)
                            else drawCircle(Line, radius - 0.75.dp.toPx(), dot, style = Stroke(1.5.dp.toPx()))
                        }
                    }
                }
            }
            val digitsEnabled = submitEnabled && length < input.lengths.last
            val editingEnabled = submitEnabled && length > 0
            val addDigit: (Int) -> Unit = { digit ->
                if (input.appendDigit(digit)) length = input.length
            }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                for (first in 1..7 step 3) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        for (digit in first until first + 3) {
                            KeyboardKey(Modifier.weight(1f), digit.toString(), "数字键 $digit", digitsEnabled) {
                                addDigit(digit)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    KeyboardKey(Modifier.weight(1f), "清空", "清空 $credentialLabel", editingEnabled, function = true) {
                        input.clear()
                        length = input.length
                    }
                    KeyboardKey(Modifier.weight(1f), "0", "数字键 0", digitsEnabled) { addDigit(0) }
                    KeyboardKey(Modifier.weight(1f), "⌫", "删除 $credentialLabel 末位", editingEnabled, function = true) {
                        input.backspace()
                        length = input.length
                    }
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
        },
    ) {
        if (targetCard != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                StatusBadge("目标卡片：$targetCard", color = TextSecondary, backgroundColor = IconWellBg)
            }
            CardActionTitle(title, center = true)
            val lengths = input.lengths
            val lengthHint = if (lengths.first == lengths.last) "${lengths.first}" else "${lengths.first}–${lengths.last}"
            CardInstruction("输入 $lengthHint 位数字，贴卡核对同卡后验证", center = true)
            val dotRows = pinDotRows(length, fixedSlots)
            val largeDots = dotRows.size == 1 && dotRows.single() <= 6
            Canvas(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
                    .height(if (dotRows.size == 1) 16.dp else 30.dp)
                    .semantics { contentDescription = "$credentialLabel 长度 $length 位" },
            ) {
                val radius = (if (largeDots) 6.5.dp else 5.5.dp).toPx()
                val gap = (if (largeDots) 14.dp else 10.dp).toPx()
                var index = 0
                dotRows.forEachIndexed { row, count ->
                    val start = center.x - (count - 1) * (2 * radius + gap) / 2
                    val y = if (dotRows.size == 1) center.y else (7 + row * 16).dp.toPx()
                    repeat(count) { column ->
                        val dot = Offset(start + column * (2 * radius + gap), y)
                        if (index++ < length) drawCircle(DeepInk, radius, dot)
                        else drawCircle(Line, radius - 0.75.dp.toPx(), dot, style = Stroke(1.5.dp.toPx()))
                    }
                }
            }
        }
        notice()
    }
}

/** Display grouping is independent of the Rust-provided submission range. */
internal fun pinDotRows(length: Int, fixedSlots: Int? = null): List<Int> {
    val slots = fixedSlots ?: maxOf(6, length)
    return if (slots <= 10) listOf(slots) else {
        val firstRow = (slots + 1) / 2
        listOf(firstRow, slots - firstRow)
    }
}

/** Placement animation never changes the actual NFC state. */
@Composable internal fun ColumnScope.TapWaiting(
    message: String,
    title: String = "贴卡",
    instruction: String = "把卡片贴在手机背面感应区，完成前请勿移开。",
    placement: CardTapPlacement = CardTapPlacement.APPROACH,
    animate: Boolean = true,
) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CardTapScene(placement, animate)
        if (title.isNotEmpty()) CardActionTitle(title, center = true)
        if (instruction.isNotEmpty()) CardInstruction(instruction, center = true)
        if (message.isNotEmpty()) HintCard(message, kind = HintKind.INFO)
    }
}

private fun networkName(network: AppNetwork?) = if (network == AppNetwork.BITCOIN) "比特币主网" else "Signet 测试网"

@Composable internal fun KeycardIdentityScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String> = emptyList(),
) {
    val blankGuide = state.cardSession.blankGuide
    if (blankGuide != null && !state.cardSession.verifyOnly) {
        val familyName = if (blankGuide.model == CardModel.KEYCARD4) "Keycard" else "Satochip"
        val stageSummary = when {
            blankGuide.model == CardModel.KEYCARD4 -> {
                val kc = blankGuide.keycardState
                when {
                    blankGuide.keycardPendingReset -> "存在上次重置卡片的待核查记录，请先贴卡只读核查。"
                    kc == null || !kc.hasIdentity -> "尚未写入卡片身份，需依次完成身份写入、PIN／PUK 与钱包设置。"
                    !kc.pinSet -> "已具备卡片身份，尚未设置 PIN／PUK 与钱包。"
                    else -> "已设置 PIN，尚未创建或导入钱包。"
                }
            }
            blankGuide.satochipState == org.oms.signer.bindings.CardInitCardState.NEEDS_SEED ->
                "已设置 PIN，尚未写入钱包助记词。"
            else -> "尚未设置 PIN 与钱包助记词。"
        }
        val canInitialize = state.accountSelection?.fixedAccount == null &&
            !session.hasImportedEnrollmentPolicy()
        Page(foot = {
            if (canInitialize) {
                Primary(
                    if (blankGuide.keycardPendingReset) "前往贴卡只读核查" else "开始初始化",
                    enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                ) { session.startInitFromBlankCard(words) }
            }
            Ghost(if (canInitialize) "取消" else "返回", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            val partiallyInitialized = blankGuide.keycardState?.hasIdentity == true ||
                blankGuide.satochipState == org.oms.signer.bindings.CardInitCardState.NEEDS_SEED
            Title(if (partiallyInitialized) "这张卡片尚未完成初始化" else "发现未初始化新卡", center = true)
            Sub(when {
                !canInitialize -> "这张 $familyName 卡还没有钱包。请返回，从添加钱包或卡片工具初始化。"
                state.enrollingWallet -> "检测到这是一张尚未初始化的 $familyName 新卡，是否立即初始化并创建钱包？"
                else -> "检测到这是一张尚未初始化的 $familyName 新卡，是否立即开始初始化？"
            })
            CardIdentityStatusCard(
                cardSessionLabel(blankGuide.model),
                rows = listOf(Triple("当前状态", when {
                    blankGuide.keycardPendingReset -> "待核查"
                    partiallyInitialized -> "待完成初始化"
                    else -> "空白新卡"
                }, if (blankGuide.keycardPendingReset) HintKind.WARNING else null)),
            )
            Sub(stageSummary, center = true)
            if (blankGuide.keycardPendingReset) {
                HintCard("上次重置卡片的结果未知，继续使用前须先贴同一张卡只读核查。", kind = HintKind.DANGER)
            } else {
                Tiny("本次只做了只读识别，未发送 PIN，也未修改卡片。", center = true)
            }
        }
        return
    }
    val selectedFamily = state.cardSession.selectedFamily
    val canChooseVersion = !state.savedProfile && !state.cardSession.verifyOnly &&
        (selectedFamily == null || state.enrollingWallet)
    if (state.cardSession.probeFailed && !state.cardSession.waitingForTap) {
        Page(foot = {
            Primary("重新贴卡", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                onClick = session::retryCardProbeTap)
            if (canChooseVersion) {
                Quiet("手动选择卡型 / 版本", enabled = !state.busy, onClick = session::showCardVersionFallback)
            }
            Ghost(if (selectedFamily == null) "取消" else "返回选择卡型", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
            Title("未能自动识别卡片", center = true)
            Sub(state.cardSession.message ?: "未检测到受支持的 Satochip 或 Keycard 芯片应用，请确认卡片放稳后重试。", center = true)
            if (canChooseVersion) {
                Tiny("如果自动识别持续失败，可点击下方「手动选择卡型 / 版本」指定协议继续。", center = true)
            }
        }
        return
    }
    val model = session.selectedCardModel
    val keycard = model == CardModel.KEYCARD4
    val keycardStatus = state.cardSession.keycardIdentityStatus
    val satochipStatus = state.cardSession.satochipIdentityStatus
    val verifyOnly = state.cardSession.verifyOnly
    val registered = if (keycard) keycardStatus == KeycardIdentityStatus.REGISTERED else satochipStatus == SatochipIdentityStatus.REGISTERED
    val canConfirm = !verifyOnly && registered
    val satochip012Unregistered = !keycard && !verifyOnly &&
        satochipStatus == SatochipIdentityStatus.UNREGISTERED_V0_12
    val unregisteredWalletCard = !verifyOnly &&
        (state.cardSession.canAcceptRisk || satochip012Unregistered)
    val wizard = !verifyOnly
    Page(centerBody = state.cardSession.waitingForTap, head = if (wizard && !state.savedProfile) ({ CardTapStepProgress(1) }) else null, foot = {
        if (verifyOnly && !state.cardSession.waitingForTap) {
            Primary("完成", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        } else {
            if (canConfirm) {
                Primary("下一步：选择账户", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::confirmCardIdentity)
            }
            if (!verifyOnly && state.cardSession.canAcceptRisk) {
                Primary("确认继续", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::acceptUnknownCardRisk)
            }
            if (satochip012Unregistered) {
                Primary("确认继续", enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED,
                    onClick = session::acceptUnregisteredSatochip012Fallback)
            }
            Ghost(if (!verifyOnly && (state.cardSession.waitingForTap || canConfirm || state.cardSession.canAcceptRisk || satochip012Unregistered)) "取消" else "返回",
                onClick = session::cancelCardIdentityFlow)
        }
    }) {
        if (state.cardSession.waitingForTap) {
            val prompt = "把卡片贴在手机背面感应区，完成前请勿移开。本步无需输入 PIN。"
            TapWaiting(
                message = "",
                title = when (selectedFamily) {
                CardFamily.SATOCHIP -> "贴卡识别 Satochip"
                CardFamily.KEYCARD -> "贴卡识别 Keycard"
                null -> if (wizard) "贴卡识别" else "贴卡核验"
            },
                instruction = prompt,
                animate = state.foreground && !state.endConfirmation,
            )
        } else {
            val matchedRecord = state.cardSession.matchedRecord
            val modelLabel = cardSessionLabel(model)
            if (verifyOnly) {
                val techDetails = buildList {
                    add("卡片型号：${org.oms.signer.session.cardProtocolLabel(model) ?: modelLabel}")
                    matchedRecord?.let { add("保存来源：${it.sourceLabel()}") }
                    if (keycard) {
                        val certLabel = when (keycardStatus) {
                            KeycardIdentityStatus.TEST_CERTIFICATE -> "测试证书"
                            KeycardIdentityStatus.UNKNOWN_ISSUER -> "未知签发者（无内置出厂校验）"
                            KeycardIdentityStatus.REGISTERED -> "已登记"
                            else -> "未确认"
                        }
                        add("证书状态：$certLabel")
                    } else {
                        add("证书状态：无出厂硬件证书链")
                    }
                    state.cardSession.verifiedKey?.let { key ->
                        add("卡片身份信息：\n${key.chunked(22).joinToString("\n")}")
                    }
                }
                if (registered) {
                    HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                    Title("已认出：${matchedRecord?.displayName ?: modelLabel}", center = true)
                    matchedRecord?.let { record ->
                        Sub("${cardSessionLabel(record.model)} · ${record.sourceLabel()}", center = true)
                    }
                } else {
                    HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                    Title("本机未记录的卡片", center = true)
                    HintCard("这台手机还没有保存过这张卡片。", kind = HintKind.WARNING)
                }
                Disclosure("查看卡片身份信息", techDetails, dropdown = true)
                Tiny("只读核验：这一步不需要输入 PIN，也不会修改卡片。", center = true)
            } else {
                if (unregisteredWalletCard) {
                    Title("确认这是你的卡片", center = true)
                    Sub("请确认这张 $modelLabel 是你本人准备的卡片。", center = true)
                    val certificate = when {
                        keycard && keycardStatus == KeycardIdentityStatus.TEST_CERTIFICATE -> "测试证书"
                        keycard -> "未知签发者"
                        else -> "无出厂硬件证书链"
                    }
                    val tone = if (satochip012Unregistered) HintKind.DANGER else HintKind.WARNING
                    val riskText = when {
                        satochip012Unregistered ->
                            "Satochip 0.12 需先验证 PIN 才能读取卡片身份。首次 PIN 会在核验身份前发送，请确认环境安全。"
                        keycard && keycardStatus == KeycardIdentityStatus.TEST_CERTIFICATE ->
                            "此卡使用测试证书，且尚未保存到「我的卡片」。请勿对来路不明的卡片输入 PIN。"
                        keycard -> "本应用不验证出厂证书，且此卡尚未保存到「我的卡片」。请勿对来路不明的卡片输入 PIN。"
                        else -> "$modelLabel 无出厂证书链，且此卡尚未保存到「我的卡片」。请勿对来路不明的卡片输入 PIN。"
                    }
                    HintCard(riskText, kind = tone)
                    val techDetails = buildList {
                        add("卡片型号：${org.oms.signer.session.cardProtocolLabel(model) ?: modelLabel}")
                        add("证书状态：$certificate")
                        add("本机登记记录：未保存")
                        state.cardSession.verifiedKey?.let { key ->
                            add("卡片身份信息：\n${key.chunked(22).joinToString("\n")}")
                        } ?: if (satochip012Unregistered) {
                            add("卡片身份信息：Satochip 0.12 需验证 PIN 后才可读取")
                        } else Unit
                    }
                    Disclosure("查看卡片身份信息", techDetails, dropdown = true)
                } else if (canConfirm) {
                    CardIdentityStatusCard(
                        matchedRecord?.displayName ?: modelLabel,
                        subtitle = modelLabel.takeIf { matchedRecord != null },
                        rows = buildList {
                            matchedRecord?.let { add(Triple("保存来源", it.sourceLabel(), null)) }
                            val publicKey = state.cardSession.verifiedKey ?: matchedRecord?.keyHex
                            publicKey?.let {
                                add(Triple("卡片身份", it.take(12).chunked(4).joinToString(" ") + "…", null))
                            }
                            add(Triple("本机记录", "已保存到我的卡片", null))
                        },
                    )
                    Tiny("可先移开卡片，选好账户并输入 PIN 后再贴回同一张卡。", center = true)
                } else {
                    Title("本机未记录的卡片", center = true)
                    Sub(state.cardSession.message ?: if (keycard) {
                        keycardStatus?.let(::keycardIdentityMessage) ?: "本次未能读取到可验证的卡片身份。"
                    } else {
                        satochipStatus?.let(::satochipIdentityMessage) ?: "本次未能读取到可验证的卡片身份。"
                    }, center = true)
                }
            }
        }
    }
}

@Composable internal fun CardIdentityStatusCard(
    name: String,
    rows: List<Triple<String, String, HintKind?>>,
    subtitle: String? = null,
    leadingIcon: IconKind? = IconKind.CARD,
) {
    SubtleCard(spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leadingIcon?.let { icon ->
                Box(
                    Modifier.size(36.dp).clip(AppShape.Small).background(IconWellBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, DeepInk, size = 18.dp)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = AppText.H2, color = DeepInk)
                subtitle?.let { Tiny(it) }
            }
        }
        if (rows.isNotEmpty()) Hairline()
        rows.forEachIndexed { index, (label, value, alert) ->
            if (index > 0) Hairline()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, Modifier.weight(1f), style = AppText.Secondary, color = TextSecondary)
                CardStatusValue(value, alert)
            }
        }
    }
}

internal fun canReselectCardAccount(state: HostState, model: CardModel, firstUse: Boolean): Boolean =
    !firstUse && state.wallet == null && state.cardSession.identityKey != null && model != CardModel.KEYCARD4

@Composable internal fun CardTapScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    firstUse: Boolean,
) {
    val model = session.selectedCardModel
    LaunchedEffect(model, state.cardSession.pinAllowed, state.cardSession.satochipFirstUseFallback) {
        if (firstUse && state.cardSession.pinAllowed && !state.cardSession.satochipFirstUseFallback) {
            while (true) {
                session.checkCardProbeConfirmation()
                delay(1000)
            }
        }
    }
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    val boundCardName = state.cardSession.matchedRecord?.displayName
    val targetCard = boundCardName ?: cardSessionLabel(model)
    val holdCard = "请将「$targetCard」贴在手机背面感应区，完成前请勿移开。"
    val tapMessage = if (!nfcReady) cardEntryMessage(nfcState.availability, model).orEmpty()
        else if (nfcState.status == NfcReaderStatus.IDLE || nfcState.status == NfcReaderStatus.SCANNING) ""
        else cardNfcMessage(nfcState.status)
    val hasWallet = state.wallet != null
    val accountChange = hasWallet && state.cardSession.targetAccount != null
    val signing = hasWallet && !accountChange
    val details = if (firstUse) cardFirstTapDetails(model)
        else cardLockedTapDetails(model, accountChange = accountChange, signing = signing)
    val summary = if (firstUse) cardFirstTapSummary(model) else cardLockedTapSummary(model)
    if (!firstUse && state.cardSession.wrongCardRetry) {
        val cardLabel = boundCardName ?: cardSessionLabel(model)
        val walletLabel = state.walletName?.takeIf { it.isNotBlank() } ?: "当前钱包"
        Page(centerBody = true, foot = {
            Primary("换卡重贴", enabled = !state.busy && nfcReady, onClick = session::retryWrongCardTap)
            Ghost(if (state.transaction.signProgress != null) "返回" else "返回交易审核",
                enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
        }) {
            BigMark(Mark.BAD)
            CardActionTitle("这不是「$cardLabel」", center = true)
            CardInstruction("刚才贴上的卡片与「$walletLabel」不匹配（未发送 PIN，已审核的交易保留）。", center = true)
        }
        return
    }
    @Composable fun ColumnScope.Context() {
        state.cardSession.remainingPinTries?.let { rem ->
            val warning = if (rem > 0) "PIN 不正确，还剩 $rem 次尝试机会（耗尽后卡片将锁定）"
            else "PIN 不正确，卡片已拒绝本次请求（耗尽后卡片将锁定）"
            HintCard(warning, kind = if (rem in 1..2) HintKind.WARNING else HintKind.DANGER)
        }
        if (accountChange) Sub("切换到 ${networkName(state.homeNetwork)} · 账户 ${state.cardSession.targetAccount}，需要重新贴卡。")
        else if (!signing && !firstUse && state.savedProfile && boundCardName != null) {
            Sub("请贴近「$boundCardName」")
        }
        state.cardSession.message?.let { Sub(it) }
        if (!nfcReady) cardEntryMessage(nfcState.availability, model)?.let { Sub(it) }
        else if (nfcState.status in setOf(NfcReaderStatus.UNSUPPORTED_TAG, NfcReaderStatus.CONNECTION_FAILED)) Sub(cardNfcMessage(nfcState.status))
    }
    if (!firstUse && hasWallet && state.cardSession.sessionPin) {
        if (state.cardSession.waitingForTap) {
            Page(centerBody = true, foot = { Quiet("取消", enabled = !state.busy, onClick = session::cancelCardIdentityFlow) }) {
                TapWaiting(
                    message = if (nfcReady) "本次续签无需重输 PIN。" else tapMessage,
                    title = if (state.busy) "正在核对卡片" else "贴回同一张卡",
                    instruction = holdCard,
                    animate = state.foreground && !state.endConfirmation)
            }
        } else {
            Page(centerBody = true, foot = {
                Primary("贴卡继续", enabled = !state.busy && nfcReady, onClick = session::waitForCardWithSessionPin)
                HintCard(summary,
                    details = details + "当前中断交易已验证过 PIN，仅本次续签可免重输：手机会先核对是否为同一张卡，确认无误后自动验证；签完或失败后立即清除。",
                    kind = HintKind.INFO)
            }) {
                TapWaiting("", title = "贴回同一张卡", placement = CardTapPlacement.READY, instruction = holdCard)
                Tiny("本次继续签名无需重新输入 PIN（签完即清除）。", center = true)
                Context()
            }
        }
        return
    }
    key(state.cardSession.pinRevision) {
        CardPinKeyboard(
            model = session.selectedCardModel,
            registerCleanup = session::registerSecretCleanup,
            onSubmit = session::submitCardPin,
            onCancel = session::cancelCardIdentityFlow,
            onDisposeCancel = session::cancelPendingCardPin,
            submitEnabled = nfcReady,
            targetCard = targetCard,
            head = if (firstUse && !state.savedProfile) ({ CardTapStepProgress(3) }) else null,
            notice = {
                Context()
                if (canReselectCardAccount(state, model, firstUse))
                    Quiet("重新选择账户", enabled = !state.busy, onClick = session::reselectCardAccount)
                if (firstUse && model == CardModel.SATOCHIP_V0_12 && state.cardSession.satochipFirstUseFallback) {
                    HintCard(summary, details = details, kind = HintKind.DANGER)
                } else if (accountChange) {
                    HintCard(summary, details = details, kind = HintKind.INFO)
                }
            },
            waiting = {
                TapWaiting(
                    message = tapMessage,
                    title = if (state.busy) "正在核对卡片" else "贴卡授权",
                    instruction = holdCard,
                    animate = state.foreground && !state.endConfirmation)
            },
        )
    }
}

@Composable internal fun CardFingerprintScreen(state: HostState, session: SessionController) {
    val reference = state.cardSession.walletReference
    val registered = state.cardSession.matchedRecord != null
    val showUnverifiedReceiveAddress = state.enrollingWallet && !registered && reference?.firstReceiveAddress != null
    Page(foot = {
        Primary(
            if (state.enrollingWallet) "保存钱包" else "进入临时钱包",
            enabled = !state.busy,
            onClick = session::confirmCardWalletFingerprint,
        )
        if (state.enrollingWallet) {
            Ghost(
                "仅本次临时使用",
                enabled = !state.busy,
                onClick = session::confirmTemporaryCardWallet,
            )
        }
        Quiet("取消", enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
    }) {
        when {
            registered -> Sub("请核对下方钱包指纹、派生路径与账户 xpub 是否和观察钱包一致。")
            showUnverifiedReceiveAddress -> Sub("请核对下方钱包指纹、派生路径、账户 xpub 与收款地址 0。")
            reference?.firstReceiveAddress == null -> Sub("请核对观察钱包相同网络和路径下的账户 xpub。如不一致，请取消。")
            else -> Sub("请核对下方钱包指纹、派生路径与账户 xpub。如不一致，请取消。")
        }
        Spacer(Modifier.height(12.dp))
        FingerprintBadgeCard(state.cardSession.fingerprintPreview ?: "", sourceLabel = cardSessionLabel(session.selectedCardModel))
        SubtleCard(spacing = 0.dp) {
            KeyValue("网络", networkName(state.homeNetwork), mono = false)
            Hairline()
            KeyValue("账户", "#${state.cardSession.targetAccount ?: 0u}", mono = false)
            reference?.let {
                Hairline()
                KeyValue("派生路径", it.path)
            }
        }
        reference?.let {
            SubtleCard(spacing = 8.dp) {
                StackedMonoValue("账户 xpub", it.xpub)
                if (showUnverifiedReceiveAddress) {
                    it.firstReceiveAddress?.let { address ->
                        Hairline()
                        StackedMonoValue("收款地址 0", address)
                    }
                }
            }
        }
        if (showUnverifiedReceiveAddress) {
            Tiny("钱包归属尚未核验；请与观察钱包或备份记录对照。", center = true)
        }
        state.cardSession.message?.let { HintCard(it, kind = HintKind.DANGER) }
        if (registered) Tiny("账户已读取，现在可以移开卡片。", center = true)
        else if (!showUnverifiedReceiveAddress) Tiny("现在可以移开卡片。确认一致后点击下方按钮继续；若不一致，请取消。", center = true)
    }
}
