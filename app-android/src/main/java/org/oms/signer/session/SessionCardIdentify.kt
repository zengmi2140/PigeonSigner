package org.oms.signer.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.identifyCardForManagement

internal fun SessionController.restoreCardActionsImpl(model: CardModel? = null, identified: Boolean = true) {
    checkOwner()
    if (closing || nativeSessionStarted || !state.value.connectivity.offline || !state.value.startupRiskAcknowledged) return
    if (model != null) {
        cardModel = model
        cardVersionResolved = identified || model == CardModel.KEYCARD4
    } else {
        cardVersionResolved = false
    }
    update { it.copy(page = HostPage.CARD_ACTIONS, cardIdentify = null, pendingSessionLaunch = null) }
}

internal fun SessionController.returnFromSessionImpl(
    model: CardModel?,
    initializationFinished: Boolean = false,
    cardFlow: Boolean = false,
) {
    checkOwner()
    if (closing || nativeSessionStarted) return
    if (model != null) {
        cardModel = model
        cardVersionResolved = true
    }
    val target = if (model != null || cardFlow) HostPage.CARD_ACTIONS else HostPage.HOME
    update {
        it.copy(
            page = target,
            cardInitFinished = initializationFinished,
            error = null,
            cardIdentify = null,
            pendingSessionLaunch = null,
        )
    }
}

internal fun SessionController.endAtCardActionsImpl() {
    checkOwner()
    if (closing || state.value.page != HostPage.CARD_ACTIONS) return
    initializationReturnRequested = true
    endSession()
}

internal fun SessionController.finishCardInitImpl(saveToWallets: Boolean = true) {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_INIT || !current.connectivity.offline) return
    val flow = activeCardInit ?: return
    if (flow.current.stage != CardInitStage.RESULT ||
        flow.current.outcome != org.oms.signer.bindings.CardInitOutcome.READBACK_MATCHED) return
    if (saveToWallets) {
        val account = flow.current.account ?: return
        val identity = if (cardModel == CardModel.KEYCARD4) cardInitTrusted.takeIf { it.size == 33 }?.let(::authentikeyHex)
            else flow.verifiedSatochipIdentity()
        if (identity == null) {
            update { it.copy(error = HostError.INTERNAL) }
            return
        }
        confirmedEnrollment = WalletEnrollmentResult(
            org.oms.signer.bindings.PublicWalletAccount(
                account.network, AccountType.P2WPKH, account.path,
                fingerprintHex(account.masterFingerprint).uppercase(java.util.Locale.ROOT),
                account.accountXpub, null,
            ),
            WalletSignerBinding(identity, cardModel),
            initializedCard = true,
        )
    }
    initializationReturnRequested = true
    initializationFinished = true
    endSession()
}

internal fun SessionController.dismissCardInitFinishedImpl() {
    checkOwner()
    update { it.copy(cardInitFinished = false) }
}

internal fun SessionController.showCardToolsImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.HOME) return
    cardVersionResolved = false
    update {
        it.copy(
            page = HostPage.CARD_ACTIONS, cardIdentify = null,
            cardInitFinished = false, pendingSessionLaunch = null, error = null,
        )
    }
}

internal fun SessionController.backFromCardActionsImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_ACTIONS) return
    cardAttemptGate.invalidate()
    manualFallbackAction = null
    update { it.copy(page = HostPage.HOME, cardIdentify = null, pendingSessionLaunch = null) }
}

internal fun SessionController.leaveCardVersionsImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_VERSION) return
    cardAttemptGate.invalidate()
    val target = when {
        current.cardIdentify != null -> HostPage.CARD_IDENTIFY
        current.cardSession.probeFailed -> HostPage.CARD_FIRST_TAP
        else -> HostPage.CARD_ACTIONS
    }
    update { it.copy(page = target, pendingSessionLaunch = null) }
}

internal fun SessionController.beginAutoCardInitImpl(words: List<String>) {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in SessionController.cardEntryPages || current.wallet != null ||
        !current.connectivity.offline) return
    pendingInitWords = words
    manualFallbackAction = CardEntryAction.INIT
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_IDENTIFY,
            cardIdentify = CardIdentifyView(action = CardEntryAction.INIT, waitingForTap = true, tapToken = token),
            cardInitFinished = false, error = null,
        )
    }
}

internal fun SessionController.beginAutoCardResetImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in SessionController.cardEntryPages || current.wallet != null ||
        !current.connectivity.offline) return
    manualFallbackAction = CardEntryAction.RESET
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_IDENTIFY,
            cardIdentify = CardIdentifyView(action = CardEntryAction.RESET, waitingForTap = true, tapToken = token),
            cardInitFinished = false, error = null,
        )
    }
}

internal fun SessionController.beginCardActionImpl(action: CardEntryAction, words: List<String>) {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in SessionController.cardEntryPages || current.wallet != null ||
        !current.connectivity.offline || cardModel == CardModel.KEYCARD4) return
    dispatchCardAction(action, words)
}

internal fun SessionController.waitForCardIdentifyImpl() {
    checkOwner()
    val current = state.value
    val view = current.cardIdentify ?: return
    if (!available() || current.page != HostPage.CARD_IDENTIFY || view.waitingForTap ||
        view.identified != null || !current.connectivity.offline) return
    val token = cardAttemptGate.begin()
    update { it.copy(cardIdentify = view.copy(waitingForTap = true, tapToken = token, notice = null)) }
}

internal fun SessionController.identifyCardImpl(channel: CardChannel, token: Long) {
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

private fun SessionController.routeManagementIdentification(
    action: CardEntryAction,
    info: org.oms.signer.bindings.CardManagementIdentification,
) {
    when (info.model) {
        CardModel.KEYCARD4 -> {
            val kcState = info.keycardState
            when (action) {
                CardEntryAction.SIGN -> beginKeycardSign()
                CardEntryAction.RESET -> {
                    clearInputBuffers()
                    update {
                        it.copy(
                            page = HostPage.KEYCARD_MANAGE, keycardManage = null,
                            keycardResetIntent = true, error = null,
                        )
                    }
                    if (kcState != null) keycardManage.startWithState(kcState) else keycardManage.start()
                }
                CardEntryAction.INIT -> {
                    clearInputBuffers()
                    val pendingReset = kcState != null &&
                        runCatching { requireNotNull(keycardPendingReset).read()?.contentEquals(kcState.identityPublicKey) == true }
                            .getOrDefault(false)
                    when {
                        kcState == null || pendingReset || kcState.hasWallet -> {
                            update {
                                it.copy(
                                    page = HostPage.KEYCARD_MANAGE, keycardManage = null,
                                    keycardResetIntent = false, error = null,
                                )
                            }
                            if (kcState != null) keycardManage.startWithState(kcState) else keycardManage.start()
                        }
                        !kcState.hasIdentity -> {
                            update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                            beginKeycardSetup()
                        }
                        !kcState.pinSet -> {
                            update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                            startKeycardCredentials(kcState.identityPublicKey)
                        }
                        else -> {
                            update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                            startKeycardWallet(kcState.identityPublicKey, pendingInitWords)
                        }
                    }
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

internal fun SessionController.selectManagementCardFamilyImpl(family: CardFamily, words: List<String>) {
    checkOwner()
    val current = state.value
    val ctx = current.cardSession.familyContext
    if (!available() || current.page != HostPage.CARD_FAMILY || ctx == CardFamilyContext.WALLET ||
        current.wallet != null || !current.connectivity.offline
    ) return
    val effectiveWords = if (words.isNotEmpty()) words else pendingInitWords
    when (ctx) {
        CardFamilyContext.INIT -> when (family) {
            CardFamily.SATOCHIP -> {
                cardModel = CardModel.SATOCHIP_V0_12
                cardVersionResolved = false
                update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                beginCardInit(effectiveWords)
            }
            CardFamily.KEYCARD -> {
                cardModel = CardModel.KEYCARD4
                cardVersionResolved = true
                update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                beginKeycardManage()
            }
        }
        CardFamilyContext.RESET -> when (family) {
            CardFamily.SATOCHIP -> {
                cardModel = CardModel.SATOCHIP_V0_12
                cardVersionResolved = false
                update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                beginCardReset()
            }
            CardFamily.KEYCARD -> {
                cardModel = CardModel.KEYCARD4
                cardVersionResolved = true
                update { it.copy(page = HostPage.CARD_ACTIONS, error = null) }
                beginKeycardReset()
            }
        }
        CardFamilyContext.WALLET -> Unit
    }
}

internal fun SessionController.showCardVersionFallbackImpl() {
    checkOwner()
    if (selectedProfile != null) return
    val current = state.value
    val fromIdentify = current.page == HostPage.CARD_IDENTIFY &&
        current.cardIdentify?.identified == null && current.cardIdentify?.notice != null
    val fromProbe = current.page == HostPage.CARD_FIRST_TAP && current.cardSession.probeFailed &&
        !current.cardSession.waitingForTap && !current.cardSession.verifyOnly
    if (!available() || (!fromIdentify && !fromProbe)) return
    if (fromProbe) manualFallbackAction = CardEntryAction.SIGN
    cardAttemptGate.invalidate()
    update { it.copy(page = HostPage.CARD_VERSION) }
}

internal fun SessionController.chooseCardVersionImpl(model: CardModel, words: List<String> = emptyList()) {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_VERSION) return
    val modelFamily = if (model == CardModel.KEYCARD4) CardFamily.KEYCARD else CardFamily.SATOCHIP
    val requiredFamily = current.cardSession.selectedFamily.takeIf { current.enrollingWallet }
    if (requiredFamily != null && modelFamily != requiredFamily) return
    cardModel = model
    cardVersionResolved = true
    val effectiveWords = if (words.isNotEmpty()) words else pendingInitWords
    val action = manualFallbackAction ?: state.value.cardIdentify?.action
    manualFallbackAction = null
    clearCardIdentityFlow()
    nativeSessionStarted = false
    sessionNetwork = null
    update {
        it.copy(
            page = HostPage.CARD_ACTIONS, cardIdentify = null, error = null,
            cardSession = it.cardSession.copy(
                autoDetect = false,
                blankGuide = null,
                probeFailed = false,
                message = null,
            ),
        )
    }
    when (action) {
        CardEntryAction.SIGN -> beginCardSign(explicitModel = model)
        CardEntryAction.INIT -> if (model == CardModel.KEYCARD4) beginKeycardManage() else beginCardInit(effectiveWords)
        CardEntryAction.RESET -> if (model == CardModel.KEYCARD4) beginKeycardReset() else beginCardReset()
        null -> Unit
    }
}

internal fun SessionController.cancelCardIdentifyImpl() {
    checkOwner()
    if (closing || state.value.page != HostPage.CARD_IDENTIFY) return
    cardAttemptGate.invalidate()
    manualFallbackAction = null
    update { it.copy(page = HostPage.CARD_ACTIONS, cardIdentify = null) }
}

internal fun SessionController.continueCardIdentifyImpl(): CardEntryAction? {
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

internal fun SessionController.consumePendingSessionLaunchImpl(): CardEntryAction? {
    checkOwner()
    val action = state.value.pendingSessionLaunch ?: return null
    update { it.copy(pendingSessionLaunch = null) }
    return action
}

private fun SessionController.dispatchCardAction(action: CardEntryAction, words: List<String>) {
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

internal fun SessionController.identifyFailureMessage(failure: Throwable): String = when (failure) {
    is SessionException.CardAppletUnavailable ->
        "没有检测到兼容的 Satochip 或 Keycard 芯片应用。连接已关闭，尚未发送 PIN。"
    is Exception -> hostErrorMessage(hostErrorFor(failure, cardContext = true), cardModel)
    else -> hostErrorMessage(HostError.INTERNAL, cardModel)
}
