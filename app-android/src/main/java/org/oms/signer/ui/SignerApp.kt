package org.oms.signer.ui

import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.semantics
import org.oms.signer.R
import androidx.compose.ui.res.stringResource
import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import kotlinx.coroutines.delay
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.ExpectedCardTarget
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.cardResetOutcomeMessage
import org.oms.signer.session.isTemporaryWalletExit
import org.oms.signer.session.sessionExitCopy
import org.oms.signer.sessionAction
import org.oms.signer.ui.transaction.AddressDetailScreen
import org.oms.signer.ui.transaction.RejectionScreen
import org.oms.signer.ui.transaction.ReviewScreen
import org.oms.signer.ui.transaction.SignedQrScreen
import org.oms.signer.ui.transaction.SigningScreen

data class CameraPermission(val granted: Boolean = false, val blocked: Boolean = false)

@OptIn(ExperimentalMaterial3Api::class)
private val keyboardRippleConfiguration = RippleConfiguration()

private val entryPages = setOf(
    HostPage.HOME, HostPage.CARD_FAMILY,
    HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY,
    HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS,
)
private val backPages = setOf(
    HostPage.CARD_FAMILY,
    HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS,
    HostPage.KEYCARD_REGISTRY, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_MANAGE, HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS, HostPage.CARD_PIN_MANAGE, HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE,
    HostPage.CARD_FINGERPRINT, HostPage.CARD_RESET, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN,
    HostPage.ADDRESS, HostPage.ADDRESS_RESULT, HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW, HostPage.ADDRESS_DETAIL,
    HostPage.REVIEW, HostPage.REJECTED, HostPage.ACCOUNT, HostPage.WALLET, HostPage.SIGNING, HostPage.INTERRUPTED,
    HostPage.SIGNED_QR,
)
private val initBackStages = setOf(
    CardInitStage.SOURCE, CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE,
    CardInitStage.COPY_GUIDE, CardInitStage.SHOW_WORD, CardInitStage.REENTER,
    CardInitStage.BACKUP_WORDS, CardInitStage.PASSPHRASE_CHOICE, CardInitStage.PASSPHRASE,
    CardInitStage.PASSPHRASE_REPEAT, CardInitStage.FINGERPRINT, CardInitStage.PIN,
    CardInitStage.IDENTIFY, CardInitStage.SEEDED, CardInitStage.RESULT, CardInitStage.STOPPED,
)

@Composable
private fun NfcTapEffect(
    nfcReader: NfcReaderController,
    active: Boolean,
    key: Any?,
    onChannel: (CardChannel) -> Unit,
) {
    DisposableEffect(nfcReader, active, key) {
        if (active) {
            nfcReader.start { channel: CardChannel ->
                if (!nfcReader.transferChannel(channel)) channel.close()
                else onChannel(channel)
            }
        }
        onDispose { if (active) nfcReader.stop() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SignerApp(
    state: HostState,
    session: SessionController,
    nfcReader: NfcReaderController,
    visible: Boolean,
    cameraPermission: CameraPermission,
    wordList: List<String>,
    captureReady: Boolean,
    acknowledgeStartupRisk: () -> Unit,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    openSystemSettings: () -> Unit,
    openNfcSettings: () -> Unit = openSystemSettings,
    openSecuritySettings: () -> Unit = openSystemSettings,
    back: () -> Unit,
    inMultiWindow: Boolean = false,
    startSession: ((SessionAction) -> Unit)? = null,
    walletProfileState: WalletProfileStartupState? = null,
    onWalletProfileAction: (WalletProfileAction) -> Unit = {},
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)? = null,
    startCardTargetSession: ((SessionAction, ExpectedCardTarget) -> Unit)? = null,
    pendingEnrollment: WalletEnrollmentResult? = null,
    cardRecords: List<CardIdentityRecord>? = null,
    enrollmentSaving: Boolean = false,
    enrollmentSaveError: String? = null,
    onSaveEnrollment: (String, String?) -> Unit = { _, _ -> },
    onCancelEnrollment: () -> Unit = {},
    profileEditBusy: Boolean = false,
    profileEditError: String? = null,
    onClearProfileEditError: () -> Unit = {},
    keycardRegistry: CardIdentityRegistry? = null,
    onSignProfile: (WalletProfile) -> Unit = {},
    onRenameProfile: (UUID, String) -> Unit = { _, _ -> },
    onDeleteProfile: (UUID) -> Unit = {},
    onCompletePolicy: (UUID, String) -> Unit = { _, _ -> },
    onReusePolicy: (UUID, String) -> Unit = { _, _ -> },
    onReorderProfiles: (AppNetwork, List<UUID>) -> Unit = { _, _ -> },
    sessionWaiting: Boolean = false,
    sessionClosing: Boolean = false,
    sessionNotice: String? = null,
    dismissSessionNotice: () -> Unit = {},
    onStrictFeeVerification: (Boolean) -> Unit = { session.selectStrictFeeVerification(it) },
    showPasswordProtectionPrompt: Boolean = false,
    showPasswordProtectionSheet: Boolean = false,
    onOpenPasswordProtectionSheet: () -> Unit = {},
    showRequireDeviceLockSheet: Boolean = false,
    passwordToggleBusy: Boolean = false,
    passwordToggleError: String? = null,
    onTogglePasswordProtection: (Boolean) -> Unit = {},
    onDismissPasswordPrompt: (Boolean) -> Unit = {},
    onDismissRequireDeviceLock: () -> Unit = {},
    onSelectHomeNetwork: (AppNetwork) -> Unit = { session.selectHomeNetwork(it) },
    lastSavedProfileId: UUID? = null,
    onConsumeLastSavedProfile: () -> Unit = {},
    openProfileId: UUID? = null,
    onConsumeOpenProfile: () -> Unit = {},
) {
    val context = LocalContext.current
    LaunchedEffect(sessionNotice) {
        if (sessionNotice != null) {
            delay(5000)
            dismissSessionNotice()
        }
    }
    @Suppress("DEPRECATION")
    val appVersion = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val pageScroll = rememberScrollState()
    var settingsPage by remember { mutableStateOf<SettingsPage?>(null) }
    var settingsDirectReturnHome by remember { mutableStateOf(false) }
    BackHandler(enabled = state.cardInitFinished) { session.dismissCardInitFinished() }
    val returnFromSettings = {
        if (settingsDirectReturnHome && settingsPage == SettingsPage.USAGE) {
            settingsDirectReturnHome = false
            settingsPage = null
        } else {
            settingsPage = settingsPage?.parent()
        }
    }
    BackHandler(enabled = settingsPage != null) { returnFromSettings() }
    LaunchedEffect(settingsPage) { pageScroll.scrollTo(0) }
    LaunchedEffect(state.page) {
        if (state.page != HostPage.HOME) {
            settingsPage = null
            settingsDirectReturnHome = false
        }
    }
    val nfcState by nfcReader.state.collectAsStateWithLifecycle()
    val haptics = rememberAppHaptics()
    var previousNfcStatus by remember { mutableStateOf(nfcState.status) }
    LaunchedEffect(nfcState.status) {
        val status = nfcState.status
        if (status != previousNfcStatus) {
            previousNfcStatus = status
            when (status) {
                org.oms.signer.card.NfcReaderStatus.CONNECTING -> haptics.tap()
                org.oms.signer.card.NfcReaderStatus.CONNECTION_FAILED,
                org.oms.signer.card.NfcReaderStatus.UNSUPPORTED_TAG -> haptics.reject()
                else -> Unit
            }
        }
    }
    var previousSuccessSignal by remember { mutableStateOf<Any?>(null) }
    val successSignal: Any? = when {
        state.page == HostPage.SIGNED_QR -> HostPage.SIGNED_QR
        state.page == HostPage.CARD_FINGERPRINT -> HostPage.CARD_FINGERPRINT
        state.cardIdentify?.identified != null -> state.cardIdentify.identified
        state.cardInit?.stage == CardInitStage.RESULT -> CardInitStage.RESULT
        state.cardPinManage?.stage == org.oms.signer.session.CardPinManageStage.SUCCESS -> "pin_manage_success"
        state.cardReset?.stage == org.oms.signer.session.CardResetStage.RESULT -> "card_reset_result"
        state.keycardSetup?.stage == org.oms.signer.session.KeycardSetupStage.SUCCESS -> "keycard_setup_success"
        else -> null
    }
    LaunchedEffect(successSignal) {
        if (successSignal != null && successSignal != previousSuccessSignal) {
            haptics.success()
        }
        previousSuccessSignal = successSignal
    }
    val rejectSignal = state.error != null || state.cardSession.wrongCardRetry
    var previousRejectSignal by remember { mutableStateOf(false) }
    LaunchedEffect(rejectSignal) {
        if (rejectSignal && !previousRejectSignal) {
            haptics.reject()
        }
        previousRejectSignal = rejectSignal
    }
    val readCard = visible && state.foreground && state.cardSession.waitingForTap &&
        state.page in listOf(HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE)
    val tapPage = state.page
    val tapAttempt = state.cardSession.attemptToken
    NfcTapEffect(nfcReader, readCard, tapPage to tapAttempt) { channel ->
        if (tapPage == HostPage.CARD_FIRST_TAP) session.authorizeCardFirstUse(channel, tapAttempt)
        else session.authorizeCardIdentity(channel, tapAttempt)
    }

    val identifyView = state.cardIdentify
    val readIdentifyCard = visible && state.foreground && state.page == HostPage.CARD_IDENTIFY &&
        identifyView?.waitingForTap == true
    val identifyToken = identifyView?.tapToken
    NfcTapEffect(nfcReader, readIdentifyCard, identifyToken) { channel ->
        if (identifyToken != null) session.identifyCard(channel, identifyToken) else channel.close()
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
    val setupToken = keycardSetupView?.tapToken
    NfcTapEffect(nfcReader, readKeycardSetup, setupToken) { channel ->
        if (setupToken != null) session.keycardSetup.onChannel(channel, setupToken) else channel.close()
    }

    val credentialView = state.keycardCredentials
    val readKeycardCredentials = visible && state.foreground && state.page == HostPage.KEYCARD_CREDENTIALS && credentialView?.waitingForTap == true
    val credentialToken = credentialView?.tapToken
    NfcTapEffect(nfcReader, readKeycardCredentials, credentialToken) { channel ->
        if (credentialToken != null) session.keycardCredentials.onChannel(channel, credentialToken) else channel.close()
    }

    val pinManageView = state.cardPinManage
    val readPinManageCard = visible && state.foreground && state.page == HostPage.CARD_PIN_MANAGE && pinManageView?.waitingForTap == true
    val pinManageToken = pinManageView?.tapToken
    NfcTapEffect(nfcReader, readPinManageCard, pinManageToken) { channel ->
        if (pinManageToken != null) session.cardPinManage.onChannel(channel, pinManageToken) else channel.close()
    }

    val manageView = state.keycardManage
    val readKeycardManage = visible && state.foreground && state.page == HostPage.KEYCARD_MANAGE && manageView?.waitingForTap == true
    val manageToken = manageView?.tapToken
    NfcTapEffect(nfcReader, readKeycardManage, manageToken) { channel ->
        if (manageToken != null) session.keycardManage.onChannel(channel, manageToken) else channel.close()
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
    val initToken = initView?.tapToken
    NfcTapEffect(nfcReader, readInitCard, initToken) { channel ->
        if (initToken != null) session.cardInit.onChannel(channel, initToken) else channel.close()
    }

    LaunchedEffect(state.page, state.error, state.addressBook.page, state.addressBook.chain, initView?.stage, initView?.position) {
        pageScroll.scrollTo(0)
    }

    val publicHandoff = sessionWaiting && startSession != null && state.page in setOf(HostPage.HOME, HostPage.CARD_ACTIONS)
    val paused = (!visible || !state.foreground) && !publicHandoff
    var waitingLong by remember { mutableStateOf(false) }
    LaunchedEffect(sessionWaiting, sessionClosing, visible) {
        waitingLong = false
        if (sessionWaiting && (visible || sessionClosing)) {
            delay(1000)
            waitingLong = true
        }
    }
    val gated = !state.connectivity.offline && state.page in entryPages
    val workbenchHome = startWorkbenchSession != null && state.page == HostPage.HOME && !state.cardInitFinished &&
        state.startupRiskAcknowledged && !gated && settingsPage == null &&
        walletProfileState?.stage == WalletProfileStage.Open
    var workbenchChrome by remember { mutableStateOf(WorkbenchChrome()) }
    LaunchedEffect(workbenchHome, pendingEnrollment) {
        if (!workbenchHome) workbenchChrome = WorkbenchChrome()
    }
    val profileGate = walletProfileState?.takeIf {
        state.page in setOf(
            HostPage.HOME,
            HostPage.CARD_ACTIONS,
            HostPage.CARD_FAMILY,
            HostPage.KEYCARD_REGISTRY,
            HostPage.KEYCARD_DETAIL,
        ) && it.stage != WalletProfileStage.Open
    }
    val signingPage = state.page == HostPage.SIGNING || state.page == HostPage.INTERRUPTED
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = DeepInk, onPrimary = Color.White,
            secondary = TextSecondary, background = AppBg, surface = SurfaceWhite, onSurface = TextPrimary,
        ),
    ) {
        val touchMode = LocalInputModeManager.current.inputMode == InputMode.Touch
        CompositionLocalProvider(
            LocalPageScroll provides pageScroll,
            LocalReducedMotion provides !ValueAnimator.areAnimatorsEnabled(),
            LocalRippleConfiguration provides if (touchMode) null else keyboardRippleConfiguration,
        ) {
            val showStartupRisk = !state.startupRiskAcknowledged && !paused && !gated && state.error == null &&
                state.page == HostPage.HOME
            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                Column(
                    Modifier.fillMaxSize().background(AppBg).statusBarsPadding().safeDrawingPadding()
                        .then(if (showStartupRisk || sessionWaiting) Modifier.clearAndSetSemantics { } else Modifier),
                ) {
                    val network = state.wallet?.network ?: initView?.account?.network ?: state.homeNetwork
                    if (network == AppNetwork.SIGNET && !paused && state.page != HostPage.ENDED) {
                        Column(Modifier.fillMaxWidth().background(SignetBg)) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.common_signet), style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold), color = WarningAccent)
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(WarningOutline))
                        }
                    }
                    val exitCopy = sessionExitCopy(state)
                    val activeChrome = if (workbenchHome) workbenchChrome else null
                    val showTopBar = !paused && !gated && !inMultiWindow && state.error == null &&
                        state.page != HostPage.ENDED && profileGate == null
                    if (showTopBar) {
                        TopBar(
                            title = if (state.cardInitFinished) stringResource(R.string.common_initialize) else settingsPage?.let { stringResource(it.titleRes) }
                                ?: if (activeChrome != null) activeChrome.title else barTitle(state, LocalContext.current::getString),
                            showBack = !state.endConfirmation && !state.transaction.confirmSigningAbandon &&
                                (state.cardInitFinished || settingsPage != null || if (activeChrome != null) activeChrome.showBack else (
                                    state.page in backPages ||
                                        (state.page == HostPage.CARD_INIT && initView != null && (initView.stage in initBackStages ||
                                            (initView.stage in setOf(CardInitStage.WRITE, CardInitStage.VERIFY) && !initView.writing)))
                                    )),
                            connectivity = state.connectivity,
                            home = activeChrome?.walletHome == true && pendingEnrollment == null,
                            viewToggle = activeChrome?.viewToggle,
                            busy = state.busy && !signingPage,
                            onBack = {
                                when {
                                    state.cardInitFinished -> session.dismissCardInitFinished()
                                    settingsPage != null -> returnFromSettings()
                                    activeChrome != null -> activeChrome.onBack?.invoke()
                                    else -> back()
                                }
                            },
                            onInfo = {
                                settingsDirectReturnHome = false
                                settingsPage = SettingsPage.ROOT
                            },
                        )
                    }
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = DeepInk, trackColor = Soft)
                    Box(Modifier.weight(1f)) {
                        when {
                            inMultiWindow && state.page != HostPage.ENDED -> MultiWindowPage()
                            gated -> OfflineGate(state.connectivity, openSystemSettings)
                            state.error != null && state.page != HostPage.ENDED -> ErrorPage(state, session)
                            state.cardInitFinished -> CardInitializationComplete(state.cardInit?.model, session::dismissCardInitFinished)
                            workbenchHome && pendingEnrollment != null -> SaveWalletProfile(
                                pendingEnrollment, cardRecords, walletProfileState.profiles, enrollmentSaving, enrollmentSaveError,
                                onSaveEnrollment, onCancelEnrollment, { workbenchChrome = it },
                            )
                            workbenchHome -> WalletWorkbench(
                                profiles = walletProfileState.profiles,
                                records = cardRecords,
                                nfcAvailable = nfcState.availability == NfcAvailability.ENABLED,
                                visible = visible && state.foreground && !sessionWaiting,
                                permission = cameraPermission,
                                session = session,
                                start = requireNotNull(startWorkbenchSession),
                                requestCamera = requestCamera,
                                openSettings = openSettings,
                                profileEditBusy = profileEditBusy,
                                profileEditError = profileEditError,
                                onClearProfileEditError = onClearProfileEditError,
                                onSignProfile = onSignProfile,
                                onRenameProfile = onRenameProfile,
                                onDeleteProfile = onDeleteProfile,
                                onCompletePolicy = onCompletePolicy,
                                onReusePolicy = onReusePolicy,
                                onChrome = { workbenchChrome = it },
                                homeNetwork = state.homeNetwork,
                                lastSavedProfileId = lastSavedProfileId,
                                onConsumeLastSavedProfile = onConsumeLastSavedProfile,
                                openProfileId = openProfileId,
                                onConsumeOpenProfile = onConsumeOpenProfile,
                                onReorder = onReorderProfiles,
                                showPasswordProtectionPrompt = showPasswordProtectionPrompt,
                                onOpenPasswordProtection = onOpenPasswordProtectionSheet,
                                onDismissPasswordProtectionPrompt = { onDismissPasswordPrompt(false) },
                                onOpenUsageGuide = {
                                    settingsDirectReturnHome = true
                                    settingsPage = SettingsPage.USAGE
                                },
                                nfcAvailability = nfcState.availability,
                                onOpenNfcSettings = openNfcSettings,
                            )
                            profileGate != null && state.startupRiskAcknowledged && !sessionWaiting ->
                                WalletProfileGate(profileGate, onWalletProfileAction)
                            settingsPage != null && state.page == HostPage.HOME -> SettingsScreen(
                                requireNotNull(settingsPage),
                                appVersion,
                                state.strictFeeVerification,
                                !state.busy && !sessionWaiting,
                                onStrictFeeVerification,
                                walletProfileState,
                                state.homeNetwork,
                                !state.busy && !sessionWaiting,
                                onSelectHomeNetwork,
                                passwordToggleBusy,
                                passwordToggleError,
                                onTogglePasswordProtection,
                            ) { settingsPage = it }
                            else -> when (state.page) {
                                HostPage.HOME -> Page { }
                                HostPage.CARD_IDENTIFY -> CardIdentifyPage(state, session, nfcState.availability)
                                HostPage.CARD_FAMILY -> EnrollmentCardFamilyPage(state, session, nfcState.availability, openNfcSettings, wordList, startSession, startWorkbenchSession)
                                HostPage.CARD_VERSION -> CardVersionPage(state, session, nfcState.availability, wordList)
                                HostPage.CARD_ACTIONS -> CardActionsPage(state, session, nfcState.availability, openNfcSettings)
                                HostPage.KEYCARD_REGISTRY -> CardRegistryScreen(state, session, nfcState.availability, openNfcSettings, startSession, startWorkbenchSession)
                                HostPage.KEYCARD_DETAIL -> CardRegistryDetailScreen(state, session, nfcState.availability, openNfcSettings, startCardTargetSession)
                                HostPage.KEYCARD_MANAGE -> KeycardManageScreen(state, session, nfcState, wordList)
                                HostPage.KEYCARD_SETUP -> KeycardSetupScreen(state, session, nfcState.availability)
                                HostPage.KEYCARD_CREDENTIALS -> if (captureReady) {
                                    KeycardCredentialsScreen(state, session, nfcState.availability, wordList)
                                }
                                HostPage.CARD_PIN_MANAGE -> CardPinManageScreen(state, session, nfcState, wordList)
                                HostPage.CARD_INIT -> if (captureReady) {
                                    CardInitScreen(state, session, nfcState, visible, wordList)
                                }
                                HostPage.CARD_RESET -> CardResetScreen(state, session, nfcState, wordList)
                                HostPage.CARD_FIRST_TAP -> if (!state.cardSession.pinAllowed) {
                                    KeycardIdentityScreen(state, session, nfcState, wordList)
                                } else CardTapScreen(state, session, nfcState, firstUse = true)
                                HostPage.CARD_REAUTHORIZE -> CardTapScreen(state, session, nfcState, firstUse = false)
                                HostPage.CARD_FINGERPRINT -> CardFingerprintScreen(state, session)
                                HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN ->
                                    ScanPage(state, session, visible, cameraPermission, requestCamera, openSettings)
                                HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> {
                                    Box(Modifier.then(if (state.page == HostPage.ADDRESS_DETAIL) Modifier.clearAndSetSemantics {} else Modifier)) {
                                        ReviewScreen(state, session)
                                    }
                                    if (state.page == HostPage.ADDRESS_DETAIL) state.transaction.detailAddress?.let {
                                        AddressDetailScreen(it, state.transaction.detailAddressIsChange, session::returnToReview)
                                    }
                                }
                                HostPage.SIGNING, HostPage.INTERRUPTED -> SigningScreen(state, session)
                                HostPage.SIGNED_QR -> SignedQrScreen(state, session, visible)
                                HostPage.REJECTED -> RejectionScreen(state, session)
                                HostPage.ACCOUNT -> AccountScreen(state, session)
                                HostPage.POLICY_REVIEW -> MultisigReviewScreen(state, session)
                                HostPage.WALLET -> Box(
                                    Modifier.fillMaxSize().then(
                                        if (state.isTemporaryWalletExit) Modifier.clearAndSetSemantics {} else Modifier,
                                    ),
                                ) { WalletScreen(state, session) }
                                HostPage.ACCOUNT_QR -> AccountExportScreen(state, session, visible)
                                HostPage.ADDRESS -> AddressListScreen(state, session, visible)
                                HostPage.ADDRESS_RESULT -> AddressResultScreen(state, session)
                                HostPage.ENDED -> EndedPage(state)
                            }
                        }
                        if (paused && !inMultiWindow && state.page != HostPage.ENDED) {
                            Box(Modifier.fillMaxSize().background(AppBg))
                        }
                        if (state.endConfirmation && !paused && state.page != HostPage.ENDED) {
                            if (state.isTemporaryWalletExit) {
                                SessionExitSheet(exitCopy, session::keepSession, { session.endSession() })
                            } else if (state.page == HostPage.CARD_RESET) {
                                Box(Modifier.fillMaxSize().background(AppBg))
                                Sheet(onDismiss = session::keepSession) {
                                    Title(exitCopy.sheetTitle, center = true)
                                    Sub(exitCopy.sheetBody, center = true)
                                    state.cardReset?.let {
                                        if (it.outcome != org.oms.signer.bindings.CardResetOutcome.NOT_SENT) {
                                            HintCard(cardResetOutcomeMessage(it.outcome))
                                        }
                                    }
                                    DangerPrimary(exitCopy.confirmLabel) {
                                        session.keepSession()
                                        session.cancelCardReset()
                                    }
                                    Quiet(stringResource(R.string.common_continue_reset), onClick = session::keepSession)
                                }
                            } else {
                                // Other flows may contain secrets or camera data beneath the sheet.
                                Box(Modifier.fillMaxSize().background(AppBg))
                                Sheet(onDismiss = session::keepSession) {
                                    Title(exitCopy.sheetTitle, center = true)
                                    Sub(exitCopy.sheetBody, center = true)
                                    Primary(exitCopy.confirmLabel) {
                                        if (state.page == HostPage.CARD_INIT) session.cancelCardInit() else session.endSession()
                                    }
                                    Quiet(stringResource(R.string.common_keep_using), onClick = session::keepSession)
                                }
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
                                HintCard(stringResource(R.string.common_wait), kind = HintKind.INFO)
                            }
                        }
                    }
                }
                if (showStartupRisk && !sessionWaiting) {
                    StartupRiskNotice(
                        saving = state.startupRiskSavePending,
                        saveFailed = state.startupRiskSaveFailed,
                        onExit = { session.endSession() },
                        onAcknowledge = acknowledgeStartupRisk,
                    )
                }
                if (workbenchHome && workbenchChrome.walletHome && showPasswordProtectionSheet && !paused && !sessionWaiting) {
                    Sheet(onDismiss = { onDismissPasswordPrompt(false) }) {
                        Title(stringResource(R.string.common_protect_prompt), center = true)
                        Sub(stringResource(R.string.common_protect_reason), center = true)
                        Primary(stringResource(R.string.common_enable_protection)) { onDismissPasswordPrompt(true) }
                        Quiet(stringResource(R.string.common_later)) { onDismissPasswordPrompt(false) }
                    }
                }
                if (!showStartupRisk && showRequireDeviceLockSheet && !paused && !sessionWaiting) {
                    Sheet(onDismiss = onDismissRequireDeviceLock) {
                        Title(stringResource(R.string.common_lock_required))
                        Sub(stringResource(R.string.common_lock_reason))
                        Primary(stringResource(R.string.common_go_settings)) {
                            onDismissRequireDeviceLock()
                            openSecuritySettings()
                        }
                        Quiet(stringResource(R.string.common_cancel), onClick = onDismissRequireDeviceLock)
                    }
                }
            }
        }
    }
}
