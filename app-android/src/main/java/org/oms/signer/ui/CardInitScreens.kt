package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitPinKind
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

internal fun cardInitTitle(view: CardInitView): String = when {
    view.stage in setOf(
        CardInitStage.PIN,
        CardInitStage.CONFIRM,
        CardInitStage.WRITE,
        CardInitStage.VERIFY,
    ) && view.setupComplete -> "写入助记词"
    view.stage == CardInitStage.SOURCE -> "准备密钥"
    view.stage == CardInitStage.FINGERPRINT -> "钱包指纹"
    view.stage in setOf(CardInitStage.COPY_GUIDE, CardInitStage.SHOW_WORD) -> "抄写助记词"
    view.stage == CardInitStage.REENTER -> "核对助记词"
    view.stage == CardInitStage.BACKUP_WORDS -> "导入助记词"
    view.stage in setOf(CardInitStage.PASSPHRASE_CHOICE, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT) -> "密码短语"
    else -> "初始化卡片"
}

@Composable internal fun CardInitScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    visible: Boolean,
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
            Title("选择密钥来源", center = true)
            Sub("新建 24 词助记词，或导入已有纸质备份。", center = true)
            if (flow.restartingInterruptedSeed) HintCard("离开后已清理上次的助记词，请重新生成或导入。",
                kind = HintKind.WARNING)
            if (view.backupShown) HintCard("之前抄写的助记词不再是本流程的助记词；再次生成会得到新的一组。",
                kind = HintKind.WARNING)
            ModeCard("创建新的助记词", "由手机与卡片共同生成随机数，抄写后完整核对", enabled = enabled, appIcon = IconKind.SEED, onClick = flow::chooseGenerate)
            ModeCard("导入已有助记词", "通过应用内置安全键盘逐词输入已有备份", enabled = enabled, appIcon = IconKind.LIST, onClick = flow::chooseBackup)
        }
        CardInitStage.CARD_ENTROPY -> {
            val collecting = view.waitingForTap || view.writing
            InitPage(center = true, foot = {
                if (!collecting) {
                    Primary(
                        if (view.notice == null) "贴卡获取随机数" else "重新贴卡获取",
                        enabled = enabled && nfcReady,
                        onClick = flow::waitForTap,
                    )
                } else if (view.waitingForTap && !view.writing) {
                    Quiet("取消贴卡", enabled = enabled, onClick = flow::stopWaiting)
                }
            }) {
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (collecting) {
                    TapWaiting(
                        if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) "保持贴合" else "贴卡获取随机数",
                        instruction = if (view.writing) "正在采集卡片随机数。" else "贴在手机背面感应区，完成前请勿移开。",
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title("采集卡片随机数", center = true)
                    Sub("助记词将由手机系统与卡片安全芯片的随机数混合生成。即使其中一方存在缺陷，只要另一方正常，助记词依然具备充足随机性。", center = true)
                    CardEntropySources()
                    if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }
        CardInitStage.CARD_ENTROPY_NOTICE -> {
            val collecting = view.waitingForTap || view.writing
            val failed = view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED
            InitPage(center = true, foot = {
                if (collecting) {
                    if (view.waitingForTap && !view.writing) Quiet("取消贴卡", enabled = enabled, onClick = flow::stopWaiting)
                } else if (failed) {
                    Primary("重新贴卡获取", enabled = enabled && nfcReady, onClick = flow::retryCardRandom)
                    Ghost("仅用手机随机数生成", enabled = enabled, onClick = flow::confirmPhoneOnly)
                } else {
                    Primary("仅用手机随机数生成", enabled = enabled, onClick = flow::confirmPhoneOnly)
                }
            }) {
                if (collecting) {
                    TapWaiting(
                        if (nfcState.status in setOf(org.oms.signer.card.NfcReaderStatus.IDLE, org.oms.signer.card.NfcReaderStatus.SCANNING)) "" else cardNfcMessage(nfcState.status),
                        title = if (view.writing) "保持贴合" else "贴卡获取随机数",
                        instruction = "贴在手机背面感应区，完成前请勿移开。",
                        placement = if (view.writing) CardTapPlacement.ATTACHED else CardTapPlacement.APPROACH,
                        animate = visible && state.foreground && !state.endConfirmation,
                    )
                } else {
                    HeroBadge(IconKind.WARNING, HintKind.WARNING)
                    Title("未读到卡片随机数", center = true)
                    val reason = when (view.cardRandom) {
                        org.oms.signer.bindings.CardRandomAvailability.DISABLED -> "卡片随机数功能未开启。"
                        org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> "卡片随机数功能已锁定。"
                        org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> "卡片随机数功能不可用。"
                        else -> "建议重新贴卡读取；若多次失败，也可仅使用手机系统安全随机数生成 24 词助记词。"
                    }
                    val message = if (failed) reason else "$reason 继续将仅使用手机系统安全随机数生成 24 词助记词。"
                    Sub(message, center = true)
                }
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
            }
        }
        CardInitStage.COPY_GUIDE -> {
            val keycard = view.model == org.oms.signer.bindings.CardModel.KEYCARD4
            val sourceText = if (keycard || view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) {
                "已由手机与卡片芯片共同生成 24 词助记词。"
            } else {
                "已由手机系统安全随机源生成 24 词助记词。"
            }
            InitPage(foot = {
                Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            }) {
                Title("准备纸笔抄写助记词", center = true)
                Sub(sourceText, center = true)
                CardNumberedList(listOf(
                    "按编号将 24 个单词抄在纸上，切勿拍照或存入手机",
                    "抄完后需按顺序完整输入全部 24 词核对",
                ))
                HintCard("本机不保存助记词；离开应用或熄屏后将清空且无法再次查看。", kind = HintKind.WARNING)
            }
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary(if (view.reviewing) "返回重新核对" else "已全部抄写，开始核对",
                enabled = enabled, onClick = flow::nextWord)
        }) {
            CardInstruction(if (view.reviewing) "核对抄写内容（共 ${view.wordCount} 词），请勿拍照。" else "按编号抄写在纸上（共 ${view.wordCount} 词），请勿拍照。")
            key(view.wordRevision) { DisplayedWords(flow, words, view.wordCount) }
        }
        CardInitStage.REENTER -> {
            val mismatch = view.notice?.problem == CardInitProblem.BACKUP_MISMATCH
            if (mismatch) {
                InitPage(center = true, foot = {
                    Primary("查看完整助记词", enabled = enabled, onClick = flow::startDisplay)
                    Ghost("重新输入", enabled = enabled, onClick = flow::restartVerification)
                }) {
                    HeroBadge(IconKind.WARNING, HintKind.DANGER)
                    CardActionTitle("助记词核对未通过", center = true)
                    Sub(cardInitNoticeMessage(checkNotNull(view.notice), view.model), center = true)
                }
            } else {
                var confirmReturn by remember(view.stage) { mutableStateOf(false) }
                val hasInput = view.enteredWords > 0 || view.prefixLength > 0
                BackHandler(enabled = hasInput && view.editingPosition == null && !confirmReturn) {
                    confirmReturn = true
                }
                val controls = WordEntryControls(
                    view.wordCount, view.enteredWords, view.editingPosition, null, enabled,
                    requestTarget = {}, confirmTarget = {}, cancelTarget = {}, cancelEdit = flow::cancelReentryEdit,
                )
                WordEntryLayout(
                    controls = controls,
                    grid = WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::reentryWord, flow::editReentryWord),
                    keys = WordKeys(
                        view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                        view.enteredWords > 0 && view.editingPosition == null,
                        flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord,
                    ),
                    words = words,
                    notice = view.notice?.let { cardInitNoticeMessage(it, view.model) },
                    showWordCountSelector = false,
                    instruction = "按顺序输入抄写的 ${view.wordCount} 个词，点按已填词格可修改。",
                    header = { CardInitProgress(view) },
                    foot = {
                        Primary("继续", enabled = enabled && controls.complete, onClick = flow::confirmReentryWords)
                    },
                )
                if (confirmReturn && state.foreground) {
                    Sheet(onDismiss = { confirmReturn = false }) {
                        Title("返回查看完整助记词？", center = true)
                        Sub("返回查看原词后，当前已输入的核对内容将被清空，需从第 1 词重新核对。", center = true)
                        DangerPrimary("清空并查看原词") {
                            confirmReturn = false
                            flow.back()
                        }
                        Quiet("继续核对") { confirmReturn = false }
                    }
                }
            }
        }
        CardInitStage.BACKUP_WORDS -> {
            var confirmDiscard by remember(view.stage) { mutableStateOf(false) }
            val hasInput = view.enteredWords > 0 || view.prefixLength > 0
            BackHandler(enabled = hasInput && view.editingPosition == null && view.pendingWordCount == null && !confirmDiscard) {
                confirmDiscard = true
            }
            val checksumErr = view.notice?.problem == CardInitProblem.INVALID_CHECKSUM && view.editingPosition == null
            val controls = WordEntryControls(view.wordCount, view.enteredWords, view.editingPosition, view.pendingWordCount,
                enabled, flow::requestBackupWordCount,
                flow::confirmBackupWordCount, flow::cancelBackupWordCount, flow::cancelBackupEdit)
            WordEntryLayout(
                controls = controls,
                grid = WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::backupWord, flow::editBackupWord),
                keys = WordKeys(view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                    view.enteredWords > 0 && view.editingPosition == null,
                    flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord),
                words = words,
                notice = view.notice?.let { cardInitNoticeMessage(it, view.model) },
                showWordCountSelector = true,
                header = { CardInitProgress(view) },
                foot = {
                    if (controls.pendingTarget == null) {
                        Primary(
                            if (checksumErr) "修改后重新验证" else "继续",
                            enabled = enabled && controls.complete,
                            onClick = flow::confirmBackupWords,
                        )
                    }
                },
            )
            if (confirmDiscard && state.foreground) {
                Sheet(onDismiss = { confirmDiscard = false }) {
                    Title("放弃已输入的助记词？", center = true)
                    Sub("返回后，当前已输入的助记词将被全部清空。", center = true)
                    DangerPrimary("清空并返回") {
                        confirmDiscard = false
                        flow.back()
                    }
                    Quiet("继续输入") { confirmDiscard = false }
                }
            }
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage {
            CardActionTitle("要使用密码短语吗？", center = true)
            HintCard("密码短语不是卡片 PIN，输错会进入其他空钱包而不报错；一旦遗忘，仅凭助记词无法找回资金。", kind = HintKind.WARNING)
            ModeCard("不使用密码短语", "推荐大多数用户选择，恢复时只需 ${view.wordCount} 词助记词", enabled = enabled, appIcon = IconKind.CHECK, onClick = flow::skipPassphrase)
            ModeCard("使用密码短语", "高级功能，需单独备份，遗忘将无法恢复资金", enabled = enabled, appIcon = IconKind.KEY, onClick = flow::enterPassphrase)
            if (view.source == CardInitSource.GENERATE) Tiny("设置新密码短语需输入两次并另行纸笔备份。")
        }
        CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> {
            val repeat = view.stage == CardInitStage.PASSPHRASE_REPEAT
            if (!repeat && view.passphraseReviewing) {
                BackHandler(enabled = true) { flow.resumePassphraseEditing() }
                InitPage(foot = {
                    Primary(
                        if (view.source == CardInitSource.GENERATE) "确认无误，再次输入" else "确认继续",
                        enabled = enabled,
                        onClick = flow::confirmPassphrase,
                    )
                    Quiet("返回修改", enabled = enabled, onClick = flow::resumePassphraseEditing)
                }) {
                    CardActionTitle("核对密码短语", center = true)
                    Sub(
                        if (view.source == CardInitSource.GENERATE) "请逐格确认字符、大小写与符号完全一致，下一步将再次输入核对。"
                        else "请逐格确认字符、大小写与符号完全一致。",
                        center = true,
                    )
                    PassphraseReviewContent(view.passphraseLength, view.passphraseRevision, view.stage, flow::readPassphrase)
                }
            } else {
                var confirmDiscard by remember(view.stage) { mutableStateOf(false) }
                BackHandler(enabled = view.passphraseLength > 0 && !confirmDiscard) {
                    confirmDiscard = true
                }
                Page(compactHeight = 700.dp * LocalDensity.current.fontScale, centerBody = true, head = { CardInitProgress(view) }, foot = {
                    PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled,
                        flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                        flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase,
                        inputContext = view.stage, revision = view.passphraseRevision, read = flow::readPassphrase))
                    Primary(
                        if (repeat) "确认继续" else "核对密码短语",
                        enabled = enabled && view.passphraseLength > 0 && view.unicodeDigits == 0,
                        onClick = if (repeat) flow::submitAndConfirmRepeatPassphrase else flow::submitPassphrase,
                    )
                }) {
                    CardActionTitle(if (repeat) "再次输入密码短语" else "输入密码短语", center = true)
                    Sub(
                        if (repeat) "再次输入刚才的密码短语，确认大小写与符号无误。"
                        else "严格区分大小写与前后空格；本机不保存，恢复钱包时须原样输入。",
                        center = true,
                    )
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                }
                if (confirmDiscard && state.foreground) {
                    Sheet(onDismiss = { confirmDiscard = false }) {
                        Title("放弃已输入的密码短语？", center = true)
                        Sub("返回后，当前已输入的密码短语内容将被清空。", center = true)
                        DangerPrimary("确认返回并清空") {
                            confirmDiscard = false
                            flow.backFromPassphrase()
                        }
                        Quiet("继续输入") { confirmDiscard = false }
                    }
                }
            }
        }
        CardInitStage.FINGERPRINT -> InitPage(foot = {
            val nextLabel = if (view.source == CardInitSource.GENERATE) "已记下，继续" else "指纹一致，继续"
            Primary(nextLabel, enabled = enabled, onClick = flow::confirmFingerprint)
            if (view.source != CardInitSource.GENERATE) {
                Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
            }
        }) {
            Title(if (view.source == CardInitSource.GENERATE) "记下钱包指纹" else "核对钱包指纹", center = true)
            FingerprintBadgeCard(
                fingerprintHex(view.account),
                sourceLabel = if (view.passphraseUsed) "已使用密码短语" else "未使用密码短语",
                light = true,
            )
            Sub(
                if (view.source == CardInitSource.GENERATE) {
                    "请将这 8 位钱包指纹记在对应备份旁，今后恢复或连接观察钱包时用于核对是否为同一钱包。"
                } else {
                    "请对照备份记录或观察钱包设置中的 8 位指纹确认一致（首次使用新卡时可记下此指纹作为日后核对依据）。"
                },
                center = true,
            )
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            InitPage(center = true, foot = {
                Primary("贴卡识别", enabled = enabled && nfcReady, onClick = flow::waitForTap)
            }) {
                HeroBadge(IconKind.CARD, HintKind.INFO)
                Title("初始化新卡", center = true)
                Sub("请使用来源可信的空白卡片，在没有旁人的地方操作。初始化完成后，本机会自动记住这张卡。", center = true)
                view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                if (!nfcReady) cardEntryMessage(nfcState.availability, view.model)?.let { HintCard(it, kind = HintKind.WARNING) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别", "贴在手机背面感应区，完成前请勿移开。本步无需输入 PIN。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.SEEDED -> InitPage(center = true, foot = {
            Primary("换一张卡识别", enabled = enabled, onClick = flow::identifyAgain)
        }) {
            HeroBadge(IconKind.WARNING, HintKind.WARNING)
            Title("这张卡已有钱包", center = true)
            Sub("请换一张空白卡；若要使用卡内现有钱包，请回首页「添加钱包」；若要清空重来，请前往「重置卡片」。", center = true)
        }
        CardInitStage.PIN -> key(view.pinRevision) {
            val newPin = view.pinKind == CardInitPinKind.NEW
            val pinTitle = when {
                !newPin -> "输入 PIN"
                view.pinConfirming -> "再次输入卡片 PIN"
                else -> "设置卡片 PIN"
            }
            CardPinKeyboard(
                model = view.model,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = flow::identifyAgain,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = pinTitle,
                submitLabel = "继续",
                notice = { CardInitProgress(view) },
                inputPrompt = {
                    view.notice?.let { HintCard(cardInitNoticeMessage(it, view.model), kind = HintKind.DANGER) }
                    CardActionTitle(pinTitle, center = true)
                    val instruction = when {
                        flow.checkingInterruptedWrite -> "请输入刚才那张卡的 PIN。下一步只核对写入结果。"
                        !newPin && view.model == org.oms.signer.bindings.CardModel.KEYCARD4 -> "输入这张卡片的 6 位 PIN。"
                        !newPin -> "输入这张卡片的 PIN，4–16 位数字。"
                        view.pinConfirming -> "再次输入刚才的 PIN 确认无误，请牢记并妥善保管。"
                        else -> "支持 4–16 位数字，建议 6–8 位。该型号无 PUK，遗忘或锁定后无法解锁。"
                    }
                    Sub(instruction, center = true)
                },
            )
        }
        CardInitStage.CONFIRM -> InitPage(foot = {
            Primary(if (view.setupComplete) "贴卡写入" else "贴卡设置", enabled = enabled, onClick = flow::acceptRisk)
            Quiet("取消", enabled = enabled, onClick = flow::declineRisk)
        }) {
            if (view.setupComplete) {
                Title("确认写入卡片", center = true)
                Sub("请核对下方钱包指纹与纸质备份一致，再贴卡写入。", center = true)
                SubtleCard {
                    KeyValue("钱包指纹", fingerprintHex(view.account))
                    KeyValue("密码短语", if (view.passphraseUsed) "恢复时需要" else "未使用", mono = false)
                }
                Disclosure("写入后无法读出助记词", listOf("助记词经加密通道写入硬件卡安全芯片后，无法再从卡内导出明文。请务必保管好纸质备份。", CARD_INIT_RISK))
            } else {
                Title("确认设置 PIN", center = true)
                Sub("将在未记录身份的卡片上设置日常 PIN，请在私密安全环境中操作。", center = true)
                CardNumberedList(listOf(
                    "本次只设置 PIN，不会写入钱包。",
                    "PIN 遗忘或锁定后无法解锁，请妥善保管备份。",
                ))
                Disclosure("为什么先设置 PIN", listOf(CARD_INIT_RISK))
            }
        }
        CardInitStage.WRITE -> if (view.writing) InitPage(center = true) {
            TapWaiting("", title = if (view.setupComplete) "正在写入助记词" else "正在设置 PIN", placement = CardTapPlacement.ATTACHED,
                instruction = "贴在手机背面感应区，完成前请勿移开。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = TextPrimary, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady,
            if (view.setupComplete) "贴卡写入" else "贴卡设置",
            if (view.setupComplete) "请贴回刚才识别的同一张卡，完成前请勿移开。" else "完成 PIN 设置并核对卡片，不会写入助记词。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.VERIFY -> if (view.writing) InitPage(center = true) {
            TapWaiting("", title = "保持贴合", placement = CardTapPlacement.ATTACHED,
                instruction = "正在只读核对卡片状态。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = TextPrimary, trackColor = Soft)
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "核对写入结果",
            "写入中途连接中断。请留好纸质备份，贴回同一张卡只读确认状态（不会重复写入）。",
            animate = visible && state.foreground && !state.endConfirmation)
        CardInitStage.RESULT -> InitPage(center = true) { }
        CardInitStage.STOPPED -> InitPage {
            HeroBadge(IconKind.WARNING, if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) HintKind.DANGER else HintKind.WARNING)
            val isUnknownOutcome = view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP
            val summaryText = if (isUnknownOutcome) {
                "写入命令可能已经发出，结果尚未核实。请保留助记词备份。"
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
                Disclosure("查看详情", details)
            }
        }
    }
}

@Composable private fun CardEntropySources() {
    Column(
        Modifier.fillMaxWidth().clip(AppShape.Large).background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            @Composable fun Source(label: String, description: String, background: Color, border: Color, foreground: Color, modifier: Modifier) {
                Column(modifier.clip(AppShape.Inset).background(background).border(1.dp, border, AppShape.Inset)
                    .padding(horizontal = 8.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, style = AppText.Caption, color = foreground, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Text("256-bit", style = AppText.H2, color = DeepInk, fontWeight = FontWeight.Bold)
                    Text(description, style = AppText.Caption, color = TextTertiary, textAlign = TextAlign.Center)
                }
            }
            Source("手机系统", "系统随机数", InfoBg, InfoOutline, BrandBlue, Modifier.weight(1f))
            Text("+", style = AppText.H1, color = BrandBlue)
            Source("卡片芯片", "芯片随机数", SuccessBg, SuccessOutline, Color(0xff047857), Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().clip(AppShape.Control).background(IconWellBg)
            .padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("共同混合生成", style = AppText.Caption, color = TextSecondary, fontWeight = FontWeight.SemiBold)
            Text("24 个助记词", style = AppText.Caption, color = DeepInk, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable internal fun CardInitializationComplete(model: org.oms.signer.bindings.CardModel?, onHome: () -> Unit) {
    Page(centerBody = true, head = {
        if (model == org.oms.signer.bindings.CardModel.KEYCARD4) KeycardSetupStepHint(3)
        else CardWorkflowProgress(3)
    }, foot = { Primary("返回首页", onClick = onHome) }) {
        Box(Modifier.size(54.dp).clip(CircleShape).background(SuccessBg).border(1.dp, SuccessOutline, CircleShape),
            contentAlignment = Alignment.Center) { Icon(IconKind.CHECK, OfflineGreen, size = 24.dp) }
        Title("写卡完成，秘密已清空", center = true)
        Sub("助记词已写入卡片安全芯片并完成核对，手机不保存助记词。", center = true)
        Column(Modifier.fillMaxWidth().clip(AppShape.Large).background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large).padding(horizontal = 16.dp, vertical = 4.dp)) {
            @Composable fun StatusRow(label: String, value: String, color: Color) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, style = AppText.Secondary, color = TextTertiary)
                    Text(value, style = AppText.Secondary, color = color, fontWeight = FontWeight.SemiBold)
                }
            }
            StatusRow("临时助记词缓存", "已清除", OfflineGreen)
            Hairline()
            StatusRow("本次开卡流程", "已安全关闭", OfflineGreen)
            Hairline()
            StatusRow("手机留存秘密", "不保存助记词", DeepInk)
        }
    }
}

@Composable private fun TapStage(
    view: CardInitView, nfcState: NfcReaderState, flow: CardInitFlow, enabled: Boolean, nfcReady: Boolean,
    action: String, instruction: String, animate: Boolean,
) {
    val nfcHint = if (!nfcReady) cardEntryMessage(nfcState.availability, view.model) else null
    if (view.waitingForTap) {
        Page(centerBody = true, head = { CardInitProgress(view) }, foot = { Quiet("取消贴卡", enabled = enabled, onClick = flow::stopWaiting) }) {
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
        CardInitStage.VERIFY, CardInitStage.RESULT, CardInitStage.FINGERPRINT -> 3
        CardInitStage.SEEDED -> 1
        CardInitStage.STOPPED -> null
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
            drawRoundRect(SurfaceWhite, Offset(x, top), cellSize, radius)
            drawRoundRect(Line, Offset(x, top), cellSize, radius, style = Stroke(1.dp.toPx()))
            val canvas = drawContext.canvas.nativeCanvas
            paint.textSize = 11.sp.toPx()
            paint.color = TextTertiary.toArgb()
            paint.textScaleX = 1f
            val y = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText((position + 1).toString().padStart(2, '0'), x + 8.dp.toPx(), y, paint)
            paint.textSize = 16.sp.toPx()
            paint.color = TextPrimary.toArgb()
            val wordX = x + 32.dp.toPx()
            val available = cellSize.width - 36.dp.toPx()
            val width = paint.measureText(words[index])
            if (width > available && available > 0) paint.textScaleX = available / width
            val baseline = top + cellSize.height / 2 - (paint.ascent() + paint.descent()) / 2
            canvas.drawText(words[index], wordX, baseline, paint)
        }
    }
}
