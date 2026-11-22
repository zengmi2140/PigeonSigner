package org.oms.signer.session

import android.os.Process
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.MultisigPreview
import org.oms.signer.qr.isMultisig
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.WordPrefix
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardModelInfo
import org.oms.signer.bindings.CardReadiness
import org.oms.signer.bindings.CrossFamilyCardProbe
import org.oms.signer.bindings.KeycardCardState
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.bindings.identifyCardForManagement
import org.oms.signer.bindings.CardSessionIdentity
import org.oms.signer.bindings.CardTapAuthorization
import org.oms.signer.bindings.KeycardIdentityProbe
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.bindings.parseKeycardIdentityBackup
import org.oms.signer.bindings.parseSatochipIdentityBackup
import org.oms.signer.bindings.satochipIdentityBackup
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.bindings.Transaction
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.SignSnapshot
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.TransactionObserver
import org.oms.signer.bindings.PendingCardPin

/** Only list models with a wired reset flow. A new model must make an explicit choice. */
internal fun supportsCardFactoryReset(model: CardModel?): Boolean = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16, CardModel.KEYCARD4, null -> true
}

/** This is the existing PIN-first screen, not a general card authentication flow. */
internal fun supportsPinFirstTap(model: CardModel, info: CardModelInfo = cardModelInfo(model)): Boolean = info.pinBeforeIdentity

/** Entry actions that need the Satochip protocol version before a session starts. */
enum class CardEntryAction { SIGN, INIT, RESET }

/** Three-tier foreground lifecycle classification (docs/02 section 4). */
enum class LifecycleTier { TIER_A_SEED, TIER_B_CARD_PIN, TIER_C_PUBLIC }

/**
 * Read-only identification before the Satochip version is known. A result only selects the protocol
 * rule set; authorization still re-checks the profile before sending a PIN.
 */
data class CardIdentifyView(
    val action: CardEntryAction,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val identified: CardModel? = null,
    val notice: String? = null,
)

/** Shown on the signing tap page when a blank / uninitialized card is detected. */
data class BlankCardGuide(
    val model: CardModel,
    val satochipState: CardInitCardState? = null,
    val keycardState: KeycardCardState? = null,
    val keycardPendingReset: Boolean = false,
)

// These are navigation states; Rust remains the authority for seed and wallet validity.
enum class HostPage { GUIDE, CAMERA_CHECK, HOME, CARD_IDENTIFY, CARD_VERSION, CARD_ACTIONS, KEYCARD_REGISTRY, KEYCARD_DETAIL, KEYCARD_MANAGE, KEYCARD_BACKUP, KEYCARD_SCAN, KEYCARD_RECOVERY, KEYCARD_SETUP, KEYCARD_CREDENTIALS, CARD_PIN_MANAGE, CARD_FIRST_TAP, CARD_REAUTHORIZE, CARD_FINGERPRINT, CARD_INIT, CARD_RESET, IMPORT, SEED_SCAN, PSBT_SCAN, POLICY_SCAN, POLICY_REVIEW, REVIEW, ADDRESS_DETAIL, REJECTED, SIGNING, INTERRUPTED, SIGNED_QR, ACCOUNT_QR, ADDRESS, ADDRESS_SCAN, ADDRESS_RESULT, WORDS, PASSPHRASE_CHOICE, PASSPHRASE, FINGERPRINT, ACCOUNT, WALLET, ENDED, PROFILE_VERIFY }
internal fun sessionContentReady(started: Boolean, page: HostPage, visible: Boolean, foreground: Boolean): Boolean =
    started && visible && foreground && page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)
data class AccountSelection(val returnPage: HostPage, val types: List<AccountType>, val fixedAccount: UInt? = null)
data class RejectionView(val code: String, val reason: String)
/** System settings snapshot; it cannot prove the radios are physically off (docs/02 section 3). */
data class Connectivity(
    val airplane: Boolean,
    val wifi: Boolean,
    val bluetooth: Boolean,
    val deviceSecure: Boolean = true,
) {
    val radiosOffline: Boolean get() = airplane && !wifi && !bluetooth
    val offline: Boolean get() = radiosOffline && deviceSecure
}
/** Public scan text plus the core lookup outcome; `invalid` means the text is not an address. */
data class AddressLookupView(val scanned: String, val match: AddressMatch?, val invalid: Boolean)
private data class PendingCardSigning(
    val sessionId: ULong,
    val transactionId: ULong,
    val resume: Boolean,
    val returnPage: HostPage,
)
private class CardTapResult(
    val candidate: WalletSession?,
    val snapshot: WalletSnapshot?,
    val identity: CardSessionIdentity?,
    val identityKey: String?,
    val fingerprint: String?,
    val failure: Exception?,
    val reference: CardWalletReference? = null,
) {
    fun close() {
        candidate?.close()
        identity?.close()
    }
}

data class CardWalletReference(
    val path: String,
    val xpub: String,
    val firstReceiveAddress: String?,
    val unknownIdentity: Boolean = true,
)

private val DEFAULT_HOME_NETWORK = AppNetwork.SIGNET

data class HostState(
    val page: HostPage,
    val homeNetwork: AppNetwork = DEFAULT_HOME_NETWORK,
    val enrollingWallet: Boolean = false,
    val temporaryCard: Boolean = false,
    val savedProfile: Boolean = false,
    val seedOnDemandSigning: Boolean = false,
    val enrollmentAccount: org.oms.signer.bindings.PublicWalletAccount? = null,
    val strictFeeVerification: Boolean = false,
    val busy: Boolean = false,
    val foreground: Boolean = true,
    val visibilityGeneration: Long = 0,
    val wordCount: Int = 0,
    val fingerprint: String? = null,
    val wallet: WalletSnapshot? = null,
    val error: HostError? = null,
    val timedOut: Boolean = false,
    val externalConnection: Boolean = false,
    val connectivity: Connectivity = Connectivity(airplane = true, wifi = false, bluetooth = false),
    val endConfirmation: Boolean = false,
    val editingAccount: Boolean = false,
    val accountSelection: AccountSelection? = null,
    val targetWords: Int = 12,
    /** Public position being corrected; the word itself stays in Rust and the display buffer. */
    val editingWord: Int? = null,
    /** A word-count switch waiting for the user to confirm discarding the entered words. */
    val pendingWordTarget: Int? = null,
    val wordsRejected: Boolean = false,
    val prefixLength: Int = 0,
    val inputRevision: Long = 0,
    val passphraseLength: Int = 0,
    val passphraseRevision: ULong = 0uL,
    val passphraseReviewing: Boolean = false,
    val unicodeDigits: Int = 0,
    val passphraseUsed: Boolean = false,
    val receiveAddress: String? = null,
    val multisigPreview: MultisigPreview? = null,
    val accountExport: AccountExportView? = null,
    val addressChain: AddressChain = AddressChain.RECEIVE,
    val addressPage: Int = 0,
    val addressRows: List<String> = emptyList(),
    val addressQr: UInt? = null,
    val addressLookup: AddressLookupView? = null,
    val cardIdentityKey: String? = null,
    val cardFingerprintPreview: String? = null,
    val cardWalletReference: CardWalletReference? = null,
    val cardTargetAccount: UInt? = null,
    val cardMode: Boolean = false,
    val cardAutoDetect: Boolean = false,
    val cardBlankGuide: BlankCardGuide? = null,
    val cardProbeFailed: Boolean = false,
    val cardMessage: String? = null,
    val cardWaitingForTap: Boolean = false,
    /** Public flag mirrored from Rust: a session PIN is held, so later taps need no PIN entry. */
    val cardSessionPin: Boolean = false,
    val cardPinRevision: Int = 0,
    val cardAttemptToken: Long = 0,
    val keycardIdentityStatus: KeycardIdentityStatus? = null,
    val satochipIdentityStatus: SatochipIdentityStatus? = null,
    val satochipFirstUseFallback: Boolean = false,
    val canRegisterCardOnFingerprint: Boolean = false,
    val cardRegisteredNotice: Boolean = false,
    val keycardVerifiedKey: String? = null,
    val keycardMatchedRecord: KeycardRecord? = null,
    val keycardPinAllowed: Boolean = false,
    val keycardCanAcceptRisk: Boolean = false,
    val keycardRecords: List<KeycardRecord> = emptyList(),
    val keycardSelected: KeycardRecord? = null,
    val keycardRecoveryLabel: String = "",
    val keycardBackupText: String? = null,
    val keycardRegistryError: String? = null,
    val keycardRegistryDamaged: Boolean = false,
    val keycardResetConfirmation: Boolean = false,
    val keycardRecovering: Boolean = false,
    /** Identity-management verification: one probe, no confirmation, no PIN. */
    val keycardVerifyOnly: Boolean = false,
    /** The reset entry opens the read-only identification with only the reset branch. */
    val keycardResetIntent: Boolean = false,
    val keycardSetup: KeycardSetupView? = null,
    val keycardManage: KeycardManageView? = null,
    val keycardCredentials: KeycardCredentialView? = null,
    val cardPinManage: CardPinManageView? = null,
    val unverifiedMultisigScan: Boolean = false,
    val scanRevision: Long = 0,
    val scanError: String? = null,
    val scanPercent: Int = 0,
    val scanCameraRunning: Boolean = false,
    val receivedPsbtBytes: Int = 0,
    val review: ReviewSnapshot? = null,
    val rejection: RejectionView? = null,
    val reviewConfirmed: Boolean = false,
    val detailAddress: String? = null,
    val signProgress: SignProgress? = null,
    val signReason: String? = null,
    val signedPsbt: ByteArray? = null,
    /** Card initialization progress; public values only (CardInitView). */
    val cardInit: CardInitView? = null,
    val cardReset: CardResetView? = null,
    val cardIdentify: CardIdentifyView? = null,
    /** The entry process hands a chosen action to the session process instead of starting it locally. */
    val pendingSessionLaunch: CardEntryAction? = null,
    val cardManagementMenu: Boolean = false,
    val cardInitFinished: Boolean = false,
    val startupRiskAcknowledged: Boolean = false,
    val startupRiskSavePending: Boolean = false,
    val startupRiskSaveFailed: Boolean = false,
)

/** Main-thread owner. No SavedStateHandle, Activity reference or persistent wallet state. */
class SessionController(
    guideComplete: Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val exitProcess: () -> Unit = { Process.killProcess(Process.myPid()) },
    private val onSessionClosed: (Boolean, CardModel?, Boolean) -> Unit = { _, _, _ -> },
    private val onSessionClosing: () -> Unit = {},
    startupNoticeRevision: Int = 0,
    private val onAccountRestartRequired: () -> Unit = {},
    private val keycardRegistry: KeycardRegistry? = null,
    private val keycardSetupJournal: KeycardSetupJournal? = null,
    private val keycardPendingReset: KeycardPendingResetStore? = null,
    private val deviceAuthenticator: DeviceAuthenticator = AlwaysAllowDeviceAuthenticator,
    private val secretsAllowed: Boolean = true,
    initialStrictFeeVerification: Boolean = false,
) : ViewModel() {
    private val ownerThread = Thread.currentThread()
    // Kept alive through native cleanup; ViewModel clearing must not cancel an in-flight JNI return.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(HostState(if (guideComplete) HostPage.HOME else HostPage.GUIDE,
        strictFeeVerification = initialStrictFeeVerification,
        startupRiskAcknowledged = startupNoticeConfirmed(startupNoticeRevision)))
    val state = mutableState.asStateFlow()
    private val cameraDrains=mutableListOf<java.util.concurrent.CompletableFuture<Unit>>()
    @Volatile private var transaction: Transaction? = null
    private var entry: SeedEntry? = null
    @Volatile private var wallet: WalletSession? = null
    private var fingerprint: ByteArray? = null // Public identifier, never seed material.
    private var nativeSessionStarted = false
        set(value) {
            check(!value || secretsAllowed) { "Secret sessions require the session process" }
            field = value
        }
    private var enrollmentPolicy: org.oms.signer.bindings.ImportedMultisigView? = null
    @Volatile private var selectedProfile: WalletEnrollmentResult? = null
    private var selectedAccountNumber: UInt = 0u
    private var seedEnrollmentSelection: Pair<UInt, AccountType>? = null
    private var confirmedEnrollment: WalletEnrollmentResult? = null
    private var completedEnrollment: WalletEnrollmentResult? = null
    private var enrollmentCredentialTarget: ByteArray? = null

    internal fun takeEnrollmentResult(): WalletEnrollmentResult? =
        completedEnrollment.also { completedEnrollment = null }

    internal fun configureEnrollment(enroll: Boolean, temporary: Boolean, policy: String?) {
        checkOwner()
        check(!nativeSessionStarted && state.value.page == HostPage.HOME)
        enrollmentPolicy = policy?.let {
            org.oms.signer.bindings.inspectMultisig(state.value.homeNetwork, it, byteArrayOf())
        }
        update { it.copy(enrollingWallet = enroll, temporaryCard = temporary) }
    }

    internal fun hasImportedEnrollmentPolicy(): Boolean = enrollmentPolicy != null

    internal fun configureSelectedProfile(profile: WalletEnrollmentResult) {
        checkOwner()
        check(!nativeSessionStarted && state.value.page == HostPage.HOME && profile.validate(state.value.homeNetwork))
        selectedAccountNumber = org.oms.signer.bindings.PublicWallet.restore(profile.account).use { it.exportAccount().account }
        selectedProfile = profile
        update { it.copy(savedProfile = true) }
    }

    internal fun configureInitialPsbt(bytes: ByteArray?) {
        checkOwner()
        pendingInitialPsbt = bytes?.takeIf { it.isNotEmpty() }?.copyOf()
    }

    private fun consumePendingInitialPsbt(): Boolean {
        val initial = pendingInitialPsbt ?: return false
        pendingInitialPsbt = null
        importTransaction(initial)
        return true
    }

    /** Opens a previously saved bound-card profile offline (zero card tap, zero PIN) straight to PSBT scan. */
    fun openSavedCardProfile() {
        checkOwner()
        val profile = selectedProfile ?: return
        val binding = profile.binding as? WalletSignerBinding.BoundCard ?: return
        val current = state.value
        if (!available() || !cameraPermissionGranted || !current.connectivity.offline ||
            wallet != null || current.page != HostPage.HOME) return
        cardModel = binding.cardModel
        cardVersionResolved = true
        if (binding.cardModel == CardModel.KEYCARD4 && !keycardResetResolved()) return
        val registry = keycardRegistry
        if (registry == null || runCatching { registry.readAll() }.isFailure) {
            update { it.copy(page = HostPage.CARD_ACTIONS) }
            showKeycardRegistry()
            return
        }
        if (!freezeNetwork()) return
        nativeSessionStarted = true
        submit(work = {
            val matched = registry.readAll().any {
                it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
            }
            if (!matched) throw SessionException.InvalidCardIdentity()
            val keyBytes = hexToBytesOrNull(binding.cardIdentityPublicKeyHex)
                ?: throw SessionException.InvalidCardIdentity()
            val opened = try {
                WalletSession.openCardProfile(profile.account, binding.cardModel, keyBytes)
            } finally {
                keyBytes.fill(0)
            }
            try {
                val snapshot = opened.snapshot()
                val address = if (snapshot.descriptor.isEmpty()) null else opened.address(AddressChain.RECEIVE, 0u)
                Triple(opened, snapshot, address)
            } catch (failure: Exception) {
                opened.close()
                throw failure
            }
        }) { (opened, snapshot, address) ->
            if (!checkWalletNetwork(snapshot)) {
                opened.close()
                return@submit
            }
            val hasInitialPsbt = pendingInitialPsbt != null
            wallet = opened
            update { it.copy(
                page = if (hasInitialPsbt) HostPage.WALLET else HostPage.PSBT_SCAN,
                wallet = snapshot,
                fingerprint = fingerprintHex(snapshot.fingerprint),
                receiveAddress = address,
                cardMode = true,
                cardSessionPin = false,
                savedProfile = true,
                cardIdentityKey = binding.cardIdentityPublicKeyHex.lowercase(),
                cardFingerprintPreview = null,
                cardWalletReference = null,
                cardWaitingForTap = false,
                scanError = null,
                scanPercent = 0,
                receivedPsbtBytes = 0,
                scanRevision = it.scanRevision + 1,
                error = null,
            ) }
            consumePendingInitialPsbt()
        }
    }

    /** Opens a previously saved SeedOnDemand profile offline (zero mnemonic/seed) straight to PSBT scan. */
    fun openSavedSeedProfile() {
        checkOwner()
        val profile = selectedProfile ?: return
        if (profile.binding != WalletSignerBinding.SeedOnDemand) return
        val current = state.value
        if (!available() || !cameraPermissionGranted || !current.connectivity.offline ||
            wallet != null || current.page != HostPage.HOME) return
        if (!freezeNetwork()) return
        nativeSessionStarted = true
        submit(work = {
            val opened = WalletSession.openSeedProfile(profile.account)
            try {
                val snapshot = opened.snapshot()
                val address = if (snapshot.descriptor.isEmpty()) null else opened.address(AddressChain.RECEIVE, 0u)
                Triple(opened, snapshot, address)
            } catch (failure: Exception) {
                opened.close()
                throw failure
            }
        }) { (opened, snapshot, address) ->
            if (!checkWalletNetwork(snapshot)) {
                opened.close()
                return@submit
            }
            val hasInitialPsbt = pendingInitialPsbt != null
            wallet = opened
            update { it.copy(
                page = if (hasInitialPsbt) HostPage.WALLET else HostPage.PSBT_SCAN,
                wallet = snapshot,
                fingerprint = fingerprintHex(snapshot.fingerprint),
                receiveAddress = address,
                cardMode = false,
                savedProfile = true,
                seedOnDemandSigning = false,
                cardIdentityKey = null,
                scanError = null,
                scanPercent = 0,
                receivedPsbtBytes = 0,
                scanRevision = it.scanRevision + 1,
                error = null,
            ) }
            consumePendingInitialPsbt()
        }
    }

    internal fun beginSeedEnrollment() {
        if (enrollmentPolicy != null) {
            seedEnrollmentSelection = requireNotNull(enrollmentPolicy).accountNumber to AccountType.P2WSH
            beginImport()
        } else {
            showAccountSelection(HostPage.IMPORT, SEED_ACCOUNT_TYPES)
        }
    }

    private fun publishEnrollmentAccount(current: WalletSession): org.oms.signer.bindings.PublicWalletAccount? =
        if (state.value.enrollingWallet) {
            val snapshot = current.snapshot()
            if (snapshot.accountType.isMultisig && snapshot.descriptor.isEmpty()) null
            else current.confirmedProfileAccount()
        } else null

    fun saveWalletEnrollment() {
        checkOwner()
        val current = state.value
        if (!available() || !current.enrollingWallet || current.page != HostPage.WALLET) return
        val account = current.enrollmentAccount ?: return
        val binding = if (current.cardMode) WalletSignerBinding.BoundCard(
            current.cardIdentityKey ?: return, cardModel,
        ) else WalletSignerBinding.SeedOnDemand
        if (account.network != sessionNetwork) return
        confirmedEnrollment = WalletEnrollmentResult(account, binding)
        endSession()
    }

    fun keepWalletTemporary() {
        checkOwner()
        if (!available() || !state.value.enrollingWallet || state.value.page != HostPage.WALLET) return
        enrollmentPolicy = null
        update { it.copy(enrollingWallet = false, temporaryCard = it.cardMode, enrollmentAccount = null) }
    }

    private fun previewImportedEnrollmentPolicy() {
        val policy = enrollmentPolicy ?: return
        if (state.value.page != HostPage.WALLET) return
        showMultisigScanner()
        previewMultisig(policy.descriptor)
    }

    private var sessionNetwork: AppNetwork? = null
    private var pendingInitialPsbt: ByteArray? = null
    private var cameraPermissionGranted = true
    private var generation = 0L
    private var closing = false
    private var prefix: WordPrefix? = null
    private var shownWords: EnteredWords? = null
    private var typedPassphrase: SecretPassphrase? = null
    private var pendingCardPin: PendingCardPin? = null // Opaque Rust owner; no PIN bytes are retained here.
    private val cardAttemptGate = CardAttemptGate()
    private var keycardExpectedIdentity: ByteArray? = null
    private var keycardRecoveryKey: ByteArray? = null
    private var keycardRecoveryPendingLabel: String? = null
    private var keycardProbe: KeycardIdentityProbe? = null
    private var satochipProbe: SatochipIdentityProbe? = null
    private var satochipExpectedModel: CardModel? = null
    private var keycardChannel: CardChannel? = null
    private var keycardUnknownMode = false
    private var keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
    private var cardBackupReturnToSign = false
    /** The signing entry matches the probe against the registry; manage uses the just-read key. */
    private var keycardMatchRegistry = false
    private var keycardVerifyOnly = false
    private var keycardVerifyReturn = HostPage.CARD_ACTIONS
    private var pendingInitWords: List<String> = emptyList()
    private var manualFallbackAction: CardEntryAction? = null
    private var activeKeycardSetup: KeycardSetupFlow? = null
    private var activeKeycardCredentials: KeycardCredentialsFlow? = null
    private var activeCardPinManage: CardPinManageFlow? = null
    private var cardIdentity: CardSessionIdentity? = null // Locked on this session's first tap.
    private var cardCandidate: CardTapResult? = null
    private var cardSetupAccount = 0u
    private var cardSetupType = AccountType.P2WPKH
    /** Placeholder until [cardVersionResolved]; Rust re-checks the profile before sending a PIN. */
    private var cardModel = CardModel.SATOCHIP_V0_12
    /** True once the Satochip protocol version was identified read-only, chosen manually, or handed back. */
    private var cardVersionResolved = false
    private var cardInitTrusted: ByteArray = ByteArray(0)
    /** Identity of the Keycard whose reset was started; only its public key is persisted. */
    private var pendingResetIdentity: ByteArray? = null
    private var initializationReturnRequested = false
    /** Set when the user finished a successful initialization and returned to the card actions. */
    private var initializationFinished = false
    private var resetReturnPending = false
    private var accountCancelPending = false
    private var pendingCardAccount: UInt? = null
    private var pendingCardAccountType: AccountType? = null
    private var pendingCardSigning: PendingCardSigning? = null
    private var cardReturnPage: HostPage? = null
    private val secretCleanups = mutableSetOf<() -> Unit>()
    private val cardInitHost: CardInitHost = object : CardInitHost {
        override fun checkOwner() = this@SessionController.checkOwner()
        override fun available() = this@SessionController.available() && state.value.page == HostPage.CARD_INIT
        override fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit) {
            val started = generation
            update { it.copy(busy = true, error = null) }
            scope.launch {
                val result = try {
                    Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                if (!closing && generation == started) {
                    update { it.copy(busy = false) }
                    done(result)
                } else {
                    result.onSuccess { runCatching { discard(it) } }
                }
            }
        }
        override fun publish(view: CardInitView) { if (!closing) update { it.copy(cardInit = view) } }
        override fun resolveCardModel(model: CardModel) {
            this@SessionController.cardModel = model
            this@SessionController.cardVersionResolved = true
        }
        override fun authenticateDevice(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
            authenticateRegistryWrite(title, description, onResult)
        override fun leave() = endCardInitialization()
        override fun end() = endSession()
    }
    /** Card initialization; Rust owns every secret, this flow only navigates. */
    private var activeCardInit: CardInitFlow? = null
    val cardInit: CardInitFlow get() = requireNotNull(activeCardInit)

    fun cancelCardInit() {
        checkOwner()
        if (state.value.page != HostPage.CARD_INIT) return
        if (state.value.cardInit?.stage == CardInitStage.RESULT) finishCardInit()
        else endCardInitialization()
    }

    private fun endCardInitialization() {
        if (state.value.page != HostPage.CARD_INIT || closing) return
        endSession()
    }

    fun saveStartupRisk(write: () -> Boolean) {
        if (!beginStartupRiskSave()) return
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching(write).getOrDefault(false) }
            finishStartupRiskSave(saved)
        }
    }

    fun beginStartupRiskSave(): Boolean {
        if (closing || state.value.startupRiskSavePending || state.value.startupRiskAcknowledged) return false
        update { it.copy(startupRiskSavePending = true, startupRiskSaveFailed = false) }
        return true
    }

    fun finishStartupRiskSave(saved: Boolean) {
        if (!closing) update { it.copy(startupRiskAcknowledged = saved, startupRiskSavePending = false,
            startupRiskSaveFailed = !saved) }
    }

    fun restoreCardActions(model: CardModel? = null, identified: Boolean = true) {
        checkOwner()
        if (closing || nativeSessionStarted || !state.value.connectivity.offline || !state.value.startupRiskAcknowledged) return
        if (model != null) {
            cardModel = model
            cardVersionResolved = identified || model == CardModel.KEYCARD4
        } else {
            cardVersionResolved = false
        }
        update { it.copy(page = HostPage.CARD_ACTIONS, cardManagementMenu = true, cardIdentify = null, pendingSessionLaunch = null) }
    }

    /**
     * Card tools and completed card initialization return to [HostPage.CARD_ACTIONS]; signing or
     * seed sessions without a card-tools context return to [HostPage.HOME].
     */
    fun returnFromSession(model: CardModel?, initializationFinished: Boolean = false, cardFlow: Boolean = false) {
        checkOwner()
        if (closing || nativeSessionStarted) return
        if (model != null) {
            cardModel = model
            cardVersionResolved = true
        }
        val target = if (model != null || cardFlow) HostPage.CARD_ACTIONS else HostPage.HOME
        update { it.copy(page = target,
            cardManagementMenu = target == HostPage.CARD_ACTIONS,
            cardInitFinished = initializationFinished, error = null, cardIdentify = null, pendingSessionLaunch = null) }
    }

    fun endAtCardActions() {
        checkOwner()
        if (closing || state.value.page != HostPage.CARD_ACTIONS) return
        initializationReturnRequested = true
        endSession()
    }

    fun finishCardInit() {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_INIT || !current.connectivity.offline) return
        val flow = activeCardInit ?: return
        if (flow.current.stage != CardInitStage.RESULT ||
            flow.current.outcome != org.oms.signer.bindings.CardInitOutcome.READBACK_MATCHED) return
        if (current.enrollingWallet) {
            val account = flow.current.account ?: return
            val identity = if (cardModel == CardModel.KEYCARD4) cardInitTrusted.takeIf { it.size == 33 }?.let(::authentikeyHex)
                else flow.verifiedSatochipIdentity()
            if (identity == null) {
                update { it.copy(error = HostError.INTERNAL) }
                return
            }
            confirmedEnrollment = WalletEnrollmentResult(
                org.oms.signer.bindings.PublicWalletAccount(
                    account.network, AccountType.P2WPKH, account.path, fingerprintHex(account.masterFingerprint).uppercase(java.util.Locale.ROOT),
                    account.accountXpub, null,
                ),
                WalletSignerBinding.BoundCard(identity, cardModel),
                initializedCard = true,
            )
        }
        initializationReturnRequested = true
        initializationFinished = true
        endSession()
    }

    fun dismissCardInitFinished() {
        checkOwner()
        update { it.copy(cardInitFinished = false) }
    }

    fun selectHomeNetwork(network: AppNetwork) {
        checkOwner()
        if (available() && state.value.page == HostPage.HOME && sessionNetwork == null && !nativeSessionStarted) {
            update { it.copy(homeNetwork = network) }
        }
    }

    fun selectStrictFeeVerification(strict: Boolean) {
        checkOwner()
        if (available() && state.value.page == HostPage.HOME && sessionNetwork == null && !nativeSessionStarted) {
            update { it.copy(strictFeeVerification = strict) }
        }
    }

    fun resetHomeNetworkAfterRecreation() {
        checkOwner()
        if (!closing && !nativeSessionStarted && sessionNetwork == null) {
            update { it.copy(homeNetwork = DEFAULT_HOME_NETWORK) }
        }
    }

    /** Card model resolved by auto-detection or manual fallback; the PIN keypad reads its bounds from Rust. */
    val selectedCardModel: CardModel get() = cardModel

    /** Opens the top-level cross-family Card Tools screen (已登记卡片 / 初始化新卡 / 重置卡片). */
    fun showCardTools() {
        checkOwner()
        if (!available() || state.value.page != HostPage.HOME) return
        cardVersionResolved = false
        update { it.copy(page = HostPage.CARD_ACTIONS, cardManagementMenu = true, cardIdentify = null,
            cardInitFinished = false, pendingSessionLaunch = null, error = null) }
    }

    fun backFromCardActions() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_ACTIONS) return
        cardAttemptGate.invalidate()
        manualFallbackAction = null
        update { it.copy(page = HostPage.HOME, cardManagementMenu = false, cardIdentify = null, pendingSessionLaunch = null) }
    }

    /** The manual model page only appears after auto-detection failed; back returns to the failed identify/probe page. */
    fun leaveCardVersions() {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_VERSION) return
        cardAttemptGate.invalidate()
        val target = when {
            current.cardIdentify != null -> HostPage.CARD_IDENTIFY
            current.cardProbeFailed -> HostPage.CARD_FIRST_TAP
            else -> HostPage.CARD_ACTIONS
        }
        update { it.copy(page = target, pendingSessionLaunch = null) }
    }

    /**
     * Starts cross-family read-only identification for card initialization (no pre-tap family selection).
     */
    fun beginAutoCardInit(words: List<String>) {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in cardEntryPages || current.wallet != null ||
            !current.connectivity.offline) return
        pendingInitWords = words
        manualFallbackAction = CardEntryAction.INIT
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_IDENTIFY,
            cardIdentify = CardIdentifyView(action = CardEntryAction.INIT, waitingForTap = true, tapToken = token),
            cardInitFinished = false, error = null) }
    }

    /**
     * Starts cross-family read-only identification for card factory reset (no pre-tap family selection).
     */
    fun beginAutoCardReset() {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in cardEntryPages || current.wallet != null ||
            !current.connectivity.offline) return
        manualFallbackAction = CardEntryAction.RESET
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_IDENTIFY,
            cardIdentify = CardIdentifyView(action = CardEntryAction.RESET, waitingForTap = true, tapToken = token),
            cardInitFinished = false, error = null) }
    }

    /**
     * Direct Satochip action entry when the model was already chosen (e.g. manual fallback or single-family tests).
     */
    fun beginCardAction(action: CardEntryAction, words: List<String>) {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in cardEntryPages || current.wallet != null ||
            !current.connectivity.offline || cardModel == CardModel.KEYCARD4) return
        dispatchCardAction(action, words)
    }

    fun waitForCardIdentify() {
        checkOwner()
        val current = state.value
        val view = current.cardIdentify ?: return
        if (!available() || current.page != HostPage.CARD_IDENTIFY || view.waitingForTap ||
            view.identified != null || !current.connectivity.offline) return
        val token = cardAttemptGate.begin()
        update { it.copy(cardIdentify = view.copy(waitingForTap = true, tapToken = token, notice = null)) }
    }

    /** Read-only cross-family identification: Satochip SELECT/(GET STATUS), else Keycard SELECT+IdentApplet. */
    fun identifyCard(channel: CardChannel, token: Long) {
        checkOwner()
        val current = state.value
        val view = current.cardIdentify
        if (!available() || current.page != HostPage.CARD_IDENTIFY || view == null || !view.waitingForTap ||
            !cardAttemptGate.accepts(token)) {
            channel.close()
            return
        }
        val started = generation
        update { it.copy(busy = true, cardIdentify = view.copy(waitingForTap = false)) }
        scope.launch {
            val result = try {
                Result.success(operations.withLock { withContext(Dispatchers.Default) {
                    CardChannelAdapter(channel).use { identifyCardForManagement(it) }
                } })
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            if (closing || generation != started) return@launch
            if (!cardAttemptGate.accepts(token)) {
                update { it.copy(busy = false) }
                return@launch
            }
            result.onSuccess { info ->
                cardModel = info.model
                cardVersionResolved = true
                manualFallbackAction = null
                update { it.copy(busy = false, cardIdentify = null) }
                routeManagementIdentification(view.action, info)
            }.onFailure { failure ->
                update { it.copy(busy = false, cardIdentify = view.copy(notice = identifyFailureMessage(failure))) }
            }
        }
    }

    private fun routeManagementIdentification(
        action: CardEntryAction,
        info: org.oms.signer.bindings.CardManagementIdentification,
    ) {
        when (info.model) {
            CardModel.KEYCARD4 -> {
                val kcState = info.keycardState
                when (action) {
                    CardEntryAction.SIGN -> beginKeycardSign()
                    CardEntryAction.INIT, CardEntryAction.RESET -> {
                        clearInputBuffers()
                        update { it.copy(page = HostPage.KEYCARD_MANAGE, keycardManage = null,
                            keycardResetIntent = action == CardEntryAction.RESET, error = null) }
                        if (kcState != null) keycardManage.startWithState(kcState) else keycardManage.start()
                    }
                }
            }
            CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> {
                when (action) {
                    CardEntryAction.SIGN -> beginSatochipSign()
                    CardEntryAction.INIT -> {
                        update { it.copy(page = HostPage.CARD_ACTIONS) }
                        beginCardInit(pendingInitWords)
                    }
                    CardEntryAction.RESET -> {
                        update { it.copy(page = HostPage.CARD_ACTIONS) }
                        beginCardReset()
                    }
                }
            }
        }
    }

    /** Failure is the only route to the manual card-model page; the identify/probe view stays for retry. */
    fun showCardVersionFallback() {
        checkOwner()
        if (selectedProfile != null) return
        val current = state.value
        val fromIdentify = current.page == HostPage.CARD_IDENTIFY &&
            current.cardIdentify?.identified == null && current.cardIdentify?.notice != null
        val fromProbe = current.page == HostPage.CARD_FIRST_TAP && current.cardProbeFailed && !current.cardWaitingForTap
        if (!available() || (!fromIdentify && !fromProbe)) return
        if (fromProbe) manualFallbackAction = CardEntryAction.SIGN
        cardAttemptGate.invalidate()
        update { it.copy(page = HostPage.CARD_VERSION) }
    }

    fun chooseCardVersion(model: CardModel, words: List<String> = emptyList()) {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_VERSION) return
        cardModel = model
        cardVersionResolved = true
        val effectiveWords = if (words.isNotEmpty()) words else pendingInitWords
        val action = manualFallbackAction ?: state.value.cardIdentify?.action
        manualFallbackAction = null
        clearCardIdentityFlow()
        nativeSessionStarted = false
        sessionNetwork = null
        update { it.copy(page = HostPage.CARD_ACTIONS, cardIdentify = null, cardAutoDetect = false,
            cardBlankGuide = null, cardProbeFailed = false, cardMessage = null, error = null) }
        when (action) {
            CardEntryAction.SIGN -> beginCardSign(explicitModel = model)
            CardEntryAction.INIT -> if (model == CardModel.KEYCARD4) beginKeycardManage() else beginCardInit(effectiveWords)
            CardEntryAction.RESET -> if (model == CardModel.KEYCARD4) beginKeycardReset() else beginCardReset()
            null -> Unit
        }
    }

    fun cancelCardIdentify() {
        checkOwner()
        if (closing || state.value.page != HostPage.CARD_IDENTIFY) return
        cardAttemptGate.invalidate()
        manualFallbackAction = null
        update { it.copy(page = HostPage.CARD_ACTIONS, cardIdentify = null) }
    }

    /** Continues with the chosen action; the entry process hands it to the session process instead. */
    fun continueCardIdentify(): CardEntryAction? {
        checkOwner()
        val current = state.value
        val view = current.cardIdentify ?: return null
        if (current.page != HostPage.CARD_IDENTIFY || view.identified == null || current.busy) return null
        if (!secretsAllowed) {
            update { it.copy(pendingSessionLaunch = view.action) }
            return null
        }
        return view.action
    }

    /** Entry-process UI launches the session process for this action; nothing starts here. */
    fun consumePendingSessionLaunch(): CardEntryAction? {
        checkOwner()
        val action = state.value.pendingSessionLaunch ?: return null
        update { it.copy(pendingSessionLaunch = null) }
        return action
    }

    private fun dispatchCardAction(action: CardEntryAction, words: List<String>) {
        if (!secretsAllowed) {
            update { it.copy(pendingSessionLaunch = action) }
            return
        }
        when (action) {
            CardEntryAction.SIGN -> beginSatochipSign()
            CardEntryAction.INIT -> beginCardInit(words)
            CardEntryAction.RESET -> beginCardReset()
        }
    }

    private fun identifyFailureMessage(failure: Throwable): String = when (failure) {
        is SessionException.CardAppletUnavailable ->
            "没有检测到兼容的 Satochip 或 Keycard 芯片应用。连接已关闭，尚未发送 PIN 码。"
        is Exception -> hostErrorMessage(hostErrorFor(failure, cardContext = true), cardModel)
        else -> hostErrorMessage(HostError.INTERNAL, cardModel)
    }

    fun showKeycardRegistry() {
        checkOwner()
        if (!available() || state.value.page !in setOf(
                HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_RECOVERY,
                HostPage.KEYCARD_REGISTRY)) return
        cardBackupReturnToSign = false
        keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
        val records = try { requireNotNull(keycardRegistry).readAll() } catch (_: Exception) {
            update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecords = emptyList(),
                keycardSelected = null, keycardBackupText = null,
                keycardRegistryDamaged = true, keycardResetConfirmation = false,
                keycardRegistryError = "无法读取卡片登记库，记录可能损坏或不可访问。请检查设备存储后重试。") }
            return
        }
        update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecords = records,
            keycardSelected = null, keycardBackupText = null, keycardRegistryError = null,
            keycardRegistryDamaged = false, keycardResetConfirmation = false) }
    }

    fun backFromKeycardRegistry() = navigate(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY)

    fun requestKeycardRegistryReset() {
        checkOwner()
        if (available() && state.value.page == HostPage.KEYCARD_REGISTRY && state.value.keycardRegistryDamaged)
            update { it.copy(keycardResetConfirmation = true) }
    }

    fun cancelKeycardRegistryReset() {
        checkOwner()
        update { it.copy(keycardResetConfirmation = false) }
    }

    fun confirmKeycardRegistryReset() {
        checkOwner()
        if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY ||
            !state.value.keycardRegistryDamaged || !state.value.keycardResetConfirmation) return
        authenticateRegistryWrite(
            title = "重建卡片登记库",
            description = "验证设备锁屏凭据后清除全部记录并重建登记库。",
        ) { authResult ->
            if (state.value.page != HostPage.KEYCARD_REGISTRY || !state.value.keycardRegistryDamaged) return@authenticateRegistryWrite
            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                update { it.copy(keycardResetConfirmation = false,
                    keycardRegistryError = deviceAuthFailureMessage(authResult, "尚未重建登记库。")) }
                return@authenticateRegistryWrite
            }
            try {
                requireNotNull(keycardRegistry).reset()
                showKeycardRegistry()
            } catch (_: Exception) {
                update { it.copy(keycardResetConfirmation = false,
                    keycardRegistryError = "无法重建登记库，请检查设备存储后重试。") }
            }
        }
    }

    fun nextDefaultCardLabel(model: CardModel): String =
        keycardRegistry?.nextDefaultLabel(model) ?: "${defaultCardPrefix(model)} #1"

    /**
     * Device credential verification may only pause focus checks on registry-management or
     * registration-confirmation screens that hold no mnemonic or seed material.
     */
    fun canHostDeviceAuthentication(): Boolean {
        if (closing) return false
        val current = state.value
        return when (current.page) {
            HostPage.KEYCARD_REGISTRY, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_RECOVERY -> true
            HostPage.CARD_FIRST_TAP -> current.keycardRecovering
            HostPage.CARD_FINGERPRINT -> current.canRegisterCardOnFingerprint && !current.cardMode
            HostPage.KEYCARD_SETUP -> current.keycardSetup?.stage == KeycardSetupStage.REVIEW
            HostPage.CARD_INIT -> current.cardInit?.stage == CardInitStage.SETUP_DONE
            else -> false
        }
    }

    private fun authenticateRegistryWrite(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        checkOwner()
        if (closing || !state.value.connectivity.deviceSecure || !canHostDeviceAuthentication()) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val started = generation
        deviceAuthenticator.authenticate(title, description) { result ->
            checkOwner()
            if (closing || generation != started) return@authenticate
            onResult(result)
        }
    }

    private fun deviceAuthFailureMessage(result: DeviceAuthResult, suffix: String): String =
        if (result == DeviceAuthResult.UNAVAILABLE) "设备未设置安全锁屏，$suffix"
        else "未通过设备锁屏凭据认证，$suffix"

    fun showKeycardDetail(key: ByteArray, model: CardModel? = null) {
        checkOwner()
        if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY || state.value.keycardRegistryError != null) return
        try {
            val all = requireNotNull(keycardRegistry).readAll()
            val record = all.single { it.key.contentEquals(key) && (model == null || it.model == model) }
            update { it.copy(page = HostPage.KEYCARD_DETAIL, keycardSelected = record, keycardRegistryError = null) }
        } catch (_: Exception) { showKeycardRegistry() }
    }

    fun showKeycardBackup() {
        checkOwner()
        val selected = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
        try {
            val record = requireNotNull(keycardRegistry).readAll().single {
                it.key.contentEquals(selected.key) && it.model == selected.model
            }
            val text = if (record.model == CardModel.KEYCARD4) {
                keycardIdentityBackup(record.key)
            } else {
                satochipIdentityBackup(record.model, record.key)
            }
            update { it.copy(page = HostPage.KEYCARD_BACKUP, keycardBackupText = text) }
        } catch (_: Exception) { showKeycardRegistry() }
    }

    fun renameKeycardRecord(newLabel: String) {
        checkOwner()
        val selected = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
        val normalized = normalizeCardLabel(newLabel) ?: run {
            update { it.copy(keycardRegistryError = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。") }
            return
        }
        authenticateRegistryWrite(
            title = "修改卡片名称",
            description = "验证设备锁屏凭据后更新已登记卡片名称。",
        ) { authResult ->
            if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.keycardSelected?.keyHex != selected.keyHex) {
                return@authenticateRegistryWrite
            }
            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                update { it.copy(keycardRegistryError = deviceAuthFailureMessage(authResult, "尚未修改卡片名称。")) }
                return@authenticateRegistryWrite
            }
            try {
                val registry = requireNotNull(keycardRegistry)
                val updated = registry.rename(selected.key, selected.model, normalized)
                val records = registry.readAll()
                update { it.copy(keycardSelected = updated, keycardRecords = records, keycardRegistryError = null) }
            } catch (_: Exception) {
                update { it.copy(keycardRegistryError = "无法修改卡片名称，请检查设备存储后重试。") }
            }
        }
    }

    fun deleteKeycardRecord() {
        checkOwner()
        val selected = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
        authenticateRegistryWrite(
            title = "删除已登记卡片",
            description = "验证设备锁屏凭据后删除本机卡片记录。",
        ) { authResult ->
            if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.keycardSelected?.keyHex != selected.keyHex) {
                return@authenticateRegistryWrite
            }
            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                update { it.copy(keycardRegistryError = deviceAuthFailureMessage(authResult, "尚未删除本机记录。")) }
                return@authenticateRegistryWrite
            }
            try {
                requireNotNull(keycardRegistry).delete(selected.key, selected.model)
                showKeycardRegistry()
            } catch (_: Exception) {
                update { it.copy(keycardRegistryError = "无法删除登记记录，请检查设备存储后重试。") }
            }
        }
    }

    fun showKeycardBackupScanner() {
        checkOwner()
        if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY || state.value.keycardRegistryError != null ||
            !cameraPermissionGranted || !state.value.connectivity.offline) return
        cardBackupReturnToSign = false
        keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
        update { it.copy(page = HostPage.KEYCARD_SCAN, scanError = null, scanRevision = it.scanRevision + 1) }
    }

    fun beginCardBackupRecovery(text: String) {
        checkOwner()
        if (!available() || state.value.page != HostPage.HOME || wallet != null || !state.value.connectivity.offline) return
        val registry = keycardRegistry
        if (registry == null || runCatching { registry.readAll() }.isFailure) {
            showKeycardRegistry()
            return
        }
        val record = parseIdentityBackupRecord(text)
        if (record == null) {
            update { it.copy(error = HostError.INTERNAL) }
            return
        }
        keycardScanReturnPage = HostPage.HOME
        cardBackupReturnToSign = false
        val defaultLabel = nextDefaultCardLabel(record.model)
        update {
            it.copy(
                page = HostPage.KEYCARD_RECOVERY,
                keycardSelected = record,
                keycardRecoveryLabel = defaultLabel,
                keycardRegistryError = null,
                scanError = null,
                error = null,
            )
        }
    }

    fun scanBackupFromProbe() {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.cardWaitingForTap ||
            keycardVerifyOnly || current.keycardRecovering ||
            !cameraPermissionGranted || !current.connectivity.offline) return
        clearCardIdentityFlow()
        nativeSessionStarted = false
        sessionNetwork = null
        cardBackupReturnToSign = true
        keycardScanReturnPage = HostPage.CARD_FIRST_TAP
        update { it.copy(page = HostPage.KEYCARD_SCAN, scanError = null, scanRevision = it.scanRevision + 1,
            cardAutoDetect = false, cardBlankGuide = null, cardProbeFailed = false,
            satochipIdentityStatus = null, keycardIdentityStatus = null, keycardVerifiedKey = null,
            keycardMatchedRecord = null, keycardCanAcceptRisk = false, cardMessage = null) }
    }

    fun confirmKeycardBackupSource(label: String? = null) {
        checkOwner()
        val selected = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_RECOVERY) return
        val normalized = if (label == null) {
            normalizeCardLabel(state.value.keycardRecoveryLabel)
        } else {
            normalizeCardLabel(label) ?: run {
                update { it.copy(keycardRegistryError = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。") }
                return
            }
        }
        update { it.copy(keycardRegistryError = null) }
        val resumeSigning = cardBackupReturnToSign
        if (selected.model == CardModel.KEYCARD4) {
            cardModel = CardModel.KEYCARD4
            cardVersionResolved = true
            startKeycardTap(selected.key, recovery = true, recoveryLabel = normalized)
            cardBackupReturnToSign = resumeSigning
        } else {
            cardModel = selected.model
            cardVersionResolved = true
            startSatochipTap(expectedModel = selected.model, expectedIdentity = selected.key,
                recovery = true, recoveryLabel = normalized)
            cardBackupReturnToSign = resumeSigning
        }
    }

    fun leaveKeycardRecovery() {
        checkOwner()
        if (!available() || state.value.page != HostPage.KEYCARD_RECOVERY) return
        if (cardBackupReturnToSign) {
            cardBackupReturnToSign = false
            beginCardSign()
        } else if (keycardScanReturnPage == HostPage.HOME) {
            update {
                it.copy(
                    page = HostPage.HOME,
                    keycardSelected = null,
                    keycardRecoveryLabel = "",
                    keycardRegistryError = null,
                )
            }
        } else {
            showKeycardRegistry()
        }
    }

    val keycardSetup: KeycardSetupFlow get() = requireNotNull(activeKeycardSetup)

    val keycardCredentials: KeycardCredentialsFlow get() = requireNotNull(activeKeycardCredentials)
    val cardPinManage: CardPinManageFlow get() = requireNotNull(activeCardPinManage)

    fun beginCardPinManage() {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in cardEntryPages || current.wallet != null ||
            !current.connectivity.offline || activeCardPinManage != null) return
        val registry = keycardRegistry ?: return
        val flow = CardPinManageFlow(
            readRegistry = { CardPinRegistrySnapshot(registry.read()) },
            host = object : CardPinManageHost {
                override fun checkOwner() = this@SessionController.checkOwner()
                override fun available() = this@SessionController.available() && state.value.page == HostPage.CARD_PIN_MANAGE
                override fun publish(view: CardPinManageView) {
                    if (!closing) update { it.copy(cardPinManage = view) }
                }
                override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                    val started = generation
                    update { it.copy(busy = true, error = null) }
                    scope.launch {
                        val result = try {
                            Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        }
                        if (!closing && generation == started) {
                            update { it.copy(busy = false) }
                            done(result)
                        }
                    }
                }
            },
        )
        activeCardPinManage = flow
        update { it.copy(page = HostPage.CARD_PIN_MANAGE, cardPinManage = null) }
        flow.start()
    }

    fun leaveCardPinManage() {
        checkOwner()
        if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
        activeCardPinManage?.close()?.let { it.cancel(); it.close() }
        activeCardPinManage = null
        update { it.copy(page = HostPage.CARD_ACTIONS, cardPinManage = null) }
    }

    fun startInitFromPinManage(words: List<String>) {
        checkOwner()
        if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
        activeCardPinManage?.close()?.let { it.cancel(); it.close() }
        activeCardPinManage = null
        update { it.copy(page = HostPage.CARD_ACTIONS, cardPinManage = null) }
        beginAutoCardInit(words)
    }

    fun startResetFromPinManage() {
        checkOwner()
        if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
        activeCardPinManage?.close()?.let { it.cancel(); it.close() }
        activeCardPinManage = null
        update { it.copy(page = HostPage.CARD_ACTIONS, cardPinManage = null) }
        beginAutoCardReset()
    }

    fun beginKeycardCredentials() {
        checkOwner()
        val selected = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_DETAIL || cardModel != CardModel.KEYCARD4 ||
            !state.value.connectivity.offline || activeKeycardCredentials != null || !keycardResetResolved()) return
        val registry = keycardRegistry ?: return
        val record = try {
            registry.read().single { it.key.contentEquals(selected.key) }
        } catch (_: Exception) { showKeycardRegistry(); return }
        startKeycardCredentials(record.key)
    }

    /** Card management already read the identity; no registry record is required. */
    private fun startKeycardCredentials(trusted: ByteArray) {
        if (activeKeycardCredentials != null) return
        val flow = KeycardCredentialsFlow(trusted, object : KeycardCredentialHost {
            override fun checkOwner() = this@SessionController.checkOwner()
            override fun available() = this@SessionController.available() && state.value.page == HostPage.KEYCARD_CREDENTIALS
            override fun beginSecretSession() { nativeSessionStarted = true }
            override fun publish(view: KeycardCredentialView) { if (!closing) update { it.copy(keycardCredentials = view) } }
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                val started = generation
                update { it.copy(busy = true, error = null) }
                scope.launch {
                    val result = try {
                        Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                    } catch (failure: Exception) { Result.failure(failure) }
                    if (!closing && generation == started) {
                        update { it.copy(busy = false) }
                        done(result)
                    }
                }
            }
        })
        activeKeycardCredentials = flow
        if (state.value.enrollingWallet) enrollmentCredentialTarget = trusted.copyOf()
        update { it.copy(page = HostPage.KEYCARD_CREDENTIALS, keycardCredentials = null) }
        flow.start()
    }

    fun continueKeycardEnrollment(words: List<String>) {
        checkOwner()
        val current = state.value
        if (!available() || !current.enrollingWallet) return
        when (current.page) {
            HostPage.KEYCARD_SETUP -> {
                val view = current.keycardSetup ?: return
                if (view.stage != KeycardSetupStage.SUCCESS || view.oldSettings) return
                val key = view.backupText?.let(::parseIdentityBackupRecord)?.key ?: return
                activeKeycardSetup?.close()?.let { it.cancel(); it.close() }
                activeKeycardSetup = null
                startKeycardCredentials(key)
            }
            HostPage.KEYCARD_CREDENTIALS -> {
                val view = current.keycardCredentials ?: return
                if (view.stage !in setOf(KeycardCredentialStage.REVIEW, KeycardCredentialStage.VERIFIED) ||
                    view.status?.let { it.initialized && !it.keysInitialized } != true) return
                val key = enrollmentCredentialTarget ?: return
                activeKeycardCredentials?.close()?.let { it.cancel(); it.close() }
                activeKeycardCredentials = null
                enrollmentCredentialTarget = null
                nativeSessionStarted = false
                startKeycardWallet(key, words)
            }
            else -> Unit
        }
    }

    fun leaveKeycardCredentials() {
        checkOwner()
        if (state.value.page != HostPage.KEYCARD_CREDENTIALS || closing) return
        if (nativeSessionStarted) {
            val view = state.value.keycardCredentials
            initializationReturnRequested = view?.stage == KeycardCredentialStage.REVIEW ||
                (view?.stage == KeycardCredentialStage.VERIFIED && view.pinVerified)
            endSession()
            return
        }
        activeKeycardCredentials?.close()?.let { it.cancel(); it.close() }
        activeKeycardCredentials = null
        val returnPage = if (state.value.keycardSelected != null) HostPage.KEYCARD_DETAIL else HostPage.CARD_ACTIONS
        update { it.copy(page = returnPage, keycardCredentials = null) }
    }

    fun beginKeycardSetup() {
        checkOwner()
        if (!available() || state.value.page !in setOf(HostPage.CARD_ACTIONS, HostPage.KEYCARD_MANAGE) ||
            cardModel != CardModel.KEYCARD4 || !state.value.connectivity.offline || activeKeycardSetup != null) return
        val registry = keycardRegistry ?: return
        // Writing a new identity is only useful if the phone can record it afterwards. This is a
        // storage preflight, not a trust decision about the card that is about to be written.
        if (runCatching { registry.read() }.isFailure) {
            keycardManage.close()?.close()
            update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardSetup = null) }
            showKeycardRegistry()
            return
        }
        val journal = keycardSetupJournal ?: return
        val flow = KeycardSetupFlow(registry, journal, object : KeycardSetupHost {
            override fun checkOwner() = this@SessionController.checkOwner()
            override fun available() = this@SessionController.available() && state.value.page == HostPage.KEYCARD_SETUP
            override fun beginSecretSession() { nativeSessionStarted = true }
            override fun publish(view: KeycardSetupView) { if (!closing) update { it.copy(keycardSetup = view) } }
            override fun authenticateDevice(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
                authenticateRegistryWrite(title, description, onResult)
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                val started = generation
                update { it.copy(busy = true, error = null) }
                scope.launch {
                    val result = try {
                        Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                    } catch (failure: Exception) { Result.failure(failure) }
                    if (!closing && generation == started) {
                        update { it.copy(busy = false) }
                        done(result)
                    }
                }
            }
        })
        activeKeycardSetup = flow
        update { it.copy(page = HostPage.KEYCARD_SETUP, keycardSetup = null) }
        flow.start()
    }

    fun leaveKeycardSetup() {
        checkOwner()
        if (state.value.page != HostPage.KEYCARD_SETUP || closing) return
        if (nativeSessionStarted) { endSession(); return }
        activeKeycardSetup?.close()?.let { it.cancel(); it.close() }
        activeKeycardSetup = null
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardSetup = null) }
    }

    val keycardManage: KeycardManageFlow = KeycardManageFlow(
        { FfiKeycardManagePort() },
        hasPendingReset = { key ->
            requireNotNull(keycardPendingReset).read()?.contentEquals(key) == true
        },
        host = object : KeycardManageHost {
            override fun checkOwner() = this@SessionController.checkOwner()
            override fun available() = this@SessionController.available() && state.value.page == HostPage.KEYCARD_MANAGE
            override fun publish(view: KeycardManageView) { if (!closing) update { it.copy(keycardManage = view) } }
            override fun clearPendingReset(key: ByteArray) {
                val store = requireNotNull(keycardPendingReset)
                check(store.read()?.contentEquals(key) == true)
                store.clear()
                check(store.read() == null)
            }
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                val started = generation
                update { it.copy(busy = true, error = null) }
                scope.launch {
                    val result = try {
                        Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                    } catch (failure: Exception) { Result.failure(failure) }
                    if (!closing && generation == started) {
                        update { it.copy(busy = false) }
                        done(result)
                    }
                }
            }
        },
    )

    /** Read-only identification entry: no PIN, no write and no secure channel. */
    fun beginKeycardManage() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_ACTIONS || cardModel != CardModel.KEYCARD4 ||
            state.value.wallet != null || !state.value.connectivity.offline) return
        clearInputBuffers()
        update { it.copy(page = HostPage.KEYCARD_MANAGE, keycardManage = null, keycardResetIntent = false, error = null) }
        keycardManage.start()
    }

    fun leaveKeycardManage() {
        checkOwner()
        if (state.value.page != HostPage.KEYCARD_MANAGE || closing) return
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
    }

    /**
     * Configuration never depends on the local registration list. The only extra gate is a
     * previous factory reset whose outcome is still unknown; that must be read back first.
     */
    private fun manageTrusted(): Boolean {
        val view = keycardManage.view
        return !view.pendingReset && keycardResetResolved()
    }

    private fun keycardResetResolved(): Boolean {
        val clear = runCatching { requireNotNull(keycardPendingReset).read() == null }.getOrDefault(false)
        if (!clear) update { it.copy(error = HostError.KEYCARD_RESET_PENDING) }
        return clear
    }

    fun manageKeycardInitializeIdentity() {
        checkOwner()
        if (state.value.page != HostPage.KEYCARD_MANAGE || keycardManage.view.card?.hasIdentity != false) return
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
        beginKeycardSetup()
    }

    fun manageKeycardCredentials() {
        checkOwner()
        val card = keycardManage.view.card ?: return
        if (!manageTrusted() || !state.value.connectivity.offline || state.value.busy) return
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
        cardModel = CardModel.KEYCARD4
        startKeycardCredentials(card.identityPublicKey)
    }

    fun manageKeycardWallet(words: List<String>) {
        checkOwner()
        val card = keycardManage.view.card ?: return
        if (!manageTrusted() || !state.value.connectivity.offline || state.value.wallet != null || state.value.busy) return
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
        startKeycardWallet(card.identityPublicKey, words)
    }

    fun manageKeycardUseWallet() {
        checkOwner()
        if (!manageTrusted() || state.value.wallet != null) return
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
        beginKeycardSign()
    }

    fun manageKeycardReset() {
        checkOwner()
        val card = keycardManage.view.card ?: return
        if (!manageTrusted() || !card.factoryReset || !state.value.connectivity.offline) return
        pendingResetIdentity = card.identityPublicKey
        keycardManage.close()?.close()
        update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
        beginCardReset()
    }

    private fun resolvedCardModel(): CardModel? =
        if (cardModel == CardModel.KEYCARD4 || cardVersionResolved) cardModel else null

    val cardReset: CardResetFlow = CardResetFlow(
        { FfiCardResetPort(resolvedCardModel(), pendingResetIdentity) },
        object : CardResetHost {
        override fun checkOwner() = this@SessionController.checkOwner()
        override fun available() = this@SessionController.available() && state.value.page == HostPage.CARD_RESET
        override fun publish(view: CardResetView) {
            if (!closing) update { it.copy(cardReset = view) }
        }
        override fun resolveCardModel(model: CardModel) {
            this@SessionController.cardModel = model
            this@SessionController.cardVersionResolved = true
        }
        override fun prepareKeycardReset() {
            val identity = requireNotNull(pendingResetIdentity)
            val store = requireNotNull(keycardPendingReset)
            check(store.read() == null) { "pending reset already exists" }
            store.write(identity)
            check(store.read()?.contentEquals(identity) == true)
        }
        override fun finishKeycardReset(outcome: org.oms.signer.bindings.CardResetOutcome) {
            check(outcome == org.oms.signer.bindings.CardResetOutcome.NOT_SENT ||
                outcome == org.oms.signer.bindings.CardResetOutcome.VERIFIED_BLANK)
            val identity = requireNotNull(pendingResetIdentity)
            val store = requireNotNull(keycardPendingReset)
            check(store.read()?.contentEquals(identity) == true)
            store.clear()
            check(store.read() == null)
        }
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
            val started = generation
            update { it.copy(busy = true, error = null) }
            scope.launch {
                val result = try {
                    Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
                } catch (failure: Exception) { Result.failure(failure) }
                if (!closing && generation == started) {
                    if (!resetReturnPending) update { it.copy(busy = false) }
                    done(result)
                }
            }
        }
    }, { resolvedCardModel() })

    fun beginCardReset() {
        checkOwner()
        if (!available() || state.value.page !in cardEntryPages || state.value.wallet != null ||
            !state.value.connectivity.offline || !supportsCardFactoryReset(cardModel)) return
        if (cardModel == CardModel.KEYCARD4 && pendingResetIdentity == null) return
        if (cardModel != CardModel.KEYCARD4) pendingResetIdentity = null
        clearInputBuffers()
        nativeSessionStarted = true
        update { it.copy(page = HostPage.CARD_RESET, error = null, cardInitFinished = false) }
        cardReset.start()
    }

    fun cancelCardReset() {
        checkOwner()
        if (state.value.page != HostPage.CARD_RESET || resetReturnPending) return
        val handle = cardReset.close()
        if (handle == null) {
            nativeSessionStarted = false
            sessionNetwork = null
            update { it.copy(page = HostPage.CARD_ACTIONS, cardReset = null) }
            return
        }
        resetReturnPending = true
        handle.cancel()
        update { it.copy(busy = true, cardReset = CardResetView(stage = CardResetStage.STOPPED,
            outcome = org.oms.signer.bindings.CardResetOutcome.RESULT_UNKNOWN,
            notice = "正在停止操作，请等待卡片连接关闭。")) }
        scope.launch {
            try {
                val outcome = operations.withLock { withContext(Dispatchers.Default) { handle.outcome() } }
                if (!closing) {
                    if (outcome == org.oms.signer.bindings.CardResetOutcome.NOT_SENT ||
                        outcome == org.oms.signer.bindings.CardResetOutcome.VERIFIED_BLANK) {
                        nativeSessionStarted = false
                        sessionNetwork = null
                        update { it.copy(page = HostPage.CARD_ACTIONS, cardReset = null) }
                    } else {
                        update { it.copy(cardReset = CardResetView(stage = CardResetStage.STOPPED, outcome = outcome)) }
                    }
                }
            } finally {
                handle.close()
                resetReturnPending = false
                if (!closing) update { it.copy(busy = false) }
            }
        }
    }

    fun initializeAfterReset(words: List<String>) {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_RESET ||
            cardReset.view.stage != CardResetStage.RESULT || !cardReset.view.removed) return
        if (cardReset.view.model == CardModel.KEYCARD4) return
        if (!freezeNetwork()) return
        cardReset.close()?.let { it.cancel(); it.close() }
        activeCardInit = CardInitFlow(FfiCardInitPorts(registry = keycardRegistry), cardInitHost, requireNotNull(sessionNetwork), resolvedCardModel())
        update { it.copy(page = HostPage.CARD_INIT, cardReset = null) }
        cardInit.start(words)
    }

    /** Starts a secret initialization session; the first choice is generating or entering a backup. */
    fun beginCardInit(words: List<String>) {
        checkOwner()
        if (!available() || state.value.page !in cardEntryPages || state.value.wallet != null ||
            !state.value.connectivity.offline || cardModel == CardModel.KEYCARD4) return
        if (!freezeNetwork()) return
        clearInputBuffers()
        nativeSessionStarted = true
        activeCardInit = CardInitFlow(FfiCardInitPorts(registry = keycardRegistry), cardInitHost, requireNotNull(sessionNetwork), resolvedCardModel())
        update { it.copy(page = HostPage.CARD_INIT, error = null, cardInitFinished = false) }
        cardInit.start(words)
    }

    /**
     * Keycard wallet setup for the selected card identity: the existing generation or
     * import flow prepares the backup, then one LOAD KEY writes it to this card.
     */
    fun beginKeycardWallet(words: List<String>) {
        checkOwner()
        val record = state.value.keycardSelected ?: return
        if (!available() || state.value.page != HostPage.KEYCARD_DETAIL || state.value.wallet != null || !keycardResetResolved() ||
            !state.value.connectivity.offline || state.value.busy) return
        startKeycardWallet(record.key, words)
    }

    /** Card management already read the identity; no registry record is required. */
    private fun startKeycardWallet(trusted: ByteArray, words: List<String>) {
        if (!freezeNetwork()) return
        clearInputBuffers()
        nativeSessionStarted = true
        cardModel = CardModel.KEYCARD4
        cardInitTrusted = trusted
        activeCardInit = CardInitFlow(FfiCardInitPorts(trusted, registry = keycardRegistry), cardInitHost, requireNotNull(sessionNetwork), CardModel.KEYCARD4)
        update { it.copy(page = HostPage.CARD_INIT, error = null, cardInitFinished = false) }
        cardInit.start(words)
    }

    /** The SeedQR scanner hands over its entry; the flow erases it if the page has moved on. */
    fun acceptScannedInitBackup(candidate: org.oms.signer.bindings.CardInitBackupEntry) {
        cardInit.acceptScannedBackup(FfiBackupEntry(candidate, cardInitTrusted))
    }

    fun registerSecretCleanup(cleanup: () -> Unit): () -> Unit {
        checkOwner()
        if (closing) cleanup() else secretCleanups.add(cleanup)
        return { checkOwner(); secretCleanups.remove(cleanup) }
    }

    private var unicodeScalar = 0
    private var unicodeLength = 0

    fun beginImport() {
        checkOwner()
        if (!available() || !cameraPermissionGranted || state.value.page !in seedEntryPages ||
            state.value.wallet != null || !state.value.connectivity.offline) return
        if (state.value.page == HostPage.HOME) {
            if (!freezeNetwork()) return
        } else if (requireSessionNetwork() == null) return
        clearInputBuffers()
        fingerprint = null
        nativeSessionStarted = true
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) { update { it.copy(page = HostPage.IMPORT, wordCount = 0, fingerprint = null, prefixLength = 0, inputRevision = it.inputRevision + 1, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, passphraseUsed = false, error = null) } }
    }

    /** Only a completion handle is retained; camera/lifecycle owners stay in the UI. */
    fun trackCameraDrain(drain:java.util.concurrent.CompletableFuture<Unit>):Boolean {
        checkOwner()
        if(closing)return false
        cameraDrains.removeAll {it.isDone}
        cameraDrains.add(drain);return true
    }
    fun showSeedScanner() {
        checkOwner()
        if (available() && state.value.page == HostPage.IMPORT) update { it.copy(page=HostPage.SEED_SCAN,scanError=null,scanRevision=it.scanRevision+1) }
    }
    fun showPsbtScanner() = openPsbtScanner(false)

    fun scanAfterMultisigRiskConfirmation() = openPsbtScanner(true)

    private fun openPsbtScanner(allowUnverified: Boolean) {
        checkOwner()
        val current = state.value.wallet ?: return
        val unverified = current.accountType == AccountType.P2WSH && current.descriptor.isEmpty()
        if (!available() || state.value.page != HostPage.WALLET) return
        if (current.descriptor.isEmpty() && !(allowUnverified && unverified)) return
        update { it.copy(page = HostPage.PSBT_SCAN, unverifiedMultisigScan = unverified,
            scanError = null, scanPercent = 0, receivedPsbtBytes = 0, scanRevision = it.scanRevision + 1) }
    }
    fun restartScanner() {
        checkOwner()
        if (available() && state.value.page in listOf(HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN,HostPage.POLICY_SCAN,HostPage.KEYCARD_SCAN)) {
            update { it.copy(scanError=null,scanPercent=0,scanRevision=it.scanRevision+1) }
        }
    }
    fun leaveScanner() {
        checkOwner()
        if (!available()) return
        if (state.value.page == HostPage.KEYCARD_SCAN && cardBackupReturnToSign) {
            cardBackupReturnToSign = false
            beginCardSign()
            return
        }
        val page=when(state.value.page) {
            HostPage.SEED_SCAN -> HostPage.IMPORT
            HostPage.PSBT_SCAN, HostPage.POLICY_SCAN -> HostPage.WALLET
            HostPage.ADDRESS_SCAN -> HostPage.ADDRESS
            HostPage.KEYCARD_SCAN -> keycardScanReturnPage
            else -> return
        }
        update { it.copy(page=page,scanError=null,scanPercent=0,receivedPsbtBytes=0,scanRevision=it.scanRevision+1) }
    }
    fun scanCameraRunning(running:Boolean) {
        checkOwner()
        if (!closing)update {it.copy(scanCameraRunning=running)}
    }
    fun scanFailed(message:String) {
        checkOwner()
        if (available())update { it.copy(scanError=message) }
    }
    fun acceptScannedSeed(candidate:SeedEntry) {
        checkOwner()
        if (!available() || state.value.page!=HostPage.SEED_SCAN) {
            try { candidate.endImport() } finally {candidate.close()};return
        }
        try {entry?.endImport()} finally {entry?.close()}
        entry=candidate
        update { it.copy(page=HostPage.PASSPHRASE_CHOICE,wordCount=0,scanError=null,passphraseUsed=false) }
    }
    fun publicScanResult(result:org.oms.signer.camera.PublicScanResult) {
        checkOwner()
        if (!available()) return
        if (state.value.page == HostPage.KEYCARD_SCAN) {
            when (result) {
                is org.oms.signer.camera.PublicScanResult.Address -> {
                    val record = parseIdentityBackupRecord(result.text)
                    if (record != null) {
                        val defaultLabel = nextDefaultCardLabel(record.model)
                        update { it.copy(page = HostPage.KEYCARD_RECOVERY, keycardSelected = record,
                            keycardRecoveryLabel = defaultLabel, keycardRegistryError = null,
                            scanError = null, scanRevision = it.scanRevision + 1) }
                    } else {
                        scanFailed("备份二维码无效或损坏，请检查后重新扫描。")
                    }
                }
                is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
                else -> Unit
            }
            return
        }
        if (state.value.page == HostPage.POLICY_SCAN) {
            when (result) {
                is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent = result.percent) }
                is org.oms.signer.camera.PublicScanResult.Address -> previewMultisig(result.text)
                is org.oms.signer.camera.PublicScanResult.PolicyText -> previewMultisig(result.text)
                is org.oms.signer.camera.PublicScanResult.PolicyUrOutput -> previewMultisigUrOutput(result.cbor)
                is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
                else -> Unit
            }
            return
        }
        if(state.value.page==HostPage.ADDRESS_SCAN) {
            when(result) {
                is org.oms.signer.camera.PublicScanResult.Address -> lookupScannedAddress(result.text)
                is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
                else -> Unit
            }
            return
        }
        if(state.value.page!=HostPage.PSBT_SCAN)return
        when(result) {
            is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent=result.percent) }
            is org.oms.signer.camera.PublicScanResult.Psbt -> {
                importTransaction(result.bytes)
            }
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> Unit
        }
    }

    private fun importTransaction(bytes: ByteArray) {
        val unverified = state.value.unverifiedMultisigScan
        val strictUtxo = state.value.strictFeeVerification
        submit(work = {
            transaction?.close()
            val session = requireNotNull(wallet)
            val current = session.importTransactionWithPolicy(bytes, unverified, strictUtxo)
            transaction = current
            try { Pair(current.review(), null) }
            catch (failure: SessionException.ReviewRejected) {
                Pair<ReviewSnapshot?, RejectionView?>(null, RejectionView(failure.code, failure.reason))
            }
        }) { result -> update { it.copy(page=if(result.first!=null) HostPage.REVIEW else HostPage.REJECTED,
            review=result.first,rejection=result.second,reviewConfirmed=false,detailAddress=null,signProgress=null,signReason=null,signedPsbt=null,scanError=null,
            scanRevision=it.scanRevision+1,receivedPsbtBytes=bytes.size) } }
    }
    fun confirmReview(sessionId: ULong, transactionId: ULong) {
        checkOwner()
        val shown=state.value.review ?: return
        if(!available() || state.value.page!=HostPage.REVIEW ||
            shown.sessionId!=sessionId || shown.transactionId!=transactionId)return
        val visibleGeneration=state.value.visibilityGeneration
        submit(work={requireNotNull(transaction).review()}) { current ->
            if(state.value.foreground && state.value.visibilityGeneration==visibleGeneration &&
                current.sessionId==shown.sessionId && current.transactionId==shown.transactionId)update {it.copy(reviewConfirmed=true)}
        }
    }
    fun showTransactionAddress(address: String) {
        checkOwner()
        val review=state.value.review ?: return
        if(!available() || state.value.page!=HostPage.REVIEW)return
        val permitted=review.payments.any { (it.destination as? org.oms.signer.bindings.PaymentDestination.Address)?.address==address } ||
            review.change.any {it.address==address}
        if(permitted)update {it.copy(page=HostPage.ADDRESS_DETAIL,detailAddress=address)}
    }
    fun returnToReview() {
        checkOwner()
        if(available() && state.value.page==HostPage.ADDRESS_DETAIL)update {it.copy(page=HostPage.REVIEW,detailAddress=null)}
    }
    fun discardTransaction() {
        checkOwner()
        if(!available() || state.value.page !in listOf(HostPage.REVIEW,HostPage.ADDRESS_DETAIL,HostPage.REJECTED,HostPage.SIGNED_QR))return
        clearInputBuffers()
        submit(work={
            entry?.endImport(); entry?.close(); entry = null
            val old=transaction;transaction=null
            try { old?.discardReview() } finally {old?.close()}
        }) {update {it.copy(page=HostPage.WALLET,seedOnDemandSigning=false,review=null,rejection=null,reviewConfirmed=false,detailAddress=null,receivedPsbtBytes=0,signProgress=null,signReason=null,signedPsbt=null)}}
    }

    /** One user action: re-read the bound review, then start signing exactly that transaction. */
    fun confirmAndSign(sessionId: ULong, transactionId: ULong) {
        checkOwner()
        val shown=state.value.review ?: return
        if(!available() || state.value.page!=HostPage.REVIEW ||
            shown.sessionId!=sessionId || shown.transactionId!=transactionId)return
        val visibleGeneration=state.value.visibilityGeneration
        submit(work={requireNotNull(transaction).review()},then={
            if(state.value.reviewConfirmed)startSigning(sessionId,transactionId)
        }) { current ->
            if(state.value.foreground && state.value.visibilityGeneration==visibleGeneration &&
                current.sessionId==shown.sessionId && current.transactionId==shown.transactionId)update {it.copy(reviewConfirmed=true)}
        }
    }
    fun startSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId,transactionId,false)
    fun resumeSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId,transactionId,true)
    private fun signTransaction(sessionId: ULong, transactionId: ULong, resume: Boolean) {
        checkOwner()
        val shown=state.value.review ?: return
        if(!available() || shown.sessionId!=sessionId || shown.transactionId!=transactionId ||
            state.value.page!=(if(resume)HostPage.INTERRUPTED else HostPage.REVIEW) ||
            (!resume && !state.value.reviewConfirmed))return
        val current=transaction ?: return
        if (state.value.cardMode) {
            beginCardSigning(shown, resume)
            return
        }
        if (state.value.savedProfile) {
            if (!resume) beginSeedProfileSigning(shown)
            return
        }
        val started=generation
        val observer=transactionObserver(shown, started)
        update {it.copy(page=HostPage.SIGNING,signProgress=null,signReason=null,signedPsbt=null)}
        submit(work={
            runTransactionSigning(current, transactionId, resume, observer)
        }) { result -> applyTransactionSigningResult(result) }
    }

    private fun beginSeedProfileSigning(review: ReviewSnapshot) {
        val currentTransaction = transaction ?: return
        clearInputBuffers()
        submit(work = {
            currentTransaction.confirm(review.transactionId)
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) {
            update { it.copy(
                page = HostPage.IMPORT,
                seedOnDemandSigning = true,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                reviewConfirmed = false,
                signProgress = null,
                signReason = null,
                signedPsbt = null,
                error = null,
            ) }
        }
    }

    fun retrySeedProfilePassphrase() {
        checkOwner()
        if (!available() || !state.value.seedOnDemandSigning || state.value.error != HostError.WALLET_ACCOUNT_MISMATCH) return
        clearInputBuffers()
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, error = null) }
    }

    fun reenterSeedProfileWords() {
        checkOwner()
        if (!available() || !state.value.seedOnDemandSigning) return
        clearInputBuffers()
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) {
            update { it.copy(
                page = HostPage.IMPORT,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                error = null,
            ) }
        }
    }

    fun cancelSeedProfileSigning() {
        checkOwner()
        if (!available() || !state.value.seedOnDemandSigning) return
        val review = state.value.review
        val currentTx = transaction
        clearInputBuffers()
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = null
            if (review != null) {
                runCatching { currentTx?.cancelAuthorization(review.transactionId) }
            }
        }) {
            update { it.copy(
                page = HostPage.REVIEW,
                seedOnDemandSigning = false,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                reviewConfirmed = false,
                error = null,
            ) }
        }
    }

    private fun beginCardSigning(review: ReviewSnapshot, resume: Boolean) {
        val currentWallet = wallet ?: return
        val currentTransaction = transaction ?: return
        val returnPage = if (resume) HostPage.INTERRUPTED else HostPage.REVIEW
        val request = PendingCardSigning(
            review.sessionId,
            review.transactionId,
            resume,
            returnPage,
        )
        pendingCardSigning = request
        cardReturnPage = returnPage
        val token = cardAttemptGate.begin()
        submit(work = {
            currentWallet.closeCardAuthorization()
            if (!resume) currentTransaction.confirm(review.transactionId)
            currentWallet.hasCardSessionPin()
        }) { sessionPin ->
            if (pendingCardSigning != request) return@submit
            update { it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardTargetAccount = null,
                cardWaitingForTap = sessionPin,
                cardSessionPin = sessionPin,
                cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1,
                cardMessage = cardSigningPrompt(resume, sessionPin),
                reviewConfirmed = false,
                signReason = null,
                signedPsbt = null,
            ) }
        }
    }

    private fun transactionObserver(review: ReviewSnapshot, started: Long) = object : TransactionObserver {
        override fun onProgress(progress: SignProgress) {
            scope.launch {
                val active = state.value.review
                if (!closing && generation == started && state.value.page == HostPage.SIGNING &&
                    active?.sessionId == review.sessionId && active.transactionId == review.transactionId &&
                    progress.sessionId == review.sessionId && progress.transactionId == review.transactionId) {
                    update { it.copy(signProgress = progress) }
                }
            }
        }
    }

    private fun runTransactionSigning(
        current: Transaction,
        transactionId: ULong,
        resume: Boolean,
        observer: TransactionObserver,
    ): Pair<SignSnapshot, ByteArray?> {
        var failure: Exception? = null
        try {
            if (resume) current.resume(transactionId, observer) else current.sign(transactionId, observer)
        } catch (caught: Exception) {
            failure = caught
        }
        val status = current.status()
        if (failure != null && (failure is SessionException.CardWalletMismatch ||
                status.state !in setOf(SignState.EXPORT, SignState.INTERRUPTED, SignState.REJECTED))) {
            throw failure
        }
        val signed = if (status.state == SignState.EXPORT) current.signedPsbt() else null
        return status to signed
    }

    private fun applyTransactionSigningResult(result: Pair<SignSnapshot, ByteArray?>) {
        val (status, signedPsbt) = result
        when (status.state) {
            SignState.EXPORT -> update { it.copy(
                page = HostPage.SIGNED_QR,
                signProgress = status.progress,
                signedPsbt = signedPsbt,
                cardMessage = null,
            ) }
            SignState.INTERRUPTED -> update { it.copy(
                page = HostPage.INTERRUPTED,
                signProgress = status.progress,
                signReason = status.reason,
                reviewConfirmed = false,
                cardMessage = null,
            ) }
            SignState.REJECTED -> update { it.copy(
                page = HostPage.REJECTED,
                review = null,
                reviewConfirmed = false,
                rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过安全核验"),
            ) }
            else -> endSession()
        }
    }
    fun finishTransaction() {
        checkOwner()
        if(state.value.page==HostPage.SIGNED_QR)discardTransaction()
    }

    fun showWordEntry() = navigate(HostPage.WORDS, HostPage.IMPORT)
    fun showPassphraseEntry() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE_CHOICE) return
        typedPassphrase?.close()
        typedPassphrase = SecretPassphrase()
        resetUnicode()
        update { it.copy(page = HostPage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0) }
    }
    fun startWords(total: Int, words: List<String>) {
        checkOwner()
        require(total == 12 || total == 24)
        if (!available() || state.value.page != HostPage.IMPORT) return
        submit(work = { requireEntry().beginWords(total.toUInt()) }) {
            prefix?.close()
            prefix = WordPrefix(words)
            closeShownWords()
            shownWords = EnteredWords()
            update { it.copy(page = HostPage.WORDS, targetWords = total, wordCount = 0, editingWord = null,
                pendingWordTarget = null, wordsRejected = false, prefixLength = 0, inputRevision = it.inputRevision + 1) }
        }
    }
    /** Canvas read of one entered slot; -1 outside the entry page or past the entered words. */
    fun displayedWord(position: Int): Int {
        val words = shownWords ?: return -1
        val current = state.value
        if (closing || current.page != HostPage.WORDS || position !in 0 until current.wordCount) return -1
        return words[position]
    }
    fun editWord(position: Int) {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.WORDS || current.pendingWordTarget != null ||
            position !in 0 until current.wordCount) return
        prefix?.clear()
        update { it.copy(editingWord = position, prefixLength = 0, inputRevision = it.inputRevision + 1, wordsRejected = false) }
    }
    fun cancelWordEdit() {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS || state.value.editingWord == null) return
        prefix?.clear()
        update { it.copy(editingWord = null, prefixLength = 0, inputRevision = it.inputRevision + 1) }
    }
    /** Switching with words entered waits for [confirmWordTarget]; the switch always clears them. */
    fun requestWordTarget(total: Int) {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.WORDS || (total != 12 && total != 24) || total == current.targetWords) return
        if (current.wordCount == 0) applyWordTarget(total) else update { it.copy(pendingWordTarget = total) }
    }
    fun confirmWordTarget() {
        checkOwner()
        val total = state.value.pendingWordTarget ?: return
        if (available() && state.value.page == HostPage.WORDS) applyWordTarget(total)
    }
    fun cancelWordTarget() {
        checkOwner()
        if (state.value.page == HostPage.WORDS) update { it.copy(pendingWordTarget = null) }
    }
    private fun applyWordTarget(total: Int) {
        prefix?.clear()
        submit(work = { requireEntry().beginWords(total.toUInt()) }) {
            shownWords?.wipe()
            update { it.copy(targetWords = total, wordCount = 0, editingWord = null, pendingWordTarget = null,
                wordsRejected = false, prefixLength = 0, inputRevision = it.inputRevision + 1) }
        }
    }
    /** Validation runs only on the user's request; a bad checksum keeps entered words for positional editing. */
    fun confirmWords() {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.WORDS || current.wordCount != current.targetWords ||
            current.editingWord != null || current.pendingWordTarget != null) return
        submit(work = {
            try {
                requireEntry().finishWords()
                true
            } catch (failure: SessionException.InvalidChecksum) {
                false
            }
        }) { valid ->
            if (valid) {
                shownWords?.wipe()
                prefix?.close(); prefix = null
                update { it.copy(page = HostPage.PASSPHRASE_CHOICE, wordsRejected = false) }
            } else {
                prefix?.clear()
                update { it.copy(wordsRejected = true, prefixLength = 0, inputRevision = it.inputRevision + 1) }
            }
        }
    }
    fun canTypeLetter(letter: Char): Boolean = prefix?.canAppend(letter) == true
    fun matchesWord(publicWord: String): Boolean = prefix?.matches(publicWord) == true
    fun typeLetter(letter: Char) {
        checkOwner()
        if (available() && state.value.page == HostPage.WORDS && prefix?.appendLetter(letter) == true) {
            update { it.copy(prefixLength = requireNotNull(prefix).length, inputRevision = it.inputRevision + 1) }
        }
    }
    fun deletePrefix() {
        checkOwner()
        if (available() && state.value.page == HostPage.WORDS) {
            prefix?.deleteLast()
            update { it.copy(prefixLength = prefix?.length ?: 0, inputRevision = it.inputRevision + 1) }
        }
    }
    fun selectWord(index: Int, revision: Long = state.value.inputRevision) {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS) return
        // A delayed view callback cannot select a word for a newer prefix.
        if (revision != state.value.inputRevision) return
        if (index !in 0..2047 || prefix?.matchesIndex(index) != true) {
            update { it.copy(error = HostError.INVALID_WORD) }
            return
        }
        val current = state.value
        val editing = current.editingWord
        if (current.pendingWordTarget != null || (editing == null && current.wordCount == current.targetWords)) return
        prefix?.clear()
        update { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
        val scratch = EnteredWords.scratch()
        // The display shows what Rust holds, read back after the change, never the tapped candidate.
        submit(cleanup = { scratch.fill(0) }, work = {
            val entry = requireEntry()
            val position = if (editing != null) {
                entry.replaceWord(editing.toUInt(), index.toUShort())
                editing
            } else {
                entry.pushWord(index.toUShort())
                entry.wordCount().toInt() - 1
            }
            EnteredWords.store(scratch, entry.wordAt(position.toUInt()).toInt())
            position
        }) { position ->
            shownWords?.take(position, scratch)
            update { it.copy(wordCount = if (editing == null) position + 1 else it.wordCount, editingWord = null, wordsRejected = false) }
        }
    }
    fun resetWords() {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS) return
        prefix?.clear()
        submit(work = { requireEntry().clearWords() }) {
            shownWords?.wipe()
            update { it.copy(wordCount = 0, editingWord = null, pendingWordTarget = null, prefixLength = 0, inputRevision = it.inputRevision + 1) }
        }
    }
    fun typeScalar(point: Int) {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE) return
        val input = requireNotNull(typedPassphrase)
        if (state.value.passphraseReviewing) return
        if (input.appendScalar(point)) update { it.copy(passphraseLength = input.characterCount, passphraseRevision = input.revision) }
        else update { it.copy(error = HostError.INVALID_CODEPOINT) }
    }
    fun deleteScalar() {
        checkOwner()
        if (available() && state.value.page == HostPage.PASSPHRASE && !state.value.passphraseReviewing) {
            typedPassphrase?.deleteLast()
            update { it.copy(passphraseLength = typedPassphrase?.characterCount ?: 0, passphraseRevision = typedPassphrase?.revision ?: 0uL) }
        }
    }
    fun typeUnicodeDigit(digit: Int) {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || state.value.passphraseReviewing || digit !in 0..15 || unicodeLength == 6) return
        unicodeScalar = (unicodeScalar shl 4) or digit
        unicodeLength++
        update { it.copy(unicodeDigits = unicodeLength) }
    }
    fun deleteUnicodeDigit() {
        checkOwner()
        if (available() && !state.value.passphraseReviewing && unicodeLength > 0) {
            unicodeScalar = unicodeScalar ushr 4
            unicodeLength--
            update { it.copy(unicodeDigits = unicodeLength) }
        }
    }
    fun commitUnicode() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || unicodeLength == 0) return
        typeScalar(unicodeScalar)
        resetUnicode()
        update { it.copy(unicodeDigits = 0) }
    }
    fun clearPassphrase() {
        checkOwner()
        if (!available()) return
        typedPassphrase?.clear()
        resetUnicode()
        update { it.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0) }
    }
    fun backToPassphraseChoice() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE) return
        typedPassphrase?.close(); typedPassphrase = null
        resetUnicode()
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0) }
    }
    fun readPassphrase(position: Int, revision: ULong): Int {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE) return -1
        return typedPassphrase?.read(position, revision) ?: -1
    }
    fun submitTypedPassphrase() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || state.value.passphraseLength == 0 || unicodeLength != 0 || state.value.passphraseReviewing) return
        requireNotNull(typedPassphrase).beginReview()
        update { it.copy(passphraseReviewing = true, passphraseRevision = typedPassphrase?.revision ?: 0uL) }
    }
    fun resumePassphraseEditing() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.passphraseReviewing) return
        typedPassphrase?.resumeEditing()
        update { it.copy(passphraseReviewing = false, passphraseRevision = typedPassphrase?.revision ?: 0uL) }
    }
    fun confirmTypedPassphrase() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.passphraseReviewing) return
        val bytes = requireNotNull(typedPassphrase).takeBytes()
        typedPassphrase?.close(); typedPassphrase = null
        update { it.copy(passphraseLength = 0, passphraseReviewing = false, passphraseRevision = 0uL) }
        choosePassphrase(bytes)
    }
    private fun resetUnicode() { unicodeScalar = 0; unicodeLength = 0 }
    private fun clearInputBuffers(): Boolean {
        var cleared = true
        secretCleanups.toList().forEach { if (runCatching { it() }.isFailure) cleared = false }
        closeShownWords()
        prefix?.close(); prefix = null
        typedPassphrase?.close(); typedPassphrase = null
        clearCardIdentityFlow()
        resetUnicode()
        return cleared
    }
    fun showCameraCheck() = navigate(HostPage.CAMERA_CHECK, HostPage.GUIDE)
    fun completeGuide() = navigate(HostPage.HOME, HostPage.CAMERA_CHECK)
    fun showGuide() = navigate(HostPage.GUIDE, HostPage.CAMERA_CHECK)
    fun cancelEmptyImport() {
        checkOwner()
        if (state.value.page != HostPage.IMPORT) return
        if (state.value.seedOnDemandSigning) {
            cancelSeedProfileSigning()
            return
        }
        if (state.value.wordCount != 0) return
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = null
        }) {
            nativeSessionStarted = false
            sessionNetwork = null
            update { it.copy(page = HostPage.HOME) }
        }
    }

    fun cancelWords() {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS) return
        closeShownWords()
        prefix?.close(); prefix = null
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) {
            update { it.copy(page = HostPage.IMPORT, wordCount = 0, targetWords = 0, pendingWordTarget = null, editingWord = null, wordsRejected = false, prefixLength = 0) }
        }
    }

    fun pushWord(index: UShort) = submit(work = {
        requireEntry().pushWord(index)
        requireEntry().wordCount().toInt()
    }) { count -> update { it.copy(wordCount = count) } }

    fun popWord() {
        checkOwner()
        if (!available() || state.value.editingWord != null || state.value.pendingWordTarget != null) return
        prefix?.clear()
        update { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
        submit(work = {
            requireEntry().popWord()
            requireEntry().wordCount().toInt()
        }) { count ->
            shownWords?.clear(count)
            update { it.copy(wordCount = count, wordsRejected = false) }
        }
    }

    fun finishWords() = submit(work = { requireEntry().finishWords() }) {
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE) }
    }

    /** Ownership transfers on entry, including rejection/busy/closing paths. */
    fun choosePassphrase(bytes: ByteArray) {
        if (state.value.seedOnDemandSigning) {
            signSavedSeedTransaction(bytes)
            return
        }
        submit(cleanup = { bytes.fill(0) }, work = {
            requireEntry().choosePassphraseClearing(bytes)
        }, then = {
            val profile = selectedProfile
            if (profile != null) establishSeedProfile(profile)
            else seedEnrollmentSelection?.let { (account, type) -> establishSeedWallet(account, type) }
        }) { publicFingerprint ->
            clearInputBuffers()
            fingerprint = publicFingerprint
            val text = publicFingerprint.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
            update { it.copy(page = if (selectedProfile == null) HostPage.FINGERPRINT else HostPage.PROFILE_VERIFY,
                fingerprint = text, passphraseUsed = bytes.isNotEmpty(), passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0) }
        }
    }

    private fun signSavedSeedTransaction(bytes: ByteArray) {
        try { checkOwner() } catch (failure: Exception) { bytes.fill(0); throw failure }
        val review = state.value.review
        val currentTransaction = transaction
        val currentEntry = entry
        if (!available() || !state.value.seedOnDemandSigning || review == null ||
            currentTransaction == null || currentEntry == null) {
            bytes.fill(0)
            return
        }
        val passphraseUsed = bytes.isNotEmpty()
        clearInputBuffers()
        val started = generation
        val observer = transactionObserver(review, started)
        update { it.copy(
            page = HostPage.SIGNING,
            passphraseUsed = passphraseUsed,
            passphraseLength = 0,
            passphraseReviewing = false,
            unicodeDigits = 0,
            signProgress = null,
            signReason = null,
            signedPsbt = null,
            error = null,
        ) }
        submit(cleanup = { bytes.fill(0) }, work = {
            val status = currentTransaction.signWithSeed(review.transactionId, currentEntry, bytes, observer)
            val signed = if (status.state == SignState.EXPORT) currentTransaction.signedPsbt() else null
            status to signed
        }) { result ->
            entry?.endImport()
            entry?.close()
            entry = null
            update { it.copy(seedOnDemandSigning = false) }
            applyTransactionSigningResult(result)
        }
    }

    private fun establishSeedProfile(profile: WalletEnrollmentResult) {
        submit(work = {
            val established = requireEntry().confirmProfile(profile.account)
            wallet = established
            entry?.close()
            entry = null
            val snapshot = established.snapshot()
            Pair(snapshot, established.address(AddressChain.RECEIVE, 0u))
        }, then = ::showPsbtScanner) { (snapshot, address) ->
            if (checkWalletNetwork(snapshot)) update { it.copy(page = HostPage.WALLET, wallet = snapshot,
                fingerprint = profile.account.masterFingerprint, receiveAddress = address, wordCount = 0,
                cardMode = false, cardIdentityKey = null) }
        }
    }

    fun confirmFingerprint() {
        checkOwner()
        if (!available() || state.value.page != HostPage.FINGERPRINT) return
        if (requireSessionNetwork() == null) return
        showAccountSelection(HostPage.FINGERPRINT, SEED_ACCOUNT_TYPES)
    }

    private fun establishSeedWallet(account: UInt, type: AccountType) {
        val network = requireSessionNetwork() ?: return
        submit(work = {
            val established = requireEntry().confirmWithType(requireNotNull(fingerprint), network, account, type)
            wallet = established
            entry?.close()
            entry = null
            val snapshot = established.snapshot()
            Triple(snapshot, if (snapshot.descriptor.isEmpty()) null else established.address(AddressChain.RECEIVE, 0u),
                publishEnrollmentAccount(established))
        }, then = ::previewImportedEnrollmentPolicy) { (snapshot, address, enrollment) ->
            if (checkWalletNetwork(snapshot)) {
                update { it.copy(page = HostPage.WALLET, accountSelection = null, wallet = snapshot,
                    receiveAddress = address, wordCount = 0, cardMode = false, cardIdentityKey = null,
                    enrollmentAccount = enrollment) }
                if (enrollmentPolicy == null) consumePendingInitialPsbt()
            }
        }
    }

    fun changeAccount(account: UInt, accountType: AccountType = state.value.wallet?.accountType ?: AccountType.P2WPKH) {
        checkOwner()
        if (selectedProfile != null) return
        if (!available() || requireSessionNetwork() == null) return
        if (account >= 0x80000000u || (accountType == AccountType.P2SH_MULTISIG && account != 0u)) {
            update { it.copy(error = HostError.INVALID_ACCOUNT) }
            return
        }
        val current = state.value.wallet
        if (current?.account == account && current.accountType == accountType) {
            update { it.copy(page = HostPage.WALLET, editingAccount = false, error = null) }
            return
        }
        if (state.value.cardMode && current != null) {
            if (!available() || state.value.page != HostPage.ACCOUNT) return
            pendingCardAccount = account
            pendingCardAccountType = accountType
            cardReturnPage = HostPage.ACCOUNT
            val currentWallet = wallet ?: return
            submit(work = {
                transaction?.close()
                transaction = null
                currentWallet.closeCardAuthorization()
                currentWallet.hasCardSessionPin()
            }) { sessionPin ->
                val token = cardAttemptGate.begin()
                update { it.copy(
                    page = HostPage.CARD_REAUTHORIZE,
                    cardTargetAccount = account,
                    cardMessage = null,
                    cardWaitingForTap = sessionPin,
                    cardSessionPin = sessionPin,
                    cardAttemptToken = token,
                    cardPinRevision = it.cardPinRevision + 1,
                    review = null,
                    rejection = null,
                    reviewConfirmed = false,
                    detailAddress = null,
                    signProgress = null,
                    signReason = null,
                    signedPsbt = null,
                    accountExport = null,
                    addressRows = emptyList(),
                    addressQr = null,
                    addressLookup = null,
                    scanError = null,
                    scanRevision = it.scanRevision + 1,
                ) }
            }
            return
        }
        submit(work = {
            transaction?.close(); transaction=null
            requireNotNull(wallet).changeAccountType(account, accountType)
            val currentWallet = requireNotNull(wallet)
            val snapshot = currentWallet.snapshot()
            Pair(snapshot, if (snapshot.descriptor.isEmpty()) null else currentWallet.address(AddressChain.RECEIVE, 0u))
        }) { result -> if (checkWalletNetwork(result.first)) update { it.copy(page = HostPage.WALLET, wallet = result.first, receiveAddress = result.second, editingAccount = false,review=null,rejection=null,reviewConfirmed=false,detailAddress=null,signProgress=null,signReason=null,signedPsbt=null,accountExport=null,addressRows=emptyList(),addressQr=null,addressLookup=null,scanError=null,scanRevision=it.scanRevision+1) } }
    }

    /** Core establishes the wallet only after the user confirms the previewed fingerprint. */
    fun confirmCardWalletFingerprint() = finishCardWalletFingerprint(temporary = false)

    fun confirmTemporaryCardWallet() = finishCardWalletFingerprint(temporary = true)

    private fun finishCardWalletFingerprint(temporary: Boolean) {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_FINGERPRINT || state.value.cardMode) return
        val result = cardCandidate ?: return
        val snapshot = result.snapshot ?: return
        if (!checkWalletNetwork(snapshot)) return
        wallet = checkNotNull(result.candidate)
        cardCandidate = null
        cardIdentity?.close()
        cardIdentity = null
        if (temporary) enrollmentPolicy = null
        update { it.copy(page = HostPage.WALLET, wallet = snapshot,
            fingerprint = result.fingerprint, cardMode = true, cardSessionPin = cardSessionPinRetained(requireNotNull(wallet)),
            cardFingerprintPreview = null, cardWalletReference = null, cardTargetAccount = null, cardWaitingForTap = false,
            canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
            enrollingWallet = it.enrollingWallet && !temporary, temporaryCard = it.temporaryCard || temporary) }
        if (state.value.enrollingWallet && !snapshot.accountType.isMultisig) {
            submit(work = { requireNotNull(wallet).confirmedProfileAccount() }, then = ::saveWalletEnrollment) { account ->
                update { it.copy(enrollmentAccount = account) }
            }
        } else if (!temporary) {
            previewImportedEnrollmentPolicy()
        } else if (enrollmentPolicy == null) {
            consumePendingInitialPsbt()
        }
    }

    fun showMultisigScanner() {
        checkOwner()
        if (selectedProfile != null) return
        if (available() && state.value.page == HostPage.WALLET && state.value.wallet?.accountType?.isMultisig == true) {
            update { it.copy(page = HostPage.POLICY_SCAN, scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
        }
    }

    private fun previewMultisig(text: String) = submitMultisigPreview {
        requireNotNull(wallet).previewMultisig(text)
    }

    private fun previewMultisigUrOutput(cbor: ByteArray) = submitMultisigPreview {
        requireNotNull(wallet).previewMultisigUrOutput(cbor)
    }

    private fun submitMultisigPreview(load: () -> MultisigPreview) {
        submit(work = {
            try {
                val requested = enrollmentPolicy?.descriptor
                load().takeIf { requested == null || requested == it.descriptor }
            }
            catch (_: SessionException) { null }
        }) { preview ->
            if (preview == null) {
                update { it.copy(scanError = "配置无效，或与本机账户、脚本类型及网络不一致。", scanPercent = 0) }
            } else {
                update { it.copy(page = HostPage.POLICY_REVIEW, multisigPreview = preview, scanError = null, scanPercent = 0) }
            }
        }
    }

    fun confirmMultisig() {
        checkOwner()
        if (selectedProfile != null) return
        val preview = state.value.multisigPreview ?: return
        if (!available() || state.value.page != HostPage.POLICY_REVIEW) return
        submit(work = {
            val current = requireNotNull(wallet)
            current.confirmMultisig(preview)
            transaction?.close()
            transaction = null
            Triple(current.snapshot(), current.address(AddressChain.RECEIVE, 0u), publishEnrollmentAccount(current))
        }) { (snapshot, address, enrollment) ->
            update { it.copy(page = HostPage.WALLET, wallet = snapshot, receiveAddress = address, multisigPreview = null,
                enrollmentAccount = enrollment) }
        }
    }

    fun showAccountQr() {
        checkOwner()
        if(state.value.page!=HostPage.WALLET)return
        submit(work={requireNotNull(wallet).exportAccount()}) {data ->
            update {it.copy(page=HostPage.ACCOUNT_QR,accountExport=data)}
        }
    }
    fun returnToWallet() {
        checkOwner()
        if(available() && state.value.page in listOf(HostPage.ACCOUNT_QR,HostPage.POLICY_REVIEW,HostPage.ADDRESS,HostPage.ADDRESS_SCAN,HostPage.ADDRESS_RESULT)) {
            update {it.copy(page=HostPage.WALLET,multisigPreview=null,accountExport=null,addressRows=emptyList(),addressQr=null,addressLookup=null,scanError=null,scanRevision=it.scanRevision+1)}
        }
    }
    fun showAddress() {
        checkOwner()
        if(state.value.page==HostPage.WALLET && !state.value.wallet?.descriptor.isNullOrEmpty())loadAddressPage(AddressChain.RECEIVE,0)
    }
    fun showAddressPage(chain:AddressChain,page:Int) {
        checkOwner()
        if(state.value.page==HostPage.ADDRESS && page in 0 until ADDRESS_PAGES)loadAddressPage(chain,page)
    }
    private fun loadAddressPage(chain:AddressChain,page:Int) {
        submit(work={
            val current=requireNotNull(wallet)
            List(ADDRESS_PAGE_SIZE) {current.address(chain,(page*ADDRESS_PAGE_SIZE+it).toUInt())}
        }) {rows ->
            update {it.copy(page=HostPage.ADDRESS,addressChain=chain,addressPage=page,addressRows=rows,addressQr=null,addressLookup=null)}
        }
    }
    fun showAddressQr(index:UInt) {
        checkOwner()
        val first=(state.value.addressPage*ADDRESS_PAGE_SIZE).toUInt()
        if(available() && state.value.page==HostPage.ADDRESS && index>=first && index<first+state.value.addressRows.size.toUInt()) {
            update {it.copy(addressQr=index)}
        }
    }
    fun hideAddressQr() {
        checkOwner()
        update {it.copy(addressQr=null)}
    }
    fun showAddressScanner() {
        checkOwner()
        if(available() && state.value.page in listOf(HostPage.ADDRESS,HostPage.ADDRESS_RESULT)) {
            update {it.copy(page=HostPage.ADDRESS_SCAN,addressQr=null,addressLookup=null,scanError=null,scanRevision=it.scanRevision+1)}
        }
    }
    fun returnToAddressList() {
        checkOwner()
        if(available() && state.value.page==HostPage.ADDRESS_RESULT)update {it.copy(page=HostPage.ADDRESS,addressLookup=null)}
    }
    /** Core searches the bounded range (docs/04 section 3 item 6); the shell only shows the outcome. */
    private fun lookupScannedAddress(text:String) {
        update {it.copy(page=HostPage.ADDRESS_RESULT,addressLookup=null)}
        submit(work={
            try { AddressLookupView(text,requireNotNull(wallet).findAddress(text),false) }
            catch(failure:SessionException) {
                if(failure !is SessionException.InvalidAddress)throw failure
                AddressLookupView(text,null,true)
            }
        }) {result ->update {it.copy(addressLookup=result)}}
    }

    fun showAccountSettings() {
        checkOwner()
        if (selectedProfile != null) return
        if (available() && state.value.page == HostPage.WALLET) update { it.copy(page = HostPage.ACCOUNT, editingAccount = true) }
    }
    fun keepAccount() {
        checkOwner()
        if (available() && state.value.page == HostPage.ACCOUNT && state.value.editingAccount) {
            update { it.copy(page = HostPage.WALLET, editingAccount = false) }
        }
    }

    fun showCardAccountSelection() {
        checkOwner()
        if (!available() || !cameraPermissionGranted || state.value.page !in cardEntryPages ||
            !state.value.connectivity.offline || state.value.wallet != null || !supportsPinFirstTap(cardModel)) return
        // Pre-tap upper bound from Rust; the tapped card's capabilities still decide the account read.
        showAccountSelection(HostPage.CARD_ACTIONS, cardModelInfo(cardModel).accountTypes)
    }

    private fun showAccountSelection(returnPage: HostPage, types: List<AccountType>) {
        val fixed = enrollmentPolicy?.accountNumber
        update { it.copy(page = HostPage.ACCOUNT,
            accountSelection = AccountSelection(returnPage, if (fixed == null) types else types.filter { it == AccountType.P2WSH }, fixed),
            cardInitFinished = false) }
    }

    fun applyAccountSelection(account: UInt, type: AccountType) {
        checkOwner()
        if (!available() || state.value.page != HostPage.ACCOUNT) return
        val selection = state.value.accountSelection ?: return
        if (type !in selection.types || account >= 0x80000000u ||
            (selection.fixedAccount != null && account != selection.fixedAccount)) return
        if (selection.returnPage == HostPage.IMPORT && state.value.enrollingWallet) {
            seedEnrollmentSelection = account to type
            update { it.copy(page = HostPage.HOME, accountSelection = null) }
            beginImport()
        } else if (selection.returnPage == HostPage.FINGERPRINT) {
            establishSeedWallet(account, type)
        } else {
            val activeProbe = when {
                selection.returnPage != HostPage.CARD_FIRST_TAP -> true
                state.value.satochipFirstUseFallback -> true
                cardModel == CardModel.KEYCARD4 -> keycardProbe?.isConfirmed() == true
                else -> satochipProbe?.isConfirmed() == true
            }
            if (!activeProbe) {
                expireCardConfirmation()
                return
            }
            cardSetupAccount = account
            cardSetupType = type
            when (selection.returnPage) {
                HostPage.CARD_FIRST_TAP -> {
                    // The signing entry picks the account after the identity check; the next tap sends PIN.
                    update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
                        keycardPinAllowed = true, cardWaitingForTap = false) }
                }
                HostPage.CARD_REAUTHORIZE -> {
                    update { it.copy(page = HostPage.CARD_REAUTHORIZE, accountSelection = null,
                        cardWaitingForTap = false, cardMessage = null) }
                }
                else -> showCardFirstTap()
            }
        }
    }

    fun reselectCardAccount() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || state.value.cardMode) return
        if (cardIdentity != null) {
            showAccountSelection(HostPage.CARD_REAUTHORIZE, cardModelInfo(cardModel).accountTypes)
        } else {
            cancelCardIdentityFlow()
            showCardAccountSelection()
        }
    }

    fun leaveAccountSelection() {
        checkOwner()
        if (!available() || state.value.page != HostPage.ACCOUNT) return
        val selection = state.value.accountSelection
        if (selection == null) {
            keepAccount()
        } else if (selection.returnPage == HostPage.IMPORT && state.value.enrollingWallet) {
            endSession()
        } else if (selection.returnPage == HostPage.CARD_FIRST_TAP) {
            // Leaving the account page revokes the confirmed probe instead of keeping it usable.
            cancelCardIdentityFlow()
        } else {
            update { it.copy(page = selection.returnPage, accountSelection = null) }
        }
    }

    /** Starts a card session; its first tap will lock the card identity for this session. */
    fun showCardFirstTap() {
        checkOwner()
        if (selectedProfile != null) return
        val current = state.value
        val selectingCard = current.page == HostPage.ACCOUNT &&
            current.accountSelection?.returnPage == HostPage.CARD_ACTIONS
        if (!available() || !cameraPermissionGranted || (current.page !in cardEntryPages && !selectingCard) ||
            state.value.wallet != null || !state.value.connectivity.offline || !supportsPinFirstTap(cardModel)) return
        if (!freezeNetwork()) return
        clearCardIdentityFlow()
        nativeSessionStarted = true
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null, cardIdentityKey = null,
            cardFingerprintPreview = null, cardTargetAccount = null,
            cardMode = false, cardMessage = null, cardWaitingForTap = false,
            cardAttemptToken = token, cardPinRevision = it.cardPinRevision + 1) }
    }

    /**
     * Cross-family signing entry: no pre-tap family selection. One zero-PIN tap identifies
     * Satochip 0.12 / 0.16 or Keycard 4.0, detects blank cards for direct initialization, and
     * verifies identity against the unified on-device registry.
     */
    fun beginCardSign(explicitModel: CardModel? = null) {
        checkOwner()
        if (selectedProfile != null) return
        val current = state.value
        if (!available() || !cameraPermissionGranted || !current.connectivity.offline || wallet != null) return
        if (current.page !in setOf(
                HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_FIRST_TAP,
                HostPage.CARD_VERSION, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY,
            )) return
        // A damaged registry must never degrade into an unregistered card.
        if (runCatching { requireNotNull(keycardRegistry).readAll() }.isFailure) {
            update { it.copy(page = HostPage.CARD_ACTIONS) }
            showKeycardRegistry()
            return
        }
        when (explicitModel) {
            null -> startCrossFamilyTap(verifyOnly = false, verifyReturn = HostPage.HOME)
            CardModel.KEYCARD4 -> {
                cardModel = CardModel.KEYCARD4
                cardVersionResolved = true
                if (!keycardResetResolved()) return
                startKeycardTap(expectedIdentity = null, recovery = false, matchRegistry = true)
            }
            CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> {
                cardModel = explicitModel
                cardVersionResolved = true
                startSatochipTap(expectedModel = explicitModel, expectedIdentity = null, recovery = false, matchRegistry = true)
            }
        }
    }

    /** Retries cross-family probing on the first-tap screen after an auto-detection failure. */
    fun retryCardProbeTap() {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.cardWaitingForTap ||
            !current.cardProbeFailed || !current.connectivity.offline) return
        val token = cardAttemptGate.begin()
        update { it.copy(cardWaitingForTap = true, cardProbeFailed = false, cardBlankGuide = null,
            cardAttemptToken = token, cardMessage = null, error = null) }
    }

    /** Routes a blank / uninitialized card detected during signing directly into its initialization flow. */
    fun startInitFromBlankCard(words: List<String>) {
        checkOwner()
        val current = state.value
        val guide = current.cardBlankGuide ?: return
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.connectivity.offline ||
            wallet != null || current.temporaryCard || enrollmentPolicy != null) return
        val effectiveWords = if (words.isNotEmpty()) words else pendingInitWords
        val frozenNetwork = sessionNetwork ?: current.homeNetwork
        clearCardIdentityFlow()
        cardModel = guide.model
        cardVersionResolved = true
        when (guide.model) {
            CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> {
                sessionNetwork = frozenNetwork
                nativeSessionStarted = true
                activeCardInit = CardInitFlow(
                    FfiCardInitPorts(registry = keycardRegistry),
                    cardInitHost,
                    frozenNetwork,
                    guide.model,
                )
                update { it.copy(page = HostPage.CARD_INIT, cardBlankGuide = null, cardAutoDetect = false,
                    cardProbeFailed = false, cardWaitingForTap = false, cardMessage = null,
                    error = null, cardInitFinished = false) }
                cardInit.start(effectiveWords)
            }
            CardModel.KEYCARD4 -> {
                val kc = guide.keycardState
                nativeSessionStarted = false
                sessionNetwork = null
                when {
                    guide.keycardPendingReset && kc != null -> {
                        update { it.copy(page = HostPage.KEYCARD_MANAGE, cardBlankGuide = null, cardAutoDetect = false,
                            cardProbeFailed = false, cardWaitingForTap = false, keycardManage = null,
                            keycardResetIntent = false, cardMessage = null, error = null) }
                        keycardManage.startWithState(kc)
                    }
                    kc == null || !kc.hasIdentity -> {
                        update { it.copy(page = HostPage.CARD_ACTIONS, cardBlankGuide = null, cardAutoDetect = false,
                            cardProbeFailed = false, cardWaitingForTap = false, cardMessage = null, error = null) }
                        beginKeycardSetup()
                    }
                    !kc.pinSet -> {
                        update { it.copy(page = HostPage.CARD_ACTIONS, cardBlankGuide = null, cardAutoDetect = false,
                            cardProbeFailed = false, cardWaitingForTap = false, cardMessage = null, error = null) }
                        startKeycardCredentials(kc.identityPublicKey)
                    }
                    else -> {
                        update { it.copy(cardBlankGuide = null, cardAutoDetect = false,
                            cardProbeFailed = false, cardWaitingForTap = false, cardMessage = null, error = null) }
                        startKeycardWallet(kc.identityPublicKey, effectiveWords)
                    }
                }
            }
        }
    }

    /** 签名交易: one tap identifies and verifies a Satochip card without PIN, then account, then PIN tap. */
    fun beginSatochipSign() {
        checkOwner()
        val current = state.value
        if (!available() || cardModel == CardModel.KEYCARD4 ||
            !cameraPermissionGranted || !current.connectivity.offline || wallet != null) return
        if (current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_FIRST_TAP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY)) return
        // A damaged registry must not degrade into an unregistered card; reuse its recovery page.
        if (runCatching { requireNotNull(keycardRegistry).readSatochip() }.isFailure) { showKeycardRegistry(); return }
        startSatochipTap(expectedModel = null, expectedIdentity = null, recovery = false, matchRegistry = true)
    }

    /** 签名交易: one tap identifies a Keycard, then the account is chosen, then the PIN tap. */
    fun beginKeycardSign() {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_IDENTIFY) ||
            cardModel != CardModel.KEYCARD4 ||
            !cameraPermissionGranted || !current.connectivity.offline || wallet != null || !keycardResetResolved()) return
        // A damaged registry must not degrade into an unregistered card; reuse its recovery page.
        if (runCatching { requireNotNull(keycardRegistry).read() }.isFailure) { showKeycardRegistry(); return }
        startKeycardTap(expectedIdentity = null, recovery = false, matchRegistry = true)
    }

    /** 卡片工具 → 已登记卡片 → 核验其他卡: cross-family zero-PIN probe, never confirms or opens PIN input. */
    fun beginKeycardVerify() {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in setOf(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY) ||
            !cameraPermissionGranted || !current.connectivity.offline ||
            wallet != null) return
        if (runCatching { requireNotNull(keycardRegistry).readAll() }.isFailure) { showKeycardRegistry(); return }
        startCrossFamilyTap(verifyOnly = true, verifyReturn = current.page)
    }

    /** 重置卡片: identify the card read-only, then continue through the existing reset flow. */
    fun beginKeycardReset() {
        checkOwner()
        val current = state.value
        if (!available() || current.page !in setOf(HostPage.CARD_ACTIONS, HostPage.CARD_IDENTIFY) ||
            cardModel != CardModel.KEYCARD4 ||
            current.wallet != null || !current.connectivity.offline) return
        clearInputBuffers()
        update { it.copy(page = HostPage.KEYCARD_MANAGE, keycardManage = null, keycardResetIntent = true, error = null) }
        keycardManage.start()
    }

    private fun startCrossFamilyTap(
        verifyOnly: Boolean,
        verifyReturn: HostPage,
    ) {
        if (!available() || !cameraPermissionGranted || !state.value.connectivity.offline ||
            wallet != null || !freezeNetwork()) return
        clearCardIdentityFlow()
        keycardMatchRegistry = true
        keycardVerifyOnly = verifyOnly
        keycardVerifyReturn = verifyReturn
        nativeSessionStarted = true
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
            cardAutoDetect = true, cardBlankGuide = null, cardProbeFailed = false,
            cardWaitingForTap = true, cardAttemptToken = token,
            keycardIdentityStatus = null, satochipIdentityStatus = null,
            satochipFirstUseFallback = false, canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
            keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = false,
            keycardVerifiedKey = null, keycardMatchedRecord = null,
            keycardVerifyOnly = verifyOnly,
            cardMessage = null, error = null) }
    }

    private fun startKeycardTap(
        expectedIdentity: ByteArray?,
        recovery: Boolean,
        matchRegistry: Boolean = false,
        verifyOnly: Boolean = false,
        verifyReturn: HostPage = HostPage.CARD_ACTIONS,
        recoveryLabel: String? = null,
    ) {
        if (!available() || cardModel != CardModel.KEYCARD4 ||
            !cameraPermissionGranted || !state.value.connectivity.offline || wallet != null || !freezeNetwork()) return
        clearCardIdentityFlow()
        keycardExpectedIdentity = expectedIdentity?.copyOf()
        keycardRecoveryKey = if (recovery) expectedIdentity?.copyOf() else null
        keycardRecoveryPendingLabel = if (recovery) recoveryLabel else null
        keycardMatchRegistry = matchRegistry
        keycardVerifyOnly = verifyOnly
        keycardVerifyReturn = verifyReturn
        nativeSessionStarted = true
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
            cardWaitingForTap = true, cardAttemptToken = token,
            keycardIdentityStatus = null, satochipIdentityStatus = null,
            satochipFirstUseFallback = false, canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
            keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = recovery,
            keycardVerifiedKey = null, keycardMatchedRecord = null,
            keycardVerifyOnly = verifyOnly,
            cardMessage = null, error = null) }
    }

    private fun startSatochipTap(
        expectedModel: CardModel?,
        expectedIdentity: ByteArray?,
        recovery: Boolean,
        matchRegistry: Boolean = false,
        verifyOnly: Boolean = false,
        verifyReturn: HostPage = HostPage.CARD_ACTIONS,
        recoveryLabel: String? = null,
    ) {
        if (!available() || cardModel == CardModel.KEYCARD4 ||
            !cameraPermissionGranted || !state.value.connectivity.offline || wallet != null || !freezeNetwork()) return
        clearCardIdentityFlow()
        satochipExpectedModel = expectedModel
        keycardExpectedIdentity = expectedIdentity?.copyOf()
        keycardRecoveryKey = if (recovery) expectedIdentity?.copyOf() else null
        keycardRecoveryPendingLabel = if (recovery) recoveryLabel else null
        keycardMatchRegistry = matchRegistry
        keycardVerifyOnly = verifyOnly
        keycardVerifyReturn = verifyReturn
        nativeSessionStarted = true
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
            cardWaitingForTap = true, cardAttemptToken = token,
            keycardIdentityStatus = null, satochipIdentityStatus = null,
            satochipFirstUseFallback = false, canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
            keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = recovery,
            keycardVerifiedKey = null, keycardMatchedRecord = null,
            keycardVerifyOnly = verifyOnly,
            cardMessage = null, error = null) }
    }

    fun confirmKeycardIdentity() = confirmCardIdentity()

    fun acceptUnknownKeycardRisk() = acceptUnknownCardRisk()

    fun confirmCardIdentity() = confirmProbe(acceptUnknownRisk = false)

    fun acceptUnknownCardRisk() = confirmProbe(acceptUnknownRisk = true)

    fun acceptUnregisteredSatochip012Fallback() {
        checkOwner()
        if (selectedProfile != null) return
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.keycardPinAllowed ||
            current.keycardRecovering || current.cardWaitingForTap || keycardVerifyOnly ||
            cardModel != CardModel.SATOCHIP_V0_12 ||
            current.satochipIdentityStatus != SatochipIdentityStatus.UNREGISTERED_V0_12 ||
            !cardAttemptGate.accepts(current.cardAttemptToken)) return
        clearKeycardProbe()
        keycardUnknownMode = true
        update { it.copy(satochipFirstUseFallback = true, keycardPinAllowed = false, keycardCanAcceptRisk = false) }
        showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
    }

    private fun confirmProbe(acceptUnknownRisk: Boolean, afterRead: Boolean = false) {
        checkOwner()
        if (selectedProfile != null && acceptUnknownRisk) return
        val current = state.value
        // The read has released its operation lock when this runs from its success callback.
        if (closing || !current.foreground || (current.busy && !afterRead) || current.page != HostPage.CARD_FIRST_TAP || current.keycardPinAllowed ||
            current.keycardRecovering || current.cardWaitingForTap || !cardAttemptGate.accepts(current.cardAttemptToken)) return
        if (acceptUnknownRisk && !current.keycardCanAcceptRisk) return
        if (keycardVerifyOnly) return
        if (cardModel == CardModel.KEYCARD4) {
            if (!acceptUnknownRisk && current.keycardIdentityStatus != KeycardIdentityStatus.REGISTERED) return
            val probe = keycardProbe ?: return
            try {
                if (acceptUnknownRisk) probe.confirmUnknownRisk() else probe.confirm()
                keycardUnknownMode = acceptUnknownRisk
                if (keycardMatchRegistry) {
                    // The signing entry keeps the confirmed handle open while the account is chosen.
                    update { it.copy(keycardPinAllowed = false, keycardCanAcceptRisk = false) }
                    if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
                } else {
                    update { it.copy(keycardPinAllowed = true, keycardCanAcceptRisk = false) }
                }
            } catch (_: SessionException) {
                clearKeycardProbe()
                update { it.copy(keycardIdentityStatus = null, keycardCanAcceptRisk = false,
                    cardMessage = "本次身份核验已失效，请返回后重新贴卡。") }
            }
            return
        }
        if (!acceptUnknownRisk && current.satochipIdentityStatus != SatochipIdentityStatus.REGISTERED) return
        val probe = satochipProbe ?: return
        try {
            if (acceptUnknownRisk) probe.confirmUnknownRisk() else probe.confirm()
            keycardUnknownMode = acceptUnknownRisk
            update { it.copy(keycardPinAllowed = false, keycardCanAcceptRisk = false, satochipFirstUseFallback = false) }
            if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
        } catch (_: SessionException) {
            clearKeycardProbe()
            update { it.copy(satochipIdentityStatus = null, keycardCanAcceptRisk = false,
                cardMessage = "本次身份核验已失效，请返回后重新贴卡。") }
        }
    }

    private fun selectSavedCardAccount() {
        val profile = selectedProfile ?: return
        cardSetupAccount = selectedAccountNumber
        cardSetupType = profile.account.accountType
        update { it.copy(keycardPinAllowed = true, cardWaitingForTap = false, accountSelection = null) }
    }

    private fun useBackupWithoutRegistration(): Boolean {
        val current = state.value
        if (!cardBackupReturnToSign || !current.enrollingWallet && !current.temporaryCard) return false
        cardBackupReturnToSign = false
        keycardRecoveryKey = null
        keycardRecoveryPendingLabel = null
        keycardExpectedIdentity = null
        satochipExpectedModel = null
        keycardMatchRegistry = true
        update { it.copy(keycardRecovering = false, keycardSelected = null, cardWaitingForTap = false) }
        return true
    }

    private fun handleKeycardTap(channel: CardChannel, token: Long) {
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.cardWaitingForTap ||
            !cardAttemptGate.accepts(token)) {
            channel.close()
            return
        }
        keycardChannel = channel
        val closeChannel = {
            channel.close()
            if (keycardChannel === channel) keycardChannel = null
        }
        if (!current.keycardPinAllowed) {
            val expectedIdentity = keycardExpectedIdentity
            val matchRegistry = keycardMatchRegistry
            val verifyOnly = keycardVerifyOnly
            submitCardFlow(token, cleanup = closeChannel, discard = { it.close() }, work = {
                CardChannelAdapter(channel).use { adapter ->
                    if (matchRegistry) {
                        // A damaged registry fails the probe instead of trusting the card.
                        val registered = requireNotNull(keycardRegistry).read().map { it.key }
                        KeycardIdentityProbe.probeAgainstRegistry(adapter, registered)
                    } else {
                        KeycardIdentityProbe.probe(adapter, expectedIdentity)
                    }
                }
            }) { probe ->
                val recoveryKey = keycardRecoveryKey
                if (recoveryKey != null) {
                    val matched = probe.status() == KeycardIdentityStatus.REGISTERED
                    if (matched && useBackupWithoutRegistration()) {
                        keycardProbe = probe
                        update { it.copy(keycardIdentityStatus = KeycardIdentityStatus.REGISTERED,
                            keycardVerifiedKey = authentikeyHex(recoveryKey), keycardCanAcceptRisk = false) }
                        confirmProbe(acceptUnknownRisk = false, afterRead = true)
                        return@submitCardFlow
                    }
                    val pendingLabel = keycardRecoveryPendingLabel
                    probe.cancel()
                    probe.close()
                    keycardRecoveryKey = null
                    keycardRecoveryPendingLabel = null
                    keycardExpectedIdentity = null
                    nativeSessionStarted = false
                    sessionNetwork = null
                    if (matched) {
                        val resumeSigning = cardBackupReturnToSign
                        cardBackupReturnToSign = false
                        authenticateRegistryWrite(
                            title = "恢复已登记卡片",
                            description = "验证设备锁屏凭据后保存恢复的卡片记录。",
                        ) { authResult ->
                            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                                val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                                update { it.copy(page = HostPage.KEYCARD_REGISTRY,
                                    keycardRecords = records.getOrDefault(emptyList()),
                                    keycardSelected = null, keycardRecovering = false, cardWaitingForTap = false,
                                    keycardRegistryDamaged = records.isFailure,
                                    keycardRegistryError = deviceAuthFailureMessage(authResult, "尚未保存恢复的卡片记录。")) }
                                return@authenticateRegistryWrite
                            }
                            try {
                                val registry = requireNotNull(keycardRegistry)
                                registry.addFromBackup(recoveryKey, CardModel.KEYCARD4, pendingLabel)
                                if (resumeSigning) {
                                    beginCardSign()
                                } else {
                                    val records = registry.readAll()
                                    update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecovering = false,
                                        cardWaitingForTap = false, keycardSelected = null, keycardRecords = records,
                                        keycardRegistryError = null, keycardRegistryDamaged = false) }
                                }
                            } catch (_: Exception) {
                                val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                                update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecords = records.getOrDefault(emptyList()),
                                    keycardSelected = null, keycardRecovering = false, cardWaitingForTap = false,
                                    keycardRegistryDamaged = records.isFailure,
                                    keycardRegistryError = "无法保存登记记录，或该卡已登记；请检查存储并重试。") }
                            }
                        }
                    } else {
                        update { it.copy(keycardIdentityStatus = KeycardIdentityStatus.MISMATCH,
                            cardWaitingForTap = false, cardMessage = "卡片与备份不匹配，未保存记录。") }
                    }
                    return@submitCardFlow
                }
                val key = probe.identityPublicKey()
                val matched = if (matchRegistry && probe.status() == KeycardIdentityStatus.REGISTERED) {
                    try { requireNotNull(keycardRegistry).read().single { it.key.contentEquals(key) } }
                    catch (_: Exception) {
                        probe.cancel()
                        probe.close()
                        update { it.copy(cardWaitingForTap = false,
                            cardMessage = "无法读取匹配的登记记录，请返回后检查登记库。") }
                        return@submitCardFlow
                    }
                } else null
                keycardProbe = probe
                val status = if (verifyOnly) probe.issuerStatus() else probe.status()
                update { it.copy(keycardIdentityStatus = status,
                    keycardVerifiedKey = authentikeyHex(key), keycardMatchedRecord = matched,
                    keycardCanAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    cardWaitingForTap = false) }
                if (!verifyOnly && status == KeycardIdentityStatus.REGISTERED) {
                    confirmProbe(acceptUnknownRisk = false, afterRead = true)
                }
            }
            return
        }

        val probe = keycardProbe
        val network = requireSessionNetwork()
        val pin = takePendingCardPin()
        if (probe == null || network == null || pin == null) {
            pin?.cancel()
            closeChannel()
            cancelCardIdentityFlow()
            return
        }
        val account = cardSetupAccount
        val type = cardSetupType
        val unknown = keycardUnknownMode
        submitCardFlow(token, cleanup = {
            pin.cancel()
            closeChannel()
            if (keycardProbe === probe) clearKeycardProbe()
        }, discard = { it.close() }, onFailure = {
            update { it.copy(keycardPinAllowed = false, keycardIdentityStatus = null, keycardCanAcceptRisk = false,
                cardMessage = "本次身份核验已结束，请返回后重新贴卡。") }
        }, work = {
            val authorization = CardChannelAdapter(channel).use { probe.authorize(it, pin) }
            val identity = authorization.identity()
            try {
                readCardTap(authorization, identity, network, account, type, unknown)
            } catch (failure: Exception) {
                identity.close()
                throw failure
            }
        }) { result ->
            update { it.copy(keycardPinAllowed = false, keycardIdentityStatus = null) }
            applyCardTapResult(result)
        }
    }

    private fun handleSatochipTap(channel: CardChannel, token: Long) {
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.cardWaitingForTap ||
            !cardAttemptGate.accepts(token)) {
            channel.close()
            return
        }
        keycardChannel = channel
        val closeChannel = {
            channel.close()
            if (keycardChannel === channel) keycardChannel = null
        }
        if (!current.keycardPinAllowed) {
            val expectedModel = satochipExpectedModel
            val recoveryKey = keycardRecoveryKey
            val matchRegistry = keycardMatchRegistry
            val verifyOnly = keycardVerifyOnly
            submitCardFlow(token, cleanup = closeChannel, discard = { it.close() }, onFailure = {
                update { it.copy(satochipIdentityStatus = null, keycardCanAcceptRisk = false,
                    cardWaitingForTap = false, cardMessage = "未能完成 Satochip 身份探测，请重新贴卡或返回。") }
            }, work = {
                CardChannelAdapter(channel).use { adapter ->
                    when {
                        recoveryKey != null -> SatochipIdentityProbe.verifyBackupMatch(
                            adapter, requireNotNull(expectedModel), recoveryKey)
                        verifyOnly -> SatochipIdentityProbe.verifyOtherCard(
                            adapter, expectedModel, requireNotNull(keycardRegistry).readSatochip())
                        else -> SatochipIdentityProbe.probeAgainstRegistry(
                            adapter, expectedModel, requireNotNull(keycardRegistry).readSatochip())
                    }
                }
            }) { probe ->
                val detectedModel = probe.model()
                cardModel = detectedModel
                cardVersionResolved = true
                if (recoveryKey != null) {
                    val matched = probe.status() == SatochipIdentityStatus.REGISTERED
                    if (matched && useBackupWithoutRegistration()) {
                        satochipProbe = probe
                        update { it.copy(satochipIdentityStatus = SatochipIdentityStatus.REGISTERED,
                            keycardVerifiedKey = authentikeyHex(recoveryKey), keycardCanAcceptRisk = false) }
                        confirmProbe(acceptUnknownRisk = false, afterRead = true)
                        return@submitCardFlow
                    }
                    val pendingLabel = keycardRecoveryPendingLabel
                    probe.cancel()
                    probe.close()
                    keycardRecoveryKey = null
                    keycardRecoveryPendingLabel = null
                    keycardExpectedIdentity = null
                    satochipExpectedModel = null
                    nativeSessionStarted = false
                    sessionNetwork = null
                    if (matched) {
                        val resumeSigning = cardBackupReturnToSign
                        cardBackupReturnToSign = false
                        authenticateRegistryWrite(
                            title = "恢复已登记卡片",
                            description = "验证设备锁屏凭据后保存恢复的卡片记录。",
                        ) { authResult ->
                            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                                val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                                update { it.copy(page = HostPage.KEYCARD_REGISTRY,
                                    keycardRecords = records.getOrDefault(emptyList()),
                                    keycardSelected = null, keycardRecovering = false, cardWaitingForTap = false,
                                    satochipIdentityStatus = null,
                                    keycardRegistryDamaged = records.isFailure,
                                    keycardRegistryError = deviceAuthFailureMessage(authResult, "尚未保存恢复的卡片记录。")) }
                                return@authenticateRegistryWrite
                            }
                            try {
                                val registry = requireNotNull(keycardRegistry)
                                registry.addSatochipConfirmed(detectedModel, recoveryKey, KeycardRecordSource.BACKUP, pendingLabel)
                                if (resumeSigning) {
                                    beginCardSign()
                                } else {
                                    val records = registry.readAll()
                                    update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecovering = false,
                                        cardWaitingForTap = false, keycardSelected = null, keycardRecords = records,
                                        satochipIdentityStatus = null, keycardRegistryError = null, keycardRegistryDamaged = false) }
                                }
                            } catch (_: Exception) {
                                val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                                update { it.copy(page = HostPage.KEYCARD_REGISTRY, keycardRecords = records.getOrDefault(emptyList()),
                                    keycardSelected = null, keycardRecovering = false, cardWaitingForTap = false,
                                    satochipIdentityStatus = null,
                                    keycardRegistryDamaged = records.isFailure,
                                    keycardRegistryError = "无法保存登记记录，或该卡已登记；请检查存储并重试。") }
                            }
                        }
                    } else {
                        update { it.copy(satochipIdentityStatus = SatochipIdentityStatus.MISMATCH,
                            cardWaitingForTap = false, cardMessage = "卡片与备份不匹配，未保存记录。") }
                    }
                    return@submitCardFlow
                }
                val key = probe.identityPublicKey()
                val matched = if (matchRegistry && probe.status() == SatochipIdentityStatus.REGISTERED && key != null) {
                    try {
                        requireNotNull(keycardRegistry).readFor(detectedModel).single { it.key.contentEquals(key) }
                    } catch (_: Exception) {
                        probe.cancel()
                        probe.close()
                        update { it.copy(cardWaitingForTap = false,
                            cardMessage = "无法读取匹配的登记记录，请返回后检查登记库。") }
                        return@submitCardFlow
                    }
                } else null
                satochipProbe = probe
                val status = probe.status()
                update { it.copy(
                    satochipIdentityStatus = status,
                    keycardIdentityStatus = null,
                    keycardVerifiedKey = key?.let(::authentikeyHex),
                    keycardMatchedRecord = matched,
                    keycardCanAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    cardWaitingForTap = false,
                    cardMessage = null,
                ) }
                if (!verifyOnly && status == SatochipIdentityStatus.REGISTERED) {
                    confirmProbe(acceptUnknownRisk = false, afterRead = true)
                }
            }
            return
        }

        if (current.satochipFirstUseFallback) {
            if (cardIdentity != null) {
                closeChannel()
                return
            }
            val network = requireSessionNetwork() ?: run { closeChannel(); return }
            val pin = takePendingCardPin()
            if (pin == null) {
                closeChannel()
                cancelCardTapAttempt()
                return
            }
            val account = cardSetupAccount
            val type = cardSetupType
            submitCardFlow(token, cleanup = { pin.cancel(); closeChannel() }, discard = { it.close() }, work = {
                val authorization = CardTapAuthorization.firstUseForModel(CardChannelAdapter(channel), pin, cardModel)
                val identity = authorization.identity()
                try {
                    readCardTap(authorization, identity, network, account, type, unknownKeycard = true)
                } catch (failure: Exception) {
                    identity.close()
                    throw failure
                }
            }) { result ->
                update { it.copy(keycardPinAllowed = false, satochipIdentityStatus = null, satochipFirstUseFallback = false) }
                applyCardTapResult(result)
            }
            return
        }

        val probe = satochipProbe
        val network = requireSessionNetwork()
        val pin = takePendingCardPin()
        if (probe == null || network == null || pin == null) {
            pin?.cancel()
            closeChannel()
            cancelCardIdentityFlow()
            return
        }
        val account = cardSetupAccount
        val type = cardSetupType
        val unknown = keycardUnknownMode
        submitCardFlow(token, cleanup = {
            pin.cancel()
            closeChannel()
            if (satochipProbe === probe) clearKeycardProbe()
        }, discard = { it.close() }, onFailure = {
            update { it.copy(keycardPinAllowed = false, satochipIdentityStatus = null, keycardCanAcceptRisk = false,
                cardMessage = "本次身份核验已结束，请返回后重新贴卡。") }
        }, work = {
            val authorization = CardChannelAdapter(channel).use { probe.authorize(it, pin) }
            val identity = authorization.identity()
            try {
                readCardTap(authorization, identity, network, account, type, unknown)
            } catch (failure: Exception) {
                identity.close()
                throw failure
            }
        }) { result ->
            update { it.copy(keycardPinAllowed = false, satochipIdentityStatus = null) }
            applyCardTapResult(result)
        }
    }

    /** The first-use and locked-identity paths share the PIN buffer, then use separate FFI calls. */
    fun submitCardPin(bytes: ByteArray): Boolean {
        try {
            checkOwner()
            val probeFirstUse = state.value.page == HostPage.CARD_FIRST_TAP && !state.value.satochipFirstUseFallback
            if (probeFirstUse && state.value.keycardPinAllowed) {
                val confirmed = if (cardModel == CardModel.KEYCARD4) keycardProbe?.isConfirmed() == true
                    else satochipProbe?.isConfirmed() == true
                if (!confirmed) {
                    expireCardConfirmation()
                    return false
                }
            }
            val identityReady = if (state.value.cardMode) {
                (pendingCardAccount != null || pendingCardSigning != null) &&
                    state.value.cardIdentityKey != null
            } else if (state.value.page == HostPage.CARD_FIRST_TAP) {
                when {
                    state.value.satochipFirstUseFallback -> state.value.keycardPinAllowed && supportsPinFirstTap(cardModel)
                    cardModel == CardModel.KEYCARD4 -> state.value.keycardPinAllowed && keycardProbe != null &&
                        !state.value.cardWaitingForTap && cardAttemptGate.accepts(state.value.cardAttemptToken)
                    else -> state.value.keycardPinAllowed && satochipProbe != null &&
                        !state.value.cardWaitingForTap && cardAttemptGate.accepts(state.value.cardAttemptToken)
                }
            }
            else cardIdentity != null
            if (!available() || state.value.page !in cardTapPages || !identityReady) return false
            nativeSessionStarted = true
            clearPendingCardPin()
            pendingCardPin = pendingCardPinClearing(bytes, cardModel)
            // A new NFC callback token rejects callbacks from the first tap; the confirmed probe stays bound to this flow.
            val token = cardAttemptGate.begin()
            update { it.copy(cardWaitingForTap = true, cardMessage = null,
                cardAttemptToken = token) }
            return true
        } finally {
            bytes.fill(0)
        }
    }

    fun checkKeycardConfirmation() = checkCardProbeConfirmation()

    fun checkCardProbeConfirmation() {
        checkOwner()
        if (state.value.page == HostPage.CARD_FIRST_TAP && state.value.keycardPinAllowed &&
            !state.value.satochipFirstUseFallback &&
            !state.value.cardWaitingForTap && !state.value.busy) {
            val valid = if (cardModel == CardModel.KEYCARD4) keycardProbe?.isConfirmed() == true
                else satochipProbe?.isConfirmed() == true
            if (!valid) expireCardConfirmation()
        }
    }

    private fun expireCardConfirmation() {
        clearKeycardProbe()
        clearPendingCardPin()
        update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null, keycardPinAllowed = false,
            keycardIdentityStatus = null, satochipIdentityStatus = null, satochipFirstUseFallback = false,
            keycardVerifiedKey = null, keycardMatchedRecord = null,
            keycardCanAcceptRisk = false, cardWaitingForTap = false,
            cardMessage = "本次身份核验已失效，请返回后重新贴卡。") }
    }

    /** First-tap dispatcher: supports cross-family auto-detection as well as explicit single-family taps. */
    fun authorizeCardFirstUse(channel: CardChannel, attemptToken: Long) {
        checkOwner()
        if (state.value.cardAutoDetect && !state.value.keycardPinAllowed) {
            return handleCrossFamilyTap(channel, attemptToken)
        }
        if (cardModel == CardModel.KEYCARD4) return handleKeycardTap(channel, attemptToken)
        handleSatochipTap(channel, attemptToken)
    }

    private fun handleCrossFamilyTap(channel: CardChannel, token: Long) {
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.cardWaitingForTap ||
            !cardAttemptGate.accepts(token)) {
            channel.close()
            return
        }
        keycardChannel = channel
        val closeChannel = {
            channel.close()
            if (keycardChannel === channel) keycardChannel = null
        }
        val verifyOnly = keycardVerifyOnly
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            val outcome = try {
                val probe = operations.withLock {
                    withContext(Dispatchers.Default) {
                        val registry = requireNotNull(keycardRegistry)
                        val binding = selectedProfile?.binding as? WalletSignerBinding.BoundCard
                        val records = registry.readAll()
                        val selected = binding?.let { target -> records.single {
                            it.model == target.cardModel && it.keyHex.equals(target.cardIdentityPublicKeyHex, ignoreCase = true)
                        } }
                        val satochipRegistered = if (selected == null) registry.readSatochip() else
                            listOfNotNull(selected.takeIf { it.model != CardModel.KEYCARD4 }?.let { org.oms.signer.bindings.SatochipRegistration(it.model, it.key) })
                        val keycardRegistered = if (selected == null) registry.read().map { it.key } else
                            listOfNotNull(selected.takeIf { it.model == CardModel.KEYCARD4 }?.key)
                        CardChannelAdapter(channel).use { adapter ->
                            if (verifyOnly) CrossFamilyCardProbe.verifyOtherCard(adapter, satochipRegistered, keycardRegistered)
                            else CrossFamilyCardProbe.probeForSigning(adapter, satochipRegistered, keycardRegistered)
                        }
                    }
                }
                Result.success(probe)
            } catch (failure: Exception) {
                Result.failure(failure)
            } finally {
                closeChannel()
            }
            if (closing || generation != started || !cardAttemptGate.accepts(token)) {
                outcome.onSuccess { it.cancel(); it.close() }
                if (!closing && generation == started) update { it.copy(busy = false) }
                return@launch
            }
            update { it.copy(busy = false) }
            outcome.onFailure { failure ->
                if (failure is SessionException.CardTwoFactorEnabled ||
                    failure is SessionException.CardNfcDisabled ||
                    failure is SessionException.CardPinBlocked) {
                    update { it.copy(error = errorFor(failure), cardWaitingForTap = false, cardProbeFailed = false) }
                } else {
                    update { it.copy(cardWaitingForTap = false, cardProbeFailed = true,
                        cardBlankGuide = null,
                        cardMessage = identifyFailureMessage(failure)) }
                }
                return@launch
            }
            val result = outcome.getOrThrow()
            val detectedModel = result.model()
            val expected = selectedProfile?.binding as? WalletSignerBinding.BoundCard
            if (expected != null && (detectedModel != expected.cardModel || result.readiness() == CardReadiness.UNINITIALIZED)) {
                result.cancel(); result.close()
                update { it.copy(cardWaitingForTap = false, cardProbeFailed = true,
                    cardMessage = "卡片与所选钱包绑定的记录不一致，请重新贴卡。") }
                return@launch
            }
            cardModel = detectedModel
            cardVersionResolved = true

            // Blank / uninitialized card on signing entry -> direct initialization guide.
            if (!verifyOnly && result.readiness() == CardReadiness.UNINITIALIZED) {
                val satoState = result.satochipInitState()
                val kcState = result.keycardState()
                result.cancel()
                result.close()
                val pendingReset = if (detectedModel == CardModel.KEYCARD4 && kcState?.hasIdentity == true) {
                    runCatching {
                        requireNotNull(keycardPendingReset).read()?.contentEquals(kcState.identityPublicKey) == true
                    }.getOrDefault(true)
                } else false
                update { it.copy(
                    cardAutoDetect = false,
                    cardWaitingForTap = false,
                    cardProbeFailed = false,
                    cardBlankGuide = BlankCardGuide(
                        model = detectedModel,
                        satochipState = satoState,
                        keycardState = kcState,
                        keycardPendingReset = pendingReset,
                    ),
                    cardMessage = null,
                    error = null,
                ) }
                return@launch
            }

            if (detectedModel == CardModel.KEYCARD4) {
                if (!verifyOnly && !keycardResetResolved()) {
                    result.cancel()
                    result.close()
                    clearCardIdentityFlow()
                    update { it.copy(cardWaitingForTap = false, cardAutoDetect = false) }
                    return@launch
                }
                val probe = result.takeKeycardProbe()
                result.close()
                if (probe == null) {
                    update { it.copy(cardAutoDetect = false, cardWaitingForTap = false, cardProbeFailed = false,
                        keycardIdentityStatus = null, satochipIdentityStatus = null,
                        cardMessage = "这张 Keycard 尚未写入卡片身份，暂无可核验的卡片记录。") }
                    return@launch
                }
                if (expected != null && probe.status() != KeycardIdentityStatus.REGISTERED) {
                    probe.cancel(); probe.close()
                    update { it.copy(cardWaitingForTap = false, cardProbeFailed = true,
                        cardMessage = "卡片与所选钱包绑定的记录不一致，请重新贴卡。") }
                    return@launch
                }
                val key = probe.identityPublicKey()
                val matched = if (probe.status() == KeycardIdentityStatus.REGISTERED) {
                    try { requireNotNull(keycardRegistry).read().single { it.key.contentEquals(key) } }
                    catch (_: Exception) {
                        probe.cancel()
                        probe.close()
                        update { it.copy(cardWaitingForTap = false, cardAutoDetect = false,
                            cardMessage = "无法读取匹配的登记记录，请返回后检查登记库。") }
                        return@launch
                    }
                } else null
                keycardProbe = probe
                val status = if (verifyOnly) probe.issuerStatus() else probe.status()
                update { it.copy(
                    cardAutoDetect = false,
                    cardBlankGuide = null,
                    cardProbeFailed = false,
                    keycardIdentityStatus = status,
                    satochipIdentityStatus = null,
                    keycardVerifiedKey = authentikeyHex(key),
                    keycardMatchedRecord = matched,
                    keycardCanAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    cardWaitingForTap = false,
                    cardMessage = null,
                ) }
                if (!verifyOnly && status == KeycardIdentityStatus.REGISTERED) {
                    confirmProbe(acceptUnknownRisk = false, afterRead = true)
                }
                return@launch
            }

            val probe = result.takeSatochipProbe()
            result.close()
            if (probe == null) {
                update { it.copy(cardAutoDetect = false, cardWaitingForTap = false, cardProbeFailed = false,
                    keycardIdentityStatus = null, satochipIdentityStatus = null,
                    cardMessage = "这张 ${cardSessionLabel(detectedModel)} 尚未完成初始化设置，暂无可核验的身份记录。") }
                return@launch
            }
            if (expected != null && probe.status() != SatochipIdentityStatus.REGISTERED) {
                probe.cancel(); probe.close()
                update { it.copy(cardWaitingForTap = false, cardProbeFailed = true,
                    cardMessage = "卡片与所选钱包绑定的记录不一致，请重新贴卡。") }
                return@launch
            }
            val key = probe.identityPublicKey()
            val matched = if (probe.status() == SatochipIdentityStatus.REGISTERED && key != null) {
                try { requireNotNull(keycardRegistry).readFor(detectedModel).single { it.key.contentEquals(key) } }
                catch (_: Exception) {
                    probe.cancel()
                    probe.close()
                    update { it.copy(cardWaitingForTap = false, cardAutoDetect = false,
                        cardMessage = "无法读取匹配的登记记录，请返回后检查登记库。") }
                    return@launch
                }
            } else null
            satochipProbe = probe
            val status = probe.status()
            update { it.copy(
                cardAutoDetect = false,
                cardBlankGuide = null,
                cardProbeFailed = false,
                satochipIdentityStatus = status,
                keycardIdentityStatus = null,
                keycardVerifiedKey = key?.let(::authentikeyHex),
                keycardMatchedRecord = matched,
                keycardCanAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                cardWaitingForTap = false,
                cardMessage = null,
            ) }
            if (!verifyOnly && status == SatochipIdentityStatus.REGISTERED) {
                confirmProbe(acceptUnknownRisk = false, afterRead = true)
            }
        }
    }

    private fun readCardTap(
        authorization: CardTapAuthorization, identity: CardSessionIdentity, network: AppNetwork,
        account: UInt, type: AccountType, unknownKeycard: Boolean = false,
    ): CardTapResult {
        try {
            val key = identity.identityPublicKey()
            val identityKey = try { authentikeyHex(key) } finally { key.fill(0) }
            val candidate = try {
                WalletSession.newCardCandidate(authorization, network, account, type)
            } catch (failure: SessionException) {
                return CardTapResult(null, null, identity, identityKey, null, failure)
            }
            try {
                val snapshot = candidate.snapshot()
                val reference = CardWalletReference(
                    path = snapshot.path,
                    xpub = candidate.exportAccount().xpub,
                    firstReceiveAddress = if ((unknownKeycard || state.value.enrollingWallet) && !snapshot.accountType.isMultisig) {
                        candidate.address(AddressChain.RECEIVE, 0u)
                    } else null,
                    unknownIdentity = unknownKeycard,
                )
                return CardTapResult(candidate, snapshot, identity, identityKey,
                    fingerprintHex(snapshot.fingerprint), null, reference)
            } catch (failure: Exception) {
                candidate.close()
                throw failure
            }
        } finally {
            authorization.close()
        }
    }

    private fun applyCardTapResult(result: CardTapResult) {
        if (cardIdentity !== result.identity) cardIdentity?.close()
        cardIdentity = result.identity
        cardCandidate = result.takeIf { it.candidate != null }
        val failure = result.failure
        if (failure != null) {
            update { it.copy(page = HostPage.CARD_REAUTHORIZE,
                cardIdentityKey = result.identityKey,
                cardWaitingForTap = false,
                cardPinRevision = it.cardPinRevision + 1,
                cardMessage = if (failure is SessionException.InvalidAccount)
                    "此卡不支持所选账户类型，请重新选择账户。"
                else "账户读取未完成；请重新输入 PIN 并贴卡。",
                error = if (failure is SessionException.InvalidAccount) null else errorFor(failure)) }
            return
        }
        update { it.copy(page = HostPage.CARD_FINGERPRINT,
            cardIdentityKey = result.identityKey,
            cardFingerprintPreview = result.fingerprint,
            cardWalletReference = result.reference,
            canRegisterCardOnFingerprint = !it.enrollingWallet && !it.temporaryCard && result.reference?.unknownIdentity == true,
            cardRegisteredNotice = false,
            cardTargetAccount = result.snapshot?.account,
            cardWaitingForTap = false,
            cardMessage = null,
            cardPinRevision = it.cardPinRevision + 1) }
    }

    /** After manual fingerprint/xpub/address check, explicitly register an unregistered Keycard or Satochip. */
    fun registerCurrentCardIdentity(label: String? = null) {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FINGERPRINT || current.cardMode ||
            !current.canRegisterCardOnFingerprint) return
        val normalized = if (label == null) null else normalizeCardLabel(label) ?: run {
            update { it.copy(cardMessage = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。") }
            return
        }
        val keyHex = current.cardIdentityKey ?: return
        val modelSnapshot = cardModel
        authenticateRegistryWrite(
            title = "登记已核对卡片",
            description = "验证设备锁屏凭据后保存已登记卡片。",
        ) { authResult ->
            val latest = state.value
            if (latest.page != HostPage.CARD_FINGERPRINT || latest.cardMode ||
                !latest.canRegisterCardOnFingerprint || latest.cardIdentityKey != keyHex) {
                return@authenticateRegistryWrite
            }
            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                update { it.copy(cardMessage = deviceAuthFailureMessage(authResult, "尚未保存卡片登记。")) }
                return@authenticateRegistryWrite
            }
            val bytes = hexToBytesOrNull(keyHex) ?: return@authenticateRegistryWrite
            try {
                requireNotNull(keycardRegistry).addFirstUseConfirmed(modelSnapshot, bytes, normalized)
                update { it.copy(canRegisterCardOnFingerprint = false, cardRegisteredNotice = true, cardMessage = null) }
            } catch (_: Exception) {
                update { it.copy(cardMessage = "无法保存本机卡片登记记录，请检查存储与 Keystore 状态。") }
            } finally {
                bytes.fill(0)
            }
        }
    }

    fun authorizeCardIdentity(channel: CardChannel, attemptToken: Long) {
        checkOwner()
        if (state.value.page != HostPage.CARD_REAUTHORIZE || !state.value.cardWaitingForTap ||
            !cardAttemptGate.accepts(attemptToken)) {
            channel.close()
            return
        }
        val network = requireSessionNetwork() ?: run { channel.close(); return }
        val pin = takePendingCardPin()
        val useSessionPin = pin == null && state.value.cardMode && state.value.cardSessionPin
        val target = pendingCardAccount
        val targetType = pendingCardAccountType
        val currentWallet = wallet
        if (state.value.cardMode && target != null && currentWallet != null) {
            if (pin == null && !useSessionPin) {
                channel.close()
                cancelCardTapAttempt()
                return
            }
            submitCardFlow(attemptToken, cleanup = { pin?.cancel() },
                onFailure = {
                    val retained = cardSessionPinRetained(currentWallet)
                    update { it.copy(cardSessionPin = retained) }
                }, work = {
                installCardTap(currentWallet, channel, pin)
                currentWallet.changeAccountType(target, requireNotNull(targetType))
                val snapshot = currentWallet.snapshot()
                Triple(snapshot, if (snapshot.descriptor.isEmpty()) null else currentWallet.address(AddressChain.RECEIVE, 0u),
                    cardSessionPinRetained(currentWallet))
            }) { (snapshot, address, sessionPin) ->
                if (!checkWalletNetwork(snapshot)) return@submitCardFlow
                transaction?.close()
                transaction = null
                pendingCardAccount = null
                pendingCardAccountType = null
                cardReturnPage = null
                update { it.copy(page = HostPage.WALLET,
                    cardSessionPin = sessionPin,
                    wallet = snapshot,
                    receiveAddress = address,
                    fingerprint = fingerprintHex(snapshot.fingerprint),
                    cardTargetAccount = null,
                    cardMessage = null,
                    cardWaitingForTap = false,
                    editingAccount = false,
                    review = null,
                    rejection = null,
                    reviewConfirmed = false,
                    detailAddress = null,
                    signProgress = null,
                    signReason = null,
                    signedPsbt = null,
                    accountExport = null,
                    addressRows = emptyList(),
                    addressQr = null,
                    addressLookup = null,
                    scanError = null,
                    scanRevision = it.scanRevision + 1) }
                if (!state.value.enrollingWallet && enrollmentPolicy == null) {
                    consumePendingInitialPsbt()
                }
            }
            return
        }
        val signing = pendingCardSigning
        val review = state.value.review
        val currentTransaction = transaction
        if (state.value.cardMode && signing != null && currentWallet != null) {
            val pinMissing = if (signing.resume) pin == null && !useSessionPin else pin == null
            if (pinMissing || currentTransaction == null || review == null ||
                review.sessionId != signing.sessionId || review.transactionId != signing.transactionId) {
                pin?.cancel()
                channel.close()
                cancelCardTapAttempt()
                return
            }
            val started = generation
            val observer = transactionObserver(review, started)
            update { it.copy(page = HostPage.SIGNING, cardWaitingForTap = false,
                signProgress = null, signReason = null, signedPsbt = null, error = null) }
            submitCardFlow(
                attemptToken,
                cleanup = { pin?.cancel() },
                discard = { currentWallet.closeCardAuthorization() },
                onFailure = { failure ->
                    forgetSessionPinUnlessKept(currentWallet)
                    val sessionPin = cardSessionPinRetained(currentWallet)
                    val status = runCatching { currentTransaction.status() }.getOrNull()
                    if (status == null || status.state == SignState.REJECTED || status.state == SignState.CLOSED) {
                        pendingCardSigning = null
                        cardReturnPage = null
                        update { it.copy(page = HostPage.REJECTED, review = null,
                            reviewConfirmed = false,
                            cardSessionPin = sessionPin,
                            rejection = RejectionView("signing_rejected",
                                if (failure is SessionException.CardWalletMismatch)
                                    hostErrorMessage(HostError.CARD_WALLET_MISMATCH, cardModel)
                                else status?.reason ?: "本次签名已结束，请重新导入交易。")) }
                    } else {
                        update { it.copy(page = HostPage.CARD_REAUTHORIZE,
                            cardWaitingForTap = false,
                            cardSessionPin = sessionPin,
                            cardMessage = if (sessionPin) {
                                "本次授权或签名未完成。请核对卡片后重新贴卡；仅当前中断交易仍保留已验证的 PIN。"
                            } else {
                                "本次授权或签名未完成。请核对卡片后重新输入 PIN。"
                            }) }
                    }
                },
                work = {
                    val result = try {
                        val status = CardChannelAdapter(channel).use { adapter ->
                            if (signing.resume) currentTransaction.resumeWithCard(signing.transactionId, adapter, pin, observer)
                            else currentTransaction.signWithCard(signing.transactionId, adapter, requireNotNull(pin), observer)
                        }
                        val signed = if (status.state == SignState.EXPORT) currentTransaction.signedPsbt() else null
                        status to signed
                    } finally {
                        currentWallet.closeCardAuthorization()
                    }
                    result to cardSessionPinRetained(currentWallet)
                },
            ) { (result, sessionPin) ->
                pendingCardSigning = null
                cardReturnPage = null
                update { it.copy(cardSessionPin = sessionPin) }
                applyTransactionSigningResult(result)
            }
            return
        }
        val identity = cardIdentity
        if (pin == null || identity == null) {
            pin?.cancel()
            channel.close()
            cancelCardTapAttempt()
            return
        }
        val account = cardSetupAccount
        val type = cardSetupType
        val unknown = keycardUnknownMode
        if (unknown) keycardChannel = channel
        submitCardFlow(attemptToken, cleanup = {
            pin.cancel()
            if (unknown) {
                channel.close()
                if (keycardChannel === channel) keycardChannel = null
            }
        }, discard = { it.candidate?.close() }, work = {
            CardChannelAdapter(channel).use { adapter ->
                readCardTap(identity.authorize(adapter, pin), identity, network, account, type, unknown)
            }
        }) { result -> applyCardTapResult(result) }
    }

    /** A typed PIN wins; otherwise Rust sends its session PIN after the locked-identity check. */
    private fun installCardTap(currentWallet: WalletSession, channel: CardChannel, pin: PendingCardPin?) {
        if (pin != null) currentWallet.installCardAuthorization(CardChannelAdapter(channel), pin)
        else currentWallet.installCardAuthorizationWithSessionPin(CardChannelAdapter(channel))
    }

    private fun forgetSessionPinUnlessKept(currentWallet: WalletSession) {
        if (!cardSessionPinRetained(currentWallet)) update { it.copy(cardSessionPin = false) }
    }

    /** Starts another tap wait with the Rust-held session PIN; no PIN is typed or staged. */
    fun waitForCardWithSessionPin() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || !state.value.cardMode ||
            !state.value.cardSessionPin || state.value.cardWaitingForTap ||
            (pendingCardAccount == null && pendingCardSigning == null)) return
        clearPendingCardPin()
        val token = cardAttemptGate.begin()
        update { it.copy(cardWaitingForTap = true, cardMessage = null, cardAttemptToken = token, error = null) }
    }

    fun cancelCardIdentityFlow() {
        checkOwner()
        val current = state.value
        val awaitingAccount = current.page == HostPage.ACCOUNT &&
            current.accountSelection?.returnPage == HostPage.CARD_FIRST_TAP
        if ((current.page !in cardPages && !awaitingAccount) || accountCancelPending) return
        val cancelPage = when {
            keycardVerifyOnly -> keycardVerifyReturn
            current.cardAutoDetect || keycardVerifyReturn == HostPage.HOME -> HostPage.HOME
            else -> HostPage.CARD_ACTIONS
        }
        clearCardIdentityFlow()
        val cardWalletActive = state.value.cardMode && wallet != null
        if (!cardWalletActive) {
            nativeSessionStarted = false
            sessionNetwork = null
            cardIdentity = null
            update { it.copy(page = cancelPage, cardMessage = null, cardWaitingForTap = false,
                cardAutoDetect = false, cardBlankGuide = null, cardProbeFailed = false,
                cardFingerprintPreview = null, cardWalletReference = null, cardTargetAccount = null, cardIdentityKey = null,
                keycardIdentityStatus = null, satochipIdentityStatus = null, satochipFirstUseFallback = false,
                canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
                keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = false,
                keycardVerifiedKey = null, keycardMatchedRecord = null,
                keycardVerifyOnly = false,
                cardAttemptToken = cardAttemptGate.invalidate(), cardPinRevision = it.cardPinRevision + 1,
                error = null, busy = false) }
            if (cancelPage == HostPage.KEYCARD_REGISTRY) showKeycardRegistry()
            return
        }
        if (pendingCardAccount != null && state.value.busy) {
            val currentWallet = requireNotNull(wallet)
            val original = state.value.wallet
            val returnPage = cardReturnPage ?: HostPage.ACCOUNT
            accountCancelPending = true
            runCatching { currentWallet.closeCardAuthorization() }
            pendingCardAccount = null
            pendingCardAccountType = null
            cardReturnPage = null
            update { it.copy(cardWaitingForTap = false, cardAttemptToken = cardAttemptGate.invalidate(),
                cardPinRevision = it.cardPinRevision + 1, error = null) }
            scope.launch {
                val unchanged = try {
                    operations.withLock {
                        withContext(Dispatchers.Default) {
                            currentWallet.closeCardAuthorization()
                            val actual = currentWallet.snapshot()
                            original != null && actual.account == original.account &&
                                actual.accountType == original.accountType && actual.network == original.network &&
                                actual.path == original.path && actual.descriptor == original.descriptor &&
                                actual.fingerprint.contentEquals(original.fingerprint)
                        }
                    }
                } catch (_: Exception) { false }
                accountCancelPending = false
                if (!closing) {
                    if (!unchanged) {
                        try { onAccountRestartRequired() } finally { endSession() }
                    } else {
                        update { it.copy(page = returnPage, busy = false, cardMessage = null,
                            cardWaitingForTap = false, cardTargetAccount = null, error = null) }
                    }
                }
            }
            return
        }
        val signing = pendingCardSigning
        if (signing != null) {
            val currentWallet = requireNotNull(wallet)
            val currentTx = transaction
            val returnPage = cardReturnPage ?: if (signing.resume) HostPage.INTERRUPTED else HostPage.REVIEW
            val started = generation
            runCatching { currentWallet.closeCardAuthorization() }
            pendingCardAccount = null
            pendingCardAccountType = null
            pendingCardSigning = null
            cardReturnPage = null
            update { it.copy(busy = true, cardMessage = null, cardWaitingForTap = false,
                cardFingerprintPreview = null, cardTargetAccount = null,
                reviewConfirmed = false,
                cardAttemptToken = cardAttemptGate.invalidate(), cardPinRevision = it.cardPinRevision + 1,
                error = null) }
            scope.launch {
                val (status, sessionPin) = try {
                    operations.withLock {
                        withContext(Dispatchers.Default) {
                            runCatching { currentWallet.closeCardAuthorization() }
                            val before = runCatching { currentTx?.status() }.getOrNull()
                            if (!signing.resume && before?.state == SignState.AUTHORIZING) {
                                runCatching { currentTx?.cancelAuthorization(signing.transactionId) }
                            }
                            if (before?.state != SignState.INTERRUPTED) {
                                runCatching { currentWallet.forgetCardSessionPin() }
                            }
                            val after = runCatching { currentTx?.status() }.getOrNull()
                            after to cardSessionPinRetained(currentWallet)
                        }
                    }
                } catch (_: Exception) {
                    null to false
                }
                if (!closing && generation == started) {
                    when (status?.state) {
                        SignState.INTERRUPTED -> update { it.copy(page = HostPage.INTERRUPTED,
                            signProgress = status.progress, signReason = status.reason,
                            cardSessionPin = sessionPin, reviewConfirmed = false, busy = false) }
                        SignState.REJECTED -> update { it.copy(page = HostPage.REJECTED,
                            review = null, cardSessionPin = false, reviewConfirmed = false,
                            rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过安全核验"),
                            busy = false) }
                        SignState.REVIEW -> update { it.copy(page = HostPage.REVIEW,
                            cardSessionPin = false, reviewConfirmed = false, busy = false) }
                        else -> update { it.copy(page = returnPage,
                            cardSessionPin = sessionPin, reviewConfirmed = false, busy = false) }
                    }
                }
            }
            return
        }
        wallet?.closeCardAuthorization()
        val returnPage = cardReturnPage ?: HostPage.WALLET
        pendingCardAccount = null
        pendingCardAccountType = null
        pendingCardSigning = null
        cardReturnPage = null
        update { it.copy(page = returnPage, cardMessage = null, cardWaitingForTap = false,
            cardFingerprintPreview = null,
            cardTargetAccount = null,
            cardIdentityKey = it.cardIdentityKey,
            cardAttemptToken = cardAttemptGate.invalidate(), cardPinRevision = it.cardPinRevision + 1,
            error = null, busy = false) }
    }

    /** NFC stop/error callbacks invalidate the current tap and force fresh PIN entry. */
    fun onCardAttemptCancelled() {
        checkOwner()
        clearPendingCardPin()
        if (state.value.page == HostPage.CARD_IDENTIFY && state.value.cardIdentify?.waitingForTap == true) {
            val token = cardAttemptGate.invalidate()
            update { it.copy(busy = false, cardIdentify = state.value.cardIdentify?.copy(waitingForTap = false,
                tapToken = token, notice = "贴卡未完成，请重新贴卡或手动选择版本。")) }
            return
        }
        if (state.value.page == HostPage.CARD_INIT) cardInit.onTapCancelled()
        if (state.value.page == HostPage.CARD_RESET) cardReset.onTapCancelled()
        if (state.value.page == HostPage.KEYCARD_SETUP) activeKeycardSetup?.onTapCancelled()
        if (state.value.page == HostPage.KEYCARD_CREDENTIALS) activeKeycardCredentials?.onTapCancelled()
        if (state.value.page == HostPage.CARD_PIN_MANAGE) activeCardPinManage?.onTapCancelled()
        if (state.value.page == HostPage.CARD_FIRST_TAP && state.value.cardWaitingForTap && !state.value.satochipFirstUseFallback) {
            val autoDetect = state.value.cardAutoDetect
            clearKeycardProbe()
            cancelCardTapAttempt()
            update { it.copy(keycardPinAllowed = false, keycardIdentityStatus = null, satochipIdentityStatus = null,
                keycardCanAcceptRisk = false, cardProbeFailed = autoDetect,
                cardMessage = if (autoDetect) "贴卡未完成，请重新贴卡或手动选择卡型。" else "贴卡未完成，请返回后重试。", busy = false) }
            return
        }
        if (state.value.page in cardPages && state.value.cardWaitingForTap) {
            val token = cardAttemptGate.invalidate()
            update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1) }
        }
    }

    private fun cancelCardTapAttempt() {
        val token = cardAttemptGate.invalidate()
        clearPendingCardPin()
        update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
            cardPinRevision = it.cardPinRevision + 1) }
    }

    private fun clearCardIdentityFlow() {
        cardAttemptGate.invalidate()
        clearKeycardProbe()
        keycardUnknownMode = false
        keycardMatchRegistry = false
        keycardVerifyOnly = false
        keycardVerifyReturn = HostPage.CARD_ACTIONS
        cardBackupReturnToSign = false
        cardCandidate?.candidate?.close()
        cardCandidate = null
        cardIdentity?.close()
        cardIdentity = null
        clearPendingCardPin()
    }

    private fun clearKeycardProbe() {
        keycardChannel?.close()
        keycardChannel = null
        keycardProbe?.let { probe -> probe.cancel(); probe.close() }
        keycardProbe = null
        satochipProbe?.let { probe -> probe.cancel(); probe.close() }
        satochipProbe = null
        satochipExpectedModel = null
        keycardExpectedIdentity = null
        keycardRecoveryKey = null
        keycardRecoveryPendingLabel = null
    }

    private fun parseIdentityBackupRecord(text: String): KeycardRecord? {
        runCatching { return KeycardRecord(parseKeycardIdentityBackup(text), KeycardRecordSource.BACKUP, CardModel.KEYCARD4) }
        return runCatching {
            val parsed = parseSatochipIdentityBackup(text)
            KeycardRecord(parsed.identityPublicKey, KeycardRecordSource.BACKUP, parsed.model)
        }.getOrNull()
    }

    private fun hexToBytesOrNull(hex: String): ByteArray? {
        if (hex.length != 66 || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun dismissError() { checkOwner(); update { it.copy(error = null) } }
    /** Entry pages hold no wallet; anywhere else a lost offline condition ends the session. */
    fun updateConnectivity(value: Connectivity) {
        if (!value.offline) initializationReturnRequested = false
        checkOwner()
        if (closing) return
        update { it.copy(connectivity = value) }
        if (!value.offline && (state.value.page !in offlineEntryPages || state.value.busy)) endSession(externalConnection = true)
    }
    fun requestEnd() {
        checkOwner()
        if (closing) return
        update { it.copy(endConfirmation = true) }
    }
    fun keepSession() {
        checkOwner()
        if (!closing) update { it.copy(endConfirmation = false) }
    }

    /** Transfers PIN bytes to a one-use Rust handle before starting the NFC wait. */
    fun stagePendingCardPin(bytes: ByteArray): Boolean {
        try {
            checkOwner()
            if (!available()) return false
            nativeSessionStarted = true
            clearPendingCardPin()
            pendingCardPin = pendingCardPinClearing(bytes, cardModel)
            return true
        } finally {
            bytes.fill(0)
        }
    }

    /** Detaches the handle for exactly one WalletSession authorization call. */
    fun takePendingCardPin(): PendingCardPin? {
        checkOwner()
        if (!available()) {
            clearPendingCardPin()
            return null
        }
        return pendingCardPin.also { pendingCardPin = null }
    }

    fun cancelPendingCardPin() {
        checkOwner()
        clearPendingCardPin()
    }

    private fun clearPendingCardPin() {
        pendingCardPin?.cancel()
        pendingCardPin = null
    }

    /** Only entry pages may survive loss of the host's foreground conditions. */
    fun pauseDisplay() = background()

    fun currentLifecycleTier(): LifecycleTier {
        val current = state.value
        if (closing || current.page == HostPage.ENDED) return LifecycleTier.TIER_C_PUBLIC
        val temporarySeedWallet = wallet != null && !current.cardMode && !current.savedProfile && selectedProfile == null
        if (entry != null ||
            fingerprint != null ||
            shownWords != null ||
            typedPassphrase != null ||
            prefix != null ||
            current.seedOnDemandSigning ||
            temporarySeedWallet ||
            current.page in setOf(
                HostPage.IMPORT,
                HostPage.SEED_SCAN,
                HostPage.WORDS,
                HostPage.PASSPHRASE_CHOICE,
                HostPage.PASSPHRASE,
                HostPage.FINGERPRINT,
                HostPage.PROFILE_VERIFY,
                HostPage.CARD_RESET,
            ) ||
            activeCardInit?.hasSeedMaterial() == true ||
            activeCardInit?.hasSetupSessionPin() == true ||
            activeKeycardSetup?.hasSecretMaterial() == true ||
            activeKeycardCredentials?.hasSecretMaterial() == true
        ) {
            return LifecycleTier.TIER_A_SEED
        }
        if (pendingCardPin != null ||
            pendingCardSigning != null ||
            pendingCardAccount != null ||
            pendingCardAccountType != null ||
            (wallet != null && current.cardMode && current.cardSessionPin) ||
            current.page in setOf(
                HostPage.CARD_FIRST_TAP,
                HostPage.CARD_REAUTHORIZE,
                HostPage.SIGNING,
            ) ||
            activeCardInit?.hasPinSecret() == true ||
            (current.page == HostPage.KEYCARD_CREDENTIALS && activeKeycardCredentials != null) ||
            activeCardPinManage?.hasPendingCredentials() == true ||
            (current.page == HostPage.CARD_PIN_MANAGE && activeCardPinManage != null)
        ) {
            return LifecycleTier.TIER_B_CARD_PIN
        }
        return LifecycleTier.TIER_C_PUBLIC
    }

    private fun wipeCardPinContextOnBackground() {
        clearPendingCardPin()
        cardAttemptGate.invalidate()
        keycardChannel?.close()
        keycardChannel = null
        val current = state.value
        val currentWallet = wallet
        val activeSigning = pendingCardSigning
        val pendingAccount = pendingCardAccount
        val currentTx = transaction
        val hasReview = current.review != null
        val isInterrupted = current.signProgress != null && current.page != HostPage.SIGNED_QR
        val accountSwitchReturn = cardReturnPage
        val reauthOrSigning = activeSigning != null || pendingAccount != null ||
            current.page in setOf(HostPage.CARD_REAUTHORIZE, HostPage.SIGNING)

        if (reauthOrSigning) {
            pendingCardSigning = null
            pendingCardAccount = null
            pendingCardAccountType = null
            cardReturnPage = null
        }

        if (currentWallet != null) {
            val started = generation
            scope.launch {
                val postStatus = runCatching {
                    operations.withLock {
                        withContext(Dispatchers.Default) {
                            if (reauthOrSigning && currentTx != null) {
                                val status = runCatching { currentTx.status() }.getOrNull()
                                if (activeSigning != null && status?.state == SignState.AUTHORIZING) {
                                    runCatching { currentTx.cancelAuthorization(activeSigning.transactionId) }
                                }
                            }
                            runCatching { currentWallet.forgetCardSessionPin() }
                            if (reauthOrSigning && currentTx != null) {
                                val after = runCatching { currentTx.status() }.getOrNull()
                                val exported = if (after?.state == SignState.EXPORT) runCatching { currentTx.signedPsbt() }.getOrNull() else null
                                after to exported
                            } else {
                                null to null
                            }
                        }
                    }
                }.getOrNull()
                if (!closing && generation == started && reauthOrSigning && postStatus?.first != null) {
                    val (status, exported) = postStatus
                    when (status?.state) {
                        SignState.EXPORT -> if (exported != null) update {
                            it.copy(
                                page = HostPage.SIGNED_QR,
                                signProgress = status.progress,
                                signedPsbt = exported,
                                cardSessionPin = false,
                                cardWaitingForTap = false,
                                cardMessage = null,
                                busy = false,
                            )
                        }
                        SignState.INTERRUPTED -> update {
                            it.copy(
                                page = HostPage.INTERRUPTED,
                                signProgress = status.progress,
                                signReason = status.reason,
                                cardSessionPin = false,
                                cardWaitingForTap = false,
                                reviewConfirmed = false,
                                cardMessage = null,
                                busy = false,
                            )
                        }
                        SignState.REJECTED -> update {
                            it.copy(
                                page = HostPage.REJECTED,
                                review = null,
                                reviewConfirmed = false,
                                cardSessionPin = false,
                                cardWaitingForTap = false,
                                rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过安全核验"),
                                busy = false,
                            )
                        }
                        else -> Unit
                    }
                }
            }
        }

        if (reauthOrSigning) {
            val targetPage = when {
                isInterrupted -> HostPage.INTERRUPTED
                hasReview && currentTx != null -> HostPage.REVIEW
                accountSwitchReturn != null -> accountSwitchReturn
                current.wallet != null -> HostPage.WALLET
                else -> current.page
            }
            update {
                it.copy(
                    page = targetPage,
                    cardSessionPin = false,
                    cardWaitingForTap = false,
                    cardTargetAccount = null,
                    cardMessage = null,
                    reviewConfirmed = false,
                    cardPinRevision = it.cardPinRevision + 1,
                    busy = false,
                )
            }
            return
        }

        if (current.page == HostPage.CARD_INIT) {
            activeCardInit?.clearPinOnBackground()
        }
        if (current.page == HostPage.KEYCARD_CREDENTIALS) {
            activeKeycardCredentials?.clearPendingPinUi()
        }
        if (current.page == HostPage.CARD_PIN_MANAGE) {
            activeCardPinManage?.clearPendingCredentialsOnBackground()
        }
        update {
            it.copy(
                cardSessionPin = false,
                cardWaitingForTap = false,
                cardMessage = null,
                cardPinRevision = it.cardPinRevision + 1,
                busy = if (current.page == HostPage.CARD_FIRST_TAP) false else it.busy,
            )
        }
    }

    fun background() {
        checkOwner()
        initializationReturnRequested = false
        if (closing) {
            update { it.copy(foreground = false) }
            return
        }
        val tier = currentLifecycleTier()
        update {
            it.copy(
                foreground = false,
                visibilityGeneration = it.visibilityGeneration + 1,
                scanCameraRunning = false,
                reviewConfirmed = false,
            )
        }
        when (tier) {
            LifecycleTier.TIER_A_SEED -> if (nativeSessionStarted) endSession()
            LifecycleTier.TIER_B_CARD_PIN -> wipeCardPinContextOnBackground()
            LifecycleTier.TIER_C_PUBLIC -> {
                cardAttemptGate.invalidate()
                activeKeycardSetup?.cancelWaitOnBackground()
                val current = state.value
                if (current.cardIdentify?.waitingForTap == true || current.cardWaitingForTap) {
                    update {
                        it.copy(
                            cardWaitingForTap = false,
                            cardIdentify = it.cardIdentify?.copy(waitingForTap = false),
                        )
                    }
                }
            }
        }
    }

    fun foreground() {
        checkOwner()
        if (!closing) update { it.copy(foreground = true) }
    }

    fun updateCameraPermission(granted: Boolean) {
        checkOwner()
        cameraPermissionGranted = granted
        if (!granted && nativeSessionStarted) {
            when (currentLifecycleTier()) {
                LifecycleTier.TIER_A_SEED -> endSession()
                LifecycleTier.TIER_B_CARD_PIN -> wipeCardPinContextOnBackground()
                LifecycleTier.TIER_C_PUBLIC -> Unit
            }
        }
    }

    /** Settings and permission dialogs are never exempted during a secret session. */
    fun prepareExternalUi(): Boolean {
        checkOwner()
        if (closing) return false
        return when (currentLifecycleTier()) {
            LifecycleTier.TIER_A_SEED -> {
                if (nativeSessionStarted) {
                    endSession()
                    false
                } else {
                    true
                }
            }
            LifecycleTier.TIER_B_CARD_PIN -> {
                wipeCardPinContextOnBackground()
                true
            }
            LifecycleTier.TIER_C_PUBLIC -> true
        }
    }

    fun endSession(timedOut: Boolean = false, externalConnection: Boolean = false, internalError: Boolean = false) {
        checkOwner()
        if (closing) return
        closing = true
        val enrollment = confirmedEnrollment
        confirmedEnrollment = null
        enrollmentPolicy = null
        pendingInitialPsbt = null
        seedEnrollmentSelection = null
        enrollmentCredentialTarget = null
        var preparationCleaned = runCatching(onSessionClosing).isSuccess
        fun <T> prepare(work: () -> T): T? = try { work() } catch (_: Exception) {
            preparationCleaned = false
            null
        }
        pendingCardAccount = null
        pendingCardAccountType = null
        pendingCardSigning = null
        cardReturnPage = null
        if (prepare { clearInputBuffers() } != true) preparationCleaned = false
        prepare { clearCardIdentityFlow() }
        val initHandles = prepare { activeCardInit?.close() } ?: emptyList()
        val resetHandle = prepare { cardReset.close() }
        val keycardSetupHandle = prepare { activeKeycardSetup?.close() }
        activeKeycardSetup = null
        val keycardManageHandle = prepare { keycardManage.close() }
        prepare { keycardManageHandle?.close() }
        val keycardCredentialHandle = prepare { activeKeycardCredentials?.close() }
        activeKeycardCredentials = null
        val cardPinManageHandle = prepare { activeCardPinManage?.close() }
        activeCardPinManage = null
        generation++
        fingerprint = null
        update { HostState(HostPage.ENDED, busy = true, foreground = it.foreground, timedOut = timedOut,
            error = if (internalError) HostError.INTERNAL else null,
            externalConnection = externalConnection, connectivity = it.connectivity) }
        // Revoke independently of the serialized worker, then drain it before destroying handles.
        val drains=cameraDrains.toList()
        cameraDrains.clear()
        val revoke = scope.async(Dispatchers.Default) {
            val checks = mutableListOf<Boolean>()
            checks += runCatching { wallet?.endSession() }.isSuccess
            checks += runCatching { initHandles.forEach(CardInitFlow::revoke) }.isSuccess
            checks += runCatching { resetHandle?.cancel() }.isSuccess
            checks += runCatching { keycardSetupHandle?.cancel() }.isSuccess
            checks += runCatching { keycardCredentialHandle?.cancel() }.isSuccess
            checks += runCatching { cardPinManageHandle?.cancel() }.isSuccess
            checks.all { it }
        }
        scope.launch {
            var cleaned = false
            try {
                val revoked = revoke.await()
                operations.withLock {
                    withContext(Dispatchers.Default) {
                        var resourcesCleaned = true
                        fun attempt(work: () -> Unit) {
                            if (runCatching(work).isFailure) resourcesCleaned = false
                        }
                        for (drain in drains) attempt { drain.get() }
                        if (!CardInitFlow.disposeAllChecked(initHandles)) resourcesCleaned = false
                        attempt { resetHandle?.close() }
                        attempt { keycardSetupHandle?.close() }
                        attempt { keycardCredentialHandle?.close() }
                        attempt { cardPinManageHandle?.close() }
                        attempt { wallet?.endSession() }
                        attempt { transaction?.close() }
                        transaction = null
                        attempt { wallet?.close() }
                        wallet = null
                        attempt { entry?.endImport() }
                        attempt { entry?.close() }
                        entry = null
                        cleaned = preparationCleaned && revoked && resourcesCleaned
                    }
                }
            } catch (_: Exception) {
                cleaned = false
            } finally {
                selectedProfile = null
                val returnReady = cleaned && initializationReturnRequested && state.value.foreground &&
                    state.value.connectivity.offline && !timedOut && !externalConnection && !internalError
                if (cleaned && state.value.foreground && state.value.connectivity.offline &&
                    !timedOut && !externalConnection && !internalError) completedEnrollment = enrollment
                update { it.copy(busy = false) }
                try { onSessionClosed(cleaned, if (returnReady) resolvedCardModel() else null, returnReady && initializationFinished) }
                finally { try { exitProcess() } finally { scope.cancel() } }
            }
        }
    }

    override fun onCleared() { endSession() }

    private fun checkOwner() = check(Thread.currentThread() === ownerThread) { "Session actions require the owner thread" }
    private fun freezeNetwork(): Boolean {
        if (sessionNetwork != null || (nativeSessionStarted && state.value.page != HostPage.CARD_RESET)) return false
        sessionNetwork = state.value.homeNetwork
        return true
    }
    private fun requireSessionNetwork(): AppNetwork? = sessionNetwork ?: run {
        endSession(internalError = true)
        null
    }
    private fun checkWalletNetwork(snapshot: WalletSnapshot): Boolean {
        val network = requireSessionNetwork() ?: return false
        if (snapshot.network == network) return true
        endSession(internalError = true)
        return false
    }
    private fun requireEntry() = requireNotNull(entry) { "No active seed entry" }
    private fun available() = !closing && state.value.foreground && !state.value.busy
    private fun update(change: (HostState) -> HostState) {
        mutableState.value = change(mutableState.value)
        // Leaving the entry page by any route erases its display copy.
        if (mutableState.value.page != HostPage.WORDS) closeShownWords()
    }
    private fun closeShownWords() { shownWords?.close(); shownWords = null }
    private fun navigate(page: HostPage, from: HostPage) {
        checkOwner()
        if (available() && state.value.page == from) update { it.copy(page = page, cardInitFinished = false) }
    }
    /** `then` runs after busy is cleared, so it may start the next serialized operation. */
    private fun <T> submit(cleanup: () -> Unit = {}, work: () -> T, then: (() -> Unit)? = null, success: (T) -> Unit) {
        try { checkOwner() } catch (failure: Exception) { cleanup(); throw failure }
        if (!available()) { cleanup(); return }
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            var next: (() -> Unit)? = null
            try {
                val result = operations.withLock { withContext(Dispatchers.Default) { work() } }
                if (!closing && generation == started) { success(result); next = then }
            } catch (failure: Exception) {
                if (!closing && generation == started) {
                    if (failure is SessionException.WalletAccountMismatch && state.value.seedOnDemandSigning) {
                        clearInputBuffers()
                        update { it.copy(page = HostPage.PASSPHRASE_CHOICE, passphraseLength = 0,
                            passphraseReviewing = false, unicodeDigits = 0,
                            error = HostError.WALLET_ACCOUNT_MISMATCH) }
                    } else if (failure is SessionException.WalletAccountMismatch && selectedProfile != null) {
                        entry?.endImport(); entry?.close(); entry = SeedEntry()
                        clearInputBuffers()
                        update { it.copy(page = HostPage.IMPORT, wordCount = 0, fingerprint = null,
                            error = HostError.WALLET_ACCOUNT_MISMATCH) }
                    } else update { it.copy(error = errorFor(failure)) }
                }
            } finally {
                cleanup()
                if (!closing && generation == started) {
                    update { it.copy(busy = false) }
                    next?.invoke()
                }
            }
        }
    }
    private fun <T> submitCardFlow(
        token: Long,
        cleanup: () -> Unit = {},
        discard: (T) -> Unit = {},
        onFailure: (Exception) -> Unit = {},
        work: () -> T,
        success: (T) -> Unit,
    ) {
        try { checkOwner() } catch (failure: Exception) { cleanup(); throw failure }
        if (!available() || !cardAttemptGate.accepts(token)) { cleanup(); return }
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                val result = operations.withLock { withContext(Dispatchers.Default) { work() } }
                if (!closing && generation == started && cardAttemptGate.accepts(token)) success(result)
                else discard(result)
            } catch (failure: Exception) {
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    onFailure(failure)
                    update { it.copy(error = errorFor(failure), cardWaitingForTap = false,
                        cardPinRevision = it.cardPinRevision + 1) }
                }
            } finally {
                cleanup()
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    update { it.copy(busy = false) }
                }
            }
        }
    }
    private fun errorFor(failure: Exception): HostError = hostErrorFor(
        failure,
        cardContext = state.value.cardMode || state.value.cardIdentityKey != null ||
            state.value.page in cardPages,
    )
    companion object {
        const val ADDRESS_PAGE_SIZE = 10
        /** Paging stops where the core scan lookup stops (ADDRESS_LOOKUP_LIMIT = 200). */
        const val ADDRESS_PAGES = 20
        private val cardEntryPages = setOf(HostPage.HOME, HostPage.CARD_ACTIONS)
        private val seedEntryPages = setOf(HostPage.HOME, HostPage.FINGERPRINT, HostPage.WORDS)
        private val offlineEntryPages = setOf(HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.HOME,
            HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY,
            HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY)
        private val cardPages = setOf(
            HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT,
        )
        private val cardTapPages = setOf(HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE)
        private val SEED_ACCOUNT_TYPES = listOf(
            AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH,
        )
    }
}
