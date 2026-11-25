package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
internal const val CARD_INIT_RISK = "本应用当前不验证卡片硬件出厂证书（自刷卡适用，请确认刷机环境与卡片来源可信）；未保存卡片身份信息时首次发送 PIN，附近冒充设备可能截获 PIN。请在私密安全环境中操作。"

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02X".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String = when (view.stage) {
    CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE -> "获取随机数"
    CardInitStage.COPY_GUIDE -> "抄写助记词"
    CardInitStage.SHOW_WORD -> if (view.reviewing) "查看助记词" else "抄写助记词"
    CardInitStage.REENTER -> "核对助记词"
    CardInitStage.BACKUP_WORDS -> "输入助记词"
    CardInitStage.BACKUP_SCAN -> "扫描 SeedQR"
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
    CardInitStage.SOURCE -> "写入密钥"
    CardInitStage.BACKUP_ENTRY -> "导入助记词"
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
                kind = HintKind.WARNING)
            ModeCard("创建新的助记词", "生成助记词，抄写后完整核对", enabled = enabled, appIcon = IconKind.SEED, onClick = flow::chooseGenerate)
            ModeCard("导入已有助记词", "扫描二维码或输入助记词", enabled = enabled, appIcon = IconKind.QR, onClick = flow::chooseBackup)
        }
        CardInitStage.CARD_ENTROPY -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val tapTitle = if (keycard) "贴卡获取随机数" else "贴回同一张卡"
            InitPage(center = true, foot = {
                if (!view.waitingForTap && !view.writing) Primary(if (view.notice == null) "贴卡获取随机数" else "重新贴卡获取",
                    enabled = enabled, onClick = flow::waitForTap)
            }) {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (view.waitingForTap || view.writing) {
                    TapWaiting(if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) "保持贴合" else tapTitle,
                        instruction = if (view.writing) "正在采集卡片随机数。" else "把卡片贴在手机背面感应区，震动或跳转前不要移开（若无反应，可缓慢上下移动卡片寻找感应区）。",
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation)
                } else {
                    TapWaiting("", title = "", placement = CardTapPlacement.READY,
                        instruction = "由手机和卡片共同生成随机数，更安全")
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
            HintCard(reason + fallback, kind = HintKind.WARNING)
            if (view.waitingForTap || view.writing) TapWaiting(cardNfcMessage(nfcState.status),
                title = if (view.writing) "保持贴合" else "重新贴卡获取",
                instruction = "请贴回刚才识别的同一张卡。",
                placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                animate = visible && state.foreground && !state.endConfirmation)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
        }
        CardInitStage.COPY_GUIDE -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            InitPage(center = true, foot = {
                Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (keycard || view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) {
                        SubtleCard {
                            CardInstruction("由手机和卡片共同生成随机数，更安全", center = true)
                        }
                        Disclosure(
                            "为什么更安全",
                            listOf("助记词由手机与卡片芯片各自提供的随机数混合产生。即便任意一方出现随机性缺陷，只要另一方正常，最终生成的助记词依然具备充足、可靠的随机安全性。"),
                            dropdown = true,
                        )
                    } else {
                        SubtleCard {
                            CardInstruction("本次仅用手机系统随机数生成助记词", center = true)
                            Tiny("已由手机系统安全随机源生成 24 词助记词。", center = true)
                        }
                    }
                    CardNumberedList(listOf(
                        "按编号抄在纸上，不要拍照或保存到手机。",
                        "抄完后需按顺序重新输入全部词进行核对。",
                    ))
                    HintCard("本机不保存；离开应用或锁屏后无法再次显示。", kind = HintKind.WARNING)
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
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                Ghost("查看完整助记词", enabled = enabled, onClick = flow::startDisplay)
            }
            WordKeypad(WordKeys(view.position, view.prefixLength, view.inputRevision, enabled, view.position > 0,
                flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord), words)
        }
        CardInitStage.BACKUP_ENTRY -> InitPage {
            CardInstruction("请在无人窥视的环境中操作。", center = true)
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
            Column {
                ListRow(IconKind.SCAN, "扫描 SeedQR", "SeedQR 或 CompactSeedQR",
                    enabled = enabled && cameraPermission.granted, onClick = flow::showScanner)
                ListRow(IconKind.LIST, "输入助记词", "使用应用内键盘逐词输入", enabled = enabled) { flow.startBackupWords(12) }
            }
            if (!cameraPermission.granted) Tiny("扫描需要相机权限。")
        }
        CardInitStage.BACKUP_WORDS -> {
            var confirmDiscard by remember { mutableStateOf(false) }
            val hasEnteredWords = view.enteredWords > 0 && view.editingPosition == null && view.pendingWordCount == null
            BackHandler(enabled = hasEnteredWords && !confirmDiscard) {
                confirmDiscard = true
            }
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
            if (confirmDiscard) {
                Sheet(onDismiss = { confirmDiscard = false }) {
                    Title("放弃已输入的助记词？")
                    Sub("返回后，当前已输入的 ${view.enteredWords} 个单词将被全部清空。")
                    DangerPrimary("确认返回并清空") {
                        confirmDiscard = false
                        flow.back()
                    }
                    Ghost("继续输入") { confirmDiscard = false }
                }
            }
        }
        CardInitStage.BACKUP_SCAN -> InitPage(center = !cameraPermission.granted, foot = {
            if (!cameraPermission.granted) Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
            if (view.scanError != null) Ghost("重新扫描", enabled = enabled, onClick = flow::restartScanner)
        }) {
            ScannerViewport(
                permissionGranted = cameraPermission.granted,
                permissionBlocked = cameraPermission.blocked,
                visible = visible,
                foreground = state.foreground,
                scanError = view.scanError,
                scanPercent = 0,
                prompt = "将一个种子二维码放入取景框。",
            ) {
                QrScanPreview(
                    Modifier.fillMaxWidth().height(minOf(260.dp, LocalViewport.current - 240.dp).coerceAtLeast(180.dp))
                        .clip(RoundedCornerShape(8.dp)),
                    CameraScanMode.INIT_SEED,
                    view.scanRevision,
                    onSeed = { it.endImport(); it.close() },
                    onPublic = {},
                    onFailure = flow::scanFailed,
                    onRunning = session::scanCameraRunning,
                    onDrain = session::trackCameraDrain,
                    registerCleanup = session::registerSecretCleanup,
                    onInitSeed = session::acceptScannedInitBackup,
                )
            }
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage {
            HintCard("注意：密码短语不是日常解锁 PIN！它会与助记词共同生成一个独立钱包，写入后日常贴卡只需要输入 PIN。若遗忘密码短语，仅凭助记词也无法恢复资产。", kind = HintKind.WARNING)
            ModeCard("不使用（推荐）", "大多数人选这项，日常只需助记词", enabled = enabled, accented = true, appIcon = IconKind.CIRCLE, onClick = flow::skipPassphrase)
            ModeCard("使用密码短语", "高级功能，忘记密码短语将无法恢复资金", enabled = enabled, appIcon = IconKind.KEYBOARD, onClick = flow::enterPassphrase)
            if (view.source == CardInitSource.GENERATE) CardInstruction("设置新密码短语需输入两次并另行纸笔备份。")
        }
        CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> {
            val repeat = view.stage == CardInitStage.PASSPHRASE_REPEAT
            var confirmDiscard by remember { mutableStateOf(false) }
            BackHandler(enabled = view.passphraseLength > 0 && !view.passphraseReviewing && !confirmDiscard) {
                confirmDiscard = true
            }
            Page(compactHeight = 700.dp * LocalDensity.current.fontScale, head = { CardInitProgress(view) }, foot = {
                CardActionTitle(if (repeat) "再次输入同一个密码短语" else "输入密码短语", center = true)
                if (!repeat) Tiny("仅在本次使用，不保存到手机。", center = true)
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled && !view.passphraseReviewing,
                    flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                    flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase, inputContext = view.stage, revision = view.passphraseRevision, read = flow::readPassphrase))
                Primary("核对密码短语",
                    enabled = enabled && !view.passphraseReviewing && view.passphraseLength > 0 && view.unicodeDigits == 0, onClick = flow::submitPassphrase)
            }) {}
            if (view.passphraseReviewing && state.foreground) PassphraseReviewPanel(view.passphraseLength, view.passphraseRevision,
                flow::readPassphrase, enabled, flow::resumePassphraseEditing, flow::confirmPassphrase)
            if (confirmDiscard) {
                Sheet(onDismiss = { confirmDiscard = false }) {
                    Title("放弃已输入的密码短语？")
                    Sub("返回后，当前已输入的密码短语内容将被清空。")
                    DangerPrimary("确认返回并清空") {
                        confirmDiscard = false
                        flow.backFromPassphrase()
                    }
                    Ghost("继续输入") { confirmDiscard = false }
                }
            }
        }
        CardInitStage.FINGERPRINT -> InitPage(center = true, foot = {
            if (view.model != org.oms.signer.bindings.CardModel.KEYCARD4) {
                Tiny("请贴回刚才识别的同一张卡，写入后会自动核对账户。", center = true)
            }
            val nextLabel = when {
                view.source == CardInitSource.GENERATE && view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "已抄好，输入 PIN"
                view.source == CardInitSource.GENERATE -> "已抄好，贴卡写入"
                view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "指纹一致，输入 PIN"
                else -> "指纹一致，贴卡写入"
            }
            Primary(nextLabel, enabled = enabled, onClick = flow::confirmFingerprint)
            if (view.source != CardInitSource.GENERATE) {
                Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
            }
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CardActionTitle(if (view.source == CardInitSource.GENERATE) "记下钱包指纹" else "核对钱包指纹", center = true)
                FingerprintBadgeCard(fingerprintHex(view.account), sourceLabel = if (view.passphraseUsed) "已使用密码短语" else "未使用密码短语")
                CardInstruction(
                    if (view.source == CardInitSource.GENERATE) {
                        "这是新钱包的 8 位指纹，请顺手抄在助记词纸旁边，以后导入观察钱包或恢复时用来核对。"
                    } else {
                        "请对照备份记录或观察钱包设置中的 8 位指纹确认一致（首次使用新卡时可记下此指纹作为日后核对依据）。"
                    },
                    Modifier.padding(top = 4.dp),
                    center = true,
                )
            }
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            InitPage(foot = {
                Primary("贴卡识别", enabled = enabled && nfcReady, onClick = flow::waitForTap)
            }) {
                CardInstruction("大约需要 5–10 分钟。请准备一张空白卡片、纸和笔，在没有旁人的地方进行。")
                HintCard("请确认卡片来自可信渠道，并在无人旁观的私密环境中完成初始化。",
                    details = listOf(
                        "本应用支持官方卡与自行烧录的开源卡片（不验证硬件出厂证书）。",
                        "设置 PIN 成功后，应用会自动记住这张卡片，防止后续步骤被调包。",
                    ),
                    kind = HintKind.INFO)
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, kind = HintKind.WARNING) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别", "把卡片贴在手机背面感应区，震动或跳转前不要移开（若无反应，可缓慢上下移动卡片寻找感应区）。这一步不需要输入 PIN。",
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
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                    if (newPin) CardActionTitle(pinTitle, center = true)
                    if (!newPin) CardInstruction(
                        if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "输入这张卡片的 6 位 PIN。"
                        else "输入这张卡片的 PIN，4–16 位数字。", center = true)
                    else if (!view.pinConfirming) Tiny("推荐 6–8 位数字，不要使用生日或简单连续数字。遗忘或锁定后无法解锁。", center = true)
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
                    val coreSummary = if (view.lockedIdentityHex != null) {
                        "已锁定目标卡身份，贴卡前会先核对同一张卡；请确认刷机环境与卡片来源可信。"
                    } else if (view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_12) {
                        "未保存卡片身份信息时首次发送 PIN，请在私密安全环境中操作。"
                    } else {
                        "发送 PIN 前会核对本次已确认的卡片身份。"
                    }
                    HintCard(coreSummary, kind = if (view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_12 && view.lockedIdentityHex == null) HintKind.WARNING else HintKind.INFO)
                    Disclosure("了解详情", listOf(CARD_INIT_RISK), dropdown = true)
                } else {
                    CardNumberedList(listOf(
                        "本次只设置 PIN，不会写入钱包。",
                        "PIN 遗忘或锁定后无法解锁，请妥善保管备份。",
                    ))
                    HintCard(
                        if (view.lockedIdentityHex != null) "已锁定目标卡身份；请确认卡片来源可信。"
                        else "请在私密安全环境中操作，确认卡片来源可信。",
                        kind = HintKind.WARNING,
                    )
                    Disclosure("了解详情", listOf(CARD_INIT_RISK), dropdown = true)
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
            Primary("保存到我的钱包", enabled = enabled) { session.finishCardInit(saveToWallets = true) }
            if (!state.enrollingWallet) {
                Ghost("暂不保存，返回卡片工具", enabled = enabled) { session.finishCardInit(saveToWallets = false) }
            }
        }) {
            BigMark(Mark.OK)
            CardActionTitle(if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) "钱包已写入" else "钱包已创建", center = true)
            Tiny(if (state.enrollingWallet) "将在首页确认钱包名称并进入新钱包。"
                else "可将此卡保存到我的钱包，或暂不保存返回卡片工具。", Modifier.padding(top = 8.dp), center = true)
        }
        CardInitStage.STOPPED -> InitPage {
            BigMark(Mark.ALERT)
            val isUnknownOutcome = view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP
            val summaryText = if (isUnknownOutcome) {
                "写入命令已发出，但未完成读回。请保留助记词备份。"
            } else {
                view.notice?.let { cardInitNoticeMessage(it, view.model) } ?: cardInitOutcomeMessage(view.outcome, view.model)
            }
            HintCard(summaryText, kind = if (isUnknownOutcome) HintKind.DANGER else HintKind.WARNING)
            Tiny(CARD_INIT_CANCEL_NOTE)
            val details = listOfNotNull(
                view.notice?.let { cardInitNoticeMessage(it, view.model) },
                cardInitOutcomeMessage(view.outcome, view.model),
            ).distinct()
            if (details.isNotEmpty()) {
                Disclosure("查看详情", details, dropdown = true)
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
            view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
        }
        return
    }
    Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Primary(action, enabled = enabled && nfcReady, onClick = flow::waitForTap) }) {
        view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
        nfcHint?.let { HintCard(it, kind = HintKind.WARNING) }
        TapWaiting("", title = action, placement = CardTapPlacement.READY, instruction = instruction, animate = animate)
    }
}

private fun cardInitProgressStep(view: CardInitView): Int? = when {
    view.model == org.oms.signer.bindings.CardModel.KEYCARD4 ->
        if (view.stage in setOf(CardInitStage.STOPPED, CardInitStage.SEEDED)) null else 3
    else -> when (view.stage) {
        CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE ->
            if (view.setupComplete) 3 else 1
        CardInitStage.RESULT, CardInitStage.FINGERPRINT -> 3
        CardInitStage.STOPPED, CardInitStage.SEEDED -> null
        else -> 2
    }
}

@Composable private fun CardInitProgress(view: CardInitView) {
    val step = cardInitProgressStep(view) ?: return
    if (view.model == org.oms.signer.bindings.CardModel.KEYCARD4) KeycardSetupStepHint(step)
    else CardWorkflowProgress(step)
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
