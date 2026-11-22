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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
internal const val CARD_INIT_RISK = "本应用当前不验证卡片硬件出厂证书（自刷卡适用，请确认刷机环境与卡片来源可信）；未保存卡片识别码时首次发送 PIN 码，附近冒充设备可能截获 PIN。请在私密安全环境中操作。"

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
        CardInitStage.SETUP_DONE -> {
            val defaultLabel = remember(view.setupIdentityKeyHex, view.model) {
                session.nextDefaultCardLabel(view.model)
            }
            var cardLabel by remember(view.setupIdentityKeyHex, defaultLabel) { mutableStateOf(defaultLabel) }
            InitPage(center = true, foot = {
                Primary("准备备份", enabled = enabled, onClick = flow::continueToSeed)
                if (view.setupIdentityKeyHex != null && !view.setupIdentityRegistered) {
                    Ghost("验证设备锁屏并登记这张卡",
                        enabled = enabled && org.oms.signer.session.normalizeCardLabel(cardLabel) != null) {
                        flow.registerCompletedSetupIdentity(cardLabel)
                    }
                }
            }) {
                BigMark(Mark.OK)
                CardInstruction("PIN 码已设置，现在可以创建或导入助记词。", center = true)
                view.setupIdentityKeyHex?.let { hex ->
                    if (view.setupIdentityRegistered) {
                        HintCard("已登记这张卡（$cardLabel）；接下来的取随机数与写入助记词都会自动核对是否为同一张卡。", kind = HintKind.INFO, fontSize = 15.sp)
                    } else {
                        Tiny("建议先登记这张卡：后续写入助记词与日常签名时，手机都能自动认出它。", center = true)
                        CardLabelField(
                            value = cardLabel,
                            onValueChange = { cardLabel = it },
                            enabled = enabled,
                            placeholder = defaultLabel,
                        )
                    }
                    Disclosure("查看卡片公钥", listOf("卡片公钥（不同于 8 位钱包指纹）：", hex.chunked(22).joinToString("\n")), dropdown = true)
                }
                view.setupIdentityRegisterError?.let { HintCard(it, kind = HintKind.DANGER, fontSize = 15.sp) }
            }
        }
        CardInitStage.CARD_ENTROPY -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val tapTitle = if (keycard) "贴卡获取硬件随机数" else "贴回同一张卡，获取硬件随机数"
            InitPage(center = true, foot = {
                if (!view.waitingForTap && !view.writing) Primary(if (view.notice == null) "贴卡获取随机数" else "重新贴卡获取",
                    enabled = enabled, onClick = flow::waitForTap)
            }) {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 15.sp) }
                if (view.waitingForTap || view.writing) {
                    TapWaiting(if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) "保持贴合" else tapTitle,
                        instruction = if (view.writing) "正在采集卡片芯片随机数。" else "将卡片贴近手机背面，采集芯片随机数并与手机随机数混合。",
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = "", placement = CardTapPlacement.READY,
                        instruction = tapTitle)
                }
                SubtleCard {
                    CardInstruction("手机随机数 ＋ 卡片芯片随机数", center = true)
                    Tiny("双源混合生成 24 词助记词：只要手机或卡片任意一方随机数正常，生成的助记词即具备充足的随机安全性。", center = true)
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
                org.oms.signer.bindings.CardRandomAvailability.DISABLED -> "卡片随机数功能未开启。"
                org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> "卡片随机数功能已锁定。"
                org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> "卡片随机数功能不可用。"
                else -> "未能读取到卡片芯片随机数。"
            }
            val fallback = if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED)
                "你可以重新贴卡尝试，或选择仅用手机系统安全随机数生成 24 词助记词。" else "继续将仅使用手机系统安全随机数生成 24 词助记词。"
            HintCard(reason + fallback, kind = HintKind.WARNING, fontSize = 15.sp)
            if (view.waitingForTap || view.writing) TapWaiting(cardNfcMessage(nfcState.status),
                title = if (view.writing) "保持贴合" else "重新贴卡获取",
                instruction = "请贴回刚才识别的同一张卡。",
                placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                animate = visible && state.foreground && !state.endConfirmation)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 15.sp) }
        }
        CardInitStage.COPY_GUIDE -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            InitPage(center = true, foot = {
                Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (keycard || view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) {
                        SubtleCard {
                            CardInstruction("手机随机数 ＋ 卡片芯片随机数", center = true)
                            Tiny("已采用双源安全混合生成 24 词助记词", center = true)
                            Divider()
                            Tiny("为什么更安全：助记词由手机与卡片芯片各自提供的随机数混合产生。即便任意一方出现随机性缺陷，只要另一方正常，最终生成的助记词依然具备充足、可靠的随机安全性。", center = false)
                        }
                    } else {
                        SubtleCard {
                            CardInstruction("本次仅用手机系统随机数生成助记词", center = true)
                            Tiny("已由手机系统安全随机源生成 24 词助记词。", center = true)
                        }
                    }
                    CardNumberedList(listOf(
                        "按编号抄在纸上，不要拍照或保存到手机。",
                        "抄完后需按顺序重新输入全部词进行核对。",
                        "本机不保存；离开应用或锁屏后无法再次显示。",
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
            Primary("不使用密码短语（推荐大多数用户）", enabled = enabled, onClick = flow::skipPassphrase)
            Ghost("输入密码短语（高级用户）", enabled = enabled, onClick = flow::enterPassphrase)
        }) {
            HintCard("注意：密码短语不是日常解锁 PIN 码！它会与助记词共同生成一个独立钱包，写入后日常贴卡只需要输入 PIN 码。若遗忘密码短语，仅凭助记词也无法恢复资产。", kind = HintKind.WARNING)
            if (view.source == CardInitSource.GENERATE) CardInstruction("设置新密码短语需输入两次并另行纸笔备份。")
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
            if (view.model != org.oms.signer.bindings.CardModel.KEYCARD4) {
                Tiny("请贴回刚才识别的同一张卡，写入后会自动核对账户。", center = true)
            }
            Primary(
                if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "指纹一致，输入 PIN"
                else "指纹一致，贴卡写入",
                enabled = enabled, onClick = flow::confirmFingerprint
            )
            Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CardActionTitle("核对钱包指纹", center = true)
                FingerprintBadgeCard(fingerprintHex(view.account), sourceLabel = if (view.passphraseUsed) "已使用密码短语" else "未使用密码短语")
                CardInstruction("请对照备份记录或桌面钱包中的 8 位指纹确认一致。", Modifier.padding(top = 4.dp), center = true)
            }
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            var showLockOption by remember(view.lockedIdentityHex) { mutableStateOf(view.lockedIdentityHex != null) }
            InitPage(foot = {
                Primary("开始识别", enabled = enabled && nfcReady, onClick = flow::waitForTap)
                if (view.lockedIdentityHex != null) {
                    Ghost("清除目标卡锁定", enabled = enabled, onClick = flow::clearExpectedIdentity)
                } else if (!showLockOption) {
                    Quiet("已在其他手机保存过卡片识别码？扫码锁定 ⌄", enabled = enabled) { showLockOption = true }
                } else {
                    Ghost("扫码锁定目标卡（可选）", enabled = enabled, onClick = flow::openIdentityScanner)
                }
            }) {
                CardInstruction("请准备一张来源可靠的空白硬件卡片。")
                HintCard("请确认卡片来自可信渠道，并在无人旁观的私密环境中完成初始化。",
                    details = listOf(
                        "本应用支持官方卡与自行烧录的开源卡片（不验证硬件出厂证书）。",
                        "设置 PIN 码成功后，应用会提示你将这张卡保存为已登记卡片，防止后续步骤被调包。",
                    ),
                    kind = HintKind.INFO, fontSize = 15.sp)
                view.lockedIdentityHex?.let { hex ->
                    SubtleCard {
                        KeyValue("已锁定目标卡", hex.take(16) + "…")
                    }
                }
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER, fontSize = 15.sp) }
                if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, fontSize = 15.sp) }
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
            Primary(if (state.enrollingWallet) "继续保存钱包档案" else "返回卡片钱包",
                enabled = enabled, onClick = session::finishCardInit)
        }) {
            BigMark(Mark.OK)
            CardActionTitle("钱包创建成功，与备份核对一致。", center = true)
            Tiny(if (state.enrollingWallet) "会话清理后，将在首页保存默认单签账户。"
                else "返回首页可将这张卡添加为常用钱包，或临时贴卡使用。", Modifier.padding(top = 8.dp), center = true)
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
