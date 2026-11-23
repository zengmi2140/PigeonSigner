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
import org.oms.signer.qr.isMultisig
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.WordPrefix
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardSessionIdentity
import org.oms.signer.bindings.KeycardIdentityProbe
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.bindings.Transaction
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.PendingCardPin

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
    internal val keycardRegistry: CardIdentityRegistry? = null,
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
        }, then = { consumePendingInitialPsbt() }) { (opened, snapshot, address) ->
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
                savedProfile = true,
                cardSession = it.cardSession.copy(
                    cardMode = true,
                    sessionPin = false,
                    identityKey = binding.cardIdentityPublicKeyHex.lowercase(),
                    fingerprintPreview = null,
                    walletReference = null,
                    waitingForTap = false,
                ),
                scanError = null,
                scanPercent = 0,
                scanRevision = it.scanRevision + 1,
                error = null,
            ) }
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
        }, then = { consumePendingInitialPsbt() }) { (opened, snapshot, address) ->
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
                savedProfile = true,
                seedOnDemandSigning = false,
                cardSession = it.cardSession.copy(cardMode = false, identityKey = null),
                scanError = null,
                scanPercent = 0,
                scanRevision = it.scanRevision + 1,
                error = null,
            ) }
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
        val binding = if (current.cardSession.cardMode) WalletSignerBinding.BoundCard(
            current.cardSession.identityKey ?: return, cardModel,
        ) else WalletSignerBinding.SeedOnDemand
        if (account.network != sessionNetwork) return
        confirmedEnrollment = WalletEnrollmentResult(account, binding)
        endSession()
    }

    fun keepWalletTemporary() {
        checkOwner()
        if (!available() || !state.value.enrollingWallet || state.value.page != HostPage.WALLET) return
        enrollmentPolicy = null
        update { it.copy(enrollingWallet = false, temporaryCard = it.cardSession.cardMode, enrollmentAccount = null) }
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
    internal var visibilityGeneration = 0L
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
    fun selectWord(index: Int, revision: Long = state.value.seedDraft.inputRevision) = selectWordImpl(index, revision)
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
    fun showCardFirstTap() = showCardFirstTapImpl()

    /**
     * Cross-family signing entry: no pre-tap family selection. One zero-PIN tap identifies
     * Satochip 0.12 / 0.16 or Keycard 4.0, detects blank cards for direct initialization, and
     * verifies identity against the unified on-device registry.
     */
    fun beginCardSign(explicitModel: CardModel? = null) = beginCardSignImpl(explicitModel)

    /** Retries cross-family probing on the first-tap screen after an auto-detection failure. */
    fun retryCardProbeTap() = retryCardProbeTapImpl()

    /** Routes a blank / uninitialized card detected during signing directly into its initialization flow. */
    fun startInitFromBlankCard(words: List<String>) = startInitFromBlankCardImpl(words)

    /** 签名交易: one tap identifies and verifies a Satochip card without PIN, then account, then PIN tap. */
    fun beginSatochipSign() = beginSatochipSignImpl()

    /** 签名交易: one tap identifies a Keycard, then the account is chosen, then the PIN tap. */
    fun beginKeycardSign() = beginKeycardSignImpl()

    /** 卡片工具 → 已登记卡片 → 核验其他卡: cross-family zero-PIN probe, never confirms or opens PIN input. */
    fun beginKeycardVerify() = beginKeycardVerifyImpl()

    /** 重置卡片: identify the card read-only, then continue through the existing reset flow. */
    fun beginKeycardReset() = beginKeycardResetImpl()

    fun confirmCardIdentity() = confirmProbe(acceptUnknownRisk = false)

    fun acceptUnknownCardRisk() = confirmProbe(acceptUnknownRisk = true)

    fun acceptUnregisteredSatochip012Fallback() = acceptUnregisteredSatochip012FallbackImpl()

    /** The first-use and locked-identity paths share the PIN buffer, then use separate FFI calls. */
    fun submitCardPin(bytes: ByteArray): Boolean = submitCardPinImpl(bytes)

    fun checkCardProbeConfirmation() = checkCardProbeConfirmationImpl()

    /** First-tap dispatcher: supports cross-family auto-detection as well as explicit single-family taps. */
    fun authorizeCardFirstUse(channel: CardChannel, attemptToken: Long) =
        authorizeCardFirstUseImpl(channel, attemptToken)

    /** After manual fingerprint/xpub/address check, explicitly register an unregistered Keycard or Satochip. */
    fun registerCurrentCardIdentity(label: String? = null) = registerCurrentCardIdentityImpl(label)

    fun authorizeCardIdentity(channel: CardChannel, attemptToken: Long) =
        authorizeCardIdentityImpl(channel, attemptToken)

    /** Starts another tap wait with the Rust-held session PIN; no PIN is typed or staged. */
    fun waitForCardWithSessionPin() = waitForCardWithSessionPinImpl()

    fun cancelCardIdentityFlow() = cancelCardIdentityFlowImpl()

    /** NFC stop/error callbacks invalidate the current tap and force fresh PIN entry. */
    fun onCardAttemptCancelled() = onCardAttemptCancelledImpl()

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
        val temporarySeedWallet = wallet != null && !current.cardSession.cardMode && !current.savedProfile && selectedProfile == null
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
            (wallet != null && current.cardSession.cardMode && current.cardSession.sessionPin) ||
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
        val hasReview = current.transaction.review != null
        val isInterrupted = current.transaction.signProgress != null && current.page != HostPage.SIGNED_QR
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
                                transaction = it.transaction.copy(signProgress = status.progress, signedPsbt = exported),
                                cardSession = it.cardSession.copy(sessionPin = false, waitingForTap = false, message = null),
                                busy = false,
                            )
                        }
                        SignState.INTERRUPTED -> update {
                            it.copy(
                                page = HostPage.INTERRUPTED,
                                transaction = it.transaction.copy(
                                    signProgress = status.progress,
                                    signReason = status.reason,
                                    reviewConfirmed = false,
                                ),
                                cardSession = it.cardSession.copy(sessionPin = false, waitingForTap = false, message = null),
                                busy = false,
                            )
                        }
                        SignState.REJECTED -> update {
                            it.copy(
                                page = HostPage.REJECTED,
                                transaction = it.transaction.copy(
                                    review = null,
                                    reviewConfirmed = false,
                                    rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过安全核验"),
                                ),
                                cardSession = it.cardSession.copy(sessionPin = false, waitingForTap = false),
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
                    transaction = it.transaction.copy(reviewConfirmed = false),
                    cardSession = it.cardSession.copy(
                        sessionPin = false,
                        waitingForTap = false,
                        targetAccount = null,
                        message = null,
                        pinRevision = it.cardSession.pinRevision + 1,
                    ),
                    busy = false,
                )
            }
            return
        }

        activeSubflows().forEach { it.onTierBBackground(current.page) }
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    sessionPin = false,
                    waitingForTap = false,
                    message = null,
                    pinRevision = it.cardSession.pinRevision + 1,
                ),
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
        visibilityGeneration++
        update {
            it.copy(
                foreground = false,
                scanCameraRunning = false,
                transaction = it.transaction.copy(reviewConfirmed = false),
            )
        }
        when (tier) {
            LifecycleTier.TIER_A_SEED -> if (nativeSessionStarted) endSession()
            LifecycleTier.TIER_B_CARD_PIN -> wipeCardPinContextOnBackground()
            LifecycleTier.TIER_C_PUBLIC -> {
                cardAttemptGate.invalidate()
                activeSubflows().forEach { it.onTierCBackground(state.value.page) }
                val current = state.value
                if (current.cardIdentify?.waitingForTap == true || current.cardSession.waitingForTap) {
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(waitingForTap = false),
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
    internal inline fun updateSeedDraft(page: HostPage? = null, crossinline change: (SeedDraftUiState) -> SeedDraftUiState) =
        update { it.copy(page = page ?: it.page, seedDraft = change(it.seedDraft)) }
    internal inline fun updateAddressBook(page: HostPage? = null, crossinline change: (AddressBookUiState) -> AddressBookUiState) =
        update { it.copy(page = page ?: it.page, addressBook = change(it.addressBook)) }
    internal inline fun updateTransaction(page: HostPage? = null, crossinline change: (TransactionUiState) -> TransactionUiState) =
        update { it.copy(page = page ?: it.page, transaction = change(it.transaction)) }
    internal inline fun updateCardSession(page: HostPage? = null, crossinline change: (CardSessionUiState) -> CardSessionUiState) =
        update { it.copy(page = page ?: it.page, cardSession = change(it.cardSession)) }
    internal inline fun updateCardRegistry(page: HostPage? = null, crossinline change: (CardRegistryUiState) -> CardRegistryUiState) =
        update { it.copy(page = page ?: it.page, cardRegistry = change(it.cardRegistry)) }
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
                        update { it.copy(page = HostPage.PASSPHRASE_CHOICE,
                            seedDraft = it.seedDraft.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0),
                            error = HostError.WALLET_ACCOUNT_MISMATCH) }
                    } else if (failure is SessionException.WalletAccountMismatch && selectedProfile != null) {
                        entry?.endImport(); entry?.close(); entry = SeedEntry()
                        clearInputBuffers()
                        update { it.copy(page = HostPage.IMPORT, seedDraft = it.seedDraft.copy(wordCount = 0), fingerprint = null,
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
        then: (() -> Unit)? = null,
        work: () -> T,
        success: (T) -> Unit,
    ) {
        try { checkOwner() } catch (failure: Exception) { cleanup(); throw failure }
        if (!available() || !cardAttemptGate.accepts(token)) { cleanup(); return }
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            var next: (() -> Unit)? = null
            try {
                val result = operations.withLock { withContext(Dispatchers.Default) { work() } }
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    success(result)
                    next = then
                } else discard(result)
            } catch (failure: Exception) {
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    onFailure(failure)
                    update { it.copy(error = errorFor(failure),
                        cardSession = it.cardSession.copy(waitingForTap = false, pinRevision = it.cardSession.pinRevision + 1)) }
                }
            } finally {
                cleanup()
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    update { it.copy(busy = false) }
                    next?.invoke()
                }
            }
        }
    }
    internal fun errorFor(failure: Exception): HostError = hostErrorFor(
        failure,
        cardContext = state.value.cardSession.cardMode || state.value.cardSession.identityKey != null ||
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
