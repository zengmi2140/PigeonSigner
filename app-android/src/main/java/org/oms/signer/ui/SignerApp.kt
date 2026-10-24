package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.oms.signer.ui.transaction.SigningScreen
import org.oms.signer.ui.transaction.SignedQrScreen
import org.oms.signer.ui.transaction.ReviewScreen
import org.oms.signer.ui.transaction.AddressDetailScreen
import org.oms.signer.ui.transaction.RejectionScreen
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.accountCbor
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.camera.CameraCheckPreview
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.PinInputBuffer
import org.oms.signer.session.isAuthentikeyHex
import org.oms.signer.card.NfcReaderController
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.bindings.CardChannel
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardErrorAction
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardTrustDisclosure
import org.oms.signer.session.hostErrorMessage

private val Ink = Color(0xff222222)
private val Muted = Color(0xff666666)
private val Line = Color(0xffbbbbbb)
private val Soft = Color(0xfff3f3f3)

data class CameraPermission(val granted: Boolean = false, val blocked: Boolean = false)

@Composable
internal fun SignerApp(
    state: HostState,
    session: SessionController,
    nfcReader: NfcReaderController,
    visible: Boolean,
    cameraPermission: CameraPermission,
    airplaneMode: Boolean,
    wordList: List<String>,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    completeGuide: () -> Unit,
) {
    val pageScroll = rememberScrollState()
    val nfcState by nfcReader.state.collectAsStateWithLifecycle()
    val readCard = visible && state.foreground && state.cardWaitingForTap &&
        state.page in listOf(HostPage.CARD_BOOTSTRAP, HostPage.CARD_REAUTHORIZE)
    DisposableEffect(nfcReader, readCard, state.page, state.cardAttemptToken) {
        if (readCard) {
            val page = state.page
            val attempt = state.cardAttemptToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) {
                    channel.close()
                    return@start
                }
                if (page == HostPage.CARD_BOOTSTRAP) session.bootstrapCardIdentity(channel, attempt)
                else session.authorizeCardIdentity(channel, attempt)
            }
        }
        onDispose { if (readCard) nfcReader.stop() }
    }
    LaunchedEffect(state.page, state.error, state.endConfirmation) { pageScroll.scrollTo(0) }
    MaterialTheme(colorScheme = lightColorScheme(primary = Ink, onPrimary = Color.White,
        secondary = Muted, background = Color.White, surface = Color.White, onSurface = Ink)) {
        Column(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("OPEN MOBILE SIGNER", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text("离线签名器", fontSize = 12.sp, color = Muted)
            }
            HorizontalDivider(color = Line)
            if (state.page !in listOf(HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.HOME, HostPage.ENDED)) {
                Row(Modifier.fillMaxWidth().background(Soft).padding(start = 20.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("当前会话 · 仅存内存", Modifier.padding(vertical = 14.dp), fontSize = 13.sp)
                    TextButton(onClick = session::requestEnd) { Text("结束会话") }
                }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Ink, trackColor = Soft)
            BoxWithConstraints(Modifier.weight(1f)) {
                val qrHeight=minOf(280.dp,(maxHeight-40.dp).coerceAtLeast(1.dp))
            Column(Modifier.fillMaxSize().verticalScroll(pageScroll).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (!visible || !state.foreground) {
                    Heading("会话已暂停")
                    Body("回到前台后才能继续。后台超过 30 秒，会话自动结束。")
                } else if (state.endConfirmation) {
                    Heading("结束当前会话？")
                    Body("内存中的身份、授权、钱包和当前交易会被销毁，随后退出应用。下次使用需要重新开始。")
                    Action("结束会话并退出", onClick = { session.endSession() })
                    Action("继续当前会话", primary = false, onClick = session::keepSession)
                } else if (state.error != null && state.page != HostPage.SEED_ERROR) {
                    Heading("无法继续")
                    Body(hostErrorMessage(state.error))
                    val cardAction = cardErrorAction(state.error)
                    if (cardAction == null) {
                        Action("返回重试", enabled = !state.busy, onClick = session::dismissError)
                        Action("结束会话并退出", enabled = !state.busy, primary = false, onClick = { session.endSession() })
                    } else when (cardAction.kind) {
                        CardErrorActionKind.RETURN_TO_FLOW -> {
                            Action(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                            Action("结束会话并退出", enabled = !state.busy, primary = false, onClick = { session.endSession() })
                        }
                        CardErrorActionKind.CLOSE_FLOW -> {
                            Action(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                            Action("结束会话并退出", enabled = !state.busy, primary = false, onClick = { session.endSession() })
                        }
                        CardErrorActionKind.END_SESSION ->
                            Action(cardAction.label, enabled = !state.busy, onClick = { session.endSession() })
                    }
                } else when (state.page) {
                    HostPage.GUIDE -> {
                        Kicker("首次使用")
                        Heading("准备一台\n专用离线手机")
                        Body("本机负责解析交易、显示收款信息并签名。请使用来源可信、未 Root、仍有安全更新且相机正常的专用手机。")
                        Rule("01", "拔除 SIM 卡，开启飞行模式，并关闭 Wi-Fi 与蓝牙。")
                        Rule("02", "只通过二维码与电脑钱包交换数据。种子备份与手机分开保管。")
                        Rule("03", "种子只在会话内存中使用。操作系统被攻破仍可能泄露私钥；本机不保存钱包。")
                        Body("种子模式的安全性弱于 SeedSigner 等专用设备。独立安全审计完成前，请勿用于真实资产。自有秘密缓冲区会擦除，结束会话后退出进程；上游、系统与硬件中的副本无法保证全部清除。智能卡模式将减少私钥在手机内存中的暴露。")
                    }
                    HostPage.CAMERA_CHECK -> {
                        Kicker("离线检查")
                        Heading("飞行模式下\n检查相机")
                        Body("请在系统中开启飞行模式，关闭 Wi-Fi 与蓝牙，然后确认下方能看到清晰的相机画面。")
                        var running by remember { mutableStateOf(false) }
                        var failed by remember { mutableStateOf(false) }
                        if (cameraPermission.granted) {
                            if (visible && !failed) CameraCheckPreview(Modifier.fillMaxWidth().height(240.dp),
                                onRunning = { running = it }, onFailure = { failed = true; running = false })
                            Body(if (failed) "无法启动相机。请关闭其他使用相机的应用后重试。" else if (running) "相机预览已开启" else "正在开启相机…")
                            if (failed) Action("重新开启相机", onClick = { failed = false })
                        } else {
                            Body(if (cameraPermission.blocked) "相机权限已关闭。请到系统设置中允许本应用使用相机，再返回这里。" else "需要相机权限来读取二维码。相机画面不会保存。")
                            Action(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                                onClick = if (cameraPermission.blocked) openSettings else requestCamera)
                        }
                        Body(if (airplaneMode) "飞行模式已开启" else "请先开启飞行模式")
                        Action("画面正常，完成检查", enabled = running && airplaneMode, onClick = completeGuide)
                        Action("返回部署说明", primary = false, onClick = session::showGuide)
                    }
                    HostPage.HOME -> {
                        Kicker("开始一个会话")
                        Heading("你的备份，\n你的签名器")
                        Body("选择种子或 Satochip 卡片模式。应用不保存钱包；重新打开后需重新导入种子或核验卡片身份。")
                        Action("种子模式", enabled = !state.busy, onClick = session::beginImport)
                        Action("Satochip 卡片模式", enabled = !state.busy && nfcState.availability == NfcAvailability.ENABLED,
                            onClick = session::showCardIdentity)
                        cardEntryMessage(nfcState.availability)?.let { Body(it) }
                        Body("没有保存的钱包。独立安全审计完成前，请勿用于真实资产。")
                    }
                    HostPage.CARD_IDENTITY -> CardIdentityStartScreen(state, session)
                    HostPage.CARD_BOOTSTRAP -> CardTapScreen(state, session, nfcState, bootstrap = true)
                    HostPage.CARD_IDENTITY_MATCH -> CardIdentityMatchScreen(state, session)
                    HostPage.CARD_REAUTHORIZE -> CardTapScreen(state, session, nfcState, bootstrap = false)
                    HostPage.CARD_AUTHORIZED -> CardAuthorizedScreen(state, session)
                    HostPage.CARD_FINGERPRINT -> CardFingerprintConfirmScreen(state, session)
                    HostPage.IMPORT -> {
                        Kicker("导入种子")
                        Heading("准备好种子备份")
                        Body("可扫描种子二维码，或使用应用内置键盘逐词输入助记词。请在无人窥视的环境中操作。")
                        Action("扫描种子二维码", enabled = !state.busy, onClick = session::showSeedScanner)
                        Action("输入 12 词助记词", enabled = !state.busy, onClick = { session.startWords(12, wordList) })
                        Action("输入 24 词助记词", enabled = !state.busy, onClick = { session.startWords(24, wordList) })
                        Action("取消", primary = false, enabled = !state.busy, onClick = session::cancelEmptyImport)
                    }
                    HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN -> {
                        val seed=state.page==HostPage.SEED_SCAN
                        val address=state.page==HostPage.ADDRESS_SCAN
                        Kicker(if(seed) "导入种子" else if(address) "核验地址" else "接收交易")
                        Heading(if(seed) "扫描种子二维码" else if(address) "扫描地址二维码" else "扫描交易二维码")
                        Body(if(seed) "请只展示一个种子二维码。识别后仍需选择 passphrase 并确认指纹。" else if(address) "请展示桌面钱包的地址二维码或 bitcoin: URI，与本钱包当前链和索引的地址比较。" else "一次只展示一笔交易；BBQr / Specter 无法检测所有混帧。换交易请重新开始，完成后仍需审核并确认。")
                        if(!cameraPermission.granted) {
                            Body(if(cameraPermission.blocked) "相机权限已关闭，请到应用设置中允许。" else "需要相机权限，画面不会保存。")
                            Action(if(cameraPermission.blocked) "打开应用设置" else "允许使用相机",onClick=if(cameraPermission.blocked) openSettings else requestCamera)
                        } else if(state.scanError!=null) Body(state.scanError)
                        else if(visible && state.foreground) QrScanPreview(Modifier.fillMaxWidth().height(280.dp),
                            if(seed) CameraScanMode.SEED else if(address) CameraScanMode.ADDRESS else CameraScanMode.PSBT,state.scanRevision,
                            session::acceptScannedSeed,session::publicScanResult,session::scanFailed,session::scanCameraRunning,session::trackCameraDrain)
                        if(state.scanCameraRunning)Body("相机已开启")
                        if(!seed && !address)Body("重组进度 ${state.scanPercent}%")
                        Action("重新开始",primary=false,onClick=session::restartScanner)
                        Action("返回",primary=false,onClick=session::leaveScanner)
                    }
                    HostPage.REVIEW -> ReviewScreen(state,session)
                    HostPage.SIGNING,HostPage.INTERRUPTED -> SigningScreen(state,session)
                    HostPage.SIGNED_QR -> SignedQrScreen(state,session,visible,qrHeight)
                    HostPage.ADDRESS_DETAIL -> state.detailAddress?.let { AddressDetailScreen(it,session::returnToReview) }
                    HostPage.REJECTED -> RejectionScreen(state,session)
                    HostPage.WORDS -> WordKeyboard(state, session, wordList)
                    HostPage.PASSPHRASE_CHOICE -> PassphraseChoice(state, session)
                    HostPage.PASSPHRASE -> PassphraseKeyboard(state, session)
                    HostPage.FINGERPRINT -> FingerprintConfirm(state, session)
                    HostPage.SEED_ERROR -> SeedError(state, session)
                    HostPage.ACCOUNT -> AccountScreen(state, session)
                    HostPage.WALLET -> {
                        Kicker("当前钱包")
                        Heading("核对，再签名")
                        PublicWallet(state)
                        if (state.cardMode) CardWalletIdentity(state)
                        DerivedAddress(state)
                        Action("扫描交易", enabled = !state.busy, onClick = session::showPsbtScanner)
                        Action("导出账户二维码", enabled = !state.busy, onClick = session::showAccountQr)
                        Action("收款地址核验", enabled = !state.busy, onClick = session::showAddress)
                        Action("更改网络或账户", primary = false, onClick = session::showAccountSettings)
                    }
                    HostPage.ACCOUNT_QR -> AccountExportScreen(state,session,visible,qrHeight)
                    HostPage.ADDRESS -> AddressScreen(state,session)
                    HostPage.ENDED -> {
                        Heading(if (state.timedOut) "会话已到期" else "正在结束会话")
                        Body("正在释放当前会话。应用随后退出，下次打开时请重新导入种子。")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            }
            HorizontalDivider(color = Line)
            if (state.page == HostPage.GUIDE && visible && state.foreground) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp)) {
                    Action("开始相机检查", onClick = session::showCameraCheck)
                }
            }
            Text("不保存种子 · 不保存钱包", Modifier.padding(horizontal = 20.dp, vertical = 14.dp), fontSize = 12.sp, color = Muted)
        }
    }
}

/** K3: dictionary candidates come from the public wordlist; prefix bytes are wipeable; selected word indices stay in Rust. */
@Composable private fun WordKeyboard(state: HostState, session: SessionController, words: List<String>) {
    Kicker("输入助记词")
    Heading("第 ${state.wordCount + 1} 个词\n共 ${state.targetWords} 个")
    Body("已输入 ${state.wordCount} 个词。已输入的词不会在界面上显示，只按词序号保存在内存中。")
    LinearProgressIndicator(progress = { state.wordCount.toFloat() / state.targetWords },
        modifier = Modifier.fillMaxWidth(), color = Ink, trackColor = Soft)
    // Prefix bytes are private mutable state; scope all dependent controls to their public revision.
    key(state.inputRevision) {
        if (state.prefixLength >= 2) {
            val candidates = words.filter { session.matchesWord(it) }
            for ((ordinal, word) in candidates.take(6).withIndex()) {
                OutlinedButton(onClick = { session.selectWord(words.indexOf(word), state.inputRevision) }, enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .semantics { contentDescription = "选择候选 ${ordinal + 1} · 第 ${state.wordCount + 1} 词 · ${state.prefixLength} 个字母" }, shape = RoundedCornerShape(6.dp)) {
                    // Draw a public dictionary label without putting the narrowed candidate in semantics.
                    Canvas(Modifier.fillMaxWidth().height(24.dp)) {
                        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            color = android.graphics.Color.DKGRAY
                            textSize = 16.sp.toPx()
                            typeface = android.graphics.Typeface.MONOSPACE
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        drawContext.canvas.nativeCanvas.drawText(word, size.width / 2,
                            size.height / 2 - (paint.ascent() + paint.descent()) / 2, paint)
                    }
                }
            }
            if (candidates.size > 6) Body("候选较多，继续输入字母可缩小范围。")
        } else {
            Body("先输入字母，再从候选词中选择。至少两个字母后显示候选。")
        }
        for (row in "abcdefghijklmnopqrstuvwxyz".chunked(6)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (letter in row) {
                    Key(modifier = Modifier.weight(1f), label = letter.toString(), description = "字母 $letter",
                        enabled = !state.busy && session.canTypeLetter(letter)) { session.typeLetter(letter) }
                }
            }
        }
        Action("删除字母", primary = false, enabled = !state.busy && state.prefixLength > 0, onClick = session::deletePrefix)
        Action("撤销上一词", primary = false, enabled = !state.busy && state.wordCount > 0, onClick = session::popWord)
        Action("重新输入全部", primary = false, enabled = !state.busy && state.wordCount > 0, onClick = session::resetWords)
    }
}

/** K4: passphrase is an explicit step; skipping submits an empty passphrase. */
@Composable private fun PassphraseChoice(state: HostState, session: SessionController) {
    Kicker("Passphrase")
    Heading("是否使用\npassphrase？")
    Body("Passphrase 是种子的隐藏部分，忘记就无法找回。请先确认备份中有这一步的记录。")
    Action("跳过 passphrase", enabled = !state.busy, onClick = { session.choosePassphrase(ByteArray(0)) })
    Action("输入 passphrase", enabled = !state.busy, onClick = session::showPassphraseEntry)
}

/** K5: only wipeable UTF-8 bytes enter Rust; nothing typed is ever rendered as content. */
@Composable private fun PassphraseKeyboard(state: HostState, session: SessionController) {
    Kicker("Passphrase")
    Heading("设置 passphrase")
    Body("输入内容不显示，只用圆点表示长度。只使用应用内置键盘。")
    Text(if (state.passphraseLength == 0) "未输入" else "●".repeat(state.passphraseLength.coerceAtMost(40)) +
        if (state.passphraseLength > 40) "…" else "", fontFamily = FontFamily.Monospace, fontSize = 16.sp)
    Body("${state.passphraseLength} 个字符")
    var tab by remember { mutableStateOf(0) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((index, name) in listOf("小写", "大写", "数字与符号", "Unicode 码点").withIndex()) {
            OutlinedButton(onClick = { tab = index }, enabled = index != tab,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp), shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
                Text(name, fontSize = 13.sp)
            }
        }
    }
    when (tab) {
        0 -> LetterRows("abcdefghijklmnopqrstuvwxyz".chunked(6), "键", state, session)
        1 -> LetterRows("ABCDEFGHIJKLMNOPQRSTUVWXYZ".chunked(6), "键", state, session)
        2 -> for (row in ("0123456789" + " !\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~").chunked(6)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (symbol in row) {
                    Key(modifier = Modifier.weight(1f), label = if (symbol == ' ') "空格" else symbol.toString(),
                        description = "键 ${if (symbol == ' ') "空格" else symbol.toString()}",
                        enabled = !state.busy) { session.typeScalar(symbol.code) }
                }
            }
        }
        3 -> {
            Body("逐位输入码点的十六进制数字，然后确认。已输入 ${state.unicodeDigits}/6 位。")
            for (row in "0123456789ABCDEF".chunked(6)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (symbol in row) {
                        Key(modifier = Modifier.weight(1f), label = symbol.toString(), description = "码点 $symbol",
                            enabled = !state.busy && state.unicodeDigits < 6) {
                            session.typeUnicodeDigit(symbol.digitToInt(16))
                        }
                    }
                }
            }
        }
    }
    if (tab == 3) {
        Action("删除一位码点", primary = false, enabled = !state.busy && state.unicodeDigits > 0, onClick = session::deleteUnicodeDigit)
        Action("确认码点", enabled = !state.busy && state.unicodeDigits > 0, onClick = session::commitUnicode)
    } else {
        Action("删除字符", primary = false, enabled = !state.busy && state.passphraseLength > 0, onClick = session::deleteScalar)
    }
    Action("清空", primary = false, enabled = !state.busy && (state.passphraseLength > 0 || state.unicodeDigits > 0), onClick = session::clearPassphrase)
    Action("返回选择", primary = false, enabled = !state.busy, onClick = session::backToPassphraseChoice)
    Action("提交 passphrase", enabled = !state.busy && state.passphraseLength > 0 && state.unicodeDigits == 0,
        onClick = session::submitTypedPassphrase)
}

@Composable private fun LetterRows(rows: List<String>, prefix: String, state: HostState, session: SessionController) {
    for (row in rows) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (letter in row) {
                Key(modifier = Modifier.weight(1f), label = letter.toString(), description = "$prefix $letter", enabled = !state.busy) {
                    session.typeScalar(letter.code)
                }
            }
        }
    }
}

/** K6: the fingerprint is the only seed-derived value shown; the user must compare it against their records. */
@Composable private fun FingerprintConfirm(state: HostState, session: SessionController) {
    Kicker("确认指纹")
    Heading("核对主密钥指纹")
    Body(if (state.passphraseUsed) "本次导入使用了 passphrase。" else "本次导入未使用 passphrase。")
    Body("请与备份记录或桌面钱包显示的指纹核对。一致才确认；不一致说明输入有误。")
    Text(state.fingerprint ?: "", fontFamily = FontFamily.Monospace, fontSize = 30.sp, fontWeight = FontWeight.Bold)
    Action("确认指纹，开始会话", enabled = !state.busy, onClick = session::confirmFingerprint)
    Action("不对，重新导入", primary = false, enabled = !state.busy, onClick = session::beginImport)
}

/** K7: checksum failures return to entry with the words cleared. */
@Composable private fun SeedError(state: HostState, session: SessionController) {
    Kicker("导入种子")
    Heading("种子导入失败")
    Body(state.error?.let(::hostErrorMessage) ?: "词数或校验和不正确，请核对备份后重新输入。")
    Action("重新输入助记词", enabled = !state.busy, onClick = session::beginImport)
    Action("结束会话并退出", primary = false, enabled = !state.busy, onClick = { session.endSession() })
}

@Composable private fun AccountScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    var network by remember(wallet.network) { mutableStateOf(wallet.network) }
    var account by remember(wallet.account) { mutableStateOf(wallet.account.toString()) }
    Kicker("账户设置")
    Heading("选择当前账户")
    PublicWallet(state)
    if (state.cardMode) CardWalletIdentity(state)
    DerivedAddress(state)
    Action(if (network == AppNetwork.SIGNET) "已选：测试网络 signet" else "测试网络 signet",
        primary = network == AppNetwork.SIGNET, onClick = { network = AppNetwork.SIGNET })
    Action(if (network == AppNetwork.BITCOIN) "已选：比特币主网" else "比特币主网",
        primary = network == AppNetwork.BITCOIN, onClick = { network = AppNetwork.BITCOIN })
    OutlinedTextField(value = account, onValueChange = { account = it }, label = { Text("BIP84 账户编号") },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    Body("默认账户为 0。请与桌面钱包使用的账户保持一致。")
    if (state.cardMode) Body("卡片钱包更改网络或账户时必须重新贴卡并输入 PIN；公开地址、账户导出和交易审核可在卡片移开后继续。")
    if (state.editingAccount) Action("保留当前账户", primary = false, enabled = !state.busy, onClick = session::keepAccount)
    Action("使用此账户", enabled = !state.busy && account.toUIntOrNull() != null,
        onClick = { account.toUIntOrNull()?.let { session.changeAccount(network, it) } })
}
@Composable private fun PublicWallet(state: HostState) {
    val wallet = state.wallet ?: return
    Body(if (wallet.network == AppNetwork.SIGNET) "测试网络 signet" else "比特币主网")
    Body("主密钥指纹 · P2WPKH")
    Text(state.fingerprint ?: "", fontFamily = FontFamily.Monospace, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Text(wallet.path, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
}
@Composable private fun DerivedAddress(state: HostState) {
    val address = state.receiveAddress ?: return
    Body("当前账户派生的收款地址 0")
    Text(address, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
}
@Composable private fun Key(modifier: Modifier = Modifier, label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(6.dp), contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp)) {
        Text(label, fontSize = 15.sp)
    }
}

/** PIN-only keypad. It never creates a text field, String value, or saveable secret state. */
@Composable internal fun CardPinKeyboard(
    onSubmit: (ByteArray) -> Boolean,
    onCancel: () -> Unit,
    onDisposeCancel: () -> Unit = onCancel,
    submitEnabled: Boolean = true,
) {
    val input = remember { PinInputBuffer() }
    var length by remember { mutableStateOf(0) }
    var submitted by remember { mutableStateOf(false) }
    val latestDisposeCancel by rememberUpdatedState(onDisposeCancel)
    DisposableEffect(input) {
        onDispose {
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

    Kicker("卡片 PIN")
    Heading("输入 PIN 后贴卡")
    Body("PIN 只通过本页数字键盘输入。确认后交给 Rust 临时保管；每次授权失败都要重新输入。")
    Text(if (length == 0) "未输入" else "●".repeat(length),
        Modifier.semantics { contentDescription = "PIN 长度 $length 位" },
        fontFamily = FontFamily.Monospace, fontSize = 22.sp)
    if (submitted) Body("PIN 已交给 Rust 临时保管。请贴卡继续；取消或切到后台会清除，失败后需重新输入。")
    for (row in listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (digit in row) Key(Modifier.weight(1f), digit.toString(), "数字键 $digit",
                submitEnabled && !submitted && length < 16) {
                if (input.appendDigit(digit)) length = input.length
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Key(Modifier.weight(1f), "清空", "清空 PIN", submitEnabled && !submitted && length > 0) {
            input.clear()
            length = input.length
        }
        Key(Modifier.weight(1f), "0", "数字键 0", submitEnabled && !submitted && length < 16) {
            if (input.appendDigit(0)) length = input.length
        }
        Key(Modifier.weight(1f), "退格", "删除 PIN 末位", submitEnabled && !submitted && length > 0) {
            input.backspace()
            length = input.length
        }
    }
    Action("确认 PIN 并等待贴卡", enabled = submitEnabled && !submitted && length in 4..16) {
        val bytes = input.takeValidatedBytes() ?: return@Action
        length = input.length
        try {
            submitted = onSubmit(bytes)
        } finally {
            bytes.fill(0)
        }
    }
    Action("取消授权", primary = false, onClick = {
        input.close()
        length = 0
        onCancel()
    })
}

@Composable private fun CardIdentityStartScreen(state: HostState, session: SessionController) {
    var reference by remember { mutableStateOf("") }
    Kicker("Satochip 身份核对")
    Heading("输入独立保管的\nAuthentikey")
    Body("请输入完整压缩公钥：33 字节、66 位十六进制。它必须来自你此前独立记录的卡片身份。")
    Body("Authentikey 是卡片身份；BIP32 主密钥指纹是钱包账户身份。二者用途不同，后者不能替代这里的卡片身份核对。")
    CardTrustNotice()
    OutlinedTextField(
        value = reference,
        onValueChange = { if (it.length <= 66) reference = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("压缩 Authentikey · 66 位十六进制") },
        singleLine = true,
    )
    state.cardMessage?.let { Body(it) }
    val complete = isAuthentikeyHex(reference)
    Action("首次引导：先 PIN，再核对身份", enabled = complete && !state.busy) {
        session.startCardIdentity(reference, bootstrapFirst = true)
    }
    Action("已有可信记录：直接验证卡片", enabled = complete && !state.busy, primary = false) {
        session.startCardIdentity(reference, bootstrapFirst = false)
    }
    Action("返回首页", primary = false, onClick = session::cancelCardIdentityFlow)
}

@Composable private fun CardTapScreen(
    state: HostState,
    session: SessionController,
    nfcState: NfcReaderState,
    bootstrap: Boolean,
) {
    Kicker(if (bootstrap) "一次性身份引导" else "新通道授权")
    Heading(if (bootstrap) "先了解首次 PIN 风险" else "重新贴卡并授权")
    if (bootstrap) {
        Body("此时卡片身份尚未认证。Applet 必须先校验 PIN 才能读取 Authentikey；主动中间人可能读取或篡改这一次 PIN。首次引导只发送一次 PIN、读取一次 Authentikey，然后关闭通道。")
        Body("引导结果只与刚才输入的独立可信参考做精确比较。无参考、不匹配或你拒绝继续都会停止；匹配后必须重新贴卡并重新输入 PIN。")
    } else {
        Body("即将用独立参考中的 Authentikey 验证新握手。握手身份不匹配时，Rust 会在发送 PIN 前拒绝并关闭通道。")
        Body("独立 Authentikey：${state.cardIdentityReference ?: state.cardAuthentikey ?: "未设置"}")
        Body("这不是 BIP32 主密钥指纹；账户指纹要在账户读取后单独核对。")
        if (state.cardMode && state.cardTargetNetwork != null && state.cardTargetAccount != null) {
            Body("本次操作会将当前钱包更改为 ${if (state.cardTargetNetwork == AppNetwork.SIGNET) "signet" else "比特币主网"}、账户 ${state.cardTargetAccount}。旧交易已清除；授权成功且账户读取通过后才会切换钱包。")
            Body("卡片钱包更改网络或账户前必须重新贴卡并重新输入 PIN。")
        } else if (state.cardMode) {
            Body("本次新授权会由 core 再次核对当前钱包账户与已确认的签名计划。每次签名尝试后通道都会关闭；中断后必须再次贴卡、输入 PIN，并明确选择续签。")
        }
        if (state.cardIdentityResult != null) Body("首次引导通道已关闭。请重新贴卡并再次输入 PIN。")
    }
    state.cardMessage?.let { Body(it) }
    key(state.cardPinRevision) {
        CardPinKeyboard(
            onSubmit = session::submitCardPin,
            onCancel = session::cancelCardIdentityFlow,
            onDisposeCancel = session::cancelPendingCardPin,
            submitEnabled = nfcState.availability == NfcAvailability.ENABLED,
        )
    }
    if (nfcState.availability != NfcAvailability.ENABLED) {
        cardEntryMessage(nfcState.availability)?.let { Body(it) }
    } else if (state.cardWaitingForTap || nfcState.status in setOf(
            NfcReaderStatus.UNSUPPORTED_TAG,
            NfcReaderStatus.CONNECTION_FAILED,
        )) Body(cardNfcMessage(nfcState.status))
    Action("取消卡片身份验证", enabled = !state.busy, primary = false, onClick = session::cancelCardIdentityFlow)
}

@Composable private fun CardIdentityMatchScreen(state: HostState, session: SessionController) {
    Kicker("身份已匹配")
    Heading("确认独立核对结果")
    Body("标签：独立保管的压缩 Authentikey")
    Text(state.cardIdentityReference ?: "", fontFamily = FontFamily.Monospace, fontSize = 14.sp)
    Body("标签：卡片引导返回的压缩 Authentikey")
    Text(state.cardIdentityResult ?: "", fontFamily = FontFamily.Monospace, fontSize = 14.sp)
    Body("Rust 已验证两者是同一个合法压缩公钥。下一步会关闭引导结果并建立全新握手；请重新输入 PIN。BIP32 主密钥指纹仍需在账户阶段单独核对。")
    Action("确认匹配，重新贴卡并输入 PIN", onClick = session::confirmCardIdentityMatch)
    Action("不继续，清除本次身份", primary = false, onClick = session::cancelCardIdentityFlow)
}

@Composable private fun CardAuthorizedScreen(state: HostState, session: SessionController) {
    Kicker("卡片身份已验证")
    Heading("新通道授权完成")
    Body("卡片 Authentikey：${state.cardAuthentikey ?: state.cardIdentityReference ?: "未设置"}")
    Body("全新握手已按独立 Authentikey 验证，PIN 已在该通道内重新输入。引导通道没有用于派生或签名。")
    Body("钱包尚未建立。读取默认 Signet、账户 0 的 BIP84 主密钥指纹后，会再要求你与现有钱包记录核对并明确确认。")
    Action("读取账户并查看主密钥指纹", enabled = !state.busy, onClick = session::previewCardWallet)
    Action("返回首页并关闭卡片通道", primary = false, onClick = session::cancelCardIdentityFlow)
}

@Composable private fun CardFingerprintConfirmScreen(state: HostState, session: SessionController) {
    Kicker("当前钱包确认")
    Heading("核对钱包主密钥指纹")
    Body("卡片身份 Authentikey（身份核验）")
    Text(state.cardAuthentikey ?: "未设置", fontFamily = FontFamily.Monospace, fontSize = 14.sp)
    Body("BIP32 主密钥指纹（账户归属）· ${if (state.cardTargetNetwork == AppNetwork.SIGNET) "signet" else "比特币主网"} · 账户 ${state.cardTargetAccount ?: 0u}")
    Text(state.cardFingerprintPreview ?: "", fontFamily = FontFamily.Monospace, fontSize = 30.sp, fontWeight = FontWeight.Bold)
    Body("请与这张卡原先的钱包记录或桌面钱包显示的主密钥指纹核对。二者一致后才确认；卡片身份 Authentikey 不能替代此步骤。确认后 core 会再次读取账户并验证指纹，再创建当前钱包。")
    Action("确认主密钥指纹并建立钱包", enabled = !state.busy, onClick = session::confirmCardWalletFingerprint)
    Action("读取失败，重新贴卡授权", enabled = !state.busy, primary = false, onClick = session::retryCardWalletAuthorization)
    Action("取消并关闭卡片通道", enabled = !state.busy, primary = false, onClick = session::cancelCardIdentityFlow)
}

@Composable private fun CardWalletIdentity(state: HostState) {
    Body("卡片身份 Authentikey")
    Text(state.cardAuthentikey ?: "未设置", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    Body("这是卡片身份；上方钱包主密钥指纹来自当前 BIP84 账户。两者不可互相替代。")
    CardTrustNotice()
}

@Composable private fun CardTrustNotice() {
    cardTrustDisclosure.forEach { Body(it) }
}

@Composable private fun Kicker(text: String) { Text(text, fontSize = 12.sp, color = Muted, fontWeight = FontWeight.Bold) }
@Composable internal fun Heading(text: String) { Text(text, fontSize = 28.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold) }
@Composable internal fun Body(text: String) { Text(text, fontSize = 16.sp, lineHeight = 25.sp, color = Muted) }
@Composable private fun Rule(number: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(number, fontFamily = FontFamily.Monospace, color = Ink, fontSize = 16.sp)
        Text(text, fontSize = 16.sp, lineHeight = 25.sp)
    }
}
@Composable internal fun Action(text: String, enabled: Boolean = true, primary: Boolean = true, onClick: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    if (primary) Button(onClick, modifier, enabled, shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Ink)) { Text(text, fontSize = 16.sp) }
    else OutlinedButton(onClick, modifier, enabled, shape = RoundedCornerShape(8.dp)) { Text(text, fontSize = 16.sp) }
}
@Composable private fun AccountExportScreen(state:HostState,session:SessionController,visible:Boolean,qrHeight:Dp) {
    val data=state.accountExport ?: return
    var textMode by remember(data) {mutableStateOf(false)}
    var density by remember(data) {mutableStateOf(30)}
    var interval by remember(data) {mutableStateOf(200L)}
    var paused by remember(data) {mutableStateOf(false)}
    var frame by remember(data) {mutableStateOf(0)}
    var failed by remember(data) {mutableStateOf(false)}
    val cbor=remember(data) {accountCbor(data)}
    Kicker("注册观察钱包")
    Heading("导出当前账户")
    Body("${state.wallet?.path} · 指纹 ${state.fingerprint}")
    Body(if(state.wallet?.network==AppNetwork.SIGNET) "测试网络 signet" else "比特币主网")
    Action(if(textMode) "切换为 UR 账户码" else "切换为文本账户码",primary=false,onClick={textMode=!textMode;paused=false;frame=0})
    if(failed)Body("二维码生成失败，请返回钱包后重试。")
    else if(visible && state.foreground)QrPlayer("crypto-account",if(textMode)null else cbor,if(textMode)data.text else null,
        density,paused,interval,onFrame={frame=it},onFailure={failed=true},height=qrHeight)
    Body(if(textMode) "文本账户码" else "UR crypto-account · 已显示第 $frame 帧")
    if(!textMode) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            for((value,label) in listOf(10 to "低密度",30 to "中密度",120 to "高密度")) {
                OutlinedButton(onClick={density=value;frame=0},modifier=Modifier.weight(1f)) {Text(if(density==value) "✓ $label" else label,fontSize=13.sp)}
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick={paused=!paused},modifier=Modifier.weight(1f)) {Text(if(paused) "继续播放" else "暂停播放")}
            OutlinedButton(onClick={interval=if(interval==200L)500L else 200L},modifier=Modifier.weight(1f)) {Text("${interval} ms")}
        }
    }
    Action("返回钱包",primary=false,onClick=session::returnToWallet)
}

@Composable private fun AddressScreen(state:HostState,session:SessionController) {
    var index by remember(state.addressChain,state.addressIndex) {mutableStateOf(state.addressIndex.toString())}
    Kicker("核对桌面钱包")
    Heading("收款地址核验")
    Body(if(state.wallet?.network==AppNetwork.SIGNET) "测试网络 signet" else "比特币主网")
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick={session.selectAddress(AddressChain.RECEIVE,index.toUIntOrNull() ?: state.addressIndex)},enabled=!state.busy && index.toUIntOrNull()!=null,modifier=Modifier.weight(1f)) {Text("收款链")}
        OutlinedButton(onClick={session.selectAddress(AddressChain.CHANGE,index.toUIntOrNull() ?: state.addressIndex)},enabled=!state.busy && index.toUIntOrNull()!=null,modifier=Modifier.weight(1f)) {Text("找零链")}
    }
    OutlinedTextField(value=index,onValueChange={index=it},label={Text("地址索引")},singleLine=true,modifier=Modifier.fillMaxWidth())
    Action("使用索引",enabled=!state.busy && index.toUIntOrNull()!=null,onClick={index.toUIntOrNull()?.let {session.selectAddress(state.addressChain,it)}})
    Body("当前：${if(state.addressChain==AddressChain.RECEIVE) "收款链" else "找零链"} · 索引 ${state.addressIndex}")
    Body("本钱包预期地址")
    Text(state.selectedAddress ?: if(state.addressError!=null) "请修改索引后重新派生地址" else "正在派生地址…",fontFamily=FontFamily.Monospace,fontSize=16.sp)
    state.addressResult?.let {Body(if(it.matches) "地址一致" else "地址不一致，请勿使用桌面钱包显示的地址")}
    state.addressError?.let {Body(it)}
    Action("扫描桌面钱包地址",enabled=!state.busy && state.selectedAddress!=null,onClick=session::showAddressScanner)
    Action("返回钱包",primary=false,onClick=session::returnToWallet)
}
