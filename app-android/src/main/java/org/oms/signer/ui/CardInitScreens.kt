package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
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

/** Shown on the source page and before writing; docs/02 section 5.1. */
internal const val CARD_INIT_RISK = "本 App 不验证卡片来源（不论正品还是自刷），只用于无资金测试"
private val riskDetails = listOf(
    "首次发送 PIN 前无法认证卡片身份，主动中间人可能读取 PIN。请只在可信环境中操作。",
    "识别卡片只读取公开状态（SELECT 与 GET_STATUS），不发送 PIN。首次连接先发送 PIN，核验卡片身份后才写入种子并读回账户比对。",
    "卡片身份核验只证明本会话一直在与同一张卡通信，不能证明这张卡来自可信来源，也不能排除被改过的 Applet。",
    "本流程生成或输入的助记词只在本次会话的 Rust 内存中使用，写入后即擦除；手机不保存任何备份。",
    "PIN 无法找回，本应用不设置也不使用 PUK。PIN 次数用完卡片锁定，只能按卡片自身规则重置。",
    "密码短语已经并入种子：卡片保存的是含密码短语的种子，之后使用卡片不需要再输入密码短语。",
)

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02x".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String = when (view.stage) {
    CardInitStage.SOURCE -> "准备你的备份"
    CardInitStage.SETUP_DONE -> "卡片 PIN 已设置"
    CardInitStage.CARD_ENTROPY -> "贴卡生成助记词"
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
        view.pinKind != CardInitPinKind.NEW -> "输入这张卡已有的 PIN"
        view.pinConfirming -> "再次输入新 PIN"
        else -> "设置新 PIN"
    }
    CardInitStage.CONFIRM -> if (view.setupComplete) "写入前确认" else "设置卡片前确认"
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
    @Composable fun InitPage(foot: @Composable ColumnScope.() -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
        Page(spacing = 12.dp, foot = foot) {
            CardInitPhase(view)
            body()
        }
    }
    when (view.stage) {
        CardInitStage.SOURCE -> InitPage {
            Sub("选择创建新备份，或使用已有备份。")
            PhaseSteps(2)
            ModeCard("创建新备份", "生成助记词，抄写后完整核对", enabled = enabled, icon = "✳", onClick = flow::chooseGenerate)
            ModeCard("导入已有备份", "扫描二维码或输入助记词", enabled = enabled, icon = "▦", onClick = flow::chooseBackup)
            Tiny(if (view.profile == org.oms.signer.bindings.CardProfile.V0_16) "生成新备份和写入种子时需贴同一张卡，会自动验证本会话 PIN。" else "写入种子时需要再次贴卡并输入 PIN。")
        }
        CardInitStage.SETUP_DONE -> InitPage(foot = {
            Primary("继续准备种子", enabled = enabled, onClick = flow::continueToSeed)
        }) {
            BigMark(Mark.OK)
            Sub("卡片已设置 PIN，目前没有种子。接下来可以生成或导入助记词。")
            HintCard(if (view.profile == org.oms.signer.bindings.CardProfile.V0_16)
                "卡片通道已关闭。PIN 仅保留在本次前台会话，生成与写卡时贴同一张卡即可继续。"
                else "设置会话已结束，PIN 与通道已清除。写入种子时需重新识别同一张卡并再次输入 PIN。", kind = HintKind.INFO)
            Tiny("现在结束也不会撤销卡片上已完成的设置；下次可继续使用已有 PIN。")
        }
        CardInitStage.CARD_ENTROPY -> InitPage(foot = {
            if (!view.waitingForTap && !view.writing) Primary("贴卡获取随机数", enabled = enabled, onClick = flow::waitForTap)
        }) {
            Sub("请将刚才设置的同一张卡贴近手机背部，读取本次生成需要的随机数。")
            Tiny(if (view.writing) "正在获取随机数，请保持卡片贴合。" else "每次生成都会重新获取手机与卡片随机数。")
        }
        CardInitStage.CARD_ENTROPY_NOTICE -> InitPage(foot = {
            Primary("确认仅用手机随机数", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::confirmPhoneOnly)
            if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.FAILED) {
                Ghost(if (view.waitingForTap) "等待贴卡" else "重新贴卡获取", enabled = enabled && !view.waitingForTap && !view.writing, onClick = flow::retryCardRandom)
            }
        }) {
            Sub(when (view.cardRandom) {
                org.oms.signer.bindings.CardRandomAvailability.DISABLED -> "卡片报告随机数功能已关闭，可用外部工具重新启用。"
                org.oms.signer.bindings.CardRandomAvailability.BLOCKED -> "卡片报告随机数功能已封锁，只能恢复出厂后恢复。"
                org.oms.signer.bindings.CardRandomAvailability.UNAVAILABLE -> "卡片报告随机数功能不可用，原因未细分。"
                else -> "获取卡片随机数失败，可以重新贴同一张卡获取。"
            })
            Sub("确认后将仅使用手机随机数生成 24 个词。")
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
            if (view.waitingForTap) Tiny("请将同一张卡贴近手机背部。")
            if (view.writing) Tiny("正在获取随机数，请保持卡片贴合。")
        }
        CardInitStage.WORD_COUNT -> InitPage {
            Sub("生成后请完整抄写，之后需要按顺序全部重新输入核对。")
            Column {
                ListRow(IconKind.LIST, "12 个词", enabled = enabled) { flow.chooseWordCount(12) }
                ListRow(IconKind.LIST, "24 个词", enabled = enabled) { flow.chooseWordCount(24) }
            }
        }
        CardInitStage.COPY_GUIDE -> InitPage(foot = {
            Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            if (view.profile == org.oms.signer.bindings.CardProfile.V0_12) Quiet("改选词数", enabled = enabled, onClick = flow::changeWordCount)
        }) {
            if (view.profile == org.oms.signer.bindings.CardProfile.V0_16) Tiny(if (view.cardRandom == org.oms.signer.bindings.CardRandomAvailability.COLLECTED) "随机数来源：手机 + 卡片" else "随机数来源：仅手机")
            Sub("接下来会同时显示全部词。请按编号顺序抄在纸上，不要拍照、截图或存进任何设备。")
            Sub("抄完后需要按顺序把全部词重新输入一遍；任何一个不一致都要从头核对。")
            Tiny("本机不保存助记词。会话结束、离开前台或锁屏都会擦除它，之后无法再次显示。")
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary("已全部抄写，开始核对", enabled = enabled, onClick = flow::nextWord)
        }) {
            Sub("按编号顺序抄写在纸上，不要拍照。")
            key(view.wordRevision) { DisplayedWords(flow, words, view.wordCount) }
        }
        CardInitStage.REENTER -> InitPage(foot = {
            Quiet("重新查看助记词", enabled = enabled, onClick = flow::startDisplay)
        }) {
            Progress(view.position.toFloat() / view.wordCount)
            view.notice?.let { Sub(cardInitNoticeMessage(it)) }
            WordKeypad(WordKeys(view.position, view.prefixLength, view.inputRevision, enabled, view.position > 0,
                flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord), words)
        }
        CardInitStage.BACKUP_ENTRY -> InitPage {
            Sub("请在无人窥视的环境中操作。")
            view.notice?.let { Sub(cardInitNoticeMessage(it)) }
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
                words, view.notice?.let(::cardInitNoticeMessage), foot = {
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
                Sub("需要相机权限，画面不会保存。")
            } else if (view.scanError != null) {
                Sub(view.scanError)
            } else if (visible && state.foreground) {
                QrScanPreview(Modifier.fillMaxWidth().height(minOf(320.dp, LocalViewport.current - 200.dp).coerceAtLeast(200.dp))
                    .clip(RoundedCornerShape(22.dp)), CameraScanMode.INIT_SEED, view.scanRevision,
                    onSeed = { it.endImport(); it.close() }, onPublic = {}, onFailure = flow::scanFailed,
                    onRunning = session::scanCameraRunning, onDrain = session::trackCameraDrain,
                    registerCleanup = session::registerSecretCleanup, onInitSeed = session::acceptScannedInitBackup)
            }
            Tiny("将二维码放入取景框内。", center = true)
            Tiny("请只展示一个种子二维码。", center = true)
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage(foot = {
            Primary("不使用密码短语", enabled = enabled, onClick = flow::skipPassphrase)
            Ghost("输入密码短语", enabled = enabled, onClick = flow::enterPassphrase)
        }) {
            Sub("密码短语会和助记词一起算出写入卡片的种子，写入后固定在卡里，不是卡片的第二道锁。")
            Sub("以后从备份恢复时，必须同时有助记词和同一个密码短语；忘记密码短语将无法恢复这个钱包。")
            if (view.source == CardInitSource.GENERATE) Tiny("输入密码短语需要输入两次。")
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
                Tiny(if (repeat) "再次输入同一个密码短语" else "输入密码短语")
                view.notice?.let { Sub(cardInitNoticeMessage(it)) }
                Sub("密码短语不保存到本机，仅用于本次会话。")
                CardInitPhase(view)
            }
            if (view.passphraseReviewing && state.foreground) PassphraseReviewPanel(view.passphraseLength, view.passphraseRevision,
                flow::readPassphrase, enabled, flow::resumePassphraseEditing, flow::confirmPassphrase)
        }
        CardInitStage.FINGERPRINT -> InitPage(foot = {
            Primary("一致，继续", enabled = enabled, onClick = flow::confirmFingerprint)
            Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
        }) {
            Sub("与备份记录或桌面钱包显示的一致才继续。")
            Spacer(Modifier.height(24.dp))
            Fingerprint(fingerprintHex(view.account))
            Tiny("主密钥指纹")
            Tiny(if (view.passphraseUsed) "已使用密码短语" else "未使用密码短语")
        }
        CardInitStage.IDENTIFY -> if (!view.setupComplete && !view.waitingForTap) {
            Page(spacing = 12.dp, foot = {
                Primary("开始设置", enabled = enabled && nfcReady, onClick = flow::waitForTap)
            }) {
                Sub("准备一张兼容的空白卡片。")
                PhaseSteps(1)
                Tiny("第 1 / 3 步 · 卡片设置", center = true)
                Column {
                    SymbolRow("01", "设置卡片", "识别卡片并设置或验证 PIN")
                    SymbolRow("02", "准备备份", "创建新备份或导入已有备份")
                    SymbolRow("03", "写入种子", "再次贴卡，完成写入与核对")
                }
                HintCard("本 App 不验证卡片来源，仅用于无真实资金的内部测试。",
                    details = riskDetails + "如果上次设置卡片时中断，请先用外部工具检查卡片状态，不要反复尝试设置。")
                view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
                if (!nfcReady) cardEntryMessage(nfcState.availability)?.let { Sub(it) }
            }
        } else TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别",
            "识别卡片") {
            Sub(if (view.setupComplete) "请重新贴卡，确认它已设置 PIN 且没有种子。识别时不发送 PIN。"
                else "先识别卡片，设置或验证 PIN；之后再准备种子。识别时不发送 PIN，也不写入任何内容。")
            if (!view.setupComplete) Tiny("如果上次设置卡片时中断，请先用外部工具检查卡片状态，不要反复尝试设置。")
            view.account?.let { Tiny("将写入的主密钥指纹 ${fingerprintHex(it)}") }
        }
        CardInitStage.SEEDED -> InitPage(foot = {
            Primary("换一张卡识别", enabled = enabled, onClick = flow::identifyAgain)
        }) {
            BigMark(Mark.ALERT)
            Sub("本应用拒绝向已有种子的卡写入，也不会重置它。")
            Sub("如需查看这张卡的账户，请结束本会话，在首页选择“Satochip 卡片”贴卡，然后在钱包页导出账户到 Sparrow 核对。")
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
                    !newPin -> "输入这张卡已有的 PIN"
                    view.pinConfirming -> "再次输入新 PIN"
                    else -> "设置新 PIN"
                },
                submitLabel = if (newPin && !view.pinConfirming) "下一步" else "确认 PIN",
                notice = {
                    view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
                    Tiny(when (view.cardState) {
                        CardInitCardState.NEEDS_SETUP -> "这张卡还没有设置 PIN。PIN 为 4 到 16 位数字，无法找回，也没有 PUK。"
                        CardInitCardState.NEEDS_SEED -> "这张卡已设置 PIN 但还没有种子。PIN 不会在本步骤发送，写入时才验证一次。"
                        else -> "PIN 为 4 到 16 位数字。"
                    })
                    Quiet("重新识别卡片", enabled = enabled, onClick = flow::identifyAgain)
                },
            )
        }
        CardInitStage.CONFIRM -> InitPage(foot = {
            Primary(if (view.setupComplete) "我已了解，贴卡写入" else "我已了解，贴卡设置", enabled = enabled, onClick = flow::acceptRisk)
            Quiet("取消", enabled = enabled, onClick = flow::declineRisk)
            HintCard(CARD_INIT_RISK, details = riskDetails)
        }) {
            Column {
                KeyValue("主密钥指纹", fingerprintHex(view.account))
                KeyValue("卡片状态", if (view.cardState == CardInitCardState.NEEDS_SETUP) "未设置，将设置新 PIN" else "已设置 PIN，未写种子", mono = false)
                KeyValue("密码短语", if (view.passphraseUsed) "已并入种子，不能更改" else "未使用", mono = false)
            }
            Sub("PIN 无法找回，本应用不提供 PUK。")
            Sub(if (view.setupComplete) "已有种子的卡会被拒绝写入。写入后读回账户与备份核对。"
                else "将设置或验证 PIN 并核验卡片身份。本步骤不生成或写入种子。")
            Tiny(CARD_INIT_CANCEL_NOTE)
        }
        CardInitStage.WRITE -> if (view.writing) InitPage {
            Sub("请保持卡片贴在手机背面，不要移动。")
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = Ink, trackColor = Soft)
            Tiny(if (view.setupComplete) "依次核验卡片身份、验证 PIN、写入种子并读回账户。"
                else "设置或验证 PIN 后核验卡片身份，不会写入种子。")
            Tiny(CARD_INIT_CANCEL_NOTE)
        } else TapStage(view, nfcState, flow, enabled, nfcReady,
            if (view.setupComplete) "贴卡写入" else "贴卡设置", if (view.setupComplete) "写入种子" else "设置卡片") {
            Sub(if (view.setupComplete) "贴同一张卡开始写入。写入只进行一次；连接中断时会先核对卡片身份再继续。"
                else "请贴刚才识别的卡片，完成设置并核验身份。")
            Tiny(CARD_INIT_CANCEL_NOTE)
        }
        CardInitStage.RESULT -> InitPage {
            RoundIllustration("✓", success = true)
            Sub(cardInitOutcomeMessage(view.outcome))
            SubtleCard {
                KeyValue("网络", if (view.account?.network == org.oms.signer.bindings.AppNetwork.BITCOIN) "比特币主网" else "Signet 测试网", mono = false)
                KeyValue("路径", view.account?.path ?: "")
            }
            Tiny("结束后进入签名入口，导出账户并在 Sparrow 核对收款地址。")
            Disclosure("读回核对详情", listOf("主密钥指纹 ${fingerprintHex(view.account)}",
                "账户 xpub（含链码）与 /0/0 子公钥读回一致；指纹只作展示。",
                "手机上的助记词与种子已擦除。会话结束后应用退出。"))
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
    action: String, title: String, content: @Composable ColumnScope.() -> Unit,
) {
    val nfcHint = if (!nfcReady) cardEntryMessage(nfcState.availability) else null
    if (view.waitingForTap) {
        Page(foot = { Ghost("取消", enabled = enabled, onClick = flow::stopWaiting) }) {
            CardInitPhase(view)
            TapWaiting(nfcHint ?: cardNfcMessage(nfcState.status), title = action)
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
            content()
        }
        return
    }
    Page(foot = { Primary(action, enabled = enabled && nfcReady, onClick = flow::waitForTap) }) {
        CardInitPhase(view)
        view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
        nfcHint?.let { Sub(it) }
        content()
    }
}

@Composable private fun CardInitPhase(view: CardInitView) {
    val label = when {
        view.stage == CardInitStage.STOPPED -> if (view.outcome == org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) "初始化 · 结果未知" else "初始化 · 已停止"
        view.stage == CardInitStage.RESULT -> "初始化 · 已完成"
        view.stage == CardInitStage.SEEDED -> "初始化 · 卡片已有种子"
        view.stage == CardInitStage.SHOW_WORD -> "第 2 / 3 步 · 备份核对"
        view.stage == CardInitStage.SETUP_DONE -> "第 1 / 3 步 · 卡片设置"
        view.setupComplete && view.stage in setOf(CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE) -> "第 3 / 3 步 · 写入与核对"
        view.setupComplete -> "第 2 / 3 步 · 准备备份"
        else -> "第 1 / 3 步 · 卡片设置"
    }
    Tiny(label, center = true)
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
            paint.textSize = 14.sp.toPx()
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
