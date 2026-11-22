package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.SessionAction
import org.oms.signer.sessionAction
import org.oms.signer.camera.CameraCheckPreview
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.supportsCardFactoryReset
import org.oms.signer.session.supportsPinFirstTap
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.cardResetOutcomeMessage
import org.oms.signer.session.CARD_INIT_CANCEL_NOTE
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.cardNfcMessage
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
    HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY,
    HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY, HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS)
private val backPages = setOf(
    HostPage.CAMERA_CHECK, HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS,
    HostPage.KEYCARD_REGISTRY, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_MANAGE, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY, HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS, HostPage.CARD_PIN_MANAGE, HostPage.IMPORT, HostPage.WORDS, HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE,
    HostPage.CARD_RESET, HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN,
    HostPage.ADDRESS, HostPage.ADDRESS_RESULT, HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW, HostPage.ADDRESS_DETAIL,
    HostPage.REJECTED, HostPage.ACCOUNT,
)
private val initBackStages = setOf(
    CardInitStage.SOURCE, CardInitStage.SHOW_WORD, CardInitStage.REENTER,
    CardInitStage.BACKUP_WORDS, CardInitStage.BACKUP_SCAN, CardInitStage.IDENTITY_SCAN, CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT,
    CardInitStage.PIN, CardInitStage.IDENTIFY, CardInitStage.RESULT, CardInitStage.STOPPED, CardInitStage.SETUP_DONE,
)

@Composable
internal fun SignerApp(
    state: HostState,
    session: SessionController,
    nfcReader: NfcReaderController,
    visible: Boolean,
    cameraPermission: CameraPermission,
    wordList: List<String>,
    acknowledgeStartupRisk: () -> Unit,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    openSystemSettings: () -> Unit,
    openSecuritySettings: () -> Unit = openSystemSettings,
    completeGuide: () -> Unit,
    back: () -> Unit,
    inMultiWindow: Boolean = false,
    startSession: ((SessionAction) -> Unit)? = null,
    walletProfileState: WalletProfileStartupState? = null,
    onWalletProfileAction: (WalletProfileAction) -> Unit = {},
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)? = null,
    pendingEnrollment: WalletEnrollmentResult? = null,
    cardRecords: List<KeycardRecord>? = null,
    enrollmentSaving: Boolean = false,
    enrollmentSaveError: String? = null,
    onSaveEnrollment: (String, String?) -> Unit = { _, _ -> },
    onCancelEnrollment: () -> Unit = {},
    onConfirmImportedEnrollment: (WalletEnrollmentResult) -> Unit = {},
    profileEditBusy: Boolean = false,
    profileEditError: String? = null,
    keycardRegistry: org.oms.signer.session.KeycardRegistry? = null,
    onSignProfile: (org.oms.signer.session.WalletProfile) -> Unit = {},
    onSignProfileWithPsbt: (org.oms.signer.session.WalletProfile, ByteArray) -> Unit = { _, _ -> },
    onStartTemporaryPsbt: (SessionAction, AppNetwork, ByteArray) -> Unit = { _, _, _ -> },
    onStartCardBackupRecovery: (String) -> Unit = {},
    onStartBlankCardInit: (AppNetwork) -> Unit = {},
    onRenameProfile: (java.util.UUID, String) -> Unit = { _, _ -> },
    onDeleteProfile: (java.util.UUID) -> Unit = {},
    onReplacePolicy: (java.util.UUID, String) -> Unit = { _, _ -> },
    sessionWaiting: Boolean = false,
    sessionClosing: Boolean = false,
    sessionNotice: String? = null,
    dismissSessionNotice: () -> Unit = {},
    onStrictFeeVerification: (Boolean) -> Unit = { session.selectStrictFeeVerification(it) },
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(sessionNotice) {
        if (sessionNotice != null) {
            kotlinx.coroutines.delay(5000)
            dismissSessionNotice()
        }
    }
    @Suppress("DEPRECATION")
    val appVersion = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val pageScroll = rememberScrollState()
    var settingsPage by remember { mutableStateOf<SettingsPage?>(null) }
    LaunchedEffect(state.cardInitFinished) {
        if (state.cardInitFinished) {
            kotlinx.coroutines.delay(3000)
            session.dismissCardInitFinished()
        }
    }
    val returnFromSettings = { settingsPage = settingsPage?.parent() }
    BackHandler(enabled = settingsPage != null) { returnFromSettings() }
    LaunchedEffect(settingsPage) { pageScroll.scrollTo(0) }
    LaunchedEffect(state.page) { if (state.page != HostPage.HOME) settingsPage = null }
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
    val identifyView = state.cardIdentify
    val readIdentifyCard = visible && state.foreground && state.page == HostPage.CARD_IDENTIFY &&
        identifyView?.waitingForTap == true
    DisposableEffect(nfcReader, readIdentifyCard, identifyView?.tapToken) {
        if (readIdentifyCard) {
            val token = identifyView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.identifyCard(channel, token)
            }
        }
        onDispose { if (readIdentifyCard) nfcReader.stop() }
    }
    val pendingLaunch = state.pendingSessionLaunch
    LaunchedEffect(pendingLaunch, startSession) {
        if (pendingLaunch == null || startSession == null) return@LaunchedEffect
        val action = session.consumePendingSessionLaunch() ?: return@LaunchedEffect
        startSession(action.sessionAction())
    }
    val initView = state.cardInit
    val resetView = state.cardReset
    val keycardSetupView = state.keycardSetup
    val readKeycardSetup = visible && state.foreground && state.page == HostPage.KEYCARD_SETUP && keycardSetupView?.waitingForTap == true
    DisposableEffect(nfcReader, readKeycardSetup, keycardSetupView?.tapToken) {
        if (readKeycardSetup) {
            val token = keycardSetupView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.keycardSetup.onChannel(channel, token)
            }
        }
        onDispose { if (readKeycardSetup) nfcReader.stop() }
    }
    val credentialView = state.keycardCredentials
    val readKeycardCredentials = visible && state.foreground && state.page == HostPage.KEYCARD_CREDENTIALS && credentialView?.waitingForTap == true
    DisposableEffect(nfcReader, readKeycardCredentials, credentialView?.tapToken) {
        if (readKeycardCredentials) {
            val token = credentialView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.keycardCredentials.onChannel(channel, token)
            }
        }
        onDispose { if (readKeycardCredentials) nfcReader.stop() }
    }
    val pinManageView = state.cardPinManage
    val readPinManageCard = visible && state.foreground && state.page == HostPage.CARD_PIN_MANAGE && pinManageView?.waitingForTap == true
    DisposableEffect(nfcReader, readPinManageCard, pinManageView?.tapToken) {
        if (readPinManageCard) {
            val token = pinManageView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.cardPinManage.onChannel(channel, token)
            }
        }
        onDispose { if (readPinManageCard) nfcReader.stop() }
    }
    val manageView = state.keycardManage
    val readKeycardManage = visible && state.foreground && state.page == HostPage.KEYCARD_MANAGE && manageView?.waitingForTap == true
    DisposableEffect(nfcReader, readKeycardManage, manageView?.tapToken) {
        if (readKeycardManage) {
            val token = manageView.tapToken
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else session.keycardManage.onChannel(channel, token)
            }
        }
        onDispose { if (readKeycardManage) nfcReader.stop() }
    }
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
        if (state.page == HostPage.ADDRESS_DETAIL) {
            // The full-address panel covers the same review; keep its scroll and confirmation gate.
        } else if (returningFromDetail) {
            pageScroll.scrollTo(lastReviewScroll)
        } else {
            pageScroll.scrollTo(0)
            if (state.page == HostPage.REVIEW && state.review?.transactionId != lastReviewTxId) {
                lastReviewScroll = 0
            }
        }
        previousPage = state.page
    }
    val publicHandoff = sessionWaiting && startSession != null && state.page in setOf(HostPage.HOME, HostPage.CARD_ACTIONS)
    val paused = (!visible || !state.foreground) && !publicHandoff
    var waitingLong by remember { mutableStateOf(false) }
    LaunchedEffect(sessionWaiting, sessionClosing, visible) {
        waitingLong = false
        if (sessionWaiting && (visible || sessionClosing)) {
            kotlinx.coroutines.delay(1000)
            waitingLong = true
        }
    }
    val gated = !state.connectivity.offline && state.page in entryPages
    val workbenchHome = startWorkbenchSession != null && state.page == HostPage.HOME &&
        state.startupRiskAcknowledged && !gated && settingsPage == null &&
        walletProfileState?.stage in setOf(WalletProfileStage.Open, WalletProfileStage.Disabled, WalletProfileStage.Temporary)
    val profileGate = walletProfileState?.takeIf {
        state.page == HostPage.HOME && it.stage != WalletProfileStage.Disabled && it.stage != WalletProfileStage.Open
    }
    val inSession = state.page !in entryPages && state.page != HostPage.ENDED
    MaterialTheme(colorScheme = lightColorScheme(primary = DeepInk, onPrimary = Color.White,
        secondary = Mid, background = PaperColor, surface = PaperWhite, onSurface = Ink)) {
        CompositionLocalProvider(
            LocalPageScroll provides pageScroll,
            LocalReducedMotion provides !android.animation.ValueAnimator.areAnimatorsEnabled(),
        ) {
        val showStartupRisk = !state.startupRiskAcknowledged && !paused && !gated && state.error == null &&
            state.page in setOf(HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.HOME)
        Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(PaperColor).statusBarsPadding().paperSurface().safeDrawingPadding()
            .then(if (showStartupRisk || sessionWaiting) Modifier.clearAndSetSemantics { } else Modifier)) {
            val network = state.wallet?.network ?: initView?.account?.network ?: state.homeNetwork
            if (network == AppNetwork.SIGNET && !paused && (inSession || startWorkbenchSession == null) &&
                state.page !in setOf(HostPage.HOME, HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.CARD_INIT, HostPage.CARD_RESET, HostPage.ENDED)) {
                Box(Modifier.fillMaxWidth().background(SignetBg).padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Text("测试网模式 · Signet", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = SignetOchre)
                }
            }
            val exitCopy = org.oms.signer.session.sessionExitCopy(state)
            TopBar(
                title = if (paused || gated || state.error != null) null else settingsPage?.title ?: barTitle(state, session.selectedCardModel),
                showBack = !paused && !gated && state.error == null && !state.endConfirmation &&
                    (settingsPage != null || state.page in backPages || state.page == HostPage.CARD_INIT && initView?.stage in initBackStages),
                connectivity = state.connectivity,
                home = profileGate == null && settingsPage == null && state.page == HostPage.HOME &&
                    !paused && !gated && state.error == null,
                showEnd = inSession && !paused,
                endLabel = exitCopy.topBarLabel,
                busy = state.busy,
                onBack = { if (settingsPage != null) returnFromSettings() else back() },
                onEnd = session::requestEnd,
                onInfo = { settingsPage = SettingsPage.ROOT },
            )
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = DeepInk, trackColor = Soft)
            Box(Modifier.weight(1f)) {
                when {
                    inMultiWindow && state.page != HostPage.ENDED -> Page {
                        Title("请在前台单窗口使用")
                        Sub("秘密输入或钱包会话只能在单窗口全屏下使用。")
                    }
                    state.page == HostPage.HOME && !cameraPermission.granted && !gated -> Page {
                        Title("先准备相机权限")
                        Sub("导入前允许相机用于二维码。离开应用或打开系统设置会结束已开始的秘密会话。")
                        Primary(if (cameraPermission.blocked) "打开应用设置" else "允许使用相机",
                            onClick = {
                                if (cameraPermission.blocked) openSettings() else requestCamera()
                            })
                    }
                    gated -> OfflineGate(state.connectivity, openSystemSettings, openSecuritySettings)
                    state.error != null && state.page != HostPage.ENDED -> ErrorPage(state, session)
                    workbenchHome && pendingEnrollment != null -> SaveWalletProfile(
                        pendingEnrollment, cardRecords, enrollmentSaving, enrollmentSaveError,
                        onSaveEnrollment, onCancelEnrollment,
                    )
                    workbenchHome -> WalletWorkbench(
                        walletProfileState?.profiles.orEmpty(), cardRecords,
                        walletProfileState?.stage == WalletProfileStage.Temporary,
                        nfcReader, nfcState.availability == NfcAvailability.ENABLED,
                        visible && state.foreground && !sessionWaiting, cameraPermission, session,
                        requireNotNull(startWorkbenchSession), { onWalletProfileAction(WalletProfileAction.ReturnToUnlock) },
                        requestCamera, openSettings, onConfirmImportedEnrollment,
                        profileEditBusy, profileEditError, onSignProfile, onRenameProfile, onDeleteProfile, onReplacePolicy,
                        keycardRegistry, onSignProfileWithPsbt, onStartTemporaryPsbt, onStartCardBackupRecovery, onStartBlankCardInit,
                    )
                    profileGate != null && state.startupRiskAcknowledged && !sessionWaiting ->
                        WalletProfileGate(profileGate, onWalletProfileAction)
                    settingsPage != null && state.page == HostPage.HOME -> SettingsScreen(
                        requireNotNull(settingsPage),
                        appVersion,
                        state.strictFeeVerification,
                        !state.busy,
                        onStrictFeeVerification,
                        walletProfileState,
                        onWalletProfileAction,
                    ) { settingsPage = it }
                    else -> when (state.page) {
                        HostPage.GUIDE -> GuidePage(startCameraCheck = session::showCameraCheck)
                        HostPage.CAMERA_CHECK -> CameraCheckPage(state, visible, cameraPermission, requestCamera, openSettings) {
                            completeGuide()
                        }
                        HostPage.HOME -> Page { }
                        HostPage.CARD_IDENTIFY -> CardIdentifyPage(state, session, nfcState.availability, nfcState.status)
                        HostPage.CARD_VERSION -> CardVersionPage(state, session, nfcState.availability, wordList)
                        HostPage.CARD_ACTIONS -> CardActionsPage(state, session, nfcState.availability, wordList, startSession, startWorkbenchSession)
                        HostPage.KEYCARD_REGISTRY -> KeycardRegistryScreen(state, session, nfcState.availability)
                        HostPage.KEYCARD_DETAIL -> KeycardDetailScreen(state, session)
                        HostPage.KEYCARD_MANAGE -> KeycardManageScreen(state, session, nfcState, wordList)
                        HostPage.KEYCARD_BACKUP -> KeycardBackupScreen(state)
                        HostPage.KEYCARD_RECOVERY -> KeycardRecoveryScreen(state, session, nfcState.availability)
                        HostPage.KEYCARD_SETUP -> KeycardSetupScreen(state, session, nfcState.availability, wordList)
                        HostPage.KEYCARD_CREDENTIALS -> KeycardCredentialsScreen(state, session, nfcState.availability, wordList)
                        HostPage.CARD_PIN_MANAGE -> CardPinManageScreen(state, session, nfcState, wordList)
                        HostPage.CARD_INIT -> CardInitScreen(state, session, nfcState, visible, cameraPermission, requestCamera, openSettings, wordList)
                        HostPage.CARD_RESET -> CardResetScreen(state, session, nfcState, wordList)
                        HostPage.CARD_FIRST_TAP -> if (!state.keycardPinAllowed) {
                            KeycardIdentityScreen(state, session, nfcState, wordList)
                        } else CardTapScreen(state, session, nfcState, firstUse = true)
                        HostPage.CARD_REAUTHORIZE -> CardTapScreen(state, session, nfcState, firstUse = false)
                        HostPage.CARD_FINGERPRINT -> CardFingerprintScreen(state, session)
                        HostPage.IMPORT -> ImportPage(state, session, wordList)
                        HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN, HostPage.KEYCARD_SCAN ->
                            ScanPage(state, session, visible, cameraPermission, requestCamera, openSettings)
                        HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> {
                            Box(Modifier.then(if (state.page == HostPage.ADDRESS_DETAIL) Modifier.clearAndSetSemantics {} else Modifier)) {
                                ReviewScreen(state, session)
                            }
                            if (state.page == HostPage.ADDRESS_DETAIL) state.detailAddress?.let {
                                AddressDetailScreen(it, session::returnToReview)
                            }
                        }
                        HostPage.SIGNING, HostPage.INTERRUPTED -> SigningScreen(state, session)
                        HostPage.SIGNED_QR -> SignedQrScreen(state, session, visible)
                        HostPage.REJECTED -> RejectionScreen(state, session)
                        HostPage.WORDS -> WordKeyboard(state, session, wordList)
                        HostPage.PASSPHRASE_CHOICE -> PassphraseChoice(state, session)
                        HostPage.PASSPHRASE -> PassphraseKeyboard(state, session)
                        HostPage.FINGERPRINT -> FingerprintConfirm(state, session)
                        HostPage.PROFILE_VERIFY -> Page(centerBody = true) {
                            Title("正在核对钱包账户")
                            Sub("请稍候。")
                        }
                        HostPage.ACCOUNT -> AccountScreen(state, session)
                        HostPage.POLICY_REVIEW -> MultisigReviewScreen(state, session)
                        HostPage.WALLET -> WalletScreen(state, session)
                        HostPage.ACCOUNT_QR -> AccountExportScreen(state, session, visible)
                        HostPage.ADDRESS -> AddressListScreen(state, session, visible)
                        HostPage.ADDRESS_RESULT -> AddressResultScreen(state, session)
                        HostPage.ENDED -> EndedPage(state)
                    }
                }
                if (paused && !inMultiWindow && state.page != HostPage.ENDED) {
                    Box(Modifier.fillMaxSize().background(PaperColor))
                }
                if (state.endConfirmation && !paused && state.page != HostPage.ENDED) {
                    // The page underneath keeps its camera/QR state; cover it so it cannot be used.
                    Box(Modifier.fillMaxSize().background(PaperColor))
                    Sheet(onDismiss = session::keepSession) {
                        Title(exitCopy.sheetTitle)
                        Sub(exitCopy.sheetBody)
                        if (state.page == HostPage.CARD_RESET) state.cardReset?.let {
                            HintCard(cardResetOutcomeMessage(it.outcome))
                        }
                        Primary(exitCopy.confirmLabel) {
                            if (state.page == HostPage.CARD_INIT) session.cancelCardInit() else session.endSession()
                        }
                        Quiet("继续使用", onClick = session::keepSession)
                    }
                }
            }
        }
        if (sessionNotice != null && !sessionWaiting && !paused) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(20.dp)) {
                HintCard(sessionNotice, kind = HintKind.INFO)
            }
        }
        if (sessionWaiting && !paused) {
            Box(Modifier.fillMaxSize().clickable(enabled = true) {}, contentAlignment = Alignment.BottomCenter) {
                if (waitingLong) {
                    Box(Modifier.fillMaxWidth().padding(20.dp)) {
                        HintCard("请稍候", kind = HintKind.INFO)
                    }
                }
            }
        }
        if (showStartupRisk && !sessionWaiting) {
            StartupRiskNotice(saving = state.startupRiskSavePending, saveFailed = state.startupRiskSaveFailed,
                onExit = { session.endSession() }, onAcknowledge = acknowledgeStartupRisk)
        }
        }
        }
    }
}

@Composable
private fun WalletProfileGate(state: WalletProfileStartupState, onAction: (WalletProfileAction) -> Unit) {
    var confirmRebuild by remember(state.stage) { mutableStateOf(false) }
    Page(spacing = 12.dp) {
        when (state.stage) {
            WalletProfileStage.Checking, WalletProfileStage.Working -> {
                Title(if (state.stage == WalletProfileStage.Checking) "正在检查钱包档案库" else "正在验证钱包档案库")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            WalletProfileStage.Locked -> {
                Title("解锁钱包工作台")
                Sub("使用系统锁屏凭据打开本机钱包档案。")
                Primary("解锁钱包档案") { onAction(WalletProfileAction.Unlock) }
                Ghost("跳过解锁，仅临时使用") { onAction(WalletProfileAction.Skip) }
            }
            WalletProfileStage.Failed -> {
                if (confirmRebuild) {
                    Title("清空并重建钱包档案库？")
                    Sub("此操作会删除本机保存的全部钱包档案。操作前需要再次通过系统认证。")
                    Primary("确认清空并重建") {
                        confirmRebuild = false
                        onAction(WalletProfileAction.Rebuild)
                    }
                    Ghost("返回") { confirmRebuild = false }
                } else {
                    Title("无法读取钱包档案库")
                    Sub("档案库可能已损坏，或系统密钥不可用。")
                    Primary("重试解锁") { onAction(WalletProfileAction.Unlock) }
                    Ghost("跳过解锁，仅临时使用") { onAction(WalletProfileAction.Skip) }
                    TextButton(onClick = { confirmRebuild = true }) { Text("清空并重建档案库") }
                }
            }
            WalletProfileStage.Temporary, WalletProfileStage.Disabled, WalletProfileStage.Open -> Unit
        }
        if (state.authenticationUnavailable) {
            Sub("系统认证暂不可用，请检查安全锁屏设置后重试。")
        }
    }
}

private fun barTitle(state: HostState, model: org.oms.signer.bindings.CardModel): String? = when (state.page) {
    HostPage.CAMERA_CHECK -> "检查相机"
    HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION -> null
    HostPage.CARD_ACTIONS -> "卡片工具"
    HostPage.KEYCARD_REGISTRY -> "已登记卡片"
    HostPage.KEYCARD_DETAIL -> "卡片详情"
    HostPage.KEYCARD_BACKUP -> "迁移与备份"
    HostPage.KEYCARD_SCAN -> "扫描卡片备份"
    HostPage.KEYCARD_RECOVERY -> "恢复卡片记录"
    HostPage.KEYCARD_SETUP -> "写入卡片身份"
    HostPage.KEYCARD_CREDENTIALS -> "卡片 PIN／PUK"
    HostPage.CARD_PIN_MANAGE -> "修改 PIN / PUK 解锁"
    HostPage.IMPORT -> "导入助记词"
    HostPage.SEED_SCAN -> "扫描种子二维码"
    HostPage.WORDS -> "输入助记词"
    HostPage.PASSPHRASE_CHOICE -> "使用密码短语？"
    HostPage.PASSPHRASE -> "输入密码短语"
    HostPage.FINGERPRINT -> "核对钱包指纹"
    HostPage.CARD_FINGERPRINT -> if (state.cardWalletReference?.unknownIdentity == true) "核对钱包资料" else "核对钱包指纹"
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE ->
        if (state.page == HostPage.CARD_FIRST_TAP && !state.keycardPinAllowed) "识别卡片"
        else if (state.cardWaitingForTap || state.busy) "卡片授权" else "输入卡片 PIN"
    HostPage.PSBT_SCAN -> "扫描交易"
    HostPage.ADDRESS -> "钱包地址"
    HostPage.ADDRESS_SCAN -> "扫描地址二维码"
    HostPage.ADDRESS_RESULT -> "核验结果"
    HostPage.POLICY_SCAN -> "扫描多签配置"
    HostPage.POLICY_REVIEW -> "核对多签钱包"
    HostPage.ACCOUNT_QR -> if (state.wallet?.accountType in setOf(org.oms.signer.bindings.AccountType.P2WSH, org.oms.signer.bindings.AccountType.P2SH_MULTISIG, org.oms.signer.bindings.AccountType.P2SH_P2WSH)) "导出多签公钥" else "导出账户"
    HostPage.ACCOUNT -> if (state.wallet == null) "选择地址类型" else "账户设置"
    HostPage.WALLET -> "当前钱包"
    HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> "审核交易"
    HostPage.SIGNING -> "正在签名"
    HostPage.INTERRUPTED -> "签名已暂停"
    HostPage.SIGNED_QR -> if (state.unverifiedMultisigScan || state.review?.multisigThreshold != null) "本机签名已完成" else "已签交易"
    HostPage.REJECTED -> "交易未签名"
    HostPage.CARD_INIT -> state.cardInit?.let(::cardInitTitle)
    HostPage.CARD_RESET -> cardResetPageTitle(state.cardReset)
    else -> null
}

@Composable private fun TopBar(
    title: String?, showBack: Boolean, connectivity: Connectivity, home: Boolean, showEnd: Boolean, endLabel: String, busy: Boolean,
    onBack: () -> Unit, onEnd: () -> Unit, onInfo: () -> Unit,
) {
    val offline = connectivity.offline
    Box(Modifier.fillMaxWidth().height(56.dp).background(PaperColor)
        .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !busy, role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = "返回" }, contentAlignment = Alignment.Center) {
                    Icon(IconKind.BACK, DeepInk, size = 22.dp)
                }
            } else if (home) Text("Pigeon Signer", Modifier.padding(start = 12.dp), fontSize = 17.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Serif, color = DeepInk)
            else Spacer(Modifier.size(48.dp))
            Spacer(Modifier.weight(1f))
            if (offline) Row(Modifier.height(48.dp).semantics(mergeDescendants = true) {
                contentDescription = "离线与安全锁屏设置符合要求"
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(IconKind.AIRPLANE, OfflineGreen, size = 18.dp)
                if (home) Text("离线", fontSize = 12.sp, color = OfflineGreen)
            }
            else Text(if (connectivity.radiosOffline && !connectivity.deviceSecure) "未设锁屏" else "未断网",
                fontSize = 12.sp, color = AirmailRed)
            if (home) Box(Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                .clickable(enabled = !busy, role = Role.Button, onClick = onInfo)
                .semantics { contentDescription = "应用设置" }, contentAlignment = Alignment.Center) {
                Icon(IconKind.SETTINGS, size = 20.dp)
            }
            if (showEnd) TextButton(onClick = onEnd,
                modifier = Modifier.height(48.dp).semantics { contentDescription = "结束会话" },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text(endLabel, fontSize = 13.sp, color = Mid, maxLines = 1) }
            else if (!home) Spacer(Modifier.size(12.dp))
        }
        if (title != null) Box(
            Modifier.align(Alignment.Center).height(48.dp).fillMaxWidth().padding(horizontal = 96.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(title, Modifier.fillMaxWidth(),
                fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = DeepInk,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable internal fun NetworkSegment(label: String, active: Boolean, color: Color, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.height(34.dp).clip(RoundedCornerShape(16.dp))
        .background(if (active) color else Color.Transparent)
        .clickable(enabled = enabled && !active, role = Role.Tab, onClick = onClick)
        .semantics { selected = active }
        .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (active) PaperWhite else Mid)
    }
}

@Composable private fun OfflineGate(
    connectivity: Connectivity,
    openSystemSettings: () -> Unit,
    openSecuritySettings: () -> Unit,
) {
    Page(foot = {
        if (!connectivity.radiosOffline) {
            Primary("打开系统设置", onClick = openSystemSettings)
            if (!connectivity.deviceSecure) {
                Ghost("打开安全／锁屏设置", onClick = openSecuritySettings)
            }
        } else {
            Primary("打开安全／锁屏设置", onClick = openSecuritySettings)
        }
        Tiny("调整完成后，返回本应用将自动检测", center = true)
    }) {
        Title("开启离线与安全保护")
        Sub("为确保私钥与本机卡片登记库安全，使用前请先切断无线连接并设置系统安全锁屏。")
        RoundIllustration("✈")
        SubtleCard {
            CheckRow("飞行模式", connectivity.airplane, if (connectivity.airplane) "已开启" else "请开启飞行模式", IconKind.AIRPLANE)
            CheckRow("Wi-Fi", !connectivity.wifi, if (connectivity.wifi) "请关闭 Wi-Fi" else "已关闭", IconKind.WIFI)
            CheckRow("蓝牙", !connectivity.bluetooth, if (connectivity.bluetooth) "请关闭蓝牙" else "已关闭", IconKind.BLUETOOTH)
            CheckRow("系统安全锁屏", connectivity.deviceSecure,
                if (connectivity.deviceSecure) "已设置（PIN / 图案 / 密码）" else "请设置系统安全锁屏（PIN / 图案 / 密码）",
                IconKind.LOCK)
        }
    }
}

@Composable private fun CheckRow(name: String, pass: Boolean, status: String, icon: IconKind) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(45.dp).clip(RoundedCornerShape(14.dp)).background(PaperWhite)
                .border(1.dp, Line, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, color = Color(0xff2a5a9c), size = 24.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Text(status, fontSize = 12.sp, color = if (pass) OfflineGreen else AirmailRed)
            }
            StatusBadge(
                if (pass) "✓ 已就绪" else "待调整",
                color = if (pass) OfflineGreen else SignetOchre,
                backgroundColor = if (pass) OfflineBg else SignetBg,
            )
        }
    }
}

internal fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) "飞行模式已关闭" else null,
    if (connectivity.wifi) "Wi-Fi 已开启" else null,
    if (connectivity.bluetooth) "蓝牙已开启" else null,
    if (!connectivity.deviceSecure) "未设置系统安全锁屏" else null,
).joinToString("、")

@Composable private fun EndedPage(state: HostState) {
    Page {
        if (state.error == org.oms.signer.session.HostError.INTERNAL) {
            Title("会话已结束")
            Sub("内部网络状态不一致。会话正在清理。")
        } else if (state.externalConnection) {
            BigMark(Mark.ALERT)
            Title(if (state.connectivity.radiosOffline && !state.connectivity.deviceSecure) "安全锁屏已移除" else "检测到外部连接")
            Sub("${connectionSummary(state.connectivity).ifEmpty { "设备安全条件已失守" }}。正在结束本次会话。")
        } else {
            Title(if (state.timedOut) "会话已到期" else "正在结束会话")
            Sub("正在释放当前会话。重新使用时请再次导入种子或贴卡。")
        }
    }
}

@Composable private fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    if (state.seedOnDemandSigning && error == org.oms.signer.session.HostError.WALLET_ACCOUNT_MISMATCH) {
        Page(foot = {
            Primary("重新输入密码短语", enabled = !state.busy, onClick = session::retrySeedProfilePassphrase)
            Ghost("重新输入助记词", enabled = !state.busy, onClick = session::reenterSeedProfileWords)
            Quiet("返回交易审核", enabled = !state.busy, onClick = session::cancelSeedProfileSigning)
        }) {
            BigMark(Mark.ALERT)
            Title("账户不一致")
            Sub(hostErrorMessage(error, session.selectedCardModel))
        }
        return
    }
    val cardAction = cardErrorAction(error)
    Page(foot = {
        if (state.savedProfile && error == org.oms.signer.session.HostError.CARD_WALLET_MISMATCH) {
            Primary("返回重试", enabled = !state.busy) { session.endSession() }
        } else if (cardAction == null) {
            Primary("返回重试", enabled = !state.busy, onClick = session::dismissError)
            Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title("无法继续")
        Sub(hostErrorMessage(error, session.selectedCardModel))
    }
}

@Composable private fun GuidePage(startCameraCheck: () -> Unit) {
    Page(foot = { Primary("开始相机检查", onClick = startCameraCheck) }) {
        Title("准备专用离线手机")
        Sub("本机负责解析交易、显示收款信息并签名。")
        Column {
            KeyValue("专用手机", "未 Root · 已拔 SIM · 有安全更新", mono = false)
            KeyValue("数据交换", "只用二维码", mono = false)
            KeyValue("备份", "与手机分开保管", mono = false)
        }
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

@Composable private fun CardVersionPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    wordList: List<String>,
) {
    Page {
        Spacer(Modifier.height(12.dp))
        Title("手动选择卡片型号")
        Sub(cardEntryMessage(nfc, null) ?: "自动识别没有成功。手动选择卡型后，贴卡时仍会按对应协议严格复检。")
        ModeCard("Satochip 0.12", "Applet 0.5 · 三种 ECDSA 单签与 P2WSH 多签", accented = true,
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = org.oms.signer.R.drawable.brand_satochip,
            onClick = { session.chooseCardVersion(org.oms.signer.bindings.CardModel.SATOCHIP_V0_12, wordList) })
        ModeCard("Satochip 0.16", "Applet 0.1 · ECDSA、Taproot 单签与 P2WSH 多签", accented = true,
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = org.oms.signer.R.drawable.brand_satochip,
            onClick = { session.chooseCardVersion(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, wordList) })
        ModeCard("Keycard 4.0", "Status 生态开源智能卡 · 双向加密通道与 PUK 保护",
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = org.oms.signer.R.drawable.brand_keycard,
            onClick = { session.chooseCardVersion(org.oms.signer.bindings.CardModel.KEYCARD4, wordList) })
    }
}

@Composable private fun CardIdentifyPage(
    state: HostState, session: SessionController, nfc: NfcAvailability, status: NfcReaderStatus,
) {
    val view = state.cardIdentify ?: return
    val identified = view.identified
    Page(centerBody = view.waitingForTap && identified == null, foot = {
        if (identified == null) {
            if (view.waitingForTap) {
                Primary("正在等待贴卡…", enabled = false, onClick = {})
            } else {
                Primary(if (view.notice == null) "贴卡识别" else "重新贴卡",
                    enabled = !state.busy && nfc == NfcAvailability.ENABLED) { session.waitForCardIdentify() }
            }
            if (view.notice != null) {
                Quiet("手动选择卡型 / 版本", enabled = !state.busy) { session.showCardVersionFallback() }
            }
            Quiet("取消", enabled = !state.busy) { session.cancelCardIdentify() }
        } else {
            Primary("继续", enabled = !state.busy, onClick = { session.continueCardIdentify() })
            Quiet("取消", enabled = !state.busy) { session.cancelCardIdentify() }
        }
    }) {
        if (identified == null && view.waitingForTap) {
            TapWaiting(
                message = cardNfcMessage(status),
                title = "将卡片贴近手机背面，保持不动",
                instruction = "自动识别 Satochip 或 Keycard 型号与状态；不发送 PIN，也不写卡。",
                animate = state.foreground && !state.endConfirmation,
            )
        } else if (identified == null) {
            Title("识别卡片")
            Sub(cardEntryMessage(nfc, null) ?: "将卡片贴近手机背面，自动识别 Satochip 或 Keycard。不会发送 PIN，也不会写卡。")
            view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
        } else {
            Title("已识别卡片")
            Sub("已识别 ${cardProtocolLabel(identified) ?: org.oms.signer.session.cardSessionLabel(identified)}")
            HintCard(when (view.action) {
                CardEntryAction.SIGN -> "只读识别完成，没有发送 PIN。继续进入签名流程。"
                CardEntryAction.INIT -> "只读识别完成，没有发送 PIN。继续进入初始化流程，为这张卡设置身份、PIN 与钱包。"
                CardEntryAction.RESET -> "只读识别完成，没有发送 PIN。继续进入恢复出厂，会先只读核对再执行重置。"
            }, kind = HintKind.INFO)
        }
    }
}

@Composable private fun CardActionsPage(
    state: HostState, session: SessionController, nfc: NfcAvailability, wordList: List<String>,
    startSession: ((SessionAction) -> Unit)?,
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)?,
) {
    var chooseNetwork by remember { mutableStateOf(false) }
    BackHandler(chooseNetwork) { chooseNetwork = false }
    if (chooseNetwork && startWorkbenchSession != null) {
        NetworkChoice("选择初始化钱包网络", { network ->
            chooseNetwork = false
            startWorkbenchSession(SessionAction.CARD_INIT, network, null)
        }, { chooseNetwork = false })
        return
    }
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    Page(foot = {
        if (state.cardInitFinished) {
            HintCard("初始化已完成，本次使用的助记词和 PIN 已安全清理。返回首页点击「添加钱包」即可贴卡建档。", kind = HintKind.INFO)
        }
    }) {
        cardEntryMessage(nfc, null)?.let { Sub(it) }
        ModeCard("已登记卡片", "查看、重命名、迁移备份、恢复或删除本机所有 Satochip / Keycard 记录，或核验其他卡",
            enabled = !state.busy, appIcon = IconKind.CARD) {
            if (startSession == null) session.showKeycardRegistry() else startSession(SessionAction.KEYCARD_REGISTRY)
        }
        ModeCard("初始化新卡", "贴卡自动识别 Satochip 或 Keycard，设置身份、PIN 码并创建或导入钱包",
            enabled = enabled, icon = "✳") {
            if (startWorkbenchSession != null) chooseNetwork = true
            else if (startSession == null) session.beginAutoCardInit(wordList)
            else startSession(SessionAction.CARD_INIT)
        }
        ModeCard("修改 PIN / PUK 解锁", "贴卡自动识别 Satochip 或 Keycard，修改卡片 PIN 或用 PUK 解锁被锁定的 Keycard",
            enabled = enabled, icon = "🔑") {
            if (startSession == null) session.beginCardPinManage() else startSession(SessionAction.CARD_PIN_MANAGE)
        }
        ModeCard("重置卡片", "贴卡自动识别卡片型号，清空卡内钱包与 PIN 码，恢复出厂设置（需已备好助记词）",
            enabled = enabled, icon = "↺") {
            if (startSession == null) session.beginAutoCardReset() else startSession(SessionAction.CARD_RESET)
        }
    }
}

@Composable private fun ImportPage(state: HostState, session: SessionController, wordList: List<String>) {
    Page {
        Sub("请在私密、无人旁观的环境中操作。")
        ModeCard("扫描种子二维码", "支持 SeedQR、CompactSeedQR 或助记词文本", enabled = !state.busy,
            appIcon = IconKind.SCAN, onClick = session::showSeedScanner)
        ModeCard("输入助记词", "使用应用内安全键盘逐词输入", enabled = !state.busy, appIcon = IconKind.LIST) {
            session.startWords(12, wordList)
        }
        HintCard(
            if (state.seedOnDemandSigning) "助记词仅用于核对账户并签署当前交易；签完后立即从内存擦除。"
            else "助记词仅在本次使用时载入内存。切出应用或退出钱包后，将自动清空本次导入的所有数据。",
            kind = HintKind.INFO,
        )
    }
}

@Composable private fun ScanPage(
    state: HostState, session: SessionController, visible: Boolean, permission: CameraPermission,
    requestCamera: () -> Unit, openSettings: () -> Unit,
) {
    val seed = state.page == HostPage.SEED_SCAN
    val address = state.page == HostPage.ADDRESS_SCAN
    val policy = state.page == HostPage.POLICY_SCAN
    val identity = state.page == HostPage.KEYCARD_SCAN
    Page(spacing = 6.dp, foot = {
        if (!permission.granted) Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
            onClick = if (permission.blocked) openSettings else requestCamera)
        Primary("重新开始", onClick = session::restartScanner)
    }) {
        PigeonMessenger("信鸽正在收信")
        if (!permission.granted) {
            Sub(if (permission.blocked) "相机权限已关闭，请到应用设置中允许。" else "需要相机权限，画面不会保存。")
        } else if (state.scanError != null) {
            Sub(state.scanError)
        } else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrScanPreview(
                    Modifier.fillMaxWidth().height(minOf(260.dp, LocalViewport.current - 240.dp).coerceAtLeast(180.dp))
                        .clip(RoundedCornerShape(8.dp)),
                    if (seed) CameraScanMode.SEED else if (policy) CameraScanMode.POLICY else if (address || identity) CameraScanMode.ADDRESS else CameraScanMode.PSBT, state.scanRevision,
                    session::acceptScannedSeed, session::publicScanResult, session::scanFailed,
                    session::scanCameraRunning, session::trackCameraDrain, session::registerSecretCleanup
                )
            }
        }
        Tiny(when {
            seed -> "将二维码放入取景框内。"
            address -> "将桌面钱包的地址放入取景框内。"
            policy -> "请扫描描述文件、BSMS 或 UR 动态配置码。"
            identity -> "扫描从独立可信渠道取得的卡片身份备份。"
            else -> "将电脑上的二维码放入取景框内。"
        }, center = true)
        if (seed) Tiny("请只展示一个种子二维码。", center = true)
        if (!seed && !address && !identity) {
            if (state.scanPercent > 0) {
                Spacer(Modifier.height(6.dp))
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
