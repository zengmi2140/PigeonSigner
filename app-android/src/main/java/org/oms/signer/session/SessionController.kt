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
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.WordPrefix
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardReadiness
import org.oms.signer.bindings.CrossFamilyCardProbe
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

internal data class PendingCardSigning(
    val sessionId: ULong,
    val transactionId: ULong,
    val resume: Boolean,
    val returnPage: HostPage,
)
internal class CardTapResult(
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

private val DEFAULT_HOME_NETWORK = AppNetwork.SIGNET

internal fun defaultHomeNetwork(): AppNetwork = DEFAULT_HOME_NETWORK

/** Main-thread owner. No SavedStateHandle, Activity reference or persistent wallet state. */
class SessionController(
    guideComplete: Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val exitProcess: () -> Unit = { Process.killProcess(Process.myPid()) },
    private val onSessionClosed: (Boolean, CardModel?, Boolean) -> Unit = { _, _, _ -> },
    private val onSessionClosing: () -> Unit = {},
    startupNoticeRevision: Int = 0,
    internal val onAccountRestartRequired: () -> Unit = {},
    internal val keycardRegistry: KeycardRegistry? = null,
    internal val keycardSetupJournal: KeycardSetupJournal? = null,
    internal val keycardPendingReset: KeycardPendingResetStore? = null,
    internal val deviceAuthenticator: DeviceAuthenticator = AlwaysAllowDeviceAuthenticator,
    internal val secretsAllowed: Boolean = true,
    initialStrictFeeVerification: Boolean = false,
) : ViewModel() {
    private val ownerThread = Thread.currentThread()
    // Kept alive through native cleanup; ViewModel clearing must not cancel an in-flight JNI return.
    internal val scope = CoroutineScope(SupervisorJob() + dispatcher)
    internal val operations = Mutex()
    internal val taskRunner = SessionTaskRunner(
        scope = scope,
        operations = operations,
        isClosing = { closing },
        currentGeneration = { generation },
        startBusy = { update { it.copy(busy = true, error = null) } },
        clearBusy = { update { it.copy(busy = false) } },
    )
    private fun activeSubflows(): List<SessionSubflow> = listOfNotNull(
        activeCardInit,
        cardReset,
        activeKeycardSetup,
        keycardManage,
        activeKeycardCredentials,
        activeCardPinManage,
    )
    private val mutableState = MutableStateFlow(HostState(if (guideComplete) HostPage.HOME else HostPage.GUIDE,
        strictFeeVerification = initialStrictFeeVerification,
        startupRiskAcknowledged = startupNoticeConfirmed(startupNoticeRevision)))
    val state = mutableState.asStateFlow()
    internal val cameraDrains = mutableListOf<java.util.concurrent.CompletableFuture<Unit>>()
    @Volatile internal var transaction: Transaction? = null
    internal var entry: SeedEntry? = null
    @Volatile internal var wallet: WalletSession? = null
    internal var fingerprint: ByteArray? = null // Public identifier, never seed material.
    internal var nativeSessionStarted = false
        set(value) {
            check(!value || secretsAllowed) { "Secret sessions require the session process" }
            field = value
        }
    internal var enrollmentPolicy: org.oms.signer.bindings.ImportedMultisigView? = null
    @Volatile internal var selectedProfile: WalletEnrollmentResult? = null
    internal var selectedAccountNumber: UInt = 0u
    internal var seedEnrollmentSelection: Pair<UInt, AccountType>? = null
    internal var confirmedEnrollment: WalletEnrollmentResult? = null
    internal var completedEnrollment: WalletEnrollmentResult? = null
    internal var enrollmentCredentialTarget: ByteArray? = null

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

    internal fun consumePendingInitialPsbt(): Boolean {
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

    internal fun publishEnrollmentAccount(current: WalletSession): org.oms.signer.bindings.PublicWalletAccount? =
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

    internal fun previewImportedEnrollmentPolicy() {
        val policy = enrollmentPolicy ?: return
        if (state.value.page != HostPage.WALLET) return
        showMultisigScanner()
        previewMultisig(policy.descriptor)
    }

    internal var sessionNetwork: AppNetwork? = null
    internal var pendingInitialPsbt: ByteArray? = null
    internal var cameraPermissionGranted = true
    internal var generation = 0L
    internal var closing = false
    internal var prefix: WordPrefix? = null
    internal var shownWords: EnteredWords? = null
    internal var typedPassphrase: SecretPassphrase? = null
    internal var unicodeScalar = 0
    internal var unicodeLength = 0
    internal var pendingCardPin: PendingCardPin? = null // Opaque Rust owner; no PIN bytes are retained here.
    internal val cardAttemptGate = CardAttemptGate()
    internal var keycardExpectedIdentity: ByteArray? = null
    internal var keycardRecoveryKey: ByteArray? = null
    internal var keycardRecoveryPendingLabel: String? = null
    internal var keycardProbe: KeycardIdentityProbe? = null
    internal var satochipProbe: SatochipIdentityProbe? = null
    internal var satochipExpectedModel: CardModel? = null
    internal var keycardChannel: CardChannel? = null
    internal var keycardUnknownMode = false
    internal var keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
    internal var cardBackupReturnToSign = false
    /** The signing entry matches the probe against the registry; manage uses the just-read key. */
    internal var keycardMatchRegistry = false
    internal var keycardVerifyOnly = false
    internal var keycardVerifyReturn = HostPage.CARD_ACTIONS
    internal var pendingInitWords: List<String> = emptyList()
    internal var manualFallbackAction: CardEntryAction? = null
    internal var activeKeycardSetup: KeycardSetupFlow? = null
    internal var activeKeycardCredentials: KeycardCredentialsFlow? = null
    internal var activeCardPinManage: CardPinManageFlow? = null
    internal var cardIdentity: CardSessionIdentity? = null // Locked on this session's first tap.
    internal var cardCandidate: CardTapResult? = null
    internal var cardSetupAccount = 0u
    internal var cardSetupType = AccountType.P2WPKH
    /** Placeholder until [cardVersionResolved]; Rust re-checks the profile before sending a PIN. */
    internal var cardModel = CardModel.SATOCHIP_V0_12
    /** True once the Satochip protocol version was identified read-only, chosen manually, or handed back. */
    internal var cardVersionResolved = false
    internal var cardInitTrusted: ByteArray = ByteArray(0)
    /** Identity of the Keycard whose reset was started; only its public key is persisted. */
    internal var pendingResetIdentity: ByteArray? = null
    internal var initializationReturnRequested = false
    /** Set when the user finished a successful initialization and returned to the card actions. */
    internal var initializationFinished = false
    internal var resetReturnPending = false
    internal var accountCancelPending = false
    internal var pendingCardAccount: UInt? = null
    internal var pendingCardAccountType: AccountType? = null
    internal var pendingCardSigning: PendingCardSigning? = null
    internal var cardReturnPage: HostPage? = null
    internal val secretCleanups = mutableSetOf<() -> Unit>()
    internal val cardInitHost: CardInitHost = buildCardInitHost()
    /** Card initialization; Rust owns every secret, this flow only navigates. */
    internal var activeCardInit: CardInitFlow? = null
    val cardInit: CardInitFlow get() = requireNotNull(activeCardInit)

    fun cancelCardInit() = cancelCardInitImpl()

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

    fun restoreCardActions(model: CardModel? = null, identified: Boolean = true) =
        restoreCardActionsImpl(model, identified)

    /**
     * Card tools and completed card initialization return to [HostPage.CARD_ACTIONS]; signing or
     * seed sessions without a card-tools context return to [HostPage.HOME].
     */
    fun returnFromSession(model: CardModel?, initializationFinished: Boolean = false, cardFlow: Boolean = false) =
        returnFromSessionImpl(model, initializationFinished, cardFlow)

    fun endAtCardActions() = endAtCardActionsImpl()

    fun finishCardInit() = finishCardInitImpl()

    fun dismissCardInitFinished() = dismissCardInitFinishedImpl()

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
    fun showCardTools() = showCardToolsImpl()

    fun backFromCardActions() = backFromCardActionsImpl()

    /** The manual model page only appears after auto-detection failed; back returns to the failed identify/probe page. */
    fun leaveCardVersions() = leaveCardVersionsImpl()

    /**
     * Starts cross-family read-only identification for card initialization (no pre-tap family selection).
     */
    fun beginAutoCardInit(words: List<String>) = beginAutoCardInitImpl(words)

    /**
     * Starts cross-family read-only identification for card factory reset (no pre-tap family selection).
     */
    fun beginAutoCardReset() = beginAutoCardResetImpl()

    /**
     * Direct Satochip action entry when the model was already chosen (e.g. manual fallback or single-family tests).
     */
    fun beginCardAction(action: CardEntryAction, words: List<String>) = beginCardActionImpl(action, words)

    fun waitForCardIdentify() = waitForCardIdentifyImpl()

    /** Read-only cross-family identification: Satochip SELECT/(GET STATUS), else Keycard SELECT+IdentApplet. */
    fun identifyCard(channel: CardChannel, token: Long) = identifyCardImpl(channel, token)

    /** Failure is the only route to the manual card-model page; the identify/probe view stays for retry. */
    fun showCardVersionFallback() = showCardVersionFallbackImpl()

    fun chooseCardVersion(model: CardModel, words: List<String> = emptyList()) = chooseCardVersionImpl(model, words)

    fun cancelCardIdentify() = cancelCardIdentifyImpl()

    /** Continues with the chosen action; the entry process hands it to the session process instead. */
    fun continueCardIdentify(): CardEntryAction? = continueCardIdentifyImpl()

    /** Entry-process UI launches the session process for this action; nothing starts here. */
    fun consumePendingSessionLaunch(): CardEntryAction? = consumePendingSessionLaunchImpl()

    fun showKeycardRegistry() = showKeycardRegistryImpl()

    fun backFromKeycardRegistry() = backFromKeycardRegistryImpl()

    fun requestKeycardRegistryReset() = requestKeycardRegistryResetImpl()

    fun cancelKeycardRegistryReset() = cancelKeycardRegistryResetImpl()

    fun confirmKeycardRegistryReset() = confirmKeycardRegistryResetImpl()

    fun nextDefaultCardLabel(model: CardModel): String = nextDefaultCardLabelImpl(model)

    /**
     * Device credential verification may only pause focus checks on registry-management or
     * registration-confirmation screens that hold no mnemonic or seed material.
     */
    fun canHostDeviceAuthentication(): Boolean = canHostDeviceAuthenticationImpl()

    fun showKeycardDetail(key: ByteArray, model: CardModel? = null) = showKeycardDetailImpl(key, model)

    fun showKeycardBackup() = showKeycardBackupImpl()

    fun renameKeycardRecord(newLabel: String) = renameKeycardRecordImpl(newLabel)

    fun deleteKeycardRecord() = deleteKeycardRecordImpl()

    fun showKeycardBackupScanner() = showKeycardBackupScannerImpl()

    fun beginCardBackupRecovery(text: String) = beginCardBackupRecoveryImpl(text)

    fun scanBackupFromProbe() = scanBackupFromProbeImpl()

    fun confirmKeycardBackupSource(label: String? = null) = confirmKeycardBackupSourceImpl(label)

    fun leaveKeycardRecovery() = leaveKeycardRecoveryImpl()

    val keycardSetup: KeycardSetupFlow get() = requireNotNull(activeKeycardSetup)

    val keycardCredentials: KeycardCredentialsFlow get() = requireNotNull(activeKeycardCredentials)
    val cardPinManage: CardPinManageFlow get() = requireNotNull(activeCardPinManage)

    fun beginCardPinManage() = beginCardPinManageImpl()

    fun leaveCardPinManage() = leaveCardPinManageImpl()

    fun startInitFromPinManage(words: List<String>) = startInitFromPinManageImpl(words)

    fun startResetFromPinManage() = startResetFromPinManageImpl()

    /** Card management already read the identity; no registry record is required. */
    internal fun startKeycardCredentials(trusted: ByteArray) = startKeycardCredentialsImpl(trusted)

    fun continueKeycardEnrollment(words: List<String>) = continueKeycardEnrollmentImpl(words)

    fun leaveKeycardCredentials() = leaveKeycardCredentialsImpl()

    fun beginKeycardSetup() = beginKeycardSetupImpl()

    fun leaveKeycardSetup() = leaveKeycardSetupImpl()

    val keycardManage: KeycardManageFlow = buildKeycardManageFlow()

    /** Read-only identification entry: no PIN, no write and no secure channel. */
    fun beginKeycardManage() = beginKeycardManageImpl()

    fun leaveKeycardManage() = leaveKeycardManageImpl()

    fun manageKeycardInitializeIdentity() = manageKeycardInitializeIdentityImpl()

    fun manageKeycardCredentials() = manageKeycardCredentialsImpl()

    fun manageKeycardWallet(words: List<String>) = manageKeycardWalletImpl(words)

    fun manageKeycardUseWallet() = manageKeycardUseWalletImpl()

    fun manageKeycardReset() = manageKeycardResetImpl()

    val cardReset: CardResetFlow = buildCardResetFlow()

    fun beginCardReset() = beginCardResetImpl()

    fun cancelCardReset() = cancelCardResetImpl()

    fun initializeAfterReset(words: List<String>) = initializeAfterResetImpl(words)

    /** Starts a secret initialization session; the first choice is generating or entering a backup. */
    fun beginCardInit(words: List<String>) = beginCardInitImpl(words)

    /** The SeedQR scanner hands over its entry; the flow erases it if the page has moved on. */
    fun acceptScannedInitBackup(candidate: org.oms.signer.bindings.CardInitBackupEntry) =
        acceptScannedInitBackupImpl(candidate)

    fun registerSecretCleanup(cleanup: () -> Unit): () -> Unit {
        checkOwner()
        if (closing) cleanup() else secretCleanups.add(cleanup)
        return { checkOwner(); secretCleanups.remove(cleanup) }
    }

    fun beginImport() = beginImportImpl()

    /** Only a completion handle is retained; camera/lifecycle owners stay in the UI. */
    fun trackCameraDrain(drain:java.util.concurrent.CompletableFuture<Unit>):Boolean {
        checkOwner()
        if(closing)return false
        cameraDrains.removeAll {it.isDone}
        cameraDrains.add(drain);return true
    }

    fun showSeedScanner() = showSeedScannerImpl()
    fun showPsbtScanner() = openPsbtScanner(false)
    fun scanAfterMultisigRiskConfirmation() = openPsbtScanner(true)
    fun restartScanner() = restartScannerImpl()
    fun leaveScanner() = leaveScannerImpl()
    fun scanCameraRunning(running: Boolean) = scanCameraRunningImpl(running)
    fun scanFailed(message: String) = scanFailedImpl(message)
    fun acceptScannedSeed(candidate: SeedEntry) = acceptScannedSeedImpl(candidate)
    fun publicScanResult(result: org.oms.signer.camera.PublicScanResult) = publicScanResultImpl(result)
    fun showTransactionAddress(address: String) = showTransactionAddressImpl(address)
    fun returnToReview() = returnToReviewImpl()
    fun discardTransaction() = discardTransactionImpl()

    /** One user action: re-read the bound review, then start signing exactly that transaction. */
    fun confirmAndSign(sessionId: ULong, transactionId: ULong) = confirmAndSignImpl(sessionId, transactionId)
    fun startSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId, transactionId, false)
    fun resumeSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId, transactionId, true)
    fun retrySeedProfilePassphrase() = retrySeedProfilePassphraseImpl()
    fun reenterSeedProfileWords() = reenterSeedProfileWordsImpl()
    fun cancelSeedProfileSigning() = cancelSeedProfileSigningImpl()
    fun finishTransaction() = finishTransactionImpl()

    fun showPassphraseEntry() = showPassphraseEntryImpl()
    fun startWords(total: Int, words: List<String>) = startWordsImpl(total, words)
    /** Canvas read of one entered slot; -1 outside the entry page or past the entered words. */
    fun displayedWord(position: Int): Int = displayedWordImpl(position)
    fun editWord(position: Int) = editWordImpl(position)
    fun cancelWordEdit() = cancelWordEditImpl()
    /** Switching with words entered waits for [confirmWordTarget]; the switch always clears them. */
    fun requestWordTarget(total: Int) = requestWordTargetImpl(total)
    fun confirmWordTarget() = confirmWordTargetImpl()
    fun cancelWordTarget() = cancelWordTargetImpl()
    /** Validation runs only on the user's request; a bad checksum keeps entered words for positional editing. */
    fun confirmWords() = confirmWordsImpl()
    fun canTypeLetter(letter: Char): Boolean = prefix?.canAppend(letter) == true
    fun matchesWord(publicWord: String): Boolean = prefix?.matches(publicWord) == true
    fun typeLetter(letter: Char) = typeLetterImpl(letter)
    fun deletePrefix() = deletePrefixImpl()
    fun selectWord(index: Int, revision: Long = state.value.inputRevision) = selectWordImpl(index, revision)
    fun resetWords() = resetWordsImpl()
    fun typeScalar(point: Int) = typeScalarImpl(point)
    fun deleteScalar() = deleteScalarImpl()
    fun typeUnicodeDigit(digit: Int) = typeUnicodeDigitImpl(digit)
    fun deleteUnicodeDigit() = deleteUnicodeDigitImpl()
    fun commitUnicode() = commitUnicodeImpl()
    fun clearPassphrase() = clearPassphraseImpl()
    fun backToPassphraseChoice() = backToPassphraseChoiceImpl()
    fun readPassphrase(position: Int, revision: ULong): Int = readPassphraseImpl(position, revision)
    fun submitTypedPassphrase() = submitTypedPassphraseImpl()
    fun resumePassphraseEditing() = resumePassphraseEditingImpl()
    fun confirmTypedPassphrase() = confirmTypedPassphraseImpl()
    fun showCameraCheck() = navigate(HostPage.CAMERA_CHECK, HostPage.GUIDE)
    fun completeGuide() = navigate(HostPage.HOME, HostPage.CAMERA_CHECK)
    fun showGuide() = navigate(HostPage.GUIDE, HostPage.CAMERA_CHECK)
    fun cancelEmptyImport() = cancelEmptyImportImpl()
    fun cancelWords() = cancelWordsImpl()
    fun pushWord(index: UShort) = pushWordImpl(index)
    fun popWord() = popWordImpl()
    fun finishWords() = finishWordsImpl()
    /** Ownership transfers on entry, including rejection/busy/closing paths. */
    fun choosePassphrase(bytes: ByteArray) = choosePassphraseImpl(bytes)
    fun confirmFingerprint() = confirmFingerprintImpl()
    fun changeAccount(account: UInt, accountType: AccountType = state.value.wallet?.accountType ?: AccountType.P2WPKH) =
        changeAccountImpl(account, accountType)
    /** Core establishes the wallet only after the user confirms the previewed fingerprint. */
    fun confirmCardWalletFingerprint() = finishCardWalletFingerprint(temporary = false)
    fun confirmTemporaryCardWallet() = finishCardWalletFingerprint(temporary = true)
    fun showMultisigScanner() = showMultisigScannerImpl()
    fun confirmMultisig() = confirmMultisigImpl()
    fun showAccountQr() = showAccountQrImpl()
    fun returnToWallet() = returnToWalletImpl()
    fun showAddress() = showAddressImpl()
    fun showAddressPage(chain: AddressChain, page: Int) = showAddressPageImpl(chain, page)
    fun showAddressQr(index: UInt) = showAddressQrImpl(index)
    fun hideAddressQr() = hideAddressQrImpl()
    fun showAddressScanner() = showAddressScannerImpl()
    fun returnToAddressList() = returnToAddressListImpl()
    fun showAccountSettings() = showAccountSettingsImpl()
    fun keepAccount() = keepAccountImpl()
    fun showCardAccountSelection() = showCardAccountSelectionImpl()
    fun applyAccountSelection(account: UInt, type: AccountType) = applyAccountSelectionImpl(account, type)
    fun reselectCardAccount() = reselectCardAccountImpl()
    fun leaveAccountSelection() = leaveAccountSelectionImpl()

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

    internal fun startKeycardTap(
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

    internal fun startSatochipTap(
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

    internal fun expireCardConfirmation() {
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

    internal fun clearCardIdentityFlow() {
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

    internal fun clearKeycardProbe() {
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

    internal fun clearPendingCardPin() {
        pendingCardPin?.cancel()
        pendingCardPin = null
    }

    /** Only entry pages may survive loss of the host's foreground conditions. */
    fun pauseDisplay() = background()

    fun currentLifecycleTier(): LifecycleTier {
        val current = state.value
        if (closing || current.page == HostPage.ENDED) return LifecycleTier.TIER_C_PUBLIC
        val subflowTiers = activeSubflows().map { it.lifecycleTier(current.page) }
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
            LifecycleTier.TIER_A_SEED in subflowTiers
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
            LifecycleTier.TIER_B_CARD_PIN in subflowTiers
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

        activeSubflows().forEach { it.onTierBBackground(current.page) }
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
                activeSubflows().forEach { it.onTierCBackground(state.value.page) }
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
        val subflowTeardowns = activeSubflows().mapNotNull { flow -> prepare { flow.detachForTeardown() } }
        activeKeycardSetup = null
        activeKeycardCredentials = null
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
            for (teardown in subflowTeardowns) checks += teardown.revoke()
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
                        for (teardown in subflowTeardowns) {
                            if (!teardown.close()) resourcesCleaned = false
                        }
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

    internal fun checkOwner() = check(Thread.currentThread() === ownerThread) { "Session actions require the owner thread" }
    internal fun freezeNetwork(): Boolean {
        if (sessionNetwork != null || (nativeSessionStarted && state.value.page != HostPage.CARD_RESET)) return false
        sessionNetwork = state.value.homeNetwork
        return true
    }
    internal fun requireSessionNetwork(): AppNetwork? = sessionNetwork ?: run {
        endSession(internalError = true)
        null
    }
    internal fun checkWalletNetwork(snapshot: WalletSnapshot): Boolean {
        val network = requireSessionNetwork() ?: return false
        if (snapshot.network == network) return true
        endSession(internalError = true)
        return false
    }
    internal fun requireEntry() = requireNotNull(entry) { "No active seed entry" }
    internal fun available() = !closing && state.value.foreground && !state.value.busy
    internal fun update(change: (HostState) -> HostState) {
        mutableState.value = change(mutableState.value)
        // Leaving the entry page by any route erases its display copy.
        if (mutableState.value.page != HostPage.WORDS) closeShownWords()
    }
    internal fun closeShownWords() { shownWords?.close(); shownWords = null }
    internal fun navigate(page: HostPage, from: HostPage) {
        checkOwner()
        if (available() && state.value.page == from) update { it.copy(page = page, cardInitFinished = false) }
    }
    /** `then` runs after busy is cleared, so it may start the next serialized operation. */
    internal fun <T> submit(cleanup: () -> Unit = {}, work: () -> T, then: (() -> Unit)? = null, success: (T) -> Unit) {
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
    internal fun <T> submitCardFlow(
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
    internal fun errorFor(failure: Exception): HostError = hostErrorFor(
        failure,
        cardContext = state.value.cardMode || state.value.cardIdentityKey != null ||
            state.value.page in cardPages,
    )
    companion object {
        const val ADDRESS_PAGE_SIZE = 10
        /** Paging stops where the core scan lookup stops (ADDRESS_LOOKUP_LIMIT = 200). */
        const val ADDRESS_PAGES = 20
        internal val cardEntryPages = setOf(HostPage.HOME, HostPage.CARD_ACTIONS)
        internal val seedEntryPages = setOf(HostPage.HOME, HostPage.FINGERPRINT, HostPage.WORDS)
        internal val offlineEntryPages = setOf(HostPage.GUIDE, HostPage.CAMERA_CHECK, HostPage.HOME,
            HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY,
            HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY)
        internal val cardPages = setOf(
            HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT,
        )
        internal val cardTapPages = setOf(HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE)
        internal val SEED_ACCOUNT_TYPES = listOf(
            AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH,
        )
    }
}
