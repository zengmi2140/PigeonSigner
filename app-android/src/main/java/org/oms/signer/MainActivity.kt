package org.oms.signer

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import org.oms.signer.session.STARTUP_NOTICE_PREFERENCE
import org.oms.signer.session.STARTUP_NOTICE_REVISION
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.oms.signer.session.Connectivity
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.DeviceAuthResult
import org.oms.signer.session.DeviceAuthenticator
import org.oms.signer.session.HostPage
import org.oms.signer.session.LifecycleTier
import org.oms.signer.session.SessionController
import org.oms.signer.session.sessionContentReady
import org.oms.signer.session.AndroidKeystoreMacProvider
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.KeycardRegistry
import org.oms.signer.session.AndroidKeycardSetupJournal
import org.oms.signer.session.AndroidKeycardPendingReset
import org.oms.signer.session.AndroidWalletProfileCrypto
import org.oms.signer.session.AndroidWalletProfileFile
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileRegistry
import org.oms.signer.session.WalletProfileStartup
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileAuthException
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName
import org.oms.signer.card.AndroidIsoDepTransportFactory
import org.oms.signer.card.AndroidNfcReaderPlatform
import org.oms.signer.card.NfcReaderController
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.SignerApp
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel

class SessionActivity : MainActivity()

private const val STRICT_UTXO_PREFERENCE = "strict_fee_verification"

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
    private var handoff: SessionHandoff? = null
    private var parentHandoff: IBinder? = null
    private var lifetime: SessionLifetime? = null
    private var parentDeath: IBinder.DeathRecipient? = null
    private var sessionAction: SessionAction? = null
    private var sessionModel: CardModel? = null
    private var sessionNetwork: AppNetwork? = null
    private var sessionStrictUtxo: Boolean = false
    private var initialPsbt: ByteArray? = null
    private var cardBackupText: String? = null
    private var actionStarted = false
    private var sessionEntered = false
    private var sessionFocused = false
    private var sessionInterrupted = false
    private var deviceAuthInFlight = false
    private var pendingDeviceAuthCallback: ((DeviceAuthResult) -> Unit)? = null
    private var walletProfiles: WalletProfileStartup? = null
    private var walletProfileJob: Job? = null
    private var enrollmentPolicy: String? = null
    private var selectedProfile: WalletEnrollmentResult? = null
    private var pendingEnrollment by mutableStateOf<WalletEnrollmentResult?>(null)
    private var enrollmentSaveError by mutableStateOf<String?>(null)
    private var enrollmentSaving by mutableStateOf(false)
    private var profileEditBusy by mutableStateOf(false)
    private var profileEditError by mutableStateOf<String?>(null)
    private var inMultiWindow by mutableStateOf(false)
    private var enrollmentId: UUID? = null
    private lateinit var cardRegistry: KeycardRegistry
    private class WalletCredentialRequest(val complete: (DeviceAuthResult) -> Unit) {
        var signal: CancellationSignal? = null
        var authenticated = false
    }
    private var walletCredential: WalletCredentialRequest? = null
    private var legacyWalletCredential: WalletCredentialRequest? = null
    private var waitingForSession by mutableStateOf(false)
    private var sessionClosing by mutableStateOf(false)
    private var sessionNotice by mutableStateOf<String?>(null)
    private var wordList: List<String> = emptyList()
    private var contentVisible by mutableStateOf(false)
    private var permission by mutableStateOf(CameraPermission())
    private val cameraRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = CameraPermission(granted, !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
        session.updateCameraPermission(granted)
    }
    private val deviceAuthLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = pendingDeviceAuthCallback
        pendingDeviceAuthCallback = null
        deviceAuthInFlight = false
        if (callback == null || !::session.isInitialized) return@registerForActivityResult
        val secure = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        val authResult = when {
            !secure -> DeviceAuthResult.UNAVAILABLE
            result.resultCode == RESULT_OK -> DeviceAuthResult.AUTHENTICATED
            else -> DeviceAuthResult.CANCELLED
        }
        callback(authResult)
    }
    private val walletCredentialLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = legacyWalletCredential
        legacyWalletCredential = null
        if (request != null) {
            walletCredentialResult(request,
                if (result.resultCode == RESULT_OK) DeviceAuthResult.AUTHENTICATED else DeviceAuthResult.CANCELLED)
        }
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Tier A ends the secret session on screen off; Tier B wipes card PIN; Tier C preserves context.
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                cancelPendingDeviceAuth()
                if (walletCredential == null) revokeWalletAccess(relock = false)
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
                val connectivity = readConnectivity()
                if (!connectivity.offline) revokeWalletAccess(relock = true)
                session.updateConnectivity(connectivity)
            }
        }
    }

    private fun registerSessionActivity(savedInstanceState: Bundle?): Boolean {
        if (savedInstanceState != null) return false
        val extras = intent.extras ?: return false
        val parent = extras.getBinder(HANDOFF_BINDER) ?: return false
        val action = SessionAction.entries.getOrNull(extras.getInt(HANDOFF_ACTION, -1)) ?: return false
        val modelCode = extras.getInt(HANDOFF_MODEL, -1)
        val model = cardModelFromCode(modelCode)
        val autoCrossFamily = action in setOf(
            SessionAction.CARD_SIGN,
            SessionAction.ADD_CARD,
            SessionAction.ADD_CARD_INIT,
            SessionAction.TEMP_CARD,
            SessionAction.PROFILE_CARD,
            SessionAction.CARD_INIT,
            SessionAction.CARD_RESET,
            SessionAction.CARD_PIN_MANAGE,
            SessionAction.KEYCARD_REGISTRY,
            SessionAction.KEYCARD_OTHER,
            SessionAction.CARD_BACKUP_RECOVERY,
        )
        val seedAction = action == SessionAction.IMPORT || action == SessionAction.ADD_SEED || action == SessionAction.PROFILE_SEED
        if (seedAction && modelCode != -1) return false
        if (!seedAction && !autoCrossFamily && model == null) return false
        if (modelCode != -1 && model == null) return false
        if (action in setOf(SessionAction.KEYCARD_MANAGE,
                SessionAction.KEYCARD_SETUP, SessionAction.KEYCARD_SIGN,
                SessionAction.KEYCARD_RESET) && model != CardModel.KEYCARD4) return false
        if (action == SessionAction.CARD_ACCOUNT && model == CardModel.KEYCARD4) return false
        val network = AppNetwork.entries.getOrNull(extras.getInt(HANDOFF_NETWORK, -1)) ?: return false
        val strictUtxo = extras.getBoolean(HANDOFF_STRICT_UTXO, false)
        val child = SessionLifetime(handler) { abortSession() }
        val death = IBinder.DeathRecipient { handler.post { abortSession() } }
        try { parent.linkToDeath(death, 0) } catch (_: android.os.RemoteException) { return false }
        if (!registerSession(parent, child)) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return false
        }
        if (action == SessionAction.ADD_SEED || action == SessionAction.ADD_CARD) {
            try { enrollmentPolicy = readEnrollmentPolicy(parent) }
            catch (_: Exception) {
                runCatching { parent.unlinkToDeath(death, 0) }
                return false
            }
        }
        if (action == SessionAction.PROFILE_SEED || action == SessionAction.PROFILE_CARD) {
            try {
                selectedProfile = readSelectedProfile(parent).also {
                    check(it.validate(network) && !it.initializedCard)
                    check((it.binding is org.oms.signer.session.WalletSignerBinding.BoundCard) == (action == SessionAction.PROFILE_CARD))
                }
            } catch (_: Exception) {
                runCatching { parent.unlinkToDeath(death, 0) }
                return false
            }
        }
        if (action in setOf(SessionAction.PROFILE_SEED, SessionAction.PROFILE_CARD, SessionAction.TEMP_CARD, SessionAction.IMPORT)) {
            try {
                initialPsbt = readInitialPsbt(parent)
            } catch (_: Exception) {
                runCatching { parent.unlinkToDeath(death, 0) }
                return false
            }
        }
        if (action == SessionAction.CARD_BACKUP_RECOVERY) {
            try {
                cardBackupText = checkNotNull(readCardBackupText(parent))
            } catch (_: Exception) {
                runCatching { parent.unlinkToDeath(death, 0) }
                return false
            }
        }
        parentHandoff = parent
        parentDeath = death
        lifetime = child
        sessionAction = action
        sessionModel = model
        sessionNetwork = network
        sessionStrictUtxo = strictUtxo
        intent.replaceExtras(Bundle())
        return true
    }

    private fun cancelPendingDeviceAuth() {
        deviceAuthInFlight = false
        pendingDeviceAuthCallback = null
    }

    private fun requestDeviceAuthentication(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        if (!::session.isInitialized || deviceAuthInFlight || !session.canHostDeviceAuthentication()) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val confirmIntent = deviceCredentialIntent(title, description)
        if (confirmIntent == null) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        deviceAuthInFlight = true
        pendingDeviceAuthCallback = onResult
        try {
            deviceAuthLauncher.launch(confirmIntent)
        } catch (_: Exception) {
            cancelPendingDeviceAuth()
            onResult(DeviceAuthResult.UNAVAILABLE)
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceCredentialIntent(title: String, description: String): Intent? =
        getSystemService(KeyguardManager::class.java)?.createConfirmDeviceCredentialIntent(title, description)

    private fun canAccessWalletProfiles(): Boolean =
        !sessionActivity && !waitingForSession && ::session.isInitialized &&
            session.state.value.page == HostPage.HOME && session.state.value.startupRiskAcknowledged &&
            !isInMultiWindowMode && safeInitializationReturn()

    private fun walletProfileAction(action: WalletProfileAction) {
        val startup = walletProfiles ?: return
        if (!canAccessWalletProfiles() || !resumed || !hasWindowFocus() || walletProfileJob?.isActive == true) return
        when (action) {
            WalletProfileAction.Skip -> { startup.skip() }
            WalletProfileAction.ReturnToUnlock -> startup.returnToUnlock()
            else -> walletProfileJob = lifecycleScope.launch {
                when (action) {
                    WalletProfileAction.Unlock -> startup.unlock()
                    WalletProfileAction.Enable -> startup.enable()
                    WalletProfileAction.Rebuild -> startup.rebuild()
                }
            }
        }
    }

    private fun revokeWalletAccess(relock: Boolean = false) {
        val request = walletCredential
        walletCredential = null
        walletProfileJob?.cancel()
        request?.signal?.cancel()
        if (relock) {
            walletProfiles?.relock()
            if (!sessionActivity) clearEnrollment()
        }
    }

    private fun clearEnrollment() {
        if (enrollmentSaving && walletProfileJob?.isActive == true) return
        pendingEnrollment = null
        enrollmentSaveError = null
        enrollmentId = null
    }

    private fun editWalletProfile(id: UUID, operation: suspend (WalletProfileStartup) -> Unit) {
        val startup = walletProfiles ?: return
        if (!canAccessWalletProfiles() || !resumed || !hasWindowFocus() || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open || startup.state.value.profiles.none { it.profileId == id }) return
        profileEditBusy = true
        profileEditError = null
        walletProfileJob = lifecycleScope.launch {
            try {
                operation(startup)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: WalletProfileAuthException) {
                profileEditError = if (failure.result == DeviceAuthResult.CANCELLED) "认证已取消，钱包档案未修改。"
                    else "无法完成系统认证，请检查锁屏设置后重试。"
            } catch (_: Exception) {
                profileEditError = "无法更新钱包档案，请检查存储后重试。"
            } finally {
                profileEditBusy = false
            }
        }
    }

    private fun launchSavedWallet(profile: WalletProfile, initialPsbt: ByteArray? = null) {
        val startup = walletProfiles ?: return
        if (!canAccessWalletProfiles() || profileEditBusy || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open ||
            startup.state.value.profiles.singleOrNull { it.profileId == profile.profileId } != profile) return
        val selection = WalletEnrollmentResult(profile.account, profile.signerBinding)
        if (!selection.validate(profile.account.network)) return
        val binding = profile.signerBinding
        if (binding is org.oms.signer.session.WalletSignerBinding.BoundCard &&
            runCatching { cardRegistry.readAll().none {
                it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
            } }.getOrDefault(true)) {
            profileEditError = "无法读取绑定的卡片记录，请先检查已登记卡片。"
            return
        }
        profileEditError = null
        launchWorkbenchSession(
            if (binding is org.oms.signer.session.WalletSignerBinding.BoundCard) SessionAction.PROFILE_CARD else SessionAction.PROFILE_SEED,
            profile.account.network,
            null,
            selection,
            initialPsbt = initialPsbt,
        )
    }

    private fun acceptEnrollment(result: WalletEnrollmentResult) {
        pendingEnrollment = result
        enrollmentId = UUID.randomUUID()
        enrollmentSaveError = null
    }

    private fun saveEnrollment(name: String, cardLabel: String?) {
        val startup = walletProfiles ?: return
        if (!canAccessWalletProfiles() || !resumed || !hasWindowFocus() || walletProfileJob?.isActive == true ||
            startup.state.value.stage !in setOf(WalletProfileStage.Disabled, WalletProfileStage.Open)) return
        val result = pendingEnrollment ?: return
        val id = enrollmentId ?: return
        val normalizedName = name.trim()
        if (!validWalletName(normalizedName)) return
        enrollmentSaving = true
        enrollmentSaveError = null
        walletProfileJob = lifecycleScope.launch {
            var registeredNow = false
            try {
                val binding = result.binding as? WalletSignerBinding.BoundCard
                if (binding != null) {
                    val registered = withContext(Dispatchers.IO) { readBoundCard(binding) != null }
                    if (!registered) {
                        val label = normalizeCardLabel(cardLabel.orEmpty()) ?: return@launch
                        val auth = suspendCancellableCoroutine { continuation ->
                            authenticateWalletProfile("登记已核对卡片", "验证设备锁屏凭据后保存卡片。") {
                                if (continuation.isActive) continuation.resume(it)
                            }
                        }
                        if (auth != DeviceAuthResult.AUTHENTICATED) throw WalletProfileAuthException(auth)
                        registeredNow = withContext(Dispatchers.IO) {
                            ensureActive()
                            if (readBoundCard(binding) == null) {
                                val key = binding.cardIdentityPublicKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                                cardRegistry.addFirstUseConfirmed(binding.cardModel, key, label)
                                true
                            } else false
                        }
                    }
                }
                startup.add(WalletProfile(id, normalizedName, result.account, result.binding, System.currentTimeMillis()))
                pendingEnrollment = null
                enrollmentId = null
                sessionNotice = "钱包档案已保存。"
            } catch (cancelled: CancellationException) {
                pendingEnrollment = null
                enrollmentId = null
                throw cancelled
            } catch (failure: WalletProfileAuthException) {
                enrollmentSaveError = when {
                    registeredNow -> "卡片已登记，钱包档案尚未保存。"
                    failure.result == DeviceAuthResult.UNAVAILABLE -> "系统认证暂不可用，钱包档案尚未保存。"
                    else -> "认证已取消，钱包档案尚未保存。"
                }
            } catch (_: Exception) {
                enrollmentSaveError = "无法保存钱包档案，请检查设备存储和系统锁屏设置。"
            } finally {
                enrollmentSaving = false
            }
        }
    }

    private fun readBoundCard(binding: WalletSignerBinding.BoundCard): KeycardRecord? =
        cardRegistry.readFor(binding.cardModel).singleOrNull {
            it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
        }

    private fun walletCredentialResult(request: WalletCredentialRequest, result: DeviceAuthResult) {
        if (request !== walletCredential) return
        if (result == DeviceAuthResult.AUTHENTICATED) {
            request.authenticated = true
            deliverWalletCredential()
        } else {
            walletCredential = null
            request.complete(result)
        }
    }

    private fun deliverWalletCredential() {
        val request = walletCredential ?: return
        if (!request.authenticated || !resumed || !hasWindowFocus()) return
        walletCredential = null
        request.complete(if (canAccessWalletProfiles()) DeviceAuthResult.AUTHENTICATED else DeviceAuthResult.CANCELLED)
    }

    private fun authenticateWalletProfile(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        if (!canAccessWalletProfiles() || !resumed || !hasWindowFocus() ||
            walletCredential != null || legacyWalletCredential != null || deviceAuthInFlight
        ) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val request = WalletCredentialRequest(onResult)
        walletCredential = request
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val signal = CancellationSignal()
                request.signal = signal
                BiometricPrompt.Builder(this).setTitle(title).setDescription(description)
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                    .build().authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            walletCredentialResult(request, DeviceAuthResult.AUTHENTICATED)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            val result = when (errorCode) {
                                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> DeviceAuthResult.CANCELLED
                                else -> DeviceAuthResult.UNAVAILABLE
                            }
                            walletCredentialResult(request, result)
                        }
                    })
            } else {
                val intent = checkNotNull(deviceCredentialIntent(title, description))
                legacyWalletCredential = request
                walletCredentialLauncher.launch(intent)
            }
        } catch (_: Exception) {
            legacyWalletCredential = null
            walletCredentialResult(request, DeviceAuthResult.UNAVAILABLE)
        }
    }

    private fun abortSession() {
        cancelPendingDeviceAuth()
        if (!::session.isInitialized) {
            Process.killProcess(Process.myPid())
            return
        }
        contentVisible = false
        session.background()
        nfcReader.onBackground()
        session.endSession()
    }

    private fun startSessionAction() {
        val action = sessionAction ?: return
        actionStarted = true
        session.selectHomeNetwork(requireNotNull(sessionNetwork))
        session.selectStrictFeeVerification(sessionStrictUtxo)
        val backupPayload = cardBackupText
        try {
            session.configureEnrollment(
                action == SessionAction.ADD_SEED || action == SessionAction.ADD_CARD || action == SessionAction.ADD_CARD_INIT,
                action == SessionAction.TEMP_CARD,
                enrollmentPolicy,
            )
            session.configureInitialPsbt(initialPsbt)
            selectedProfile?.let(session::configureSelectedProfile)
        } catch (_: Exception) {
            session.endSession(internalError = true)
            return
        } finally {
            enrollmentPolicy = null
            selectedProfile = null
            initialPsbt = null
            cardBackupText = null
        }
        val explicitModel = sessionModel
        if (action !in setOf(SessionAction.IMPORT, SessionAction.ADD_SEED, SessionAction.ADD_CARD, SessionAction.ADD_CARD_INIT, SessionAction.TEMP_CARD, SessionAction.PROFILE_SEED, SessionAction.PROFILE_CARD, SessionAction.CARD_BACKUP_RECOVERY)) {
            session.restoreCardActions(
                model = explicitModel,
                identified = explicitModel != null && action !in setOf(
                    SessionAction.CARD_RESET, SessionAction.CARD_INIT, SessionAction.CARD_ACCOUNT, SessionAction.CARD_SIGN,
                ),
            )
        }
        when (action) {
            SessionAction.IMPORT -> session.beginImport()
            SessionAction.PROFILE_SEED -> session.openSavedSeedProfile()
            SessionAction.PROFILE_CARD -> session.openSavedCardProfile()
            SessionAction.ADD_SEED -> session.beginSeedEnrollment()
            SessionAction.CARD_SIGN, SessionAction.ADD_CARD, SessionAction.TEMP_CARD -> session.beginCardSign(explicitModel)
            SessionAction.ADD_CARD_INIT -> session.beginAutoCardInit(wordList)
            SessionAction.CARD_BACKUP_RECOVERY -> session.beginCardBackupRecovery(requireNotNull(backupPayload))
            SessionAction.CARD_ACCOUNT -> session.beginCardAction(CardEntryAction.SIGN, wordList)
            SessionAction.CARD_INIT -> if (explicitModel == null) session.beginAutoCardInit(wordList)
                else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardManage()
                else session.beginCardAction(CardEntryAction.INIT, wordList)
            SessionAction.CARD_RESET -> if (explicitModel == null) session.beginAutoCardReset()
                else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardReset()
                else session.beginCardAction(CardEntryAction.RESET, wordList)
            SessionAction.CARD_PIN_MANAGE -> session.beginCardPinManage()
            SessionAction.KEYCARD_REGISTRY -> session.showKeycardRegistry()
            SessionAction.KEYCARD_MANAGE -> session.beginKeycardManage()
            SessionAction.KEYCARD_OTHER -> session.beginKeycardVerify()
            SessionAction.KEYCARD_SETUP -> session.beginKeycardSetup()
            SessionAction.KEYCARD_SIGN -> session.beginKeycardSign()
            SessionAction.KEYCARD_RESET -> session.beginKeycardReset()
        }
        sessionAction = null
        if (!session.state.value.busy && session.state.value.page in setOf(HostPage.HOME, HostPage.CARD_ACTIONS)) {
            session.endSession()
        }
    }

    private fun launchSession(action: SessionAction) =
        launchWorkbenchSession(action, session.state.value.homeNetwork, null)

    private fun launchWorkbenchSession(
        action: SessionAction,
        network: AppNetwork,
        policy: String?,
        profile: WalletEnrollmentResult? = null,
        initialPsbt: ByteArray? = null,
        cardBackupText: String? = null,
    ) {
        val stage = walletProfiles?.state?.value?.stage
        val enroll = action == SessionAction.ADD_SEED || action == SessionAction.ADD_CARD || action == SessionAction.ADD_CARD_INIT
        if (enroll && (stage !in setOf(WalletProfileStage.Open, WalletProfileStage.Disabled) || pendingEnrollment != null)) return
        if (policy != null && (!enroll || policy.length !in 1..org.oms.signer.session.MAX_ENROLLMENT_POLICY)) return
        val cardToolsFlow = action in setOf(
            SessionAction.CARD_INIT,
            SessionAction.CARD_RESET,
            SessionAction.CARD_PIN_MANAGE,
            SessionAction.KEYCARD_REGISTRY,
            SessionAction.KEYCARD_MANAGE,
            SessionAction.KEYCARD_OTHER,
            SessionAction.KEYCARD_SETUP,
            SessionAction.KEYCARD_RESET,
            SessionAction.CARD_BACKUP_RECOVERY,
        )
        if (sessionActivity || waitingForSession || !resumed || !hasWindowFocus() ||
            isInMultiWindowMode || !safeInitializationReturn()) return
        if (sessionProcessRunning()) {
            waitingForSession = true
            awaitOrphanSession(cardToolsFlow)
            return
        }
        val explicitModel = when (action) {
            SessionAction.CARD_ACCOUNT,
            SessionAction.KEYCARD_MANAGE,
            SessionAction.KEYCARD_SETUP,
            SessionAction.KEYCARD_SIGN,
            SessionAction.KEYCARD_RESET -> session.selectedCardModel
            else -> null
        }
        val gateway = SessionHandoff(
            handler,
            enrollmentAction = action,
            policy = policy,
            profile = profile,
            initialPsbt = initialPsbt,
            cardBackupText = cardBackupText,
            onClosing = { sessionClosing = true },
        ) { result ->
            handoff = null
            waitingForSession = false
            sessionClosing = false
            val enrollment = result?.enrollment?.takeIf {
                enroll && safeInitializationReturn() &&
                    walletProfiles?.state?.value?.stage in setOf(WalletProfileStage.Open, WalletProfileStage.Disabled) &&
                    it.validate(network)
            }
            session.returnFromSession(result?.cardModel.takeIf { !enroll }, result?.initializationFinished == true && !enroll,
                cardFlow = cardToolsFlow)
            if (enrollment != null) acceptEnrollment(enrollment)
            sessionNotice = if (enrollment != null) null else if (result?.cleaned == true) {
                val reason = if (result.interrupted) "离开应用后，本次会话已结束。" else "本次会话已结束。"
                reason + "已清理本次使用的助记词、PIN／PUK、钱包及交易信息。"
            }
                else "会话已中断，请重新开始。"
        }
        handoff = gateway
        waitingForSession = true
        sessionClosing = false
        sessionNotice = null
        val extras = Bundle().apply {
            putBinder(HANDOFF_BINDER, gateway)
            putInt(HANDOFF_ACTION, action.ordinal)
            putInt(HANDOFF_MODEL, explicitModel?.let(::cardModelCode) ?: -1)
            putInt(HANDOFF_NETWORK, network.ordinal)
            putBoolean(HANDOFF_STRICT_UTXO, session.state.value.strictFeeVerification)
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
            waitingForSession = false
            sessionNotice = "无法开始会话，请重试。"
        }
    }

    private fun awaitOrphanSession(cardFlow: Boolean = false) {
        handler.postDelayed({
            if (!sessionProcessRunning()) {
                waitingForSession = false
                session.returnFromSession(null, cardFlow = cardFlow)
                sessionNotice = "会话已中断，请重新开始。"
            } else if (!isDestroyed) awaitOrphanSession(cardFlow)
        }, 300)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (sessionActivity) {
            if (!sessionProcessClaimed.compareAndSet(false, true)) {
                finish()
                return
            }
            if (!registerSessionActivity(savedInstanceState)) {
                finish()
                Process.killProcess(Process.myPid())
                return
            }
        }
        // Debug permits UI screenshots; non-debuggable release windows remain protected (A-102).
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        nfcReader = NfcReaderController(AndroidNfcReaderPlatform(this), AndroidIsoDepTransportFactory())
        val preferences = getSharedPreferences("onboarding", MODE_PRIVATE)
        // The public BIP39 dictionary is product data; entered words never exist as Kotlin strings.
        wordList = assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }
        val setupJournal = AndroidKeycardSetupJournal(runCatching { noBackupFilesDir }.getOrNull())
        cardRegistry = KeycardRegistry(
            AndroidRegistryFile(runCatching { noBackupFilesDir }.getOrNull()), AndroidKeystoreMacProvider(), setupJournal,
        )
        if (!sessionActivity) {
            walletProfiles = WalletProfileStartup(WalletProfileRegistry(
                AndroidWalletProfileFile { noBackupFilesDir },
                AndroidWalletProfileCrypto(),
                object : DeviceAuthenticator {
                    override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
                        authenticateWalletProfile(title, description, onResult)
                },
                isRegistered = { binding ->
                    cardRegistry.readAll().any {
                        it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
                    }
                },
            ))
        }
        session = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == SessionController::class.java)
                return modelClass.cast(SessionController(sessionActivity || preferences.getBoolean("deployment_camera_checked", false),
                    exitProcess = {
                        if (sessionActivity) {
                            finish()
                            Process.killProcess(Process.myPid())
                        }
                    },
                    onSessionClosed = { cleaned, model, initializationFinished ->
                        if (sessionActivity) parentHandoff?.let {
                            reportSessionResult(it, cleaned, model, sessionInterrupted, initializationFinished,
                                session.takeEnrollmentResult().takeUnless { sessionInterrupted })
                        }
                    },
                    onSessionClosing = {
                        if (sessionActivity) {
                            contentVisible = false
                            parentHandoff?.let(::reportSessionClosing)
                            nfcReader.onBackground()
                        }
                    },
                    startupNoticeRevision = runCatching { preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) }.getOrDefault(0),
                    keycardRegistry = cardRegistry,
                    keycardSetupJournal = setupJournal,
                    keycardPendingReset = AndroidKeycardPendingReset(runCatching { noBackupFilesDir }.getOrNull()),
                    deviceAuthenticator = object : DeviceAuthenticator {
                        override fun authenticate(
                            title: String,
                            description: String,
                            onResult: (DeviceAuthResult) -> Unit,
                        ) = requestDeviceAuthentication(title, description, onResult)
                    },
                    secretsAllowed = sessionActivity,
                    initialStrictFeeVerification = if (sessionActivity) false else runCatching {
                        preferences.getBoolean(STRICT_UTXO_PREFERENCE, false)
                    }.getOrDefault(false),
                    onAccountRestartRequired = {
                        android.widget.Toast.makeText(applicationContext, "账户状态已变化，请重新开始会话。", android.widget.Toast.LENGTH_LONG).show()
                    }))!!
            }
        })[SessionController::class.java]
        if (savedInstanceState != null) session.resetHomeNetworkAfterRecreation()
        if (!sessionActivity && sessionProcessRunning()) {
            waitingForSession = true
            awaitOrphanSession()
        }
        session.background()
        session.updateCameraPermission(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        nfcReader.setOnPinAttemptCancelled(session::onCardAttemptCancelled)
        session.updateConnectivity(readConnectivity())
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
                val state = session.state.value
                if (state.endConfirmation) { session.keepSession(); return }
                if (state.error != null) { session.dismissError(); return }
                when (state.page) {
                    HostPage.CAMERA_CHECK -> session.showGuide()
                    HostPage.HOME, HostPage.GUIDE -> finish()
                    HostPage.CARD_IDENTIFY -> session.cancelCardIdentify()
                    HostPage.CARD_VERSION -> session.leaveCardVersions()
                    HostPage.CARD_ACTIONS -> session.backFromCardActions()
                    HostPage.KEYCARD_REGISTRY -> session.backFromKeycardRegistry()
                    HostPage.KEYCARD_MANAGE -> session.leaveKeycardManage()
                    HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP -> session.showKeycardRegistry()
                    HostPage.KEYCARD_RECOVERY -> session.leaveKeycardRecovery()
                    HostPage.KEYCARD_SETUP -> session.leaveKeycardSetup()
                    HostPage.KEYCARD_CREDENTIALS -> session.leaveKeycardCredentials()
                    HostPage.CARD_FIRST_TAP -> session.cancelCardIdentityFlow()
                    HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT -> session.cancelCardIdentityFlow()
                    HostPage.IMPORT -> session.cancelEmptyImport()
                    HostPage.WORDS -> when {
                        state.pendingWordTarget != null -> session.cancelWordTarget()
                        state.editingWord != null -> session.cancelWordEdit()
                        else -> session.cancelWords()
                    }
                    HostPage.CARD_INIT -> if (!session.cardInit.back()) session.cancelCardInit()
                    HostPage.CARD_RESET -> session.cancelCardReset()
                    HostPage.CARD_PIN_MANAGE -> if (!session.cardPinManage.back()) session.leaveCardPinManage()
                    HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN,HostPage.POLICY_SCAN,HostPage.KEYCARD_SCAN -> session.leaveScanner()
                    HostPage.ADDRESS_RESULT -> session.returnToAddressList()
                    HostPage.REVIEW,HostPage.REJECTED,HostPage.SIGNED_QR -> session.discardTransaction()
                    HostPage.ADDRESS_DETAIL -> session.returnToReview()
                    HostPage.ADDRESS -> if (state.addressQr != null) session.hideAddressQr() else session.returnToWallet()
                    HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW -> session.returnToWallet()
                    HostPage.ACCOUNT -> session.leaveAccountSelection()
                    HostPage.WALLET -> session.requestEnd()
                    else -> session.requestEnd()
                }
            }
        })
        setContent {
            val state by session.state.collectAsStateWithLifecycle()
            val profileState = walletProfiles?.state?.collectAsStateWithLifecycle()?.value
            val canCheckProfiles = !sessionActivity && contentVisible && !waitingForSession &&
                state.page == HostPage.HOME && state.startupRiskAcknowledged && state.connectivity.offline
            LaunchedEffect(canCheckProfiles, profileState?.stage) {
                if (canCheckProfiles) walletProfiles?.checkPresence()
            }
            androidx.compose.runtime.LaunchedEffect(state.page, actionStarted) {
                if (sessionActivity && actionStarted) {
                    if (state.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)) sessionEntered = true
                    else if (sessionEntered && state.page == HostPage.CARD_ACTIONS) session.endAtCardActions()
                    else if (sessionEntered && state.page == HostPage.HOME) session.endSession()
                }
            }
            val enrollment = pendingEnrollment
            var cardRecords by androidx.compose.runtime.remember { mutableStateOf<List<KeycardRecord>?>(null) }
            LaunchedEffect(profileState, enrollment, enrollmentSaveError, state.page, waitingForSession, contentVisible) {
                if (!sessionActivity && contentVisible && !waitingForSession && state.page == HostPage.HOME &&
                    profileState?.stage in setOf(WalletProfileStage.Disabled, WalletProfileStage.Open)) {
                    cardRecords = withContext(Dispatchers.IO) { runCatching { cardRegistry.readAll() }.getOrNull() }
                } else {
                    cardRecords = null
                }
            }
            val keepMountedNonTierA = actionStarted &&
                session.currentLifecycleTier() != LifecycleTier.TIER_A_SEED &&
                state.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)
            if (!sessionActivity || sessionContentReady(actionStarted, state.page, contentVisible, state.foreground) || keepMountedNonTierA) {
            SignerApp(state, session, nfcReader, contentVisible, permission, wordList,
                inMultiWindow = inMultiWindow,
                startSession = if (sessionActivity) null else ::launchSession,
                walletProfileState = profileState,
                onWalletProfileAction = ::walletProfileAction,
                startWorkbenchSession = if (sessionActivity) null else { action, network, policy ->
                    launchWorkbenchSession(action, network, policy)
                },
                pendingEnrollment = enrollment,
                cardRecords = cardRecords,
                enrollmentSaving = enrollmentSaving,
                enrollmentSaveError = enrollmentSaveError,
                onSaveEnrollment = ::saveEnrollment,
                onCancelEnrollment = ::clearEnrollment,
                onConfirmImportedEnrollment = { candidate ->
                    if (canAccessWalletProfiles() && resumed && hasWindowFocus() && pendingEnrollment == null &&
                        walletProfiles?.state?.value?.stage in setOf(WalletProfileStage.Disabled, WalletProfileStage.Open) &&
                        candidate.validate(candidate.account.network)) acceptEnrollment(candidate)
                },
                profileEditBusy = profileEditBusy,
                profileEditError = profileEditError,
                keycardRegistry = if (::cardRegistry.isInitialized) cardRegistry else null,
                onSignProfile = { profile -> launchSavedWallet(profile) },
                onSignProfileWithPsbt = { profile, psbt -> launchSavedWallet(profile, psbt) },
                onStartTemporaryPsbt = { action, network, psbt ->
                    launchWorkbenchSession(action, network, null, null, initialPsbt = psbt)
                },
                onStartCardBackupRecovery = { text ->
                    launchWorkbenchSession(SessionAction.CARD_BACKUP_RECOVERY, session.state.value.homeNetwork, null, null, cardBackupText = text)
                },
                onStartBlankCardInit = { network ->
                    launchWorkbenchSession(SessionAction.ADD_CARD_INIT, network, null)
                },
                onRenameProfile = { id, name -> editWalletProfile(id) { it.rename(id, name) } },
                onDeleteProfile = { id -> editWalletProfile(id) { it.delete(id) } },
                onReplacePolicy = { id, descriptor -> editWalletProfile(id) { it.updateMultisigDescriptor(id, descriptor) } },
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
                requestCamera = { if (session.prepareExternalUi()) cameraRequest.launch(Manifest.permission.CAMERA) },
                openSettings = {
                    if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
                openSystemSettings = { if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_SETTINGS)) },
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
                completeGuide = {
                    if (contentVisible && permission.granted && state.connectivity.offline && state.page == HostPage.CAMERA_CHECK) {
                        session.completeGuide()
                        preferences.edit { putBoolean("deployment_camera_checked", true) }
                    }
                })
            }
        }
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        if (::session.isInitialized) refreshForeground()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::session.isInitialized) return
        if (hasFocus) {
            if (sessionActivity) sessionFocused = true
            refreshForeground()
        } else {
            contentVisible = false
            nfcReader.onBackground()
            if (walletCredential == null) revokeWalletAccess()
            if (deviceAuthInFlight && session.canHostDeviceAuthentication()) return
            val terminateSession = sessionActivity && sessionFocused &&
                session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED
            if (terminateSession) sessionInterrupted = true
            session.pauseDisplay()
            if (terminateSession) session.endSession()
        }
    }
    private fun refreshForeground() {
        inMultiWindow = isInMultiWindowMode
        permission = permission.copy(granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        session.updateCameraPermission(permission.granted)
        val connectivity = readConnectivity()
        val hardViolation = !connectivity.offline || isInMultiWindowMode
        if (hardViolation) revokeWalletAccess(relock = true)
        session.updateConnectivity(connectivity)
        if (session.state.value.page == HostPage.ENDED) {
            cancelPendingDeviceAuth()
            contentVisible = false
            nfcReader.onBackground()
            return
        }
        val unlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (resumed && hasWindowFocus() && unlocked && interactive && !isInMultiWindowMode) {
            session.foreground()
            if (sessionActivity && !actionStarted) startSessionAction()
            if (session.state.value.page == HostPage.ENDED) return
            contentVisible = true
            deliverWalletCredential()
            // Focus can return without onResume (notification shade, quick settings); the reader must leave background too.
            nfcReader.onForeground()
        } else {
            contentVisible = false
            nfcReader.onBackground()
            if (hardViolation || walletCredential == null) {
                revokeWalletAccess(relock = hardViolation)
            }
            if (!hardViolation && unlocked && interactive && deviceAuthInFlight && session.canHostDeviceAuthentication()) {
                return
            }
            cancelPendingDeviceAuth()
            val terminateSession = sessionActivity && sessionFocused &&
                (hardViolation || session.currentLifecycleTier() == LifecycleTier.TIER_A_SEED)
            if (terminateSession) sessionInterrupted = true
            session.background()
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
            if (walletCredential == null) revokeWalletAccess()
            if (deviceAuthInFlight && session.canHostDeviceAuthentication()) {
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
        if (::session.isInitialized && !(deviceAuthInFlight && session.canHostDeviceAuthentication())) {
            session.background()
        }
        super.onStop()
    }
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        inMultiWindow = isInMultiWindowMode
        if (isInMultiWindowMode) cancelPendingDeviceAuth()
        if (isInMultiWindowMode) revokeWalletAccess(relock = true)
        if (::session.isInitialized) refreshForeground()
    }
    override fun onDestroy() {
        cancelPendingDeviceAuth()
        revokeWalletAccess()
        if (!::session.isInitialized) { super.onDestroy(); return }
        session.background()
        if (sessionActivity) session.endSession() else handoff?.revoke()
        parentDeath?.let { death -> runCatching { parentHandoff?.unlinkToDeath(death, 0) } }
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(screenOff)
        unregisterReceiver(nfcStateChanged)
        contentResolver.unregisterContentObserver(connectivityChanged)
        nfcReader.destroy()
        super.onDestroy()
    }
}
