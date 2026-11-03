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
    "Passphrase 已经并入种子：卡片保存的是含 passphrase 的种子，之后使用卡片不需要再输入 passphrase。",
)

internal fun fingerprintHex(account: CardInitAccount?): String =
    account?.masterFingerprint?.joinToString("") { "%02x".format(it) } ?: ""

internal fun cardInitTitle(view: CardInitView): String? = when (view.stage) {
    CardInitStage.SHOW_WORD -> "抄写助记词"
    CardInitStage.REENTER -> "核对第 ${view.position + 1} / ${view.wordCount} 词"
    CardInitStage.BACKUP_WORDS -> wordEntryTitle(view.enteredWords, view.wordCount, view.editingPosition)
    CardInitStage.BACKUP_SCAN -> "扫描备份"
    CardInitStage.PASSPHRASE_CHOICE, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> "Passphrase"
    CardInitStage.RESULT, CardInitStage.STOPPED -> null
    else -> "初始化卡片"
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
        Page(foot = foot) {
            CardInitPhase(view)
            body()
        }
    }
    when (view.stage) {
        CardInitStage.SOURCE -> InitPage(foot = { HintCard(CARD_INIT_RISK, details = riskDetails) }) {
            Title("准备种子")
            Sub("卡片已设置 PIN。请选择生成新助记词，或使用已有备份。")
            Column {
                Divider()
                ListRow(IconKind.LIST, "生成新助记词", "由本机随机生成，抄写后核对", enabled = enabled, onClick = flow::chooseGenerate)
                ListRow(IconKind.SCAN, "使用已有备份", "扫描 SeedQR 或用内置键盘输入", enabled = enabled, onClick = flow::chooseBackup)
            }
        }
        CardInitStage.SETUP_DONE -> InitPage(foot = {
            Primary("继续准备种子", enabled = enabled, onClick = flow::continueToSeed)
        }) {
            BigMark(Mark.OK)
            Title("卡片 PIN 已设置")
            Sub("卡片已设置 PIN，目前没有种子。接下来可以生成或导入助记词。")
            HintCard("设置会话已结束，PIN 与通道已清除。写入种子时需重新识别同一张卡并再次输入 PIN。", kind = HintKind.INFO)
            Tiny("现在结束也不会撤销卡片上已完成的设置；下次可继续使用已有 PIN。")
        }
        CardInitStage.WORD_COUNT -> InitPage {
            Title("选择词数")
            Sub("生成后请完整抄写，之后需要按顺序全部重新输入核对。")
            Column {
                Divider()
                ListRow(IconKind.LIST, "12 个词", enabled = enabled) { flow.chooseWordCount(12) }
                ListRow(IconKind.LIST, "24 个词", enabled = enabled) { flow.chooseWordCount(24) }
            }
        }
        CardInitStage.COPY_GUIDE -> InitPage(foot = {
            Primary("显示助记词", enabled = enabled, onClick = flow::startDisplay)
            Ghost("换一组助记词", enabled = enabled, onClick = flow::regenerate)
            Quiet("改选词数", enabled = enabled, onClick = flow::changeWordCount)
        }) {
            Title("准备抄写 ${view.wordCount} 个词")
            Sub("接下来会同时显示全部词。请按编号顺序抄在纸上，不要拍照、截图或存进任何设备。")
            Sub("抄完后需要按顺序把全部词重新输入一遍；任何一个不一致都要从头核对。")
            Tiny("本机不保存助记词。会话结束、离开前台或锁屏都会擦除它，之后无法再次显示。")
        }
        CardInitStage.SHOW_WORD -> InitPage(foot = {
            Primary("已全部抄写，开始核对", enabled = enabled, onClick = flow::nextWord)
            Ghost("返回说明", enabled = enabled, onClick = flow::previousWord)
        }) {
            Tiny("请按编号抄写并核对拼写，不要拍照。", center = true)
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
            Title("输入已有备份")
            Sub("请在无人窥视的环境中操作。")
            view.notice?.let { Sub(cardInitNoticeMessage(it)) }
            Column {
                Divider()
                ListRow(IconKind.SCAN, "扫描 SeedQR", "SeedQR 或 CompactSeedQR",
                    enabled = enabled && cameraPermission.granted, onClick = flow::showScanner)
                ListRow(IconKind.LIST, "输入 12 词", enabled = enabled) { flow.startBackupWords(12) }
                ListRow(IconKind.LIST, "输入 24 词", enabled = enabled) { flow.startBackupWords(24) }
            }
            if (!cameraPermission.granted) Tiny("扫描需要相机权限。")
        }
        CardInitStage.BACKUP_WORDS -> {
            val controls = WordEntryControls(view.wordCount, view.enteredWords, view.editingPosition, view.pendingWordCount,
                enabled, flow::requestBackupWordCount,
                flow::confirmBackupWordCount, flow::cancelBackupWordCount, flow::cancelBackupEdit)
            InitPage(foot = {
                if (controls.complete && controls.pendingTarget == null) {
                    Primary("确认并校验", enabled = enabled, onClick = flow::confirmBackupWords)
                    Ghost("撤销最后一词", enabled = enabled, onClick = flow::undoWord)
                }
                Quiet("重新输入全部", enabled = enabled && view.enteredWords > 0 && view.pendingWordCount == null,
                    onClick = flow::resetBackupWords)
            }) {
                WordEntryBody(controls,
                    WordGridState(view.wordCount, view.enteredWords, view.editingPosition, enabled, flow::backupWord, flow::editBackupWord),
                    WordKeys(view.editingPosition ?: view.enteredWords, view.prefixLength, view.inputRevision, enabled,
                        view.enteredWords > 0 && view.editingPosition == null,
                        flow::canTypeLetter, flow::matchesWord, flow::typeLetter, flow::deleteLetter, flow::selectWord, flow::undoWord),
                    words, view.notice?.let(::cardInitNoticeMessage))
            }
        }
        CardInitStage.BACKUP_SCAN -> InitPage(foot = {
            if (!cameraPermission.granted) Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
            Ghost("重新开始", enabled = enabled, onClick = flow::restartScanner)
        }) {
            Title("扫描 SeedQR")
            Sub("请只展示一个种子二维码。")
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
            if (state.scanCameraRunning) Tiny("相机已开启")
        }
        CardInitStage.PASSPHRASE_CHOICE -> InitPage(foot = {
            Primary("不使用 passphrase", enabled = enabled, onClick = flow::skipPassphrase)
            Ghost("输入 passphrase", enabled = enabled, onClick = flow::enterPassphrase)
        }) {
            Title("使用 passphrase？")
            Sub("Passphrase 会和助记词一起算出写入卡片的种子，写入后固定在卡里，不是卡片的第二道锁。")
            Sub("以后从备份恢复时，必须同时有助记词和同一个 passphrase；忘记 passphrase 将无法恢复这个钱包。")
            if (view.source == CardInitSource.GENERATE) Tiny("输入 passphrase 需要输入两次。")
        }
        CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> {
            val repeat = view.stage == CardInitStage.PASSPHRASE_REPEAT
            InitPage(foot = {
                Primary(if (repeat || view.source == CardInitSource.BACKUP) "提交 passphrase" else "下一步：再次输入",
                    enabled = enabled && view.passphraseLength > 0 && view.unicodeDigits == 0, onClick = flow::submitPassphrase)
            }) {
                Tiny(if (repeat) "再次输入同一个 passphrase" else "输入 passphrase")
                view.notice?.let { Sub(cardInitNoticeMessage(it)) }
                PassphraseKeypad(PassphraseKeys(view.passphraseLength, view.unicodeDigits, enabled,
                    flow::typeScalar, flow::deleteScalar, flow::typeUnicodeDigit, flow::deleteUnicodeDigit,
                    flow::commitUnicode, flow::clearPassphrase, flow::backFromPassphrase))
            }
        }
        CardInitStage.FINGERPRINT -> InitPage(foot = {
            Primary("一致，继续", enabled = enabled, onClick = flow::confirmFingerprint)
            Quiet("不一致，重新输入备份", enabled = enabled, onClick = flow::rejectFingerprint)
        }) {
            Title("核对指纹")
            Sub("与备份记录或桌面钱包显示的一致才继续。")
            Spacer(Modifier.height(24.dp))
            Fingerprint(fingerprintHex(view.account))
            Tiny("主密钥指纹")
            Tiny(if (view.passphraseUsed) "已使用 passphrase" else "未使用 passphrase")
        }
        CardInitStage.IDENTIFY -> TapStage(view, nfcState, flow, enabled, nfcReady, "贴卡识别",
            "识别卡片") {
            Sub(if (view.setupComplete) "请重新贴卡，确认它已设置 PIN 且没有种子。识别时不发送 PIN。"
                else "先识别卡片，设置或验证 PIN；之后再准备种子。识别时不发送 PIN，也不写入任何内容。")
            if (!view.setupComplete) SubtleCard {
                Label("初始化流程")
                Sub("01  设置卡片 PIN 并核验身份")
                Sub("02  生成或导入备份，核对指纹")
                Sub("03  再次贴卡，写入种子并读回核对")
            }
            if (!view.setupComplete) Tiny("如果上次设置卡片时中断，请先用外部工具检查卡片状态，不要反复尝试设置。")
            view.account?.let { Tiny("将写入的主密钥指纹 ${fingerprintHex(it)}") }
        }
        CardInitStage.SEEDED -> InitPage(foot = {
            Primary("换一张卡识别", enabled = enabled, onClick = flow::identifyAgain)
            Quiet("结束并退出", enabled = enabled) { session.endSession() }
        }) {
            BigMark(Mark.ALERT)
            Title("这张卡已有种子")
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
            Title(if (view.setupComplete) "写入前确认" else "设置卡片前确认")
            Column {
                KeyValue("主密钥指纹", fingerprintHex(view.account))
                KeyValue("卡片状态", if (view.cardState == CardInitCardState.NEEDS_SETUP) "未设置，将设置新 PIN" else "已设置 PIN，未写种子", mono = false)
                KeyValue("Passphrase", if (view.passphraseUsed) "已并入种子，不能更改" else "未使用", mono = false)
            }
            Sub("PIN 无法找回，本应用不提供 PUK。")
            Sub(if (view.setupComplete) "已有种子的卡会被拒绝写入。写入后读回账户与备份核对。"
                else "将设置或验证 PIN 并核验卡片身份。本步骤不生成或写入种子。")
            Tiny(CARD_INIT_CANCEL_NOTE)
        }
        CardInitStage.WRITE -> if (view.writing) InitPage {
            Title(if (view.setupComplete) "正在写入" else "正在设置卡片")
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
        CardInitStage.RESULT -> InitPage(foot = {
            Primary("结束并退出", enabled = !state.busy) { session.endSession() }
        }) {
            BigMark(Mark.OK)
            Title("卡片初始化完成")
            Sub(cardInitOutcomeMessage(view.outcome))
            Spacer(Modifier.height(8.dp))
            Fingerprint(fingerprintHex(view.account))
            Tiny("主密钥指纹")
            SubtleCard {
                KeyValue("网络", if (view.account?.network == org.oms.signer.bindings.AppNetwork.BITCOIN) "比特币主网" else "Signet", mono = false)
                KeyValue("账户路径", view.account?.path ?: "")
                Tiny("账户 xpub（含链码）与 /0/0 子公钥读回一致；指纹只作展示。")
            }
            Sub("结束后重新打开应用，从卡片签名入口导出账户到 Sparrow，并与备份核对收款地址。")
            Tiny("手机上的助记词与种子已擦除。会话结束后应用退出。")
        }
        CardInitStage.STOPPED -> InitPage(foot = {
            Primary("结束并退出", enabled = !state.busy) { session.endSession() }
        }) {
            BigMark(Mark.ALERT)
            Title("初始化已停止")
            view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
            HintCard(cardInitOutcomeMessage(view.outcome), kind = HintKind.WARNING)
            Tiny(CARD_INIT_CANCEL_NOTE)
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
        Title(title)
        view.notice?.let { HintCard(cardInitNoticeMessage(it), kind = HintKind.DANGER) }
        nfcHint?.let { Sub(it) }
        content()
    }
}

@Composable private fun CardInitPhase(view: CardInitView) {
    Kicker(when {
        view.stage == CardInitStage.STOPPED -> "初始化 / 已停止"
        view.stage == CardInitStage.RESULT -> "初始化 / 读回匹配"
        view.stage == CardInitStage.SETUP_DONE -> "01 设置卡片 / 已结束 PIN 会话"
        view.setupComplete && view.stage in setOf(CardInitStage.IDENTIFY, CardInitStage.PIN, CardInitStage.CONFIRM, CardInitStage.WRITE) -> "03 写入与核对"
        view.setupComplete -> "02 准备备份"
        else -> "01 设置卡片"
    })
}

/** Drawn on a canvas so no word text enters the semantics tree, saved state or a Kotlin String field. */
@Composable private fun DisplayedWords(flow: CardInitFlow, words: List<String>, count: Int) {
    val rows = count / 2
    val rowHeight = with(LocalDensity.current) { maxOf(28.dp, 24.sp.toDp()) }
    Canvas(Modifier.fillMaxWidth().height(rowHeight * rows)) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0x1a, 0x26, 0x43)
            textSize = 16.sp.toPx()
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            textAlign = android.graphics.Paint.Align.LEFT
        }
        val rowHeight = size.height / rows
        val columnWidth = size.width / 2
        for (position in 0 until count) {
            val index = flow.displayedWord(position)
            if (index !in words.indices) continue
            val x = (position / rows) * columnWidth
            val y = (position % rows + 0.5f) * rowHeight - (paint.ascent() + paint.descent()) / 2
            val canvas = drawContext.canvas.nativeCanvas
            canvas.drawText("${position + 1}.", x, y, paint)
            val wordX = x + 34.dp.toPx()
            val available = columnWidth - 38.dp.toPx()
            val width = paint.measureText(words[index])
            if (width > available && available > 0) paint.textScaleX = available / width
            canvas.drawText(words[index], wordX, y, paint)
            paint.textScaleX = 1f
        }
    }
}
