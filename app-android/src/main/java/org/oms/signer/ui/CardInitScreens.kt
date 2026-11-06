package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.session.CARD_INIT_CANCEL_NOTE
import org.oms.signer.session.CardInitFlow
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardInitNoticeMessage
import org.oms.signer.session.cardInitOutcomeMessage
import org.oms.signer.session.cardNfcMessage

/** First-PIN disclosure required by docs/02 section 5.1. */
internal const val CARD_INIT_RISK = "本应用不验证卡片来源；首次发送 PIN 时，附近冒充设备可能截获 PIN。请在可信环境操作。"

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02x".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String = when (view.stage) {
    CardInitStage.SOURCE -> "准备你的备份"
    CardInitStage.SETUP_DONE -> "卡片 PIN 已设置"
    CardInitStage.CARD_ENTROPY -> "生成助记词"
    CardInitStage.CARD_ENTROPY_NOTICE -> "卡片随机数不可用"
    CardInitStage.WORD_COUNT -> "选择词数"
    CardInitStage.COPY_GUIDE -> "准备抄写 ${view.wordCount} 个词"
    CardInitStage.SHOW_WORD -> "抄写助记词"
    CardInitStage.REENTER -> "核对第 ${view.position + 1} / ${view.wordCount} 词"
    CardInitStage.BACKUP_ENTRY -> "输入已有备份"
    CardInitStage.BACKUP_WORDS -> "输入助记词"
    CardInitStage.BACKUP_SCAN -> "扫描 SeedQR"
    CardInitStage.PASSPHRASE_CHOICE -> "使用密码短语？"
    CardInitStage.PASSPHRASE -> "输入密码短语"
    CardInitStage.PASSPHRASE_REPEAT -> "再次输入密码短语"
    CardInitStage.FINGERPRINT -> "核对指纹"
    CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) "初始化卡片" else "识别卡片"
    CardInitStage.SEEDED -> "这张卡已有种子"
    CardInitStage.PIN -> when {
        view.pinKind != CardInitPinKind.NEW -> "输入 PIN"
        view.pinConfirming -> "再次输入新 PIN"
        else -> "设置新 PIN"
    }
    CardInitStage.CONFIRM -> if (view.setupComplete) "写入前确认" else "设置卡片"
    CardInitStage.WRITE -> if (view.setupComplete) "写入种子" else "设置卡片"
    CardInitStage.RESULT -> "卡片已准备好"
    CardInitStage.STOPPED -> if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) "写入结果未知" else "初始化已停止"
}

@Composable internal fun CardInitScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    visible: Boolean,
    cameraPermission: CameraPermission,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    words: List<String>,
) {
    val view = state.cardInit ?: return
    val flow = session.cardInit
    val enabled = !state.busy
    val nfcReady = nfcState.availability == NfcAvailability.ENABLED
    @Composable fun InitPage(center: Boolean = false, foot: @Composable ColumnScope.() -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
        Page(spacing = 12.dp, centerBody = center, head = if (center) ({ CardInitProgress(view) }) else null, foot = foot) {
            if (!center) CardInitProgress(view)
            body()
        }
    }
    when (view.stage) {
        CardInitStage.SOURCE -> InitPage {
            ModeCard("创建新备份", "生成助记词，抄写后完整核对", enabled = enabled, icon = "✳", onClick = flow::chooseGenerate)
            ModeCard("导入已有备份", "扫描二维码或输入助记词", enabled = enabled, icon = "▦", onClick = flow::chooseBackup)
        }
        CardInitStage.SETUP_DONE -> InitPage(foot = {
            Primary("准备备份", enabled = enabled, onClick = flow::continueToSeed)
        }) {
            CardActionTitle("下一步：准备备份")
            CardInstruction("创建新备份，或导入已有备份。")
        }
        CardInitStage.CARD_ENTROPY -> InitPage(center = true, foot = {
            if (!view.waitingForTap && !view.writing) Primary("贴卡获取随机数", enabled = enabled, onClick = flow::waitForTap)
        }) {
            if (view.waitingForTap || view.writing) {
                TapWaiting(if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                    title = if (view.writing) "保持贴合" else "贴卡获取随机数",
                    instruction = "请将刚才识别的同一张卡片贴近手机背部 NFC 区域。",
                    placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                    animate = visible && state.foreground && !state.endConfirmation)
            } else {
                Text("贴卡获取随机数", Modifier.fillMaxWidth(), fontSize = 22.sp, lineHeight = 29.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = DeepInk,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                CardTapScene(CardTapPlacement.READY)
                CardInstruction("请将刚才识别的同一张卡片贴近手机背部 NFC 区域。")
            }
        }
        CardInitStage.CARD_ENTROPY_NOTICE -> InitPage(center = view.waitingForTap || view.writing, foot = {
            Primary("确认仅用手机随机数", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::confirmPhoneOnly)
            if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED) {
                Ghost(if (view.waitingForTap) "等待贴卡" else "重新贴卡获取", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::retryCardRandom)
            }
        }) {
            CardInstruction(when (view.cardRandom) {
                org.oms.signer.bindings.CardRandomAvailability.DISABLED -> "卡片随机数功能已关闭。"
                org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> "卡片随机数功能已锁定。"
                org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> "卡片随机数功能不可用。"
                else -> "未读到卡片随机数。"
            })
            HintCard("继续将仅用手机随机数生成 24 个词。", kind = HintKind.WARNING, fontSize = 16.sp)
            if (view.waitingForTap || view.writing) TapWaiting(cardNfcMessage(nfcState.status),
                title = if (view.writing) "保持贴合" else "重新贴卡获取",
                instruction = "贴回刚才识别的同一张卡。",
                placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                animate = visible && state.foreground && !state.endConfirmation)
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
        }
        CardInitStage.WORD_COUNT -> InitPage {
            CardInstruction("生成后请完整抄写，并按顺序重新输入核对。")
            Column {
                ListRow(IconKind.LIST, "12 个词", enabled = enabled) { flow.chooseWordCount(12) }
                ListRow(IconKind.LIST, "24 个词", enabled = enabled) { flow.chooseWordCount(24) }
            }
        }
        CardInitStage.COPY_GUIDE -> InitPage(foot = {
            Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            if (view.profile == org.oms.signer.bindings.CardProfile.V0_12) Quiet("改选词数", enabled = enabled, onClick = flow::changeWordCount)
        }) {
            if (view.profile == org.oms.signer.bindings.CardProfile.V0_16) {
                CardInstruction(if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED)
                    "本次随机数来源：手机 + 卡片。" else "本次随机数来源：仅手机。")
            }
            CardNumberedList(listOf(
                "按编号抄在纸上，不要拍照或保存到设备。",
                "抄完后按顺序重新输入全部词。",
                "本机不保存；离开应用或锁屏后无法再次显示助记词。",
            ))
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary("已全部抄写，开始核对", enabled = enabled, onClick = flow::nextWord)
        }) {
            CardInstruction("按编号抄写在纸上，不要拍照。")
            key(view.wordRevision) { DisplayedWords(flow, words, view.wordCount) }
        }
        CardInitStage.REENTER -> Column(
            Modifier.fillMaxSize().paperSurface().padding(horizontal = 26.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CardInitProgress(view)
            Progress(view.position.toFloat() / view.wordCount)
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
            Spacer(Modifier.weight(1f))
            WordKeypad(WordKeys(view.position, view.prefixLength, view.inputRevision, enabled, view.position > 0,
                flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord), words)
            Quiet("重新查看助记词", enabled = enabled, onClick = flow::startDisplay)
        }
        CardInitStage.BACKUP_ENTRY -> InitPage {
            CardInstruction("请在无人窥视的环境中操作。")
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
            Column {
                ListRow(IconKind.SCAN, "扫描 SeedQR", "SeedQR 或 CompactSeedQR",
                    enabled = enabled && cameraPermission.granted, onClick = flow::showScanner)
                ListRow(IconKind.LIST, "输入助记词", "使用应用内键盘逐词输入", enabled = enabled) { flow.startBackupWords(12) }
            }
            if (!cameraPermission.granted) Tiny("扫描需要相机权限。")
        }
        CardInitStage.BACKUP_WORDS -> {
            val controls = WordEntryControls(view.wordCount, view.enteredWords, view.editingPosition, view.pendingWordCount,
                enabled, flow::requestBackupWordCount,
                flow::confirmBackupWordCount, flow::cancelBackupWordCount, flow::cancelBackupEdit)
            WordEntryLayout(controls,
                WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::backupWord, flow::editBackupWord),
                WordKeys(view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                    view.enteredWords > 0 && view.editingPosition == null,
                    flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord),
                words, view.notice?.let(::cardInitNoticeMessage), header = { CardInitProgress(view) }, foot = {
                    if (controls.complete && controls.pendingTarget == null) {
                        Primary("确认并校验", enabled = enabled, onClick = flow::confirmBackupWords)
                        Ghost("撤销最后一词", enabled = enabled, onClick = flow::undoWord)
                    }
                    Quiet("重新输入全部", enabled = enabled && view.enteredWords > 0 && view.pendingWordCount == null,
                        onClick = flow::resetBackupWords)
                })
        }
        CardInitStage.BACKUP_SCAN -> InitPage(foot = {
            if (!cameraPermission.granted) Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
            Ghost("重新开始", enabled = enabled, onClick = flow::restartScanner)
        }) {
            if (!cameraPermission.granted) {
                CardInstruction("需要相机权限读取二维码；画面不会保存。")
            } else if (view.scanError != null) {
                HintCard(view.scanError, kind = HintKind.DANGER, fontSize = 16.sp)
            } else if (visible && state.foreground) {
                QrScanPreview(Modifier.fillMaxWidth().height(minOf(320.dp, LocalViewport.current - 200.dp).coerceAtLeast(200.dp))
                    .clip(RoundedCornerShape(22.dp)), CameraScanMode.INIT_SEED, view.scanRevision,
                    onSeed = { it.endImport(); it.close() }, onPublic = {}, onFailure = flow::scanFailed,
                    onRunning = session::scanCameraRunning, onDrain = session::trackCameraDrain,
                    registerCleanup = session::registerSecretCleanup, onInitSeed = session::acceptScannedInitBackup)
            }
            if (cameraPermission.granted) {
                CardInstruction("将二维码放入取景框内。")
                CardInstruction("请只展示一个种子二维码。")
            }
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage(foot = {
            Primary("不使用密码短语", enabled = enabled, onClick = flow::skipPassphrase)
            Ghost("输入密码短语", enabled = enabled, onClick = flow::enterPassphrase)
        }) {
            CardNumberedList(listOf(
                "密码短语会与助记词共同生成钱包种子；恢复时必须使用同一个短语。",
                "写入后，日常贴卡只需 PIN。",
            ))
            if (view.source == CardInitSource.GENERATE) CardInstruction("新密码短语需输入两次并另行备份。")
        }
        CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> {
            val repeat = view.stage == CardInitStage.PASSPHRASE_REPEAT
            Page(compactHeight = 700.dp * LocalDensity.current.fontScale, foot = {
                PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled && !view.passphraseReviewing,
                    flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                    flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase, inputContext = view.stage, revision = view.passphraseRevision, read = flow::readPassphrase))
                Primary("核对密码短语",
                    enabled = enabled && !view.passphraseReviewing && view.passphraseLength > 0 && view.unicodeDigits == 0, onClick = flow::submitPassphrase)
            }) {
                CardInitProgress(view)
                CardActionTitle(if (repeat) "再次输入同一个密码短语" else "输入密码短语")
                view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
                CardInstruction("仅在本次会话使用，不保存到手机。")
            }
            if (view.passphraseReviewing && state.foreground) PassphraseReviewPanel(view.passphraseLength, view.passphraseRevision,
                flow::readPassphrase, enabled, flow::resumePassphraseEditing, flow::confirmPassphrase)
        }
        CardInitStage.FINGERPRINT -> InitPage(foot = {
            Primary("一致，继续", enabled = enabled, onClick = flow::confirmFingerprint)
            Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
        }) {
            CardInstruction("确认与备份记录或桌面钱包一致。")
            Spacer(Modifier.height(24.dp))
            Fingerprint(fingerprintHex(view.account))
            CardInstruction(if (view.passphraseUsed) "已使用密码短语。" else "未使用密码短语。")
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            InitPage(foot = {
                Primary("开始设置", enabled = enabled && nfcReady, onClick = flow::waitForTap)
            }) {
                CardInstruction("准备一张兼容的空白卡片。")
                HintCard("本应用不验证卡片来源，请使用可信来源的兼容空白卡。", fontSize = 16.sp)
                view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
                if (!nfcReady) cardEntryMessage(nfcState.availability)?.let { HintCard(it, fontSize = 16.sp) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别", "请将卡片贴近手机背部 NFC 区域", "",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.SEEDED -> InitPage(foot = {
            Primary("换一张卡识别", enabled = enabled, onClick = flow::identifyAgain)
        }) {
            CardActionTitle("保留现有钱包")
            CardInstruction("此流程不会覆盖或重置已有种子。")
            CardInstruction("返回卡片钱包，贴卡后导出账户。")
        }
        CardInitStage.PIN -> key(view.pinRevision) {
            val newPin = view.pinKind == CardInitPinKind.NEW
            CardPinKeyboard(
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = flow::identifyAgain,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = when {
                    !newPin -> "输入 PIN"
                    view.pinConfirming -> "再次输入新 PIN"
                    else -> "设置新 PIN"
                },
                submitLabel = if (newPin && !view.pinConfirming) "下一步" else "确认 PIN",
                notice = {
                    CardInitProgress(view)
                    view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
                    CardInstruction(when {
                        !newPin -> "输入这张卡片的 PIN，4～16 位。"
                        view.pinConfirming -> "请再次输入新 PIN。"
                        else -> "4–16 位数字。遗忘或锁定后无法解锁。"
                    })
                },
            )
        }
        CardInitStage.CONFIRM -> InitPage(foot = {
            Primary(if (view.setupComplete) "我已了解，贴卡写入" else "我已了解，贴卡设置", enabled = enabled, onClick = flow::acceptRisk)
            Quiet("取消", enabled = enabled, onClick = flow::declineRisk)
        }) {
            if (view.setupComplete) {
                SubtleCard {
                    KeyValue("钱包指纹", fingerprintHex(view.account))
                    KeyValue("密码短语", if (view.passphraseUsed) "恢复时需要" else "未使用", mono = false)
                }
                CardNumberedList(listOf(
                    "将备份写入卡片并核对账户。",
                    "请使用刚才识别的同一张卡。",
                    if (view.profile == org.oms.signer.bindings.CardProfile.V0_12) CARD_INIT_RISK
                    else "写入前会先核对本次会话已确认的卡片身份。",
                ))
            } else {
                CardNumberedList(listOf(
                    "本次只设置 PIN，不会写入钱包。",
                    "PIN 遗忘或锁定后无法解锁，请妥善保管备份。",
                    CARD_INIT_RISK,
                ))
            }
        }
        CardInitStage.WRITE -> if (view.writing) InitPage(center = true) {
            CardActionTitle("保持贴合")
            CardTapScene(CardTapPlacement.ATTACHED)
            CardInstruction(if (view.setupComplete) "正在写入备份并核对账户，请勿移动卡片。"
                else "正在设置卡片并核对身份，请勿移动。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = Ink, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady,
            if (view.setupComplete) "贴卡写入" else "贴卡设置", if (view.setupComplete) "写入种子" else "设置卡片",
            if (view.setupComplete) "写入备份并核对账户。贴回刚才识别的同一张卡。"
            else "完成 PIN 设置并核对卡片，不会写入种子。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.RESULT -> InitPage(foot = {
            Primary("去签名交易", enabled = enabled, onClick = session::finishCardInit)
        }) {
            CardResultLine(cardInitOutcomeMessage(view.outcome), IconKind.CHECK)
            CardResultLine("下一步：导出账户，在 Sparrow 核对收款地址。", IconKind.CHEVRON, AirmailBlue)
        }
        CardInitStage.STOPPED -> InitPage {
            BigMark(Mark.ALERT)
            if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) {
                Sub("卡片可能已经写入种子，也可能尚未完成。")
                HintCard("请保留你的备份。重新使用卡片前核对当前状态，不要销毁助记词。", kind = HintKind.DANGER)
                Disclosure("查看详情", listOfNotNull(view.notice?.let { cardInitNoticeMessage(it) },
                    cardInitOutcomeMessage(view.outcome), CARD_INIT_CANCEL_NOTE), dropdown = true)
            } else {
                view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
                HintCard(cardInitOutcomeMessage(view.outcome), kind = HintKind.WARNING)
                Tiny(CARD_INIT_CANCEL_NOTE)
            }
        }
    }
}

@Composable private fun TapStage(
    view: CardInitView, nfcState: NfcReaderState, flow: CardInitFlow, enabled: Boolean, nfcReady: Boolean,
    action: String, title: String, instruction: String, animate: Boolean,
) {
    val nfcHint = if (!nfcReady) cardEntryMessage(nfcState.availability) else null
    if (view.waitingForTap) {
        Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Ghost("取消", enabled = enabled, onClick = flow::stopWaiting) }) {
            val message = nfcHint ?: if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status)
            TapWaiting(message, title = if (view.stage == CardInitStage.IDENTIFY) title else action, instruction = instruction, animate = animate)
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
        }
        return
    }
    Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Primary(action, enabled = enabled && nfcReady, onClick = flow::waitForTap) }) {
        view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER, fontSize = 16.sp) }
        nfcHint?.let { HintCard(it, fontSize = 16.sp) }
        CardActionTitle(title)
        CardTapScene(CardTapPlacement.READY)
        CardInstruction(instruction)
    }
}

private fun cardInitProgressStep(view: CardInitView): Int? = when (view.stage) {
    CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE ->
        if (view.setupComplete) 3 else 1
    CardInitStage.SETUP_DONE -> 1
    CardInitStage.RESULT -> 3
    CardInitStage.STOPPED, CardInitStage.SEEDED -> null
    else -> 2
}

@Composable private fun CardInitProgress(view: CardInitView) {
    val step = cardInitProgressStep(view)
    if (step != null) CardWorkflowProgress(step)
}

/** Drawn on a canvas so no word text enters the semantics tree, saved state or a Kotlin String field. */
@Composable private fun DisplayedWords(flow: CardInitFlow, words: List<String>, count: Int) {
    val rows = count / 2
    val rowHeight = with(LocalDensity.current) { maxOf(44.dp, 32.sp.toDp()) }
    Canvas(Modifier.fillMaxWidth().height(rowHeight * rows)) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textAlign = android.graphics.Paint.Align.LEFT
        }
        val rowHeight = size.height / rows
        val columnWidth = size.width / 2
        val gap = 8.dp.toPx()
        for (position in 0 until count) {
            val index = flow.displayedWord(position)
            if (index !in words.indices) continue
            val x = (position % 2) * columnWidth
            val top = (position / 2) * rowHeight
            val cellSize = Size(columnWidth - gap, rowHeight - gap)
            val radius = CornerRadius(8.dp.toPx())
            drawRoundRect(PaperWhite, Offset(x, top), cellSize, radius)
            drawRoundRect(Line, Offset(x, top), cellSize, radius, style = Stroke(1.dp.toPx()))
            val canvas = drawContext.canvas.nativeCanvas
            paint.textSize = 11.sp.toPx()
            paint.color = Faint.toArgb()
            paint.textScaleX = 1f
            val y = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText((position + 1).toString().padStart(2, '0'), x + 8.dp.toPx(), y, paint)
            paint.textSize = 16.sp.toPx()
            paint.color = Ink.toArgb()
            val wordX = x + 32.dp.toPx()
            val available = cellSize.width - 36.dp.toPx()
            val width = paint.measureText(words[index])
            if (width > available && available > 0) paint.textScaleX = available / width
            val baseline = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText(words[index], wordX, baseline, paint)
        }
    }
}
