package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.camera.CameraCheckPreview
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.cardResetOutcomeMessage
import org.oms.signer.session.CARD_INIT_CANCEL_NOTE
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardErrorAction
import org.oms.signer.session.hostErrorMessage
import org.oms.signer.ui.transaction.AddressDetailScreen
import org.oms.signer.ui.transaction.RejectionScreen
import org.oms.signer.ui.transaction.ReviewScreen
import org.oms.signer.ui.transaction.SignedQrScreen
import org.oms.signer.ui.transaction.SigningScreen

data class CameraPermission(val granted: Boolean = false, val blocked: Boolean = false)

private val entryPages = setOf(HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.HOME,
    HostPage.CARD_TYPES, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS)
private val backPages = setOf(
    HostPage.CAMERA_CHECK, HostPage.CARD_TYPES, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS,
    HostPage.IMPORT, HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE,
    HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.ADDRESS, HostPage.ADDRESS_RESULT,
    HostPage.ACCOUNT_QR, HostPage.ADDRESS_DETAIL, HostPage.REJECTED, HostPage.ACCOUNT,
)
private val initBackStages = setOf(
    CardInitStage.SOURCE, CardInitStage.WORD_COUNT, CardInitStage.SHOW_WORD, CardInitStage.REENTER,
    CardInitStage.BACKUP_WORDS, CardInitStage.BACKUP_SCAN, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT,
    CardInitStage.PIN,
)

@Composable
internal fun SignerApp(
    state: HostState,
    session: SessionController,
    nfcReader: NfcReaderController,
    visible: Boolean,
    cameraPermission: CameraPermission,
    wordList: List<String>,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    openSystemSettings: () -> Unit,
    completeGuide: () -> Unit,
    back: () -> Unit,
) {
    val pageScroll = rememberScrollState()
    var lastReviewTxId by remember { mutableStateOf<ULong?>(null) }
    var lastReviewScroll by remember { mutableStateOf(0) }
    var previousPage by remember { mutableStateOf<HostPage?>(null) }
    LaunchedEffect(state.page, state.review?.transactionId) {
        if (state.page == HostPage.REVIEW && state.review != null) {
            lastReviewTxId = state.review.transactionId
            snapshotFlow { pageScroll.value }.collect {
                lastReviewScroll = it
            }
        }
    }
    val nfcState by nfcReader.state.collectAsStateWithLifecycle()
    val readCard = visible && state.foreground && state.cardWaitingForTap &&
        state.page in listOf(HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE)
    DisposableEffect(nfcReader, readCard, state.page, state.cardAttemptToken) {
        if (readCard) {
            val page = state.page
            val attempt = state.cardAttemptToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) {
                    channel.close()
                    return@start
                }
                if (page == HostPage.CARD_FIRST_TAP) session.authorizeCardFirstUse(channel, attempt)
                else session.authorizeCardIdentity(channel, attempt)
            }
        }
        onDispose { if (readCard) nfcReader.stop() }
    }
    val initView = state.cardInit
    val resetView = state.cardReset
    val readResetCard = visible && state.foreground && state.page == HostPage.CARD_RESET && resetView?.waitingForTap == true
    DisposableEffect(nfcReader, readResetCard, resetView?.tapToken) {
        if (readResetCard) {
            val token = resetView.tapToken
            nfcReader.startReset(onChannel = { channel, tagId ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.cardReset.onChannel(channel, tagId, token)
            }, onRemoved = { accepted -> session.cardReset.onRemoved(accepted, token) })
        }
        onDispose { if (readResetCard) nfcReader.stop() }
    }
    val readInitCard = visible && state.foreground && state.page == HostPage.CARD_INIT && initView?.waitingForTap == true
    DisposableEffect(nfcReader, readInitCard, initView?.tapToken) {
        if (readInitCard) {
            val token = initView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) {
                    channel.close()
                    return@start
                }
                session.cardInit.onChannel(channel, token)
            }
        }
        onDispose { if (readInitCard) nfcReader.stop() }
    }
    LaunchedEffect(state.page, state.error, state.addressPage, state.addressChain, initView?.stage, initView?.position) {
        val returningFromDetail = state.page == HostPage.REVIEW && previousPage == HostPage.ADDRESS_DETAIL &&
            state.review?.transactionId == lastReviewTxId
        if (returningFromDetail) {
            pageScroll.scrollTo(lastReviewScroll)
        } else {
            pageScroll.scrollTo(0)
            if (state.page == HostPage.REVIEW && state.review?.transactionId != lastReviewTxId) {
                lastReviewScroll = 0
            }
        }
        previousPage = state.page
    }
    val paused = !visible || !state.foreground
    val gated = !state.connectivity.offline && state.page in entryPages
    val inSession = state.page !in entryPages && state.page != HostPage.ENDED
    MaterialTheme(colorScheme = lightColorScheme(primary = DeepInk, onPrimary = Color.White,
        secondary = Mid, background = PaperColor, surface = PaperWhite, onSurface = Ink)) {
        CompositionLocalProvider(
            LocalPageScroll provides pageScroll,
            LocalReducedMotion provides false,
        ) {
        Column(Modifier.fillMaxSize().background(PaperColor).safeDrawingPadding()) {
            if (state.wallet?.network == AppNetwork.SIGNET && !paused && !gated && state.error == null) {
                Box(Modifier.fillMaxWidth().background(SignetBg).padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Text("测试网模式 · Signet", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = SignetOchre)
                }
            }
            TopBar(
                title = if (paused || gated || state.error != null) null else barTitle(state),
                showBack = !paused && !gated && state.error == null && !state.endConfirmation &&
                    (state.page in backPages || state.page == HostPage.CARD_INIT && initView?.stage in initBackStages) &&
                    !(state.page == HostPage.ACCOUNT && !state.editingAccount),
                chip = state.wallet?.let { if (it.network == AppNetwork.SIGNET) "signet" else "主网" } ?: if (state.connectivity.offline) "离线" else "未断网",
                sessionLabel = if (state.wallet != null) (if (state.cardMode) "卡片会话" else "种子会话")
                    else if (state.page == HostPage.CARD_INIT) "初始化会话"
                    else if (state.page == HostPage.CARD_RESET) "重置会话" else null,
                showEnd = inSession && !paused,
                busy = state.busy,
                onBack = back,
                onEnd = session::requestEnd,
                network = if (state.page == HostPage.HOME && !paused && !gated && state.error == null) state.homeNetwork else null,
                onNetwork = session::selectHomeNetwork,
            )
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = DeepInk, trackColor = Soft)
            Box(Modifier.weight(1f)) {
                when {
                    paused -> Page {
                        Title("请在前台单窗口使用")
                        Sub("秘密输入或钱包会话离开前台即结束，清理后退出。")
                    }
                    state.page == HostPage.HOME && !cameraPermission.granted -> Page {
                        Title("先准备相机权限")
                        Sub("导入前允许相机用于二维码。离开应用或打开系统设置会结束已开始的秘密会话。")
                        Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                            onClick = if (cameraPermission.blocked) openSettings else requestCamera)
                    }
                    gated -> OfflineGate(state.connectivity, openSystemSettings)
                    state.error != null && state.page != HostPage.ENDED -> ErrorPage(state, session)
                    else -> when (state.page) {
                        HostPage.GUIDE -> GuidePage(session)
                        HostPage.CAMERA_CHECK -> CameraCheckPage(state, visible, cameraPermission, requestCamera, openSettings, completeGuide)
                        HostPage.HOME -> HomePage(state, session, nfcState.availability)
                        HostPage.CARD_TYPES -> CardTypesPage(state, session, nfcState.availability)
                        HostPage.CARD_VERSION -> CardVersionPage(state, session, nfcState.availability)
                        HostPage.CARD_ACTIONS -> CardActionsPage(state, session, nfcState.availability, wordList)
                        HostPage.CARD_INIT -> CardInitScreen(state, session, nfcState, visible, cameraPermission, requestCamera, openSettings, wordList)
                        HostPage.CARD_RESET -> CardResetScreen(state, session, nfcState, wordList)
                        HostPage.CARD_FIRST_TAP -> CardTapScreen(state, session, nfcState, firstUse = true)
                        HostPage.CARD_REAUTHORIZE -> CardTapScreen(state, session, nfcState, firstUse = false)
                        HostPage.CARD_FINGERPRINT -> CardFingerprintScreen(state, session)
                        HostPage.IMPORT -> ImportPage(state, session, wordList)
                        HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN ->
                            ScanPage(state, session, visible, cameraPermission, requestCamera, openSettings)
                        HostPage.REVIEW -> ReviewScreen(state, session)
                        HostPage.SIGNING, HostPage.INTERRUPTED -> SigningScreen(state, session)
                        HostPage.SIGNED_QR -> SignedQrScreen(state, session, visible)
                        HostPage.ADDRESS_DETAIL -> state.detailAddress?.let { AddressDetailScreen(it, session::returnToReview) }
                        HostPage.REJECTED -> RejectionScreen(state, session)
                        HostPage.WORDS -> WordKeyboard(state, session, wordList)
                        HostPage.PASSPHRASE_CHOICE -> PassphraseChoice(state, session)
                        HostPage.PASSPHRASE -> PassphraseKeyboard(state, session)
                        HostPage.FINGERPRINT -> FingerprintConfirm(state, session)
                        HostPage.ACCOUNT -> AccountScreen(state, session)
                        HostPage.WALLET -> WalletScreen(state, session)
                        HostPage.ACCOUNT_QR -> AccountExportScreen(state, session, visible)
                        HostPage.ADDRESS -> AddressListScreen(state, session, visible)
                        HostPage.ADDRESS_RESULT -> AddressResultScreen(state, session)
                        HostPage.ENDED -> EndedPage(state)
                    }
                }
                if (state.endConfirmation && !paused && state.page != HostPage.ENDED) {
                    // The page underneath keeps its camera/QR state; cover it so it cannot be used.
                    Box(Modifier.fillMaxSize().background(PaperColor))
                    Sheet(onDismiss = session::keepSession) {
                        Title("结束会话？")
                        Sub(when (state.page) {
                            HostPage.CARD_RESET -> "将停止恢复出厂并退出；已发送的卡片命令无法撤销。结果未知时请保留备份，重新识别并检查卡片。"
                            HostPage.CARD_INIT -> CARD_INIT_CANCEL_NOTE
                            else -> "钱包与交易会从内存中销毁，应用随后退出。"
                        })
                        if (state.page == HostPage.CARD_RESET) state.cardReset?.let {
                            HintCard(cardResetOutcomeMessage(it.outcome))
                        }
                        Primary("结束并退出") { session.endSession() }
                        Quiet("继续使用", onClick = session::keepSession)
                    }
                }
            }
        }
        }
    }
}

internal fun wordEntryTitle(entered: Int, target: Int, editing: Int?): String = when {
    editing != null -> "修改第 ${editing + 1} 词"
    entered == target -> "核对 $target 个词"
    else -> "第 ${entered + 1} / $target 词"
}

private fun barTitle(state: HostState): String? = when (state.page) {
    HostPage.CAMERA_CHECK -> "相机检查"
    HostPage.CARD_TYPES -> "选择卡片"
    HostPage.CARD_VERSION -> "Satochip 协议"
    HostPage.CARD_ACTIONS -> "Satochip"
    HostPage.IMPORT -> "导入种子"
    HostPage.SEED_SCAN -> "扫描种子"
    HostPage.WORDS -> wordEntryTitle(state.wordCount, state.targetWords, state.editingWord)
    HostPage.PASSPHRASE_CHOICE, HostPage.PASSPHRASE -> "Passphrase"
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE -> "Satochip"
    HostPage.PSBT_SCAN -> "扫描交易"
    HostPage.ADDRESS -> "地址"
    HostPage.ADDRESS_SCAN -> "扫描核验"
    HostPage.ADDRESS_RESULT -> "核验结果"
    HostPage.ACCOUNT_QR -> "导出账户"
    HostPage.ACCOUNT -> "账户设置"
    HostPage.ADDRESS_DETAIL -> "逐字核对"
    HostPage.REJECTED -> "交易被拒绝"
    HostPage.CARD_INIT -> state.cardInit?.let(::cardInitTitle)
    HostPage.CARD_RESET -> "恢复出厂"
    else -> null
}

@Composable private fun TopBar(
    title: String?, showBack: Boolean, chip: String, sessionLabel: String?, showEnd: Boolean, busy: Boolean,
    onBack: () -> Unit, onEnd: () -> Unit, network: AppNetwork?, onNetwork: (AppNetwork) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .background(PaperColor)
            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (showBack) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Soft)
                    .border(1.dp, Line, CircleShape)
                    .clickable(enabled = !busy, role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = "返回" },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", fontSize = 22.sp, fontWeight = FontWeight.Medium, color = DeepInk)
            }
        }
        if (title != null) {
            Text(title, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = DeepInk, maxLines = 1)
        } else {
            Text(
                sessionLabel ?: "Pigeon Signer",
                Modifier.weight(1f),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = DeepInk,
                maxLines = 1
            )
        }
        TopChip(chip)
        if (network != null) {
            Chip("主网", Modifier.semantics { selected = network == AppNetwork.BITCOIN },
                selected = network == AppNetwork.BITCOIN, enabled = !busy) { onNetwork(AppNetwork.BITCOIN) }
            Chip("Signet", Modifier.semantics { selected = network == AppNetwork.SIGNET },
                selected = network == AppNetwork.SIGNET, enabled = !busy) { onNetwork(AppNetwork.SIGNET) }
        }
        if (showEnd) {
            TextButton(
                onClick = onEnd,
                modifier = Modifier.semantics { contentDescription = "结束会话" },
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text("结束", fontSize = 13.sp, color = Mid)
            }
        } else {
            Box(Modifier.size(8.dp))
        }
    }
}

@Composable private fun TopChip(chip: String) {
    when (chip) {
        "离线" -> StatusBadge("● 离线", color = OfflineGreen, backgroundColor = OfflineBg, borderColor = Color(0xffbedfd3))
        "未断网" -> StatusBadge("未断网", color = AirmailRed, backgroundColor = Color(0xfff9e6e0), borderColor = Color(0xffefd0c8))
        "signet" -> StatusBadge("● SIGNET", color = SignetOchre, backgroundColor = SignetBg, borderColor = SignetBannerBorder)
        "主网" -> StatusBadge("● 主网", color = Color(0xff1f4679), backgroundColor = Color(0xffe0e9f5), borderColor = Color(0xffbcd0ea))
        else -> Text(
            chip,
            Modifier
                .border(1.dp, Line, RoundedCornerShape(20.dp))
                .background(PaperWhite)
                .padding(horizontal = 9.dp, vertical = 2.dp),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = DeepInk
        )
    }
}

@Composable private fun OfflineGate(connectivity: Connectivity, openSystemSettings: () -> Unit) {
    Page(foot = {
        Primary("打开系统设置", onClick = openSystemSettings)
        Tiny("返回后自动重新检测", center = true)
    }) {
        Title("先断开外部连接")
        Sub("满足以下三项后才能继续。")
        CheckRow("飞行模式", connectivity.airplane, if (connectivity.airplane) "已开启" else "未开启")
        CheckRow("Wi-Fi", !connectivity.wifi, if (connectivity.wifi) "仍开启" else "已关闭")
        CheckRow("蓝牙", !connectivity.bluetooth, if (connectivity.bluetooth) "仍开启" else "已关闭")
    }
}

@Composable private fun CheckRow(name: String, pass: Boolean, status: String) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(if (pass) DeepInk else PaperWhite)
                .then(if (pass) Modifier else Modifier.border(1.5.dp, Line, CircleShape)), contentAlignment = Alignment.Center) {
                Text(if (pass) "✓" else "✕", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (pass) Color.White else DeepInk)
            }
            Text(name, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = DeepInk)
            Text(status, fontSize = 13.sp, color = if (pass) Mid else AirmailRed, fontWeight = if (pass) null else FontWeight.Bold)
        }
        Divider()
    }
}

internal fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) "飞行模式已关闭" else null,
    if (connectivity.wifi) "Wi-Fi 已开启" else null,
    if (connectivity.bluetooth) "蓝牙已开启" else null,
).joinToString("、")

@Composable private fun EndedPage(state: HostState) {
    Page {
        if (state.error == org.oms.signer.session.HostError.INTERNAL) {
            Title("会话已结束")
            Sub("内部网络状态不一致。会话正在清理，应用随后退出。")
        } else if (state.externalConnection) {
            BigMark(Mark.ALERT)
            Title("检测到外部连接")
            Sub("${connectionSummary(state.connectivity).ifEmpty { "外部连接已开启" }}。当前会话已结束，内存中的钱包与交易已销毁，应用随即退出。")
        } else {
            Title(if (state.timedOut) "会话已到期" else "正在结束会话")
            Sub("正在释放当前会话。应用随后退出，下次打开时请重新导入种子或重新贴卡。")
        }
    }
}

@Composable private fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    val cardAction = cardErrorAction(error)
    Page(foot = {
        if (cardAction == null) {
            Primary("返回重试", enabled = !state.busy, onClick = session::dismissError)
            Quiet("结束并退出", enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet("结束并退出", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet("结束并退出", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title("无法继续")
        Sub(hostErrorMessage(error))
    }
}

@Composable private fun GuidePage(session: SessionController) {
    Page(foot = { Primary("开始相机检查", onClick = session::showCameraCheck) }) {
        Title("准备专用离线手机")
        Sub("本机负责解析交易、显示收款信息并签名。")
        Column {
            KeyValue("专用手机", "未 Root · 已拔 SIM · 有安全更新", mono = false)
            KeyValue("数据交换", "只用二维码", mono = false)
            KeyValue("备份", "与手机分开保管", mono = false)
        }
        Disclosure("独立安全审计完成前，请勿用于真实资产", listOf(
            "种子模式的安全性弱于 SeedSigner 等专用设备。种子只在会话内存中使用，本机不保存钱包；操作系统被攻破仍可能泄露私钥。",
            "自有秘密缓冲区会擦除，结束会话后退出进程；上游、系统与硬件中的副本无法保证全部清除。智能卡模式将减少私钥在手机内存中的暴露。",
            "每次启动会检查飞行模式、Wi-Fi 与蓝牙；这只读取系统设置，不能证明射频硬件已关闭。",
        ))
    }
}

@Composable private fun CameraCheckPage(
    state: HostState, visible: Boolean, permission: CameraPermission,
    requestCamera: () -> Unit, openSettings: () -> Unit, completeGuide: () -> Unit,
) {
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Page(foot = {
        if (!permission.granted) {
            Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (permission.blocked) openSettings else requestCamera)
        } else if (failed) {
            Primary("重新开启相机", onClick = { failed = false })
        } else {
            Primary("画面正常，开始使用", enabled = running && state.connectivity.offline, onClick = completeGuide)
        }
    }) {
        Title("检查相机")
        Sub("确认下方能看到清晰的相机画面。")
        if (permission.granted) {
            if (visible && !failed) CameraCheckPreview(Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(22.dp)),
                onRunning = { running = it }, onFailure = { failed = true; running = false })
            Tiny(if (failed) "无法启动相机。请关闭其他使用相机的应用后重试。" else if (running) "相机预览已开启" else "正在开启相机…")
        } else {
            Sub(if (permission.blocked) "相机权限已关闭。请到系统设置中允许本应用使用相机，再返回这里。" else "需要相机权限来读取二维码。相机画面不会保存。")
        }
    }
}

@Composable private fun HomePage(state: HostState, session: SessionController, nfc: NfcAvailability) {
    Page(foot = { Tiny("独立安全审计完成前，请勿用于真实资产", center = true) }) {
        Title("选择签名方式")
        Sub("本机不保存钱包。")
        ModeCard("种子", "扫描种子二维码或输入助记词", enabled = !state.busy, onClick = session::beginImport)
        ModeCard("卡片", cardEntryMessage(nfc) ?: "使用 Satochip 卡片签名或管理卡片",
            enabled = !state.busy && nfc == NfcAvailability.ENABLED, onClick = session::showCardTypes)
    }
}

@Composable private fun CardTypesPage(state: HostState, session: SessionController, nfc: NfcAvailability) {
    Page {
        Title("选择卡片")
        Sub(cardEntryMessage(nfc) ?: "选择卡片类型。")
        ModeCard("Satochip", "签名与卡片管理", enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            onClick = session::showCardVersions)
        ModeCard("Keycard", "尚未支持", enabled = false) { }
    }
}

@Composable private fun CardVersionPage(state: HostState, session: SessionController, nfc: NfcAvailability) {
    Page {
        Title("选择协议版本")
        Sub(cardEntryMessage(nfc) ?: "请选择卡片的 Satochip 协议版本。")
        ModeCard("协议 0.12", "Applet 0.5", enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            onClick = session::showCardActions)
        ModeCard("协议 0.16", "尚未支持", enabled = false) { }
    }
}

@Composable private fun CardActionsPage(state: HostState, session: SessionController, nfc: NfcAvailability, wordList: List<String>) {
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    Page(foot = { Tiny("独立安全审计完成前，请勿用于真实资产", center = true) }) {
        Title("Satochip")
        Sub(cardEntryMessage(nfc) ?: "协议 0.12 · Applet 0.5")
        ModeCard("签名交易", "读取卡片钱包并签名", enabled = enabled, onClick = session::showCardFirstTap)
        ModeCard("初始化卡片", "为空白卡写入种子，仅用于无资金测试", enabled = enabled) { session.beginCardInit(wordList) }
        Quiet("重置卡片 · 恢复出厂", enabled = enabled, onClick = session::beginCardReset)
    }
}

@Composable private fun ImportPage(state: HostState, session: SessionController, wordList: List<String>) {
    Page(foot = { Tiny("种子模式安全性弱于专用硬件，卡片模式更安全", center = true) }) {
        Title("导入种子")
        Sub("请在无人窥视的环境中操作。")
        Column {
            Divider()
            ListRow(IconKind.SCAN, "扫描种子二维码", "SeedQR、CompactSeedQR 或助记词文本", enabled = !state.busy, onClick = session::showSeedScanner)
            ListRow(IconKind.LIST, "输入 12 词", enabled = !state.busy) { session.startWords(12, wordList) }
            ListRow(IconKind.LIST, "输入 24 词", enabled = !state.busy) { session.startWords(24, wordList) }
        }
    }
}

@Composable private fun ScanPage(
    state: HostState, session: SessionController, visible: Boolean, permission: CameraPermission,
    requestCamera: () -> Unit, openSettings: () -> Unit,
) {
    val seed = state.page == HostPage.SEED_SCAN
    val address = state.page == HostPage.ADDRESS_SCAN
    Page(foot = {
        if (!permission.granted) Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
            onClick = if (permission.blocked) openSettings else requestCamera)
        Ghost("重新开始", onClick = session::restartScanner)
    }) {
        Kicker(if (seed) "TEMPORARY SEED" else if (address) "ADDRESS CHECK" else "RECEIVE THE LETTER")
        Title(if (seed) "扫描种子二维码" else if (address) "扫描地址二维码" else "扫描交易")
        Sub(if (seed) "请只展示一个种子二维码。" else if (address) "对准桌面钱包显示的地址或 bitcoin: URI。" else "将电脑上的二维码放入取景框内。")
        Spacer(Modifier.height(4.dp))
        PigeonMessenger("信鸽正在收信")
        Spacer(Modifier.height(8.dp))
        if (!permission.granted) {
            Sub(if (permission.blocked) "相机权限已关闭，请到应用设置中允许。" else "需要相机权限，画面不会保存。")
        } else if (state.scanError != null) {
            Sub(state.scanError)
        } else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrScanPreview(
                    Modifier.fillMaxWidth().height(minOf(260.dp, LocalViewport.current - 240.dp).coerceAtLeast(180.dp))
                        .clip(RoundedCornerShape(8.dp)),
                    if (seed) CameraScanMode.SEED else if (address) CameraScanMode.ADDRESS else CameraScanMode.PSBT, state.scanRevision,
                    session::acceptScannedSeed, session::publicScanResult, session::scanFailed,
                    session::scanCameraRunning, session::trackCameraDrain, session::registerSecretCleanup
                )
            }
        }
        if (state.scanCameraRunning) {
            Spacer(Modifier.height(4.dp))
            Tiny("相机已开启", center = true)
        }
        if (!seed && !address) {
            if (state.scanPercent > 0) {
                Spacer(Modifier.height(6.dp))
                Progress(state.scanPercent / 100f)
                Tiny("已接收 ${state.scanPercent}%", center = true)
            }
            Spacer(Modifier.height(6.dp))
            Tiny("更换交易时，请先重新开始扫描。", center = true)
            Tiny("部分格式无法检测所有混帧，请确保仅扫描同一笔交易。", center = true)
        }
    }
}

@Composable internal fun Bar(text: String) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ink).padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(text, fontSize = 13.5.sp, color = Color.White)
    }
}
