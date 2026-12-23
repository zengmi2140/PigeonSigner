package org.oms.signer

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.card.AndroidIsoDepTransportFactory
import org.oms.signer.card.AndroidNfcReaderPlatform
import org.oms.signer.card.NfcReaderController
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.session.AndroidKeycardPendingReset
import org.oms.signer.session.AndroidKeycardSetupJournal
import org.oms.signer.session.AssociatedWalletsLookup
import org.oms.signer.session.CardRegistryProtection
import org.oms.signer.session.CardSetupRecovery
import org.oms.signer.session.ExpectedCardTarget
import org.oms.signer.session.LinkedWalletSummary
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.androidCardRegistryProtection
import org.oms.signer.session.clearCardRegistryForLock
import org.oms.signer.session.isTemporaryWalletExit
import org.oms.signer.session.AndroidWalletProfileCrypto
import org.oms.signer.session.AndroidWalletProfileFile
import org.oms.signer.session.Connectivity
import org.oms.signer.session.DeviceAuthResult
import org.oms.signer.session.DeviceAuthenticator
import org.oms.signer.session.HostPage
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.LifecycleTier
import org.oms.signer.session.STARTUP_NOTICE_PREFERENCE
import org.oms.signer.session.STARTUP_NOTICE_REVISION
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfileRegistry
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartup
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.sessionContentReady
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.SignerApp
import org.oms.signer.ui.WalletProfileGate

class SessionActivity : MainActivity()

private const val STRICT_UTXO_PREFERENCE = "strict_fee_verification"
private const val PREFERRED_NETWORK_PREFERENCE = "preferred_bitcoin_network"
private const val PASSWORD_PROTECTION_PREFERENCE = "password_protection_enabled"
private const val PASSWORD_PROMPTED_PREFERENCE = "password_protection_prompted"

open class MainActivity : ComponentActivity() {
    companion object {
        private val sessionProcessClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    lateinit var session: SessionController
        private set
    private lateinit var nfcReader: NfcReaderController
    private var resumed = false
    private val sessionActivity get() = this is SessionActivity
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var handoff: SessionHandoff? = null
    private var pendingSession: PendingSessionLaunch? = null
    private var actionStarted = false
    private var sessionEntered = false
    private var sessionFocused = false
    private var sessionInterrupted = false
    private var sessionConfigSnapshot: SessionConfigSnapshot? = null
    private var walletProfiles: WalletProfileHostCoordinator? = null
    private var walletProfileStorage: WalletProfileRegistry? = null
    private var cardProtection: CardRegistryProtection? = null
    private var sessionCardStorage: SessionCardStorage? = null
    private var protectedSession = false
    private var sessionCardLocked by mutableStateOf(false)
    private var sessionCardUnlockBusy by mutableStateOf(false)
    private var sessionCardUnlockUnavailable by mutableStateOf(false)
    private var sessionCardUnlockGeneration = 0L
    private var inMultiWindow by mutableStateOf(false)
    private lateinit var cardRegistry: CardIdentityRegistry
    @Volatile private var sessionWaiting = false
    private var waitingForSession by mutableStateOf(false)
    private var sessionClosing by mutableStateOf(false)
    private var sessionNotice by mutableStateOf<String?>(null)
    private var pendingCardSetupRecovery by mutableStateOf<CardSetupRecovery?>(null)
    private var wordList: List<String> = emptyList()
    private var contentVisible by mutableStateOf(false)
    private var permission by mutableStateOf(CameraPermission())
    private var cameraPermissionInFlight = false
    private var passwordProtectionPromptDismissed by mutableStateOf(false)
    private var showPasswordProtectionPrompt by mutableStateOf(false)
    private var showRequireDeviceLockSheet by mutableStateOf(false)

    private val authBridge = ActivityDeviceAuthBridge(
        activity = this,
        isSessionReady = { ::session.isInitialized },
        canHostDeviceAuth = { session.canHostDeviceAuthentication() },
        canAccessWalletProfiles = {
            if (sessionActivity) sessionCardLocked && safeInitializationReturn() && !isInMultiWindowMode
            else canAccessWalletProfiles()
        },
        isForegroundReady = { resumed && hasWindowFocus() },
    )

    private val cameraRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraPermissionInFlight = false
        permission = CameraPermission(granted, !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
        session.updateCameraPermission(granted)
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Tier A ends the secret session on screen off; Tier B wipes card PIN; Tier C preserves context.
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                cameraPermissionInFlight = false
                showPasswordProtectionPrompt = false
                showRequireDeviceLockSheet = false
                authBridge.cancelPendingDeviceAuth()
                revokeWalletAccess(relock = true)
                lockSessionCardStorage()
                contentVisible = false
                val terminateSession = ::session.isInitialized && sessionActivity &&
                    session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED
                if (terminateSession) sessionInterrupted = true
                if (::session.isInitialized) session.background()
                nfcReader.onBackground()
                if (terminateSession) session.endSession()
            }
        }
    }

    private val nfcStateChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) nfcReader.onAvailabilityChanged()
        }
    }

    private val connectivityChanged = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (::session.isInitialized) {
                applyConnectivity(readConnectivity())
            }
        }
    }

    private fun canAccessWalletProfiles(): Boolean =
        !sessionActivity && !sessionWaiting && ::session.isInitialized &&
            session.state.value.page in setOf(
                HostPage.HOME,
                HostPage.CARD_ACTIONS,
                HostPage.CARD_FAMILY,
                HostPage.KEYCARD_REGISTRY,
                HostPage.KEYCARD_DETAIL,
            ) &&
            session.state.value.startupRiskAcknowledged &&
            !isInMultiWindowMode && safeInitializationReturn()

    private fun canAccessWalletProfilesForSession(gateway: SessionHandoff): Boolean {
        val stage = walletProfiles?.startup?.state?.value?.stage ?: return false
        return !sessionActivity &&
            sessionWaiting &&
            handoff === gateway &&
            gateway.hasUnlockedCardAccess() &&
            stage in setOf(WalletProfileStage.Open, WalletProfileStage.Locked) &&
            ::session.isInitialized &&
            session.state.value.startupRiskAcknowledged &&
            !isInMultiWindowMode &&
            safeInitializationReturn()
    }

    private fun queryAssociatedWalletsWithGate(
        binding: WalletSignerBinding,
        requireOpenStage: Boolean,
        accessCheck: () -> Boolean,
    ): AssociatedWalletsLookup {
        val profiles = walletProfiles
        val storage = walletProfileStorage
        if (sessionActivity || profiles == null || storage == null ||
            (requireOpenStage && profiles.startup.state.value.stage != WalletProfileStage.Open) ||
            !accessCheck()
        ) {
            return AssociatedWalletsLookup.Unavailable(getString(R.string.common_unlock_linked))
        }
        return runCatching {
            val wallets = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                storage.associatedWallets(binding)
            }.map {
                LinkedWalletSummary(
                    profileId = it.profileId,
                    name = it.name,
                    network = it.account.network,
                    accountType = it.scriptType,
                    derivationPath = it.account.derivationPath,
                    pendingMultisig = it.pendingMultisig,
                )
            }
            AssociatedWalletsLookup.Ready(wallets)
        }.getOrElse {
            AssociatedWalletsLookup.Unavailable(getString(R.string.common_check_linked))
        }
    }

    private fun queryAssociatedWalletsForMain(binding: WalletSignerBinding): AssociatedWalletsLookup =
        queryAssociatedWalletsWithGate(binding, requireOpenStage = true, ::canAccessWalletProfiles)

    private fun queryAssociatedWalletsForSession(
        gateway: SessionHandoff,
        binding: WalletSignerBinding,
    ): AssociatedWalletsLookup =
        queryAssociatedWalletsWithGate(binding, requireOpenStage = false) {
            canAccessWalletProfilesForSession(gateway)
        }

    private fun guardedCardWriteWithGate(
        removedBindings: List<org.oms.signer.session.WalletSignerBinding>,
        requireOpenStage: Boolean,
        accessCheck: () -> Boolean,
        writeAction: () -> Unit,
    ): org.oms.signer.session.GuardedCardWriteResult {
        val profiles = walletProfiles
        val storage = walletProfileStorage
        if (sessionActivity || profiles == null || storage == null ||
            (requireOpenStage && profiles.startup.state.value.stage != WalletProfileStage.Open) ||
            !accessCheck()
        ) {
            return org.oms.signer.session.GuardedCardWriteResult.Unavailable(getString(R.string.common_unlock_linked))
        }
        return kotlinx.coroutines.runBlocking(Dispatchers.IO) {
            storage.withUnlinkedCardsWriteGuard(
                bindings = removedBindings,
                isOpenCheck = {
                    !sessionActivity &&
                        (!requireOpenStage || profiles.startup.state.value.stage == WalletProfileStage.Open) &&
                        accessCheck()
                },
                writeAction = writeAction,
            )
        }
    }

    private fun guardedCardWriteForMain(
        removedBindings: List<org.oms.signer.session.WalletSignerBinding>,
        writeAction: () -> Unit,
    ): org.oms.signer.session.GuardedCardWriteResult =
        guardedCardWriteWithGate(removedBindings, requireOpenStage = true, ::canAccessWalletProfiles, writeAction)

    private fun guardedCardWriteForSession(
        gateway: SessionHandoff,
        removedBindings: List<org.oms.signer.session.WalletSignerBinding>,
        writeAction: () -> Unit,
    ): org.oms.signer.session.GuardedCardWriteResult =
        guardedCardWriteWithGate(
            removedBindings,
            requireOpenStage = false,
            { canAccessWalletProfilesForSession(gateway) },
            writeAction,
        )

    /** Entry for public main-process navigation, including the card's associated-wallet list. */
    internal fun openSavedWalletProfile(id: UUID): Boolean {
        if (sessionActivity || waitingForSession || !::session.isInitialized || !resumed || !hasWindowFocus() ||
            isInMultiWindowMode || !safeInitializationReturn() || !session.state.value.startupRiskAcknowledged) return false
        val profiles = walletProfiles ?: return false
        if (!profiles.requestOpenProfile(id, session.state.value.homeNetwork)) return false
        if (session.state.value.page != HostPage.HOME) session.returnFromSession(model = null)
        return true
    }

    private fun revokeWalletAccess(relock: Boolean = false) {
        authBridge.cancelWalletCredential()
        walletProfiles?.revokeAccess(relock)
        if (relock && !sessionActivity && ::session.isInitialized) {
            session.clearCardRegistryForLock()
        }
    }

    private fun lockSessionCardStorage() {
        if (!protectedSession || sessionClosing) return
        sessionCardUnlockGeneration++
        sessionCardUnlockBusy = false
        if (sessionCardLocked) return
        sessionCardLocked = true
        if (::session.isInitialized) session.clearCardRegistryForLock()
        if (runCatching { checkNotNull(sessionCardStorage).lock() }.isFailure && actionStarted) {
            sessionInterrupted = true
            abortSession()
        }
    }

    private fun requestSessionCardUnlock() {
        if (!sessionCardLocked || sessionCardUnlockBusy || !resumed || !hasWindowFocus()) return
        sessionCardUnlockBusy = true
        sessionCardUnlockUnavailable = false
        val generation = sessionCardUnlockGeneration
        authBridge.authenticateWalletProfile(getString(R.string.common_unlock), getString(R.string.common_auth_prompt)) { result ->
            if (result != DeviceAuthResult.AUTHENTICATED || generation != sessionCardUnlockGeneration) {
                sessionCardUnlockBusy = false
                sessionCardUnlockUnavailable = result == DeviceAuthResult.UNAVAILABLE
                return@authenticateWalletProfile
            }
            lifecycleScope.launch {
                val reopened = withContext(Dispatchers.IO) { runCatching { checkNotNull(sessionCardStorage).unlock() }.isSuccess }
                sessionCardUnlockBusy = false
                if (reopened && generation == sessionCardUnlockGeneration && resumed && safeInitializationReturn()) {
                    sessionCardLocked = false
                    if (session.state.value.page == HostPage.KEYCARD_REGISTRY) session.showKeycardRegistry()
                    refreshForeground()
                } else {
                    if (reopened) runCatching { checkNotNull(sessionCardStorage).lock() }
                    sessionCardUnlockUnavailable = true
                }
            }
        }
    }

    private fun abortSession() {
        authBridge.cancelPendingDeviceAuth()
        if (!::session.isInitialized) {
            Process.killProcess(Process.myPid())
            return
        }
        contentVisible = false
        session.background(allowSetupRecovery = false)
        nfcReader.onBackground()
        session.endSession()
    }

    private fun startSessionAction() {
        val launch = pendingSession ?: return
        if (!launch.hasPendingAction) return
        actionStarted = true
        launch.startOn(session, wordList)
    }

    private fun launchSession(action: SessionAction) =
        launchWorkbenchSession(action, session.state.value.homeNetwork, null)

    private fun launchWorkbenchSession(
        action: SessionAction,
        network: AppNetwork,
        policy: String?,
        profile: WalletEnrollmentResult? = null,
        profileId: UUID? = null,
        cardTarget: ExpectedCardTarget? = null,
        recovery: CardSetupRecovery? = null,
    ) {
        val profiles = walletProfiles ?: return
        if (profiles.startup.state.value.stage != WalletProfileStage.Open ||
            profiles.passwordToggleBusy || authBridge.hasPendingWalletCredential) return
        val passwordProtected = profiles.startup.state.value.passwordProtectionEnabled
        val enroll = action == SessionAction.ADD_CARD
        val allowTempCardSave = action == SessionAction.CARD_SIGN && policy == null
        if (enroll && profiles.pendingEnrollment != null) return
        if (policy != null && (!enroll || policy.length !in 1..org.oms.signer.session.MAX_ENROLLMENT_POLICY)) return
        val cardToolsFlow = isCardToolsAction(action)
        if (sessionActivity || waitingForSession || !resumed || !hasWindowFocus() ||
            isInMultiWindowMode || !safeInitializationReturn()) return
        if (sessionProcessRunning()) {
            sessionWaiting = true
            waitingForSession = true
            awaitOrphanSession(cardToolsFlow)
            return
        }
        val explicitModel = recovery?.model ?: cardTarget?.model ?: explicitModelForSessionAction(action)
        val launchedFromRegistry = session.state.value.page == HostPage.KEYCARD_REGISTRY && action == SessionAction.KEYCARD_OTHER
        val launchedFromCardDetail = session.state.value.page == HostPage.KEYCARD_DETAIL && action == SessionAction.CARD_PIN_MANAGE
        lateinit var gateway: SessionHandoff
        gateway = SessionHandoff(
            handler,
            enrollmentAction = action,
            policy = policy,
            profile = profile,
            cardTarget = cardTarget,
            recovery = recovery,
            onClosing = { sessionClosing = true },
            cardStorage = cardProtection,
            canUseCardStorage = { safeInitializationReturn() && !isInMultiWindowMode },
            resetCardStorage = cardRegistry::reset,
            lockCardStorage = {
                check(passwordProtected)
                checkNotNull(walletProfileStorage).lock()
                handler.post {
                    if (handoff === gateway && !gateway.hasUnlockedCardAccess()) revokeWalletAccess(relock = true)
                }
            },
            unlockCardStorage = {
                check(passwordProtected)
                val opened = checkNotNull(walletProfileStorage).resumeProtectedSession()
                handler.post {
                    if (handoff === gateway && gateway.hasUnlockedCardAccess() && safeInitializationReturn()) {
                        walletProfiles?.startup?.acceptSessionUnlock(opened)
                    }
                }
            },
            queryAssociatedWallets = { binding -> queryAssociatedWalletsForSession(gateway, binding) },
            decodeCardRecords = cardRegistry::decodeRecords,
            guardedCardWrite = { removedBindings, writeAction -> guardedCardWriteForSession(gateway, removedBindings, writeAction) },
        ) { result ->
            handoff = null
            sessionWaiting = false
            waitingForSession = false
            sessionClosing = false
            pendingCardSetupRecovery = result?.cardSetupRecovery?.takeIf {
                it.network == network && readConnectivity().offline && !isInMultiWindowMode
            }
            val currentProfiles = walletProfiles
            val validReturn = result != null && !result.interrupted &&
                result.endReason == org.oms.signer.session.SessionEndReason.NORMAL && safeInitializationReturn()
            if (!validReturn) {
                revokeWalletAccess(relock = true)
            }
            val enrollment = result?.enrollment?.takeIf {
                validReturn &&
                    (enroll || allowTempCardSave) &&
                    currentProfiles?.startup?.state?.value?.stage == WalletProfileStage.Open &&
                    it.validate(network)
            }
            val requestedOpenProfileId = result?.openProfileId?.takeIf { id ->
                validReturn && result.cleaned && !isInMultiWindowMode && safeInitializationReturn() &&
                    currentProfiles?.startup?.state?.value?.let { startupState ->
                        startupState.stage == WalletProfileStage.Open &&
                            startupState.profiles.any { it.profileId == id && it.account.network == network }
                    } == true
            }
            val initializationFinished = validReturn && !isInMultiWindowMode && result.cleaned &&
                result.initializationFinished && result.cardModel != null && enrollment == null
            if (requestedOpenProfileId != null) {
                session.returnFromSession(model = null, initializationFinished = false, cardFlow = false)
                currentProfiles?.requestOpenProfile(requestedOpenProfileId, network)
            } else if (!((launchedFromRegistry || launchedFromCardDetail) && validReturn && enrollment == null && !initializationFinished)) {
                session.returnFromSession(
                    result?.cardModel.takeIf { initializationFinished || (!enroll && enrollment == null && !action.opensSavedWallet) },
                    initializationFinished,
                    cardFlow = cardToolsFlow && enrollment == null,
                )
            }
            if (enrollment != null) currentProfiles?.acceptEnrollment(enrollment)
            if (requestedOpenProfileId == null && profileId != null && validReturn && result.cleaned) {
                currentProfiles?.requestOpenProfile(profileId, network)
            }
            sessionNotice = sessionFailureNotice(result, validReturn)?.let(::getString) ?: when {
                enrollment != null || requestedOpenProfileId != null || (initializationFinished && result.cleaned) -> null
                (launchedFromRegistry || launchedFromCardDetail) && validReturn && result.cleaned -> null
                action.opensSavedWallet && result != null && result.cleaned && !result.interrupted -> null
                result?.cleaned == true -> null
                else -> getString(R.string.common_interrupted)
            }
        }
        handoff = gateway
        sessionWaiting = true
        waitingForSession = true
        sessionClosing = false
        sessionNotice = null
        val extras = Bundle().apply {
            putBinder(HANDOFF_BINDER, gateway)
            putInt(HANDOFF_ACTION, action.ordinal)
            putInt(HANDOFF_MODEL, explicitModel?.let(::cardModelCode) ?: -1)
            putInt(HANDOFF_NETWORK, network.ordinal)
            putBoolean(HANDOFF_STRICT_UTXO, session.state.value.strictFeeVerification)
            putBoolean(HANDOFF_PASSWORD_PROTECTED, passwordProtected)
            putBoolean(HANDOFF_TARGETED, cardTarget != null)
        }
        try {
            startActivity(Intent(this, SessionActivity::class.java).putExtras(extras))
            handler.postDelayed({
                if (handoff === gateway && gateway.revokeIfUnregistered()) {
                    handoff = null
                    awaitOrphanSession(cardToolsFlow)
                }
            }, 10_000)
        } catch (_: Exception) {
            gateway.revoke()
            handoff = null
            sessionWaiting = false
            waitingForSession = false
            sessionNotice = getString(R.string.common_start_failed)
        }
    }

    private fun awaitOrphanSession(cardFlow: Boolean = false) {
        handler.postDelayed({
            if (!sessionProcessRunning()) {
                sessionWaiting = false
                waitingForSession = false
                session.returnFromSession(null, cardFlow = cardFlow)
                sessionNotice = getString(R.string.common_interrupted)
            } else if (!isDestroyed) awaitOrphanSession(cardFlow)
        }, 300)
    }

    override fun attachBaseContext(newBase: Context) {
        val localized = AppLanguages.wrap(newBase)
        org.oms.signer.i18n.CardText.bind(localized.resources)
        super.attachBaseContext(localized)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Both the public host and SessionActivity use this window policy, including in Debug.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }
        if (sessionActivity) {
            if (!sessionProcessClaimed.compareAndSet(false, true)) {
                finish()
                return
            }
            pendingSession = registerSessionHandoff(intent, savedInstanceState, handler) { abortSession() }
            if (pendingSession == null) {
                finish()
                Process.killProcess(Process.myPid())
                return
            }
            sessionConfigSnapshot = SessionConfigSnapshot.from(resources.configuration)
        }
        val protectScreenshots = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        nfcReader = NfcReaderController(AndroidNfcReaderPlatform(this), AndroidIsoDepTransportFactory())
        val preferences = getSharedPreferences("onboarding", MODE_PRIVATE)
        passwordProtectionPromptDismissed = runCatching {
            preferences.getBoolean(PASSWORD_PROMPTED_PREFERENCE, false)
        }.getOrDefault(false)
        // The public BIP39 dictionary is product data; entered words never exist as Kotlin strings.
        wordList = assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }
        val preferredNetwork = if (runCatching { preferences.getString(PREFERRED_NETWORK_PREFERENCE, null) }.getOrNull() == "SIGNET") {
            AppNetwork.SIGNET
        } else {
            AppNetwork.BITCOIN
        }
        val setupJournal = AndroidKeycardSetupJournal(runCatching { noBackupFilesDir }.getOrNull())
        if (sessionActivity) {
            protectedSession = checkNotNull(pendingSession).passwordProtected
            val storage = SessionCardStorage(checkNotNull(pendingSession).parentHandoff)
            sessionCardStorage = storage
            cardRegistry = CardIdentityRegistry(storage, setupJournal)
        } else {
            val cardVault = androidCardRegistryProtection(noBackupFilesDir)
            cardProtection = cardVault
            cardRegistry = CardIdentityRegistry(cardVault, setupJournal)
            val walletVault = WalletProfileRegistry(
                this@MainActivity::getString,
                AndroidWalletProfileFile { noBackupFilesDir },
                AndroidWalletProfileCrypto(),
                object : DeviceAuthenticator {
                    override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
                        authBridge.authenticateWalletProfile(title, description, onResult)
                },
                isRegistered = { binding ->
                    cardRegistry.readAll().any {
                        it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
                    }
                },
                preferenceProtected = {
                    runCatching { preferences.getBoolean(PASSWORD_PROTECTION_PREFERENCE, false) }.getOrDefault(false)
                },
                setPreferenceProtected = { enabled ->
                    preferences.edit { putBoolean(PASSWORD_PROTECTION_PREFERENCE, enabled) }
                },
                cardProtection = cardVault,
            )
            walletProfileStorage = walletVault
            val startup = WalletProfileStartup(walletVault)
            walletProfiles = WalletProfileHostCoordinator(
                this@MainActivity::getString,
                startup = startup,
                scope = lifecycleScope,
                cardRegistry = cardRegistry,
                canAccessProfiles = ::canAccessWalletProfiles,
                isForegroundReady = { resumed && hasWindowFocus() },
                onLaunchSavedWallet = { action, network, selection, id ->
                    launchWorkbenchSession(action, network, null, selection, id)
                },
                onNotice = { sessionNotice = it },
                onFirstWalletSaved = {
                    if (passwordProtectionPromptDismissed) sessionNotice = getString(R.string.common_saved)
                },
            )
        }
        session = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == SessionController::class.java)
                return modelClass.cast(SessionController(
                    exitProcess = {
                        if (sessionActivity) {
                            finish()
                            Process.killProcess(Process.myPid())
                        }
                    },
                    onSessionClosed = { cleaned, model, initializationFinished ->
                        if (sessionActivity) pendingSession?.parentHandoff?.let {
                            reportSessionResult(
                                it, cleaned, model, sessionInterrupted, initializationFinished,
                                session.takeEnrollmentResult().takeUnless { sessionInterrupted },
                                session.takeOpenProfileId().takeUnless { sessionInterrupted },
                                resetResultUnknown = session.lastResetOutcomeUnknown,
                                cardSetupRecovery = session.cardSetupRecovery.takeIf { sessionInterrupted },
                                endReason = when {
                                    session.sessionEndReason == org.oms.signer.session.SessionEndReason.INTERNAL_ERROR -> session.sessionEndReason
                                    sessionInterrupted -> org.oms.signer.session.SessionEndReason.INTERRUPTED
                                    else -> session.sessionEndReason
                                },
                            )
                        }
                    },
                    onSessionClosing = {
                        if (sessionActivity) {
                            sessionClosing = true
                            contentVisible = false
                            pendingSession?.parentHandoff?.let(::reportSessionClosing)
                            nfcReader.onBackground()
                        }
                    },
                    startupNoticeRevision = runCatching { preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) }.getOrDefault(0),
                    keycardRegistry = cardRegistry,
                    cardRegistryProtected = protectedSession,
                    keycardSetupJournal = setupJournal,
                    keycardPendingReset = AndroidKeycardPendingReset(runCatching { noBackupFilesDir }.getOrNull()),
                    deviceAuthenticator = object : DeviceAuthenticator {
                        override fun authenticate(
                            title: String,
                            description: String,
                            onResult: (DeviceAuthResult) -> Unit,
                        ) = authBridge.requestDeviceAuthentication(title, description, onResult)
                    },
                    secretsAllowed = sessionActivity,
                    initialStrictFeeVerification = if (sessionActivity) false else runCatching {
                        preferences.getBoolean(STRICT_UTXO_PREFERENCE, false)
                    }.getOrDefault(false),
                    initialHomeNetwork = if (sessionActivity) AppNetwork.BITCOIN else preferredNetwork,
                    queryAssociatedWallets = if (sessionActivity) {
                        val parent = checkNotNull(pendingSession).parentHandoff
                        { model, keyHex -> queryAssociatedWalletsFromParent(parent, WalletSignerBinding(keyHex, model)) }
                    } else {
                        { model, keyHex -> queryAssociatedWalletsForMain(WalletSignerBinding(keyHex, model)) }
                    },
                    guardedCardDelete = if (sessionActivity) null else { record, write ->
                        guardedCardWriteForMain(listOf(WalletSignerBinding(record.keyHex, record.model)), write)
                    },
                    onOpenLinkedWallet = if (sessionActivity) null else ::openSavedWalletProfile,
                    onAccountRestartRequired = {
                        android.widget.Toast.makeText(this@MainActivity, getString(R.string.common_account_changed), android.widget.Toast.LENGTH_LONG).show()
                    }))!!
            }
        })[SessionController::class.java]
        if (savedInstanceState != null) {
            session.resetHomeNetworkAfterRecreation(if (sessionActivity) AppNetwork.BITCOIN else preferredNetwork)
        }
        if (!sessionActivity && sessionProcessRunning()) {
            sessionWaiting = true
            waitingForSession = true
            awaitOrphanSession()
        }
        session.background()
        session.updateCameraPermission(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        nfcReader.setOnPinAttemptCancelled(session::onCardAttemptCancelled)
        applyConnectivity(readConnectivity())
        for (name in listOf(Settings.Global.AIRPLANE_MODE_ON, Settings.Global.WIFI_ON, Settings.Global.BLUETOOTH_ON)) {
            contentResolver.registerContentObserver(Settings.Global.getUriFor(name), false, connectivityChanged)
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        val nfcFilter = IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(nfcStateChanged, nfcFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOff, filter)
            registerReceiver(nfcStateChanged, nfcFilter)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!sessionActivity && waitingForSession) return
                handleSessionBackPress(session, ::finish)
            }
        })
        setContent {
            val state by session.state.collectAsStateWithLifecycle()
            val captureReady = !protectScreenshots || captureWindowReady(window, state.requiresCaptureProtection())
            if (sessionActivity && sessionCardLocked && state.page != HostPage.ENDED) {
                if (contentVisible) {
                    WalletProfileGate(WalletProfileStartupState(
                        stage = if (sessionCardUnlockBusy) WalletProfileStage.Working else WalletProfileStage.Locked,
                        passwordProtectionEnabled = true,
                        authenticationUnavailable = sessionCardUnlockUnavailable,
                    )) { requestSessionCardUnlock() }
                }
                return@setContent
            }
            val profiles = walletProfiles
            val profileState = profiles?.startup?.state?.collectAsStateWithLifecycle()?.value
            val canCheckProfiles = !sessionActivity && contentVisible && !waitingForSession &&
                state.page in setOf(
                    HostPage.HOME,
                    HostPage.CARD_ACTIONS,
                    HostPage.CARD_FAMILY,
                    HostPage.KEYCARD_REGISTRY,
                    HostPage.KEYCARD_DETAIL,
                ) && state.startupRiskAcknowledged && state.connectivity.offline
            LaunchedEffect(pendingCardSetupRecovery, canCheckProfiles, profileState?.stage) {
                val recovery = pendingCardSetupRecovery ?: return@LaunchedEffect
                if (canCheckProfiles && profileState?.stage == WalletProfileStage.Open &&
                    resumed && hasWindowFocus() && safeInitializationReturn()) {
                    pendingCardSetupRecovery = null
                    launchWorkbenchSession(SessionAction.CARD_SETUP_RECOVERY, recovery.network, null, recovery = recovery)
                }
            }
            LaunchedEffect(canCheckProfiles, profileState?.stage, contentVisible, state.page) {
                if (canCheckProfiles) {
                    profiles?.startup?.checkPresence()
                    if (canAccessWalletProfiles() && resumed && hasWindowFocus()) {
                        profiles?.attemptAutoUnlockIfNeeded()
                    }
                    if (profileState?.stage == WalletProfileStage.Open &&
                        state.page == HostPage.KEYCARD_REGISTRY &&
                        state.cardRegistry.records.isEmpty() && state.cardRegistry.error == null
                    ) {
                        session.showKeycardRegistry()
                    }
                }
            }
            LaunchedEffect(state.page, actionStarted) {
                if (sessionActivity && actionStarted) {
                    if (state.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)) sessionEntered = true
                    else if (sessionEntered && state.page == HostPage.CARD_ACTIONS) session.endAtCardActions()
                    else if (sessionEntered && state.page == HostPage.HOME) session.endSession()
                }
            }
            val enrollment = profiles?.pendingEnrollment
            val enrollmentSaveError = profiles?.enrollmentSaveError
            var cardRecords by androidx.compose.runtime.remember { mutableStateOf<List<CardIdentityRecord>?>(null) }
            LaunchedEffect(profileState, enrollment, enrollmentSaveError, state.page, waitingForSession, contentVisible) {
                if (!sessionActivity && contentVisible && !waitingForSession && state.page == HostPage.HOME &&
                    profileState?.stage == WalletProfileStage.Open) {
                    cardRecords = withContext(Dispatchers.IO) { runCatching { cardRegistry.readAll() }.getOrNull() }
                } else {
                    cardRecords = null
                }
            }
            val keepMountedNonTierA = actionStarted &&
                session.currentLifecycleTier() != LifecycleTier.TIER_A_SEED &&
                state.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)
            if (!sessionActivity || sessionContentReady(actionStarted, state.page, contentVisible, state.foreground) || keepMountedNonTierA) {
                SignerApp(
                    state, session, nfcReader, contentVisible, permission, wordList,
                    captureReady = captureReady,
                    inMultiWindow = inMultiWindow,
                    startSession = if (sessionActivity) null else ::launchSession,
                    walletProfileState = profileState,
                    onWalletProfileAction = { profiles?.performAction(it) },
                    startWorkbenchSession = if (sessionActivity) null else { action, network, policy ->
                        launchWorkbenchSession(action, network, policy)
                    },
                    startCardTargetSession = if (sessionActivity) null else { action, target ->
                        launchWorkbenchSession(action, session.state.value.homeNetwork, null, cardTarget = target)
                    },
                    pendingEnrollment = enrollment,
                    cardRecords = cardRecords,
                    enrollmentSaving = profiles?.enrollmentSaving == true,
                    enrollmentSaveError = enrollmentSaveError,
                    onSaveEnrollment = { name, label -> profiles?.saveEnrollment(name, label) },
                    onCancelEnrollment = { profiles?.clearEnrollment() },
                    profileEditBusy = profiles?.profileEditBusy == true,
                    profileEditError = profiles?.profileEditError,
                    onClearProfileEditError = { profiles?.clearProfileEditError() },
                    keycardRegistry = if (::cardRegistry.isInitialized) cardRegistry else null,
                    onSignProfile = { profile -> profiles?.launchSavedWallet(profile) },
                    onRenameProfile = { id, name -> profiles?.editProfile(id) { it.rename(id, name) } },
                    onDeleteProfile = { id -> profiles?.editProfile(id) { it.delete(id) } },
                    onCompletePolicy = { id, descriptor -> profiles?.completeMultisigPolicy(id, descriptor) },
                    onReusePolicy = { id, descriptor -> profiles?.reuseMultisigPolicy(id, descriptor) },
                    onReorderProfiles = { network, ids -> profiles?.reorder(network, ids) },
                    sessionWaiting = waitingForSession,
                    sessionClosing = sessionClosing,
                    sessionNotice = sessionNotice,
                    dismissSessionNotice = { sessionNotice = null },
                    onStrictFeeVerification = { enabled ->
                        if (!sessionActivity) {
                            preferences.edit { putBoolean(STRICT_UTXO_PREFERENCE, enabled) }
                            session.selectStrictFeeVerification(enabled)
                        }
                    },
                    showPasswordProtectionPrompt = !passwordProtectionPromptDismissed &&
                        profileState?.passwordProtectionEnabled == false && profileState.profiles.isNotEmpty(),
                    showPasswordProtectionSheet = showPasswordProtectionPrompt,
                    onOpenPasswordProtectionSheet = { showPasswordProtectionPrompt = true },
                    showRequireDeviceLockSheet = showRequireDeviceLockSheet,
                    passwordToggleBusy = profiles?.passwordToggleBusy == true,
                    passwordToggleError = profiles?.passwordToggleError,
                    onTogglePasswordProtection = { enabled ->
                        val secure = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
                        profiles?.togglePasswordProtection(enabled, secure) {
                            showRequireDeviceLockSheet = true
                        }
                    },
                    onDismissPasswordPrompt = { enableNow ->
                        showPasswordProtectionPrompt = false
                        passwordProtectionPromptDismissed = true
                        preferences.edit { putBoolean(PASSWORD_PROMPTED_PREFERENCE, true) }
                        if (enableNow) {
                            val secure = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
                            profiles?.togglePasswordProtection(true, secure) {
                                showRequireDeviceLockSheet = true
                            }
                        }
                    },
                    onDismissRequireDeviceLock = { showRequireDeviceLockSheet = false },
                    onSelectHomeNetwork = { network ->
                        if (!sessionActivity && !waitingForSession && !state.busy) {
                            preferences.edit {
                                putString(PREFERRED_NETWORK_PREFERENCE, if (network == AppNetwork.SIGNET) "SIGNET" else "BITCOIN")
                            }
                            session.selectHomeNetwork(network)
                        }
                    },
                    lastSavedProfileId = profiles?.lastSavedProfileId,
                    onConsumeLastSavedProfile = { profiles?.consumeLastSavedProfileId() },
                    openProfileId = profiles?.requestedProfileId,
                    onConsumeOpenProfile = { profiles?.consumeRequestedProfileId() },
                    acknowledgeStartupRisk = {
                        session.saveStartupRisk {
                            val previous = runCatching { preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) }.getOrDefault(0)
                            val written = runCatching {
                                val editor = preferences.edit()
                                editor.putInt(STARTUP_NOTICE_PREFERENCE, STARTUP_NOTICE_REVISION)
                                val committed = editor.commit()
                                committed
                            }.getOrDefault(false)
                            // commit updates the memory cache even if the disk write fails.
                            if (!written) runCatching {
                                val rollback = preferences.edit()
                                rollback.putInt(STARTUP_NOTICE_PREFERENCE, previous)
                                val restored = rollback.commit()
                                restored
                            }
                            written
                        }
                    },
                    requestCamera = {
                        if (session.prepareExternalUi()) {
                            cameraPermissionInFlight = true
                            try {
                                cameraRequest.launch(Manifest.permission.CAMERA)
                            } catch (failure: Exception) {
                                cameraPermissionInFlight = false
                                throw failure
                            }
                        }
                    },
                    openSettings = {
                        if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                    },
                    openSystemSettings = { if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_SETTINGS)) },
                    openNfcSettings = {
                        if (session.prepareExternalUi()) {
                            try {
                                startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                            } catch (_: Exception) {
                                startActivity(Intent(Settings.ACTION_SETTINGS))
                            }
                        }
                    },
                    openSecuritySettings = {
                        if (session.prepareExternalUi()) {
                            try {
                                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                            } catch (_: Exception) {
                                startActivity(Intent(Settings.ACTION_SETTINGS))
                            }
                        }
                    },
                    back = { onBackPressedDispatcher.onBackPressed() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (::session.isInitialized) refreshForeground()
    }

    private fun canKeepSessionForSystemDialog(): Boolean =
        authBridge.isDeviceAuthInFlight && session.canHostDeviceAuthentication()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::session.isInitialized) return
        if (hasFocus) {
            if (sessionActivity) sessionFocused = true
            refreshForeground()
        } else {
            contentVisible = false
            nfcReader.onBackground()
            if (!authBridge.hasPendingWalletCredential) revokeWalletAccess()
            if (canKeepSessionForSystemDialog()) return
            val terminateSession = sessionActivity && sessionFocused &&
                (session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED || session.state.value.isTemporaryWalletExit)
            if (terminateSession) sessionInterrupted = true
            session.pauseDisplay()
            if (terminateSession) session.endSession()
        }
    }

    private fun applyConnectivity(connectivity: Connectivity) {
        if (!connectivity.offline || isInMultiWindowMode) {
            pendingCardSetupRecovery = null
            revokeWalletAccess(relock = true)
        }
        if (!connectivity.offline) {
            if (sessionActivity) sessionInterrupted = true
            handoff?.interruptForConnectivity()
        }
        session.updateConnectivity(connectivity)
    }

    private fun refreshForeground() {
        inMultiWindow = isInMultiWindowMode
        permission = permission.copy(granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        session.updateCameraPermission(permission.granted)
        val connectivity = readConnectivity()
        val hardViolation = !connectivity.offline || isInMultiWindowMode
        applyConnectivity(connectivity)
        if (session.state.value.page == HostPage.ENDED) {
            authBridge.cancelPendingDeviceAuth()
            contentVisible = false
            nfcReader.onBackground()
            return
        }
        val unlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (resumed && hasWindowFocus() && unlocked && interactive && !isInMultiWindowMode) {
            session.foreground()
            if (sessionActivity && !actionStarted && !sessionCardLocked) startSessionAction()
            if (session.state.value.page == HostPage.ENDED) return
            contentVisible = true
            authBridge.deliverWalletCredential()
            // Focus can return without onResume (notification shade, quick settings); the reader must leave background too.
            if (!sessionCardLocked) nfcReader.onForeground()
        } else {
            contentVisible = false
            nfcReader.onBackground()
            if (hardViolation || !authBridge.hasPendingWalletCredential) {
                revokeWalletAccess(relock = hardViolation)
            }
            if (!hardViolation && unlocked && interactive && canKeepSessionForSystemDialog()) {
                return
            }
            authBridge.cancelPendingDeviceAuth()
            val terminateSession = sessionActivity && sessionFocused &&
                (hardViolation || session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED)
            if (terminateSession) sessionInterrupted = true
            session.background(allowSetupRecovery = !hardViolation)
            if (terminateSession) session.endSession(externalConnection = !connectivity.offline)
        }
    }

    /**
     * Reads the persisted radio settings and device screen-lock status without new permissions.
     * Wi-Fi/Bluetooth store 1 or 2 when on (2 = kept on in airplane mode); a missing value counts
     * as on unless the hardware is absent.
     */
    private fun readConnectivity(): Connectivity {
        fun radioOn(name: String, feature: String): Boolean {
            if (!packageManager.hasSystemFeature(feature)) return false
            return Settings.Global.getInt(contentResolver, name, 1) in 1..2
        }
        val deviceSecure = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        return Connectivity(
            airplane = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1,
            wifi = radioOn(Settings.Global.WIFI_ON, PackageManager.FEATURE_WIFI),
            bluetooth = radioOn(Settings.Global.BLUETOOTH_ON, PackageManager.FEATURE_BLUETOOTH),
            deviceSecure = deviceSecure,
        )
    }

    override fun onPause() {
        resumed = false
        contentVisible = false
        if (::session.isInitialized) {
            nfcReader.onBackground()
            if (!authBridge.hasPendingWalletCredential) revokeWalletAccess()
            if (canKeepSessionForSystemDialog()) {
                super.onPause()
                return
            }
            val terminateSession = sessionActivity && sessionFocused &&
                session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED
            if (terminateSession) sessionInterrupted = true
            session.pauseDisplay()
            if (terminateSession) session.endSession()
        }
        super.onPause()
    }

    override fun onStop() {
        cameraPermissionInFlight = false
        if (shouldRevokeMainWalletAccessOnStop(
                sessionActivity = sessionActivity,
                isChangingConfigurations = isChangingConfigurations,
                waitingForSession = waitingForSession,
                hasPendingLegacyWalletCredential = authBridge.hasPendingLegacyWalletCredential,
            )
        ) {
            showPasswordProtectionPrompt = false
            showRequireDeviceLockSheet = false
            revokeWalletAccess(relock = true)
        }
        if (sessionActivity && !isChangingConfigurations && !authBridge.hasPendingWalletCredential &&
            !canKeepSessionForSystemDialog() && !sessionClosing) lockSessionCardStorage()
        if (::session.isInitialized && !(authBridge.isDeviceAuthInFlight && session.canHostDeviceAuthentication())) {
            val terminateSession = sessionActivity && sessionFocused &&
                session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED
            if (terminateSession) sessionInterrupted = true
            session.background()
            if (terminateSession) session.endSession()
        }
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!sessionActivity) return
        val next = SessionConfigSnapshot.from(newConfig)
        val tier = if (::session.isInitialized) session.currentLifecycleTier() else LifecycleTier.TIER_A_SEED
        if (shouldAbsorbSessionConfigurationChange(
                sessionActivity = true,
                previous = sessionConfigSnapshot,
                next = next,
                tier = tier,
                inMultiWindowMode = isInMultiWindowMode,
            )
        ) {
            sessionConfigSnapshot = next
            return
        }
        sessionInterrupted = true
        abortSession()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        inMultiWindow = isInMultiWindowMode
        if (isInMultiWindowMode) authBridge.cancelPendingDeviceAuth()
        if (isInMultiWindowMode) revokeWalletAccess(relock = true)
        if (::session.isInitialized) refreshForeground()
    }

    override fun onDestroy() {
        cameraPermissionInFlight = false
        authBridge.cancelPendingDeviceAuth()
        revokeWalletAccess()
        if (!::session.isInitialized) {
            super.onDestroy()
            return
        }
        session.background(allowSetupRecovery = false)
        if (sessionActivity) session.endSession() else handoff?.revoke()
        pendingSession?.unlinkParent()
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(screenOff)
        unregisterReceiver(nfcStateChanged)
        contentResolver.unregisterContentObserver(connectivityChanged)
        nfcReader.destroy()
        super.onDestroy()
    }
}

internal const val SESSION_PUBLIC_SCREEN_LAYOUT_MASK =
    android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK or
        android.content.res.Configuration.SCREENLAYOUT_LONG_MASK or
        android.content.res.Configuration.SCREENLAYOUT_LAYOUTDIR_MASK or
        android.content.res.Configuration.SCREENLAYOUT_ROUND_MASK

internal data class SessionConfigSnapshot(
    val screenLayout: Int,
    val orientation: Int,
    val screenWidthDp: Int,
    val screenHeightDp: Int,
    val smallestScreenWidthDp: Int,
    val densityDpi: Int,
    val uiMode: Int,
    val fontScale: Float,
) {
    companion object {
        fun from(config: android.content.res.Configuration): SessionConfigSnapshot = SessionConfigSnapshot(
            screenLayout = config.screenLayout,
            orientation = config.orientation,
            screenWidthDp = config.screenWidthDp,
            screenHeightDp = config.screenHeightDp,
            smallestScreenWidthDp = config.smallestScreenWidthDp,
            densityDpi = config.densityDpi,
            uiMode = config.uiMode,
            fontScale = config.fontScale,
        )
    }
}

/**
 * Android 17 (API 37) drops a hidden screenLayout compat flag when per-app locales are active and
 * restores it after camera close. SessionActivity absorbs that hidden bit flip only outside Tier A
 * and multi-window; any real layout/metric change or Tier A still terminates the session.
 */
internal fun shouldAbsorbSessionConfigurationChange(
    sessionActivity: Boolean,
    previous: SessionConfigSnapshot?,
    next: SessionConfigSnapshot,
    tier: LifecycleTier,
    inMultiWindowMode: Boolean,
): Boolean {
    if (!sessionActivity || previous == null || inMultiWindowMode || tier == LifecycleTier.TIER_A_SEED) return false
    return (previous.screenLayout and SESSION_PUBLIC_SCREEN_LAYOUT_MASK) ==
        (next.screenLayout and SESSION_PUBLIC_SCREEN_LAYOUT_MASK) &&
        previous.orientation == next.orientation &&
        previous.screenWidthDp == next.screenWidthDp &&
        previous.screenHeightDp == next.screenHeightDp &&
        previous.smallestScreenWidthDp == next.smallestScreenWidthDp &&
        previous.densityDpi == next.densityDpi &&
        previous.uiMode == next.uiMode &&
        previous.fontScale == next.fontScale
}
