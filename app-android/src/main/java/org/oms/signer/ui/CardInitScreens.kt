package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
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
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.session.CARD_INIT_CANCEL_NOTE
import org.oms.signer.session.CardInitFlow
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitSource
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardInitView
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardInitNoticeMessage
import org.oms.signer.session.cardInitOutcomeMessage
import org.oms.signer.session.cardNfcMessage

/** Self-flashed card and first-PIN disclosure required by docs/02 section 5.1. */
internal const val CARD_INIT_RISK = "本应用当前不验证卡片硬件 CA 证书（适用于自刷卡，请确认刷机环境与卡片物理来源可信）；未锁定身份时首次发送 PIN，附近冒充设备可能截获 PIN。请在可信环境操作。"

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02x".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String = when (view.stage) {
    CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE -> "获取随机数"
    CardInitStage.COPY_GUIDE -> "抄写助记词"
    CardInitStage.SHOW_WORD -> if (view.reviewing) "查看助记词" else "抄写助记词"
    CardInitStage.REENTER -> "核对助记词"
    CardInitStage.BACKUP_WORDS -> "输入助记词"
    CardInitStage.BACKUP_SCAN -> "扫描 SeedQR"
    CardInitStage.IDENTITY_SCAN -> "扫描身份备份"
    CardInitStage.PASSPHRASE_CHOICE, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> "密码短语"
    CardInitStage.IDENTIFY, CardInitStage.SEEDED -> "初始化卡片"
    CardInitStage.VERIFY -> "核对卡片钱包"
    CardInitStage.PIN -> if (view.pinKind == CardInitPinKind.NEW) "设置 PIN" else "输入 PIN"
    CardInitStage.CONFIRM -> if (view.setupComplete) "写入助记词" else "确认设置"
    CardInitStage.WRITE -> when {
        view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "写入钱包"
        view.setupComplete -> "写入助记词"
        else -> "设置 PIN"
    }
    CardInitStage.SETUP_DONE -> "PIN 已设置"
    CardInitStage.SOURCE -> "选择备份"
    CardInitStage.WORD_COUNT -> "选择词数"
    CardInitStage.BACKUP_ENTRY -> "导入备份"
    CardInitStage.FINGERPRINT -> "写入助记词"
    CardInitStage.RESULT -> if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "钱包已写入" else "初始化完成"
    CardInitStage.STOPPED -> when {
        view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP -> "写入结果未知"
        view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "钱包设置已停止"
        else -> "初始化已停止"
    }
}

private fun cardInitBodyTitle(view: CardInitView): String? = when (view.stage) {
    CardInitStage.PASSPHRASE_CHOICE -> "要使用密码短语吗？"
    CardInitStage.CONFIRM -> if (view.setupComplete) "写入前确认" else null
    else -> null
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
            if (!center) cardInitBodyTitle(view)?.let { CardActionTitle(it) }
            body()
        }
    }
    when (view.stage) {
        CardInitStage.SOURCE -> InitPage {
            if (view.backupShown) HintCard("之前抄写的助记词不再是本流程的助记词；再次生成会得到新的一组。",
                kind = HintKind.WARNING, fontSize = 16.sp)
            ModeCard("创建新备份", "生成助记词，抄写后完整核对", enabled = enabled, icon = "✳", onClick = flow::chooseGenerate)
            ModeCard("导入已有备份", "扫描二维码或输入助记词", enabled = enabled, icon = "▦", onClick = flow::chooseBackup)
        }
        CardInitStage.SETUP_DONE -> InitPage(center = true, foot = {
            Primary("准备备份", enabled = enabled, onClick = flow::continueToSeed)
            if (view.setupIdentityKeyHex != null && !view.setupIdentityRegistered) {
                Ghost("确认并将此卡登记到本机（防写种子调包）", enabled = enabled,
                    onClick = flow::registerCompletedSetupIdentity)
            }
        }) {
            BigMark(Mark.OK)
            CardInstruction("现在可以创建或导入备份。", center = true)
            view.setupIdentityKeyHex?.let { hex ->
                Tiny("新设置卡片身份公钥（与钱包指纹不同）", center = true)
                Tiny(hex.chunked(22).joinToString("\n"), mono = true)
                if (view.setupIdentityRegistered) {
                    HintCard("已将该卡登记为本机可信卡；后续步骤与写种子都会强制核对同一张卡。", kind = HintKind.INFO, fontSize = 15.sp)
                } else {
                    Tiny("建议先登记为本机可信卡：尤其是 Satochip 0.12，后续写种子或退出重进后才能零 PIN 核对卡片身份。", center = true)
                }
            }
            view.setupIdentityRegisterError?.let { HintCard(it, kind = HintKind.DANGER, fontSize = 15.sp) }
        }
        CardInitStage.CARD_ENTROPY -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val tapTitle = if (keycard) "贴卡读取卡内随机数" else "贴回同一张卡，读取卡内随机数"
            InitPage(center = true, foot = {
                if (!view.waitingForTap && !view.writing) Primary(if (view.notice == null) "贴卡获取随机数" else "重新贴卡获取",
                    enabled = enabled, onClick = flow::waitForTap)
            }) {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
                if (view.waitingForTap || view.writing) {
                    TapWaiting(if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) "保持贴合" else tapTitle,
                        instruction = if (view.writing) "正在读取卡片随机数。" else "将卡片贴近手机背部 NFC 区域。",
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = "", placement = CardTapPlacement.READY,
                        instruction = tapTitle)
                }
            }
        }
        CardInitStage.CARD_ENTROPY_NOTICE -> InitPage(center = view.waitingForTap || view.writing, foot = {
            Primary("确认仅用手机随机数", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::confirmPhoneOnly)
            if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED) {
                Ghost(if (view.waitingForTap) "等待贴卡" else "重新贴卡获取", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::retryCardRandom)
            }
        }) {
            val reason = when (view.cardRandom) {
                org.oms.signer.bindings.CardRandomAvailability.DISABLED -> "卡片随机数功能已关闭。"
                org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> "卡片随机数功能已锁定。"
                org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> "卡片随机数功能不可用。"
                else -> "未读到卡片随机数。"
            }
            val fallback = if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED)
                "可以重试，或仅用手机随机数生成 24 个词。" else "继续将仅用手机随机数生成 24 个词。"
            HintCard(reason + fallback, kind = HintKind.WARNING, fontSize = 16.sp)
            if (view.waitingForTap || view.writing) TapWaiting(cardNfcMessage(nfcState.status),
                title = if (view.writing) "保持贴合" else "重新贴卡获取",
                instruction = "贴回刚才识别的同一张卡。",
                placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                animate = visible && state.foreground && !state.endConfirmation)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
        }
        CardInitStage.WORD_COUNT -> InitPage {
            CardInstruction("生成后请完整抄写，并按顺序重新输入核对。")
            if (view.backupShown) HintCard("改选词数会生成一组新的助记词，之前抄写的备份不再是本流程的助记词。",
                kind = HintKind.WARNING, fontSize = 16.sp)
            Column {
                ListRow(IconKind.LIST, "12 个词", enabled = enabled) { flow.chooseWordCount(12) }
                ListRow(IconKind.LIST, "24 个词", enabled = enabled) { flow.chooseWordCount(24) }
            }
        }
        CardInitStage.COPY_GUIDE -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val mixed = keycard || view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16
            InitPage(center = mixed, foot = {
                Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
                if (!mixed) Quiet("改选词数", enabled = enabled, onClick = flow::changeWordCount)
            }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (keycard || view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            CardInstruction("手机随机数 ＋ 卡内随机数", center = true)
                            Tiny("混合后生成助记词", center = true)
                        }
                    } else if (mixed) {
                        CardInstruction("本次仅用手机随机数生成助记词", center = true)
                    } else {
                        CardInstruction("共 ${view.wordCount} 个词")
                    }
                    CardNumberedList(listOf(
                        "按编号抄在纸上，不要拍照或保存到设备。",
                        "抄完后按顺序重新输入全部词。",
                        "本机不保存；离开应用或锁屏后无法再次显示助记词。",
                    ))
                }
            }
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary(if (view.reviewing) "返回核对（从第 1 词开始）" else "已全部抄写，开始核对",
                enabled = enabled, onClick = flow::nextWord)
        }) {
            CardInstruction(if (view.reviewing) "核对抄写内容，不要拍照。" else "按编号抄写在纸上，不要拍照。")
            key(view.wordRevision) { DisplayedWords(flow, words, view.wordCount) }
        }
        CardInitStage.REENTER -> Column(
            Modifier.fillMaxSize().paperSurface().padding(horizontal = 26.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CardInitProgress(view)
            Spacer(Modifier.weight(1f))
            CardInstruction("第 ${view.position + 1} / ${view.wordCount} 词", center = true)
            Progress(view.position.toFloat() / view.wordCount)
            val mismatch = view.notice?.problem == CardInitProblem.BACKUP_MISMATCH
            if (mismatch) {
                // Compact so the keypad stays on screen: the two actions carry the guidance.
                Tiny(cardInitNoticeMessage(checkNotNull(view.notice), view.model), center = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("查看完整助记词", Modifier.weight(1f), enabled = enabled, onClick = flow::startDisplay)
                    Chip("重新核对", Modifier.weight(1f), enabled = enabled, onClick = flow::restartVerification)
                }
            } else {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
                Ghost("查看完整助记词", enabled = enabled, onClick = flow::startDisplay)
            }
            WordKeypad(WordKeys(view.position, view.prefixLength, view.inputRevision, enabled, view.position > 0,
                flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord), words)
        }
        CardInitStage.BACKUP_ENTRY -> InitPage {
            CardInstruction("请在无人窥视的环境中操作。", center = true)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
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
                words, view.notice?.let { cardInitNoticeMessage(it, view.model) }, header = { CardInitProgress(view) }, foot = {
                    if (controls.complete && controls.pendingTarget == null) {
                        Primary("确认并校验", enabled = enabled, onClick = flow::confirmBackupWords)
                        Ghost("撤销最后一词", enabled = enabled, onClick = flow::undoWord)
                    }
                    Quiet("重新输入全部", enabled = enabled && view.enteredWords > 0 && view.pendingWordCount == null,
                        onClick = flow::resetBackupWords)
                })
        }
        CardInitStage.BACKUP_SCAN -> InitPage(center = !cameraPermission.granted, foot = {
            if (!cameraPermission.granted) Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
            Ghost("重新开始", enabled = enabled, onClick = flow::restartScanner)
        }) {
            if (!cameraPermission.granted) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(IconKind.SCAN, AirmailBlue, size = 36.dp)
                    CardInstruction("需要相机权限读取二维码，画面不会保存。", center = true)
                }
            } else if (view.scanError != null) {
                HintCard(view.scanError, kind = HintKind.DANGER, fontSize = 16.sp)
            } else if (visible && state.foreground) {
                QrScanPreview(Modifier.fillMaxWidth().height(minOf(320.dp, LocalViewport.current - 200.dp).coerceAtLeast(200.dp))
                    .clip(RoundedCornerShape(22.dp)), CameraScanMode.INIT_SEED, view.scanRevision,
                    onSeed = { it.endImport(); it.close() }, onPublic = {}, onFailure = flow::scanFailed,
                    onRunning = session::scanCameraRunning, onDrain = session::trackCameraDrain,
                    registerCleanup = session::registerSecretCleanup, onInitSeed = session::acceptScannedInitBackup)
                CardInstruction("将一个种子二维码放入取景框。", center = true)
            }
        }
        CardInitStage.IDENTITY_SCAN -> InitPage(center = !cameraPermission.granted, foot = {
            if (!cameraPermission.granted) Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
            Ghost("重新开始", enabled = enabled, onClick = flow::restartIdentityScanner)
        }) {
            if (!cameraPermission.granted) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(IconKind.SCAN, AirmailBlue, size = 36.dp)
                    CardInstruction("需要相机权限读取 PIGEON-SC1 身份备份二维码。", center = true)
                }
            } else if (view.scanError != null) {
                HintCard(view.scanError, kind = HintKind.DANGER, fontSize = 16.sp)
            } else if (visible && state.foreground) {
                QrScanPreview(Modifier.fillMaxWidth().height(minOf(320.dp, LocalViewport.current - 200.dp).coerceAtLeast(200.dp))
                    .clip(RoundedCornerShape(22.dp)), CameraScanMode.ADDRESS, view.scanRevision,
                    onSeed = { it.endImport(); it.close() },
                    onPublic = { if (it is PublicScanResult.Address) flow.acceptIdentityBackupText(it.text) },
                    onFailure = flow::identityScanFailed,
                    onRunning = session::scanCameraRunning, onDrain = session::trackCameraDrain,
                    registerCleanup = session::registerSecretCleanup)
                CardInstruction("将 PIGEON-SC1 身份备份二维码放入取景框。", center = true)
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
            Page(compactHeight = 700.dp * LocalDensity.current.fontScale, head = { CardInitProgress(view) }, foot = {
                CardActionTitle(if (repeat) "再次输入同一个密码短语" else "输入密码短语", center = true)
                if (!repeat) Tiny("仅在本次会话使用，不保存到手机。", center = true)
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
                PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled && !view.passphraseReviewing,
                    flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                    flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase, inputContext = view.stage, revision = view.passphraseRevision, read = flow::readPassphrase))
                Primary("核对密码短语",
                    enabled = enabled && !view.passphraseReviewing && view.passphraseLength > 0 && view.unicodeDigits == 0, onClick = flow::submitPassphrase)
            }) {}
            if (view.passphraseReviewing && state.foreground) PassphraseReviewPanel(view.passphraseLength, view.passphraseRevision,
                flow::readPassphrase, enabled, flow::resumePassphraseEditing, flow::confirmPassphrase)
        }
        CardInitStage.FINGERPRINT -> InitPage(center = true, foot = {
            if (view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16) {
                Tiny("贴回刚才识别的同一张卡。写入后会读回并核对账户。", center = true)
            }
            Primary(when {
                view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "指纹一致，输入 PIN"
                view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16 -> "指纹一致，贴卡写入"
                else -> "指纹一致，继续识别卡片"
            }, enabled = enabled, onClick = flow::confirmFingerprint)
            Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CardActionTitle("核对钱包指纹", center = true)
                Fingerprint(fingerprintHex(view.account))
                Tiny(if (view.passphraseUsed) "已使用密码短语。" else "未使用密码短语。", center = true)
                CardInstruction("确认与备份记录或桌面钱包一致。", Modifier.padding(top = 8.dp), center = true)
            }
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            InitPage(foot = {
                Primary("开始识别", enabled = enabled && nfcReady, onClick = flow::waitForTap)
                if (view.lockedIdentityHex != null) {
                    Ghost("清除目标卡锁定", enabled = enabled, onClick = flow::clearExpectedIdentity)
                } else {
                    Ghost("扫码锁定目标卡（可选）", enabled = enabled, onClick = flow::openIdentityScanner)
                }
            }) {
                CardInstruction("准备一张来自可信物理来源、且你自己确认过固件环境的兼容卡片。")
                HintCard("本应用当前不验证卡片硬件 CA 证书（适用于自刷卡）；如需防写种子调包，可先扫码 PIGEON-SC1 备份或使用已登记卡片。", fontSize = 16.sp)
                view.lockedIdentityHex?.let { hex ->
                    SubtleCard {
                        KeyValue("已锁定目标卡", hex.take(16) + "…")
                    }
                }
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
                if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, fontSize = 16.sp) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别", "请将卡片贴近手机背部 NFC 区域。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.SEEDED -> InitPage(center = true, foot = {
            Primary("换一张卡识别", enabled = enabled, onClick = flow::identifyAgain)
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CardActionTitle("这张卡已有钱包", center = true)
                CardInstruction("请换一张空白卡，或返回卡片钱包使用这张卡。", center = true)
            }
        }
        CardInitStage.PIN -> key(view.pinRevision) {
            val newPin = view.pinKind == CardInitPinKind.NEW
            val pinTitle = when {
                !newPin -> "输入 PIN"
                view.pinConfirming -> "再次输入新 PIN"
                else -> "设置新的 PIN"
            }
            CardPinKeyboard(
                model = view.model,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = flow::identifyAgain,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = pinTitle,
                submitLabel = if (newPin && !view.pinConfirming) "下一步" else "确认 PIN",
                notice = { CardInitProgress(view) },
                inputPrompt = {
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
                    if (newPin) CardActionTitle(pinTitle, center = true)
                    if (!newPin) CardInstruction(
                        if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "输入这张卡片的 6 位 PIN。"
                        else "输入这张卡片的 PIN，4–16 位数字。", center = true)
                    else if (!view.pinConfirming) Tiny("4–16 位数字，遗忘或锁定后无法解锁。", center = true)
                },
            )
        }
        CardInitStage.CONFIRM -> InitPage(center = true, foot = {
            Primary(if (view.setupComplete) "我已了解，贴卡写入" else "我已了解，贴卡设置", enabled = enabled, onClick = flow::acceptRisk)
            Quiet("取消", enabled = enabled, onClick = flow::declineRisk)
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                cardInitBodyTitle(view)?.let { CardActionTitle(it) }
                if (view.setupComplete) {
                    if (view.source == CardInitSource.GENERATE) {
                        SubtleCard {
                            KeyValue("钱包指纹", fingerprintHex(view.account))
                            KeyValue("密码短语", if (view.passphraseUsed) "恢复时需要" else "未使用", mono = false)
                        }
                    }
                    CardInstruction("贴回刚才识别的卡片。写入后会读回并核对账户。")
                    if (view.lockedIdentityHex != null) {
                        CardInstruction("已锁定目标卡身份，发送 PIN 或写入前都会先核对同一张卡；本应用当前不验证硬件 CA 证书（自刷卡适用）。")
                    } else if (view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_12) {
                        HintCard(CARD_INIT_RISK, kind = HintKind.WARNING, fontSize = 16.sp)
                    } else {
                        CardInstruction("发送 PIN 前会核对本次会话已确认的卡片身份。")
                    }
                } else {
                    CardNumberedList(listOf(
                        "本次只设置 PIN，不会写入钱包。",
                        "PIN 遗忘或锁定后无法解锁，请妥善保管备份。",
                        if (view.lockedIdentityHex != null) "已锁定目标卡身份；当前未验证硬件 CA 证书，请确认刷机来源可信。"
                        else CARD_INIT_RISK,
                    ))
                }
            }
        }
        CardInitStage.WRITE -> if (view.writing) InitPage(center = true) {
            TapWaiting("", title = "保持贴合", placement = CardTapPlacement.ATTACHED,
                instruction = if (view.setupComplete) "正在写入备份并核对账户。" else "正在设置卡片并核对身份。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = Ink, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady,
            if (view.setupComplete) "贴卡写入" else "贴卡设置",
            if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "写入助记词并读回账户。请贴这张已识别的卡。"
            else if (view.setupComplete) "写入备份并核对账户。贴回刚才识别的同一张卡。"
            else "完成 PIN 设置并核对卡片，不会写入种子。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.VERIFY -> if (view.writing) InitPage(center = true) {
            TapWaiting("", title = "保持贴合", placement = CardTapPlacement.ATTACHED,
                instruction = "正在只读核对卡片账户。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = Ink, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡核对",
            "写入结果未知。请贴同一张卡，用新通道只读核对；不会再次发送助记词。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.RESULT -> InitPage(center = true, foot = {
            Primary("返回卡片钱包", enabled = enabled, onClick = session::finishCardInit)
        }) {
            BigMark(Mark.OK)
            CardActionTitle("卡片账户与备份核对一致。", center = true)
            Tiny("可先导出账户，在 Sparrow 核对收款地址。", Modifier.padding(top = 8.dp), center = true)
        }
        CardInitStage.STOPPED -> InitPage {
            BigMark(Mark.ALERT)
            if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) {
                HintCard("写入命令已发出，但未完成读回。请保留助记词备份。", kind = HintKind.DANGER)
                Disclosure("查看详情", listOfNotNull(view.notice?.let { cardInitNoticeMessage(it, view.model) },
                    cardInitOutcomeMessage(view.outcome, view.model), CARD_INIT_CANCEL_NOTE), dropdown = true)
            } else {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                HintCard(cardInitOutcomeMessage(view.outcome, view.model), kind = HintKind.WARNING)
                Tiny(CARD_INIT_CANCEL_NOTE)
            }
        }
    }
}

@Composable private fun TapStage(
    view: CardInitView, nfcState: NfcReaderState, flow: CardInitFlow, enabled: Boolean, nfcReady: Boolean,
    action: String, instruction: String, animate: Boolean,
) {
    val nfcHint = if (!nfcReady) cardEntryMessage(nfcState.availability, view.model) else null
    if (view.waitingForTap) {
        Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Ghost("取消", enabled = enabled, onClick = flow::stopWaiting) }) {
            val message = nfcHint ?: if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status)
            TapWaiting(message, title = action, instruction = instruction, animate = animate)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
        }
        return
    }
    Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Primary(action, enabled = enabled && nfcReady, onClick = flow::waitForTap) }) {
        view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 16.sp) }
        nfcHint?.let { HintCard(it, fontSize = 16.sp) }
        TapWaiting("", title = action, placement = CardTapPlacement.READY, instruction = instruction, animate = animate)
    }
}

private fun cardInitProgressStep(view: CardInitView): Int? = when {
    view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> null
    else -> when (view.stage) {
    CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE ->
        if (view.setupComplete) 3 else 1
    CardInitStage.SETUP_DONE -> 1
    CardInitStage.RESULT, CardInitStage.FINGERPRINT -> 3
    CardInitStage.STOPPED, CardInitStage.SEEDED -> null
    else -> 2
    }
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
