package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CrossFamilyCardProbe
import org.oms.signer.bindings.KeycardSetupStatus
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.SatochipRegistration

internal fun SessionController.buildCardInitHost(): CardInitHost = object : CardInitHost {
    override fun checkOwner() = this@buildCardInitHost.checkOwner()
    override fun available() = this@buildCardInitHost.available() && state.value.page == HostPage.CARD_INIT
    override fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit) =
        taskRunner.runSubflow(work = work, discard = discard, done = done)
    override fun publish(view: CardInitView) {
        if (closing) return
        update { it.copy(cardInit = view) }
        if (view.stage == CardInitStage.RESULT && view.outcome == org.oms.signer.bindings.CardInitOutcome.READBACK_MATCHED) {
            scope.launch { finishCardInit() }
        }
    }
    override fun resolveCardModel(model: CardModel) {
        this@buildCardInitHost.cardModel = model
        this@buildCardInitHost.cardVersionResolved = true
    }
    override fun leave() = endCardInitialization()
    override fun end() = endSession()
}

internal fun SessionController.cancelCardInitImpl() {
    checkOwner()
    if (state.value.page != HostPage.CARD_INIT) return
    val current = state.value
    if (current.cardInit?.stage == CardInitStage.RESULT) finishCardInit()
    else endCardInitialization()
}

internal fun SessionController.endCardInitialization() {
    if (state.value.page != HostPage.CARD_INIT || closing) return
    endSession()
}

internal fun SessionController.beginCardPinManageImpl(target: ExpectedCardTarget? = null) {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.KEYCARD_DETAIL) ||
        current.wallet != null || !current.connectivity.offline || activeCardPinManage != null) return
    val registry = keycardRegistry ?: return
    val flow = CardPinManageFlow(
        readRegistry = { CardPinRegistrySnapshot(registry.readAll()) },
        host = object : CardPinManageHost {
            override fun checkOwner() = this@beginCardPinManageImpl.checkOwner()
            override fun available() = this@beginCardPinManageImpl.available() && state.value.page == HostPage.CARD_PIN_MANAGE
            override fun publish(view: CardPinManageView) {
                if (!closing) update { it.copy(cardPinManage = view) }
            }
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
                taskRunner.runSubflow(work = work, done = done)
        },
        expectedTarget = target,
    )
    activeCardPinManage = flow
    update { it.copy(page = HostPage.CARD_PIN_MANAGE, cardPinManage = null) }
    flow.start()
}

internal fun SessionController.beginTargetedResetImpl(target: ExpectedCardTarget) {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.KEYCARD_DETAIL) ||
        current.wallet != null || !current.connectivity.offline) return
    cardModel = target.model
    cardVersionResolved = true
    if (target.model == CardModel.KEYCARD4) {
        if (!keycardResetResolved()) return
        pendingResetIdentity = target.key.copyOf()
    } else {
        pendingResetIdentity = null
    }
    update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
    beginCardResetWithTarget(target)
}

internal fun SessionController.leaveCardPinManageImpl() {
    checkOwner()
    if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
    activeCardPinManage?.close()?.let { it.cancel(); it.close() }
    activeCardPinManage = null
    val returnPage = if (state.value.cardRegistry.selected != null) HostPage.KEYCARD_DETAIL else HostPage.CARD_ACTIONS
    update { it.copy(page = returnPage, cardPinManage = null) }
}

internal fun SessionController.startInitFromPinManageImpl(words: List<String>) {
    checkOwner()
    if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
    activeCardPinManage?.close()?.let { it.cancel(); it.close() }
    activeCardPinManage = null
    update { it.copy(page = HostPage.CARD_ACTIONS, cardPinManage = null) }
    beginAutoCardInit(words)
}

internal fun SessionController.startResetFromPinManageImpl() {
    checkOwner()
    if (state.value.page != HostPage.CARD_PIN_MANAGE || closing) return
    val target = activeCardPinManage?.resolvedResetTarget()
    activeCardPinManage?.close()?.let { it.cancel(); it.close() }
    activeCardPinManage = null
    update { it.copy(page = HostPage.CARD_ACTIONS, cardPinManage = null) }
    if (target != null) {
        beginTargetedResetImpl(target)
    } else {
        beginAutoCardReset()
    }
}

internal fun SessionController.startKeycardCredentialsImpl(trusted: ByteArray) {
    if (activeKeycardCredentials != null) return
    val flow = KeycardCredentialsFlow(trusted, object : KeycardCredentialHost {
        override fun checkOwner() = this@startKeycardCredentialsImpl.checkOwner()
        override fun available() = this@startKeycardCredentialsImpl.available() && state.value.page == HostPage.KEYCARD_CREDENTIALS
        override fun beginSecretSession() { nativeSessionStarted = true }
        override fun publish(view: KeycardCredentialView) { if (!closing) update { it.copy(keycardCredentials = view) } }
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
            taskRunner.runSubflow(work = work, done = done)
    })
    activeKeycardCredentials = flow
    enrollmentCredentialTarget = trusted.copyOf()
    update { it.copy(page = HostPage.KEYCARD_CREDENTIALS, keycardCredentials = null) }
    flow.start()
}

internal fun SessionController.continueKeycardEnrollmentImpl(words: List<String>) {
    checkOwner()
    val current = state.value
    if (!available()) return
    when (current.page) {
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

internal fun SessionController.leaveKeycardCredentialsImpl() {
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
    enrollmentCredentialTarget = null
    val returnPage = if (state.value.cardRegistry.selected != null) HostPage.KEYCARD_DETAIL else HostPage.CARD_ACTIONS
    update { it.copy(page = returnPage, keycardCredentials = null) }
}

internal fun SessionController.beginKeycardSetupImpl() {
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
        override fun checkOwner() = this@beginKeycardSetupImpl.checkOwner()
        override fun available() = this@beginKeycardSetupImpl.available() && state.value.page == HostPage.KEYCARD_SETUP
        override fun beginSecretSession() { nativeSessionStarted = true }
        override fun publish(view: KeycardSetupView) { if (!closing) update { it.copy(keycardSetup = view) } }
        override fun onIdentityReady(identityKey: ByteArray, status: KeycardSetupStatus): Boolean {
            activeKeycardSetup?.close()?.let { it.cancel(); it.close() }
            activeKeycardSetup = null
            if (!status.initialized) {
                startKeycardCredentials(identityKey)
            } else {
                update { it.copy(keycardSetup = null) }
                startKeycardWallet(identityKey, pendingInitWords)
            }
            return true
        }
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
            taskRunner.runSubflow(work = work, done = done)
    })
    activeKeycardSetup = flow
    update { it.copy(page = HostPage.KEYCARD_SETUP, keycardSetup = null) }
    flow.start()
}

internal fun SessionController.leaveKeycardSetupImpl() {
    checkOwner()
    if (state.value.page != HostPage.KEYCARD_SETUP || closing) return
    if (nativeSessionStarted) { endSession(); return }
    activeKeycardSetup?.close()?.let { it.cancel(); it.close() }
    activeKeycardSetup = null
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardSetup = null) }
}

internal fun SessionController.buildKeycardManageFlow(): KeycardManageFlow = KeycardManageFlow(
    { FfiKeycardManagePort() },
    hasPendingReset = { key ->
        requireNotNull(keycardPendingReset).read()?.contentEquals(key) == true
    },
    host = object : KeycardManageHost {
        override fun checkOwner() = this@buildKeycardManageFlow.checkOwner()
        override fun available() = this@buildKeycardManageFlow.available() && state.value.page == HostPage.KEYCARD_MANAGE
        override fun publish(view: KeycardManageView) { if (!closing) update { it.copy(keycardManage = view) } }
        override fun clearPendingReset(key: ByteArray) {
            val store = requireNotNull(keycardPendingReset)
            check(store.read()?.contentEquals(key) == true)
            store.clear()
            check(store.read() == null)
        }
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
            taskRunner.runSubflow(work = work, done = done)
    },
)

internal fun SessionController.beginKeycardManageImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_ACTIONS || cardModel != CardModel.KEYCARD4 ||
        state.value.wallet != null || !state.value.connectivity.offline) return
    clearInputBuffers()
    update { it.copy(page = HostPage.KEYCARD_MANAGE, keycardManage = null, keycardResetIntent = false, error = null) }
    keycardManage.start()
}

internal fun SessionController.leaveKeycardManageImpl() {
    checkOwner()
    if (state.value.page != HostPage.KEYCARD_MANAGE || closing) return
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
}

/**
 * Configuration never depends on the local registration list. The only extra gate is a
 * previous factory reset whose outcome is still unknown; that must be read back first.
 */
private fun SessionController.manageTrusted(): Boolean {
    val view = keycardManage.view
    return !view.pendingReset && keycardResetResolved()
}

internal fun SessionController.keycardResetResolved(): Boolean {
    val clear = runCatching { requireNotNull(keycardPendingReset).read() == null }.getOrDefault(false)
    if (!clear) update { it.copy(error = HostError.KEYCARD_RESET_PENDING) }
    return clear
}

internal fun SessionController.manageKeycardInitializeIdentityImpl() {
    checkOwner()
    if (state.value.page != HostPage.KEYCARD_MANAGE || keycardManage.view.card?.hasIdentity != false) return
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
    beginKeycardSetup()
}

internal fun SessionController.manageKeycardCredentialsImpl() {
    checkOwner()
    val card = keycardManage.view.card ?: return
    if (!manageTrusted() || !state.value.connectivity.offline || state.value.busy) return
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
    cardModel = CardModel.KEYCARD4
    startKeycardCredentials(card.identityPublicKey)
}

internal fun SessionController.manageKeycardWalletImpl(words: List<String>) {
    checkOwner()
    val card = keycardManage.view.card ?: return
    if (!manageTrusted() || !state.value.connectivity.offline || state.value.wallet != null || state.value.busy) return
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null) }
    startKeycardWallet(card.identityPublicKey, words)
}

internal fun SessionController.manageKeycardUseWalletImpl() {
    checkOwner()
    if (!manageTrusted() || state.value.wallet != null) return
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
    beginKeycardSign()
}

internal fun SessionController.manageKeycardResetImpl() {
    checkOwner()
    val card = keycardManage.view.card ?: return
    if (!manageTrusted() || !card.factoryReset || !state.value.connectivity.offline) return
    pendingResetIdentity = card.identityPublicKey
    keycardManage.close()?.close()
    update { it.copy(page = HostPage.CARD_ACTIONS, keycardManage = null, keycardResetIntent = false) }
    beginCardReset()
}

internal fun SessionController.resolvedCardModel(): CardModel? =
    if (cardModel == CardModel.KEYCARD4 || cardVersionResolved) cardModel else null

internal fun SessionController.buildCardResetFlow(): CardResetFlow = CardResetFlow(
    { FfiCardResetPort(resolvedCardModel(), pendingResetIdentity) },
    object : CardResetHost {
        override fun checkOwner() = this@buildCardResetFlow.checkOwner()
        override fun available() = this@buildCardResetFlow.available() && state.value.page == HostPage.CARD_RESET
        override fun publish(view: CardResetView) {
            if (!closing) update { it.copy(cardReset = view) }
        }
        override fun resolveCardModel(model: CardModel) {
            this@buildCardResetFlow.cardModel = model
            this@buildCardResetFlow.cardVersionResolved = true
        }
        override fun verifySatochipTarget(channel: CardChannel, target: ExpectedCardTarget): SatochipResetTargetCheck {
            val probe = runCatching {
                CardChannelAdapter(channel).use { adapter ->
                    CrossFamilyCardProbe.probeSelectedFamily(
                        adapter,
                        listOf(SatochipRegistration(target.model, target.key)),
                        emptyList(),
                        CardFamily.SATOCHIP,
                    )
                }
            }.getOrElse { return SatochipResetTargetCheck.FAILED }
            try {
                if (probe.model() != target.model) return SatochipResetTargetCheck.MISMATCH
                if (probe.satochipInitState() == CardInitCardState.NEEDS_SETUP) {
                    return SatochipResetTargetCheck.ALREADY_BLANK
                }
                val satochip = probe.takeSatochipProbe() ?: return SatochipResetTargetCheck.MISMATCH
                try {
                    val matched = satochip.status() == SatochipIdentityStatus.REGISTERED &&
                        satochip.identityPublicKey()?.contentEquals(target.key) == true
                    return if (matched) SatochipResetTargetCheck.MATCHED else SatochipResetTargetCheck.MISMATCH
                } finally {
                    satochip.close()
                }
            } finally {
                probe.cancel()
                probe.close()
            }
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
        override fun onTeardownResetOutcome(outcome: org.oms.signer.bindings.CardResetOutcome) {
            if (outcome in setOf(
                    org.oms.signer.bindings.CardResetOutcome.COUNTDOWN_STARTED,
                    org.oms.signer.bindings.CardResetOutcome.RESET_REPORTED,
                    org.oms.signer.bindings.CardResetOutcome.RESULT_UNKNOWN,
                )
            ) {
                lastResetOutcomeUnknown = true
            }
        }
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
            taskRunner.runSubflow(work = work, keepBusyOnComplete = { resetReturnPending }, done = done)
    },
    { resolvedCardModel() },
)

internal fun SessionController.beginCardResetImpl() = beginCardResetWithTarget(null)

private fun SessionController.beginCardResetWithTarget(target: ExpectedCardTarget?) {
    checkOwner()
    if (!available() || state.value.page !in SessionController.cardEntryPages || state.value.wallet != null ||
        !state.value.connectivity.offline || !supportsCardFactoryReset(cardModel)) return
    if (cardModel == CardModel.KEYCARD4 && pendingResetIdentity == null) return
    if (cardModel != CardModel.KEYCARD4) pendingResetIdentity = null
    clearInputBuffers()
    nativeSessionStarted = true
    update { it.copy(page = HostPage.CARD_RESET, error = null, cardInitFinished = false) }
    cardReset.start(target)
}

internal fun SessionController.cancelCardResetImpl() {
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
        notice = CardText.get(R.string.card_access_stopping))) }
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

internal fun SessionController.initializeAfterResetImpl(words: List<String>) {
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

internal fun SessionController.beginCardInitImpl(words: List<String>) {
    checkOwner()
    if (!available() || state.value.page !in SessionController.cardEntryPages || state.value.wallet != null ||
        !state.value.connectivity.offline || cardModel == CardModel.KEYCARD4) return
    if (!freezeNetwork()) return
    clearInputBuffers()
    nativeSessionStarted = true
    activeCardInit = CardInitFlow(FfiCardInitPorts(registry = keycardRegistry), cardInitHost, requireNotNull(sessionNetwork), resolvedCardModel())
    update { it.copy(page = HostPage.CARD_INIT, error = null, cardInitFinished = false) }
    cardInit.start(words)
}

internal fun SessionController.startKeycardWallet(trusted: ByteArray, words: List<String>) {
    if (!freezeNetwork()) return
    clearInputBuffers()
    nativeSessionStarted = true
    cardModel = CardModel.KEYCARD4
    cardInitTrusted = trusted
    activeCardInit = CardInitFlow(FfiCardInitPorts(trusted, registry = keycardRegistry), cardInitHost, requireNotNull(sessionNetwork), CardModel.KEYCARD4)
    cardInit.expectedIdentity = trusted.copyOf()
    update { it.copy(page = HostPage.CARD_INIT, error = null, cardInitFinished = false) }
    cardInit.start(words)
}

internal fun SessionController.restoreCardSetup(recovery: CardSetupRecovery, words: List<String>) {
    checkOwner()
    if (!available() || recovery.network != state.value.homeNetwork) return
    if (recovery.step == CardSetupRecoveryStep.KEYCARD_IDENTITY) {
        pendingInitWords = words
        beginKeycardSetup()
        return
    }
    if (!freezeNetwork()) return
    clearInputBuffers()
    nativeSessionStarted = true
    cardModel = recovery.model
    cardVersionResolved = true
    val trusted = recovery.identity.takeIf { recovery.model == CardModel.KEYCARD4 }
    cardInitTrusted = trusted ?: ByteArray(0)
    val flow = CardInitFlow(FfiCardInitPorts(cardInitTrusted, keycardRegistry),
        cardInitHost, recovery.network, recovery.model)
    activeCardInit = flow
    update { it.copy(page = HostPage.CARD_INIT, error = null, cardInitFinished = false) }
    flow.restore(words, recovery)
}
