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
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardSessionIdentity
import org.oms.signer.bindings.KeycardIdentityProbe
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.bindings.Transaction
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.PendingCardPin

private val DEFAULT_HOME_NETWORK = AppNetwork.BITCOIN

internal enum class SessionEndReason { NORMAL, INTERRUPTED, INTERNAL_ERROR }

internal fun defaultHomeNetwork(): AppNetwork = DEFAULT_HOME_NETWORK

/** Main-thread owner. No SavedStateHandle, Activity reference or persistent wallet state. */
class SessionController(
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val exitProcess: () -> Unit = { Process.killProcess(Process.myPid()) },
    private val onSessionClosed: (Boolean, CardModel?, Boolean) -> Unit = { _, _, _ -> },
    private val onSessionClosing: () -> Unit = {},
    startupNoticeRevision: Int = 0,
    internal val onAccountRestartRequired: () -> Unit = {},
    internal val keycardRegistry: CardIdentityRegistry? = null,
    internal val cardRegistryProtected: Boolean = false,
    internal val keycardSetupJournal: KeycardSetupJournal? = null,
    internal val keycardPendingReset: KeycardPendingResetStore? = null,
    internal val deviceAuthenticator: DeviceAuthenticator = AlwaysAllowDeviceAuthenticator,
    internal val secretsAllowed: Boolean = true,
    initialStrictFeeVerification: Boolean = false,
    initialHomeNetwork: AppNetwork = DEFAULT_HOME_NETWORK,
    internal val queryAssociatedWallets: ((CardModel, String) -> AssociatedWalletsLookup)? = null,
    internal val guardedCardDelete: ((CardIdentityRecord, () -> Unit) -> GuardedCardWriteResult)? = null,
    internal val onOpenLinkedWallet: ((java.util.UUID) -> Boolean)? = null,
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
    private val mutableState = MutableStateFlow(HostState(HostPage.HOME,
        homeNetwork = initialHomeNetwork,
        strictFeeVerification = initialStrictFeeVerification,
        startupRiskAcknowledged = startupNoticeConfirmed(startupNoticeRevision)))
    val state = mutableState.asStateFlow()
    internal val cameraDrains = mutableListOf<java.util.concurrent.CompletableFuture<Unit>>()
    @Volatile internal var transaction: Transaction? = null
    @Volatile internal var wallet: WalletSession? = null
    internal var fingerprint: ByteArray? = null // Public identifier, never seed material.
    internal var nativeSessionStarted = false
        set(value) {
            check(!value || secretsAllowed) { "Secret sessions require the session process" }
            field = value
        }
    internal var enrollmentPolicy: org.oms.signer.bindings.ImportedMultisigView? = null
    internal var policyScanReturnPage = HostPage.WALLET
    @Volatile internal var selectedProfile: WalletEnrollmentResult? = null
    internal var selectedAccountNumber: UInt = 0u
    internal var confirmedEnrollment: WalletEnrollmentResult? = null
    internal var completedEnrollment: WalletEnrollmentResult? = null
    internal var pendingOpenProfileId: java.util.UUID? = null
    internal var completedOpenProfileId: java.util.UUID? = null
    internal var enrollmentCredentialTarget: ByteArray? = null

    internal fun takeEnrollmentResult(): WalletEnrollmentResult? =
        completedEnrollment.also { completedEnrollment = null }

    internal fun takeOpenProfileId(): java.util.UUID? =
        completedOpenProfileId.also { completedOpenProfileId = null }

    internal fun configureEnrollment(enroll: Boolean, policy: String?) {
        checkOwner()
        check(!nativeSessionStarted && state.value.page == HostPage.HOME)
        enrollmentPolicy = policy?.let {
            org.oms.signer.bindings.inspectMultisig(state.value.homeNetwork, it, byteArrayOf())
        }
        update { it.copy(enrollingWallet = enroll, temporaryCard = false) }
    }

    internal fun hasImportedEnrollmentPolicy(): Boolean = enrollmentPolicy != null

    internal fun configureSelectedProfile(profile: WalletEnrollmentResult) {
        checkOwner()
        check(!nativeSessionStarted && state.value.page == HostPage.HOME && profile.validate(state.value.homeNetwork))
        selectedAccountNumber = org.oms.signer.bindings.PublicWallet.restore(profile.account).use { it.exportAccount().account }
        selectedProfile = profile
        update { it.copy(savedProfile = true, walletName = profile.walletName) }
    }

    /** Opens a previously saved bound-card profile offline (zero card tap, zero PIN) straight to PSBT scan. */
    fun openSavedCardProfile(allowUnverified: Boolean = false) {
        checkOwner()
        val profile = selectedProfile ?: return
        val binding = profile.binding
        val current = state.value
        val pendingPolicy = profile.account.accountType == AccountType.P2WSH && profile.account.multisigDescriptor == null
        if (!available() || !current.connectivity.offline ||
            wallet != null || current.page != HostPage.HOME || pendingPolicy != allowUnverified) return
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
            val matchedRecord = registry.readAll().singleOrNull {
                it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
            } ?: throw SessionException.InvalidCardIdentity()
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
                Pair(Pair(opened, snapshot), Pair(address, matchedRecord))
            } catch (failure: Exception) {
                opened.close()
                throw failure
            }
        }, then = {}) { (walletPair, metaPair) ->
            val (opened, snapshot) = walletPair
            val (address, matchedRecord) = metaPair
            if (!checkWalletNetwork(snapshot)) {
                opened.close()
                return@submit
            }
            wallet = opened
            update { it.copy(
                page = HostPage.PSBT_SCAN,
                wallet = snapshot,
                fingerprint = fingerprintHex(snapshot.fingerprint),
                receiveAddress = address,
                savedProfile = true,
                walletName = profile.walletName,
                transaction = it.transaction.copy(unverifiedMultisigScan = pendingPolicy),
                cardSession = it.cardSession.copy(
                    sessionPin = false,
                    identityKey = binding.cardIdentityPublicKeyHex.lowercase(),
                    matchedRecord = matchedRecord,
                    fingerprintPreview = null,
                    walletReference = null,
                    waitingForTap = false,
                    remainingPinTries = null,
                    wrongCardRetry = false,
                ),
                scanError = null,
                scanPercent = 0,
                scanRevision = it.scanRevision + 1,
                error = null,
            ) }
        }
    }

    internal fun publishEnrollmentAccount(current: WalletSession): org.oms.signer.bindings.PublicWalletAccount? =
        if (state.value.enrollingWallet) {
            val snapshot = current.snapshot()
            if (enrollmentPolicy != null && snapshot.accountType.isMultisig && snapshot.descriptor.isEmpty()) null
            else current.confirmedProfileAccount()
        } else null

    fun saveWalletEnrollment() {
        checkOwner()
        val current = state.value
        if (!available() || !current.enrollingWallet || wallet == null || current.wallet == null || current.page != HostPage.WALLET) return
        val account = current.enrollmentAccount ?: return
        val identityKey = current.cardSession.identityKey ?: return
        if (account.network != sessionNetwork) return
        confirmedEnrollment = WalletEnrollmentResult(
            account,
            WalletSignerBinding(identityKey, cardModel),
        )
        endSession()
    }

    fun saveTemporaryCardToMyWallets() {
        checkOwner()
        val current = state.value
        val currentWallet = wallet ?: return
        current.wallet ?: return
        val identityKey = current.cardSession.identityKey ?: return
        if (!available() || current.savedProfile || current.enrollingWallet || current.page != HostPage.WALLET) return
        submit(work = { currentWallet.confirmedProfileAccount() }) { account ->
            if (account.network == sessionNetwork) {
                confirmedEnrollment = WalletEnrollmentResult(
                    account,
                    WalletSignerBinding(identityKey, cardModel),
                )
                endSession()
            }
        }
    }

    fun keepWalletTemporary() {
        checkOwner()
        if (!available() || !state.value.enrollingWallet || wallet == null || state.value.wallet == null ||
            state.value.page != HostPage.WALLET) return
        enrollmentPolicy = null
        update { it.copy(enrollingWallet = false, temporaryCard = true, enrollmentAccount = null) }
    }

    internal fun previewImportedEnrollmentPolicy() {
        val policy = enrollmentPolicy ?: return
        if (state.value.page != HostPage.WALLET) return
        showMultisigScanner()
        previewMultisig(policy.descriptor)
    }

    internal var sessionNetwork: AppNetwork? = null
    internal var cameraPermissionGranted = true
    internal var generation = 0L
    internal var closing = false
    internal var visibilityGeneration = 0L
    internal var pendingCardPin: PendingCardPin? = null // Opaque Rust owner; no PIN bytes are retained here.
    internal val cardAttemptGate = CardAttemptGate()
    internal var keycardExpectedIdentity: ByteArray? = null
    internal var keycardProbe: KeycardIdentityProbe? = null
    internal var satochipProbe: SatochipIdentityProbe? = null
    internal var satochipExpectedModel: CardModel? = null
    internal var keycardChannel: CardChannel? = null
    internal var keycardUnknownMode = false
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
    internal var sessionEndReason = SessionEndReason.NORMAL
        private set
    @Volatile var lastResetOutcomeUnknown = false
        internal set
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
     * Card tools return to [HostPage.CARD_ACTIONS]; completed initialization returns to [HostPage.HOME]; signing or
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

    fun resetHomeNetworkAfterRecreation(preferred: AppNetwork = DEFAULT_HOME_NETWORK) {
        checkOwner()
        if (!closing && !nativeSessionStarted && sessionNetwork == null) {
            update { it.copy(homeNetwork = preferred) }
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

    fun rebuildCardRegistry() = rebuildCardRegistryImpl()

    fun backFromKeycardRegistry() = backFromKeycardRegistryImpl()

    /**
     * Device credential verification may only pause focus checks on registry-management screens
     * that hold no mnemonic or seed material.
     */
    fun canHostDeviceAuthentication(): Boolean = canHostDeviceAuthenticationImpl()

    fun showKeycardDetail(key: ByteArray, model: CardModel? = null) = showKeycardDetailImpl(key, model)

    fun openLinkedWallet(summary: LinkedWalletSummary) = openLinkedWalletImpl(summary)

    fun openFirstAssociatedWallet() = openFirstAssociatedWalletImpl()

    fun dismissCrossNetworkNotice() = dismissCrossNetworkNoticeImpl()

    fun renameKeycardRecord(newLabel: String) = renameKeycardRecordImpl(newLabel)

    fun deleteKeycardRecord() = deleteKeycardRecordImpl()

    fun refreshCardAssociatedWallets(): AssociatedWalletsLookup? = refreshCardAssociatedWalletsImpl()

    val keycardSetup: KeycardSetupFlow get() = requireNotNull(activeKeycardSetup)

    val keycardCredentials: KeycardCredentialsFlow get() = requireNotNull(activeKeycardCredentials)
    val cardPinManage: CardPinManageFlow get() = requireNotNull(activeCardPinManage)

    fun beginCardPinManage(target: ExpectedCardTarget? = null) = beginCardPinManageImpl(target)

    fun beginTargetedReset(target: ExpectedCardTarget) = beginTargetedResetImpl(target)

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

    fun registerSecretCleanup(cleanup: () -> Unit): () -> Unit {
        checkOwner()
        if (closing) cleanup() else secretCleanups.add(cleanup)
        return { checkOwner(); secretCleanups.remove(cleanup) }
    }

    /** Only a completion handle is retained; camera/lifecycle owners stay in the UI. */
    fun trackCameraDrain(drain:java.util.concurrent.CompletableFuture<Unit>):Boolean {
        checkOwner()
        if(closing)return false
        cameraDrains.removeAll {it.isDone}
        cameraDrains.add(drain);return true
    }

    fun showPsbtScanner() = openPsbtScanner(false)
    fun scanAfterMultisigRiskConfirmation() = openPsbtScanner(true)
    fun restartScanner() = restartScannerImpl()
    fun leaveScanner() = leaveScannerImpl()
    fun scanCameraRunning(running: Boolean) = scanCameraRunningImpl(running)
    fun scanFailed(message: String) = scanFailedImpl(message)
    fun publicScanResult(result: org.oms.signer.camera.PublicScanResult) = publicScanResultImpl(result)
    fun showTransactionAddress(address: String, isChange: Boolean = false) = showTransactionAddressImpl(address, isChange)
    fun returnToReview() = returnToReviewImpl()
    fun discardTransaction() = discardTransactionImpl()

    /** One user action: re-read the bound review, then start signing exactly that transaction. */
    fun confirmAndSign(sessionId: ULong, transactionId: ULong) = confirmAndSignImpl(sessionId, transactionId)
    fun startSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId, transactionId, false)
    fun resumeSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId, transactionId, true)
    fun abandonInterruptedTransaction() = abandonInterruptedTransactionImpl()
    fun showSigningAbandon() {
        checkOwner()
        val current = state.value
        if (!closing && current.foreground && current.connectivity.offline && current.error == null &&
            current.page in setOf(HostPage.SIGNING, HostPage.INTERRUPTED)) {
            updateTransaction { it.copy(confirmSigningAbandon = true) }
        }
    }

    fun keepSigning() {
        checkOwner()
        if (!closing) updateTransaction { it.copy(confirmSigningAbandon = false) }
    }

    fun confirmSigningAbandon() {
        checkOwner()
        val current = state.value
        if (closing || !current.foreground || !current.connectivity.offline ||
            !current.transaction.confirmSigningAbandon) return
        when (current.page) {
            HostPage.SIGNING -> endSession()
            HostPage.INTERRUPTED -> {
                keepSigning()
                abandonInterruptedTransaction()
            }
            else -> Unit
        }
    }

    fun finishTransaction() = finishTransactionImpl()

    fun changeAccount(account: UInt, accountType: AccountType = state.value.wallet?.accountType ?: AccountType.P2WPKH) =
        changeAccountImpl(account, accountType)
    /** Core establishes the wallet only after the user confirms the previewed fingerprint. */
    fun confirmCardWalletFingerprint() = finishCardWalletFingerprint(temporary = false)
    fun confirmTemporaryCardWallet() = finishCardWalletFingerprint(temporary = true)
    fun showMultisigScanner() = showMultisigScannerImpl()
    fun returnToMultisigScanner() = returnToMultisigScannerImpl()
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
    fun showEnrollmentCardFamilies() {
        checkOwner()
        if (available() && state.value.enrollingWallet && state.value.page == HostPage.HOME) {
            update {
                it.copy(
                    page = HostPage.CARD_FAMILY,
                    cardSession = it.cardSession.copy(familyContext = CardFamilyContext.WALLET, selectedFamily = null),
                )
            }
        }
    }

    fun showCardFamilyFor(context: CardFamilyContext) {
        checkOwner()
        if (available() && state.value.page == HostPage.CARD_ACTIONS && state.value.wallet == null) {
            update {
                it.copy(
                    page = HostPage.CARD_FAMILY,
                    cardInitFinished = false,
                    cardSession = it.cardSession.copy(familyContext = context, selectedFamily = null),
                )
            }
        }
    }

    fun backFromCardFamily(): Boolean {
        checkOwner()
        val current = state.value
        if (!available() || current.page != HostPage.CARD_FAMILY) return false
        if (current.cardSession.familyContext == CardFamilyContext.WALLET) return false
        update {
            it.copy(
                page = HostPage.CARD_ACTIONS,
                cardSession = it.cardSession.copy(familyContext = CardFamilyContext.WALLET, selectedFamily = null),
            )
        }
        return true
    }

    fun selectEnrollmentCardFamily(family: CardFamily) = selectEnrollmentCardFamilyImpl(family)

    fun selectManagementCardFamily(family: CardFamily, words: List<String> = emptyList()) =
        selectManagementCardFamilyImpl(family, words)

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

    fun authorizeCardIdentity(channel: CardChannel, attemptToken: Long) =
        authorizeCardIdentityImpl(channel, attemptToken)

    /** Starts another tap wait with the Rust-held session PIN; no PIN is typed or staged. */
    fun waitForCardWithSessionPin() = waitForCardWithSessionPinImpl()

    /** Clears an inline mismatched-card retry prompt and allows re-tapping the bound card. */
    fun retryWrongCardTap() = retryWrongCardTapImpl()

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
        if (fingerprint != null ||
            LifecycleTier.TIER_A_SEED in subflowTiers
        ) {
            return LifecycleTier.TIER_A_SEED
        }
        if (pendingCardPin != null ||
            pendingCardSigning != null ||
            pendingCardAccount != null ||
            pendingCardAccountType != null ||
            (wallet != null && current.cardSession.sessionPin) ||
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
                                    rejection = RejectionView("signing_rejected", signingRejection(status.reason)),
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

    internal var cardSetupRecovery: CardSetupRecovery? = null
        private set
    private var resolveCardSetupRecovery: (() -> CardSetupRecovery?)? = null

    fun background(allowSetupRecovery: Boolean = true) {
        checkOwner()
        initializationReturnRequested = false
        if (closing) {
            update { it.copy(foreground = false) }
            return
        }
        if (state.value.isTemporaryWalletExit) {
            update { it.copy(foreground = false) }
            endSession()
            return
        }
        val tier = currentLifecycleTier()
        if (allowSetupRecovery && tier == LifecycleTier.TIER_A_SEED && state.value.connectivity.offline) {
            val current = state.value
            resolveCardSetupRecovery = when (current.page) {
                HostPage.CARD_INIT -> activeCardInit?.recoveryAfterTeardown()
                HostPage.KEYCARD_SETUP -> {
                    { CardSetupRecovery(CardSetupRecoveryStep.KEYCARD_IDENTITY, CardModel.KEYCARD4, current.homeNetwork) }
                }
                else -> null
            }
        }
        visibilityGeneration++
        update {
            it.copy(
                foreground = false,
                scanCameraRunning = false,
                transaction = it.transaction.copy(reviewConfirmed = false, confirmSigningAbandon = false),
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
        val wasGranted = cameraPermissionGranted
        cameraPermissionGranted = granted
        if (wasGranted && !granted && nativeSessionStarted) {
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
        sessionEndReason = when {
            internalError -> SessionEndReason.INTERNAL_ERROR
            timedOut || externalConnection -> SessionEndReason.INTERRUPTED
            else -> SessionEndReason.NORMAL
        }
        val enrollment = confirmedEnrollment
        confirmedEnrollment = null
        val openProfileId = pendingOpenProfileId
        pendingOpenProfileId = null
        enrollmentPolicy = null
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
        val resetUnknownOnClose = state.value.page == HostPage.CARD_RESET &&
            state.value.cardReset?.outcome in setOf(
                org.oms.signer.bindings.CardResetOutcome.COUNTDOWN_STARTED,
                org.oms.signer.bindings.CardResetOutcome.RESET_REPORTED,
                org.oms.signer.bindings.CardResetOutcome.RESULT_UNKNOWN,
            )
        if (resetUnknownOnClose) lastResetOutcomeUnknown = true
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
                        attempt {
                            if (!timedOut && !externalConnection && !internalError) {
                                cardSetupRecovery = resolveCardSetupRecovery?.invoke()
                            }
                        }
                        for (teardown in subflowTeardowns) {
                            if (!teardown.close()) resourcesCleaned = false
                        }
                        attempt { wallet?.endSession() }
                        attempt { transaction?.close() }
                        transaction = null
                        attempt { wallet?.close() }
                        wallet = null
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
                    !timedOut && !externalConnection && !internalError) {
                    completedEnrollment = enrollment
                    completedOpenProfileId = openProfileId
                }
                update { it.copy(busy = false) }
                if (!cleaned) cardSetupRecovery = null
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
    internal fun available() = !closing && state.value.foreground && !state.value.busy
    internal fun update(change: (HostState) -> HostState) {
        mutableState.value = change(mutableState.value)
    }
    internal inline fun updateAddressBook(page: HostPage? = null, crossinline change: (AddressBookUiState) -> AddressBookUiState) =
        update { it.copy(page = page ?: it.page, addressBook = change(it.addressBook)) }
    internal inline fun updateTransaction(page: HostPage? = null, crossinline change: (TransactionUiState) -> TransactionUiState) =
        update { it.copy(page = page ?: it.page, transaction = change(it.transaction)) }
    internal inline fun updateCardSession(page: HostPage? = null, crossinline change: (CardSessionUiState) -> CardSessionUiState) =
        update { it.copy(page = page ?: it.page, cardSession = change(it.cardSession)) }
    internal inline fun updateCardRegistry(page: HostPage? = null, crossinline change: (CardRegistryUiState) -> CardRegistryUiState) =
        update { it.copy(page = page ?: it.page, cardRegistry = change(it.cardRegistry)) }
    internal fun clearInputBuffers(): Boolean {
        var cleaned = true
        for (cleanup in secretCleanups.toList()) {
            if (runCatching(cleanup).isFailure) cleaned = false
        }
        secretCleanups.clear()
        return cleaned
    }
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
                    update { it.copy(error = errorFor(failure)) }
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
        reportError: (Exception) -> Boolean = { true },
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
                    val reportedError = if (reportError(failure)) errorFor(failure) else null
                    update { it.copy(error = reportedError,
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
        cardContext = wallet != null || state.value.wallet != null || state.value.cardSession.identityKey != null ||
            state.value.page in cardPages,
    )
    companion object {
        const val ADDRESS_PAGE_SIZE = 10
        /** Paging stops where the core scan lookup stops (ADDRESS_LOOKUP_LIMIT = 200). */
        const val ADDRESS_PAGES = 20
        internal val cardEntryPages = setOf(HostPage.HOME, HostPage.CARD_ACTIONS)
        internal val offlineEntryPages = setOf(HostPage.HOME,
            HostPage.CARD_FAMILY, HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION, HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY,
            HostPage.KEYCARD_DETAIL)
        internal val cardPages = setOf(
            HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT,
        )
        internal val cardTapPages = setOf(HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE)
    }
}
