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
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardReadiness
import org.oms.signer.bindings.CardTapAuthorization
import org.oms.signer.bindings.CrossFamilyCardProbe
import org.oms.signer.bindings.KeycardIdentityProbe
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.cardModelInfo

internal fun SessionController.showCardFirstTapImpl() {
    checkOwner()
    if (selectedProfile != null) return
    val current = state.value
    val selectingCard = current.page == HostPage.ACCOUNT &&
        current.accountSelection?.returnPage == HostPage.CARD_ACTIONS
    if (!available() || (current.page !in SessionController.cardEntryPages && !selectingCard) ||
        state.value.wallet != null || !state.value.connectivity.offline || !supportsPinFirstTap(cardModel)) return
    if (!freezeNetwork()) return
    clearCardIdentityFlow()
    nativeSessionStarted = true
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                identityKey = null,
                fingerprintPreview = null,
                targetAccount = null,
                message = null,
                waitingForTap = false,
                attemptToken = token,
                pinRevision = it.cardSession.pinRevision + 1,
            ),
        )
    }
}

internal fun SessionController.beginCardSignImpl(explicitModel: CardModel? = null) {
    checkOwner()
    if (selectedProfile != null) return
    val current = state.value
    if (!available() || !current.connectivity.offline || wallet != null) return
    if (current.page !in setOf(
            HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_FIRST_TAP,
            HostPage.CARD_VERSION,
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
            startKeycardTap(expectedIdentity = null, matchRegistry = true)
        }
        CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> {
            cardModel = explicitModel
            cardVersionResolved = true
            startSatochipTap(expectedModel = explicitModel, expectedIdentity = null, matchRegistry = true)
        }
    }
}

internal fun SessionController.retryCardProbeTapImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.cardSession.waitingForTap ||
        !current.cardSession.probeFailed || !current.connectivity.offline) return
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            cardSession = it.cardSession.copy(
                waitingForTap = true,
                probeFailed = false,
                blankGuide = null,
                attemptToken = token,
                message = null,
            ),
            error = null,
        )
    }
}

internal fun SessionController.startInitFromBlankCardImpl(words: List<String>) {
    checkOwner()
    val current = state.value
    val guide = current.cardSession.blankGuide ?: return
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.connectivity.offline ||
        wallet != null || enrollmentPolicy != null) return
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
            update {
                it.copy(
                    page = HostPage.CARD_INIT,
                    cardSession = it.cardSession.copy(
                        blankGuide = null,
                        autoDetect = false,
                        probeFailed = false,
                        waitingForTap = false,
                        message = null,
                    ),
                    error = null,
                    cardInitFinished = false,
                )
            }
            cardInit.start(effectiveWords)
        }
        CardModel.KEYCARD4 -> {
            val kc = guide.keycardState
            nativeSessionStarted = false
            sessionNetwork = null
            when {
                guide.keycardPendingReset && kc != null -> {
                    update {
                        it.copy(
                            page = HostPage.KEYCARD_MANAGE,
                            cardSession = it.cardSession.copy(
                                blankGuide = null,
                                autoDetect = false,
                                probeFailed = false,
                                waitingForTap = false,
                                message = null,
                            ),
                            keycardManage = null,
                            keycardResetIntent = false,
                            error = null,
                        )
                    }
                    keycardManage.startWithState(kc)
                }
                kc == null || !kc.hasIdentity -> {
                    update {
                        it.copy(
                            page = HostPage.CARD_ACTIONS,
                            cardSession = it.cardSession.copy(
                                blankGuide = null,
                                autoDetect = false,
                                probeFailed = false,
                                waitingForTap = false,
                                message = null,
                            ),
                            error = null,
                        )
                    }
                    beginKeycardSetup()
                }
                !kc.pinSet -> {
                    update {
                        it.copy(
                            page = HostPage.CARD_ACTIONS,
                            cardSession = it.cardSession.copy(
                                blankGuide = null,
                                autoDetect = false,
                                probeFailed = false,
                                waitingForTap = false,
                                message = null,
                            ),
                            error = null,
                        )
                    }
                    startKeycardCredentials(kc.identityPublicKey)
                }
                else -> {
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                blankGuide = null,
                                autoDetect = false,
                                probeFailed = false,
                                waitingForTap = false,
                                message = null,
                            ),
                            error = null,
                        )
                    }
                    startKeycardWallet(kc.identityPublicKey, effectiveWords)
                }
            }
        }
    }
}

internal fun SessionController.beginSatochipSignImpl() {
    checkOwner()
    val current = state.value
    if (!available() || cardModel == CardModel.KEYCARD4 ||
        !current.connectivity.offline || wallet != null) return
    if (current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_FIRST_TAP)) return
    // A damaged registry fails the probe instead of degrading into an unregistered card.
    if (runCatching { requireNotNull(keycardRegistry).readSatochip() }.isFailure) { showKeycardRegistry(); return }
    startSatochipTap(expectedModel = null, expectedIdentity = null, matchRegistry = true)
}

internal fun SessionController.beginKeycardSignImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_IDENTIFY) ||
        cardModel != CardModel.KEYCARD4 ||
        !current.connectivity.offline || wallet != null || !keycardResetResolved()) return
    // A damaged registry fails the probe instead of degrading into an unregistered card.
    if (runCatching { requireNotNull(keycardRegistry).read() }.isFailure) { showKeycardRegistry(); return }
    startKeycardTap(expectedIdentity = null, matchRegistry = true)
}

internal fun SessionController.beginKeycardVerifyImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY) ||
        !current.connectivity.offline ||
        wallet != null) return
    if (runCatching { requireNotNull(keycardRegistry).readAll() }.isFailure) { showKeycardRegistry(); return }
    startCrossFamilyTap(verifyOnly = true, verifyReturn = current.page)
}

internal fun SessionController.beginKeycardResetImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.CARD_ACTIONS, HostPage.CARD_IDENTIFY) ||
        cardModel != CardModel.KEYCARD4 ||
        current.wallet != null || !current.connectivity.offline) return
    clearInputBuffers()
    update { it.copy(page = HostPage.KEYCARD_MANAGE, keycardManage = null, keycardResetIntent = true, error = null) }
    keycardManage.start()
}

internal fun SessionController.selectEnrollmentCardFamilyImpl(family: CardFamily) {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_FAMILY || !current.enrollingWallet) return
    startCrossFamilyTap(verifyOnly = false, verifyReturn = HostPage.HOME, family = family)
}

private fun SessionController.startCrossFamilyTap(
    verifyOnly: Boolean,
    verifyReturn: HostPage,
    family: CardFamily? = null,
) {
    if (!available() || !state.value.connectivity.offline ||
        wallet != null || !freezeNetwork()) return
    clearCardIdentityFlow()
    keycardMatchRegistry = true
    keycardVerifyOnly = verifyOnly
    keycardVerifyReturn = verifyReturn
    nativeSessionStarted = true
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                autoDetect = true,
                selectedFamily = family,
                blankGuide = null,
                probeFailed = false,
                waitingForTap = true,
                attemptToken = token,
                keycardIdentityStatus = null,
                satochipIdentityStatus = null,
                satochipFirstUseFallback = false,
                canRegisterOnFingerprint = false,
                registeredNotice = false,
                pinAllowed = false,
                canAcceptRisk = false,
                verifiedKey = null,
                matchedRecord = null,
                verifyOnly = verifyOnly,
                message = null,
            ),
            error = null,
        )
    }
}

internal fun SessionController.startKeycardTap(
    expectedIdentity: ByteArray?,
    matchRegistry: Boolean = false,
    verifyOnly: Boolean = false,
    verifyReturn: HostPage = HostPage.CARD_ACTIONS,
) {
    if (!available() || cardModel != CardModel.KEYCARD4 ||
        !state.value.connectivity.offline || wallet != null || !freezeNetwork()) return
    clearCardIdentityFlow()
    keycardExpectedIdentity = expectedIdentity?.copyOf()
    keycardMatchRegistry = matchRegistry
    keycardVerifyOnly = verifyOnly
    keycardVerifyReturn = verifyReturn
    nativeSessionStarted = true
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                waitingForTap = true,
                attemptToken = token,
                keycardIdentityStatus = null,
                satochipIdentityStatus = null,
                satochipFirstUseFallback = false,
                canRegisterOnFingerprint = false,
                registeredNotice = false,
                pinAllowed = false,
                canAcceptRisk = false,
                verifiedKey = null,
                matchedRecord = null,
                verifyOnly = verifyOnly,
                message = null,
            ),
            error = null,
        )
    }
}

internal fun SessionController.startSatochipTap(
    expectedModel: CardModel?,
    expectedIdentity: ByteArray?,
    matchRegistry: Boolean = false,
    verifyOnly: Boolean = false,
    verifyReturn: HostPage = HostPage.CARD_ACTIONS,
) {
    if (!available() || cardModel == CardModel.KEYCARD4 ||
        !state.value.connectivity.offline || wallet != null || !freezeNetwork()) return
    clearCardIdentityFlow()
    satochipExpectedModel = expectedModel
    keycardExpectedIdentity = expectedIdentity?.copyOf()
    keycardMatchRegistry = matchRegistry
    keycardVerifyOnly = verifyOnly
    keycardVerifyReturn = verifyReturn
    nativeSessionStarted = true
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                waitingForTap = true,
                attemptToken = token,
                keycardIdentityStatus = null,
                satochipIdentityStatus = null,
                satochipFirstUseFallback = false,
                canRegisterOnFingerprint = false,
                registeredNotice = false,
                pinAllowed = false,
                canAcceptRisk = false,
                verifiedKey = null,
                matchedRecord = null,
                verifyOnly = verifyOnly,
                message = null,
            ),
            error = null,
        )
    }
}

internal fun SessionController.acceptUnregisteredSatochip012FallbackImpl() {
    checkOwner()
    if (selectedProfile != null) return
    val current = state.value
    val cs = current.cardSession
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || cs.pinAllowed ||
        cs.waitingForTap || keycardVerifyOnly ||
        cardModel != CardModel.SATOCHIP_V0_12 ||
        cs.satochipIdentityStatus != SatochipIdentityStatus.UNREGISTERED_V0_12 ||
        !cardAttemptGate.accepts(cs.attemptToken)) return
    clearKeycardProbe()
    keycardUnknownMode = true
    updateCardSession { it.copy(satochipFirstUseFallback = true, pinAllowed = false, canAcceptRisk = false) }
    showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
}

internal fun SessionController.confirmProbe(acceptUnknownRisk: Boolean, afterRead: Boolean = false) {
    checkOwner()
    if (selectedProfile != null && acceptUnknownRisk) return
    val current = state.value
    val cs = current.cardSession
    // The read has released its operation lock when this runs from its success callback.
    if (closing || !current.foreground || (current.busy && !afterRead) || current.page != HostPage.CARD_FIRST_TAP || cs.pinAllowed ||
        cs.waitingForTap || !cardAttemptGate.accepts(cs.attemptToken)) return
    if (acceptUnknownRisk && !cs.canAcceptRisk) return
    if (keycardVerifyOnly) return
    if (cardModel == CardModel.KEYCARD4) {
        if (!acceptUnknownRisk && cs.keycardIdentityStatus != KeycardIdentityStatus.REGISTERED) return
        val probe = keycardProbe ?: return
        try {
            if (acceptUnknownRisk) probe.confirmUnknownRisk() else probe.confirm()
            keycardUnknownMode = acceptUnknownRisk
            if (keycardMatchRegistry) {
                // The signing entry keeps the confirmed handle open while the account is chosen.
                updateCardSession { it.copy(pinAllowed = false, canAcceptRisk = false) }
                if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
            } else {
                updateCardSession { it.copy(pinAllowed = true, canAcceptRisk = false) }
            }
        } catch (_: SessionException) {
            clearKeycardProbe()
            updateCardSession {
                it.copy(
                    keycardIdentityStatus = null,
                    canAcceptRisk = false,
                    message = CardText.get(R.string.card_access_identity_expired),
                )
            }
        }
        return
    }
    if (!acceptUnknownRisk && cs.satochipIdentityStatus != SatochipIdentityStatus.REGISTERED) return
    val probe = satochipProbe ?: return
    try {
        if (acceptUnknownRisk) probe.confirmUnknownRisk() else probe.confirm()
        keycardUnknownMode = acceptUnknownRisk
        updateCardSession { it.copy(pinAllowed = false, canAcceptRisk = false, satochipFirstUseFallback = false) }
        if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
    } catch (_: SessionException) {
        clearKeycardProbe()
        updateCardSession {
            it.copy(
                satochipIdentityStatus = null,
                canAcceptRisk = false,
                message = CardText.get(R.string.card_access_identity_expired),
            )
        }
    }
}

private fun SessionController.selectSavedCardAccount() {
    val profile = selectedProfile ?: return
    cardSetupAccount = selectedAccountNumber
    cardSetupType = profile.account.accountType
    update {
        it.copy(
            cardSession = it.cardSession.copy(pinAllowed = true, waitingForTap = false),
            accountSelection = null,
        )
    }
}

internal fun SessionController.handleKeycardTap(channel: CardChannel, token: Long) {
    val current = state.value
    val cs = current.cardSession
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || !cs.waitingForTap ||
        !cardAttemptGate.accepts(token)) {
        channel.close()
        return
    }
    keycardChannel = channel
    val closeChannel = {
        channel.close()
        if (keycardChannel === channel) keycardChannel = null
    }
    if (!cs.pinAllowed) {
        val expectedIdentity = keycardExpectedIdentity
        val matchRegistry = keycardMatchRegistry
        val verifyOnly = keycardVerifyOnly
        submitCardFlow(token, cleanup = closeChannel, discard = { it.close() }, onFailure = {
            updateCardSession {
                it.copy(
                    keycardIdentityStatus = null,
                    canAcceptRisk = false,
                    waitingForTap = false,
                    probeFailed = true,
                    message = CardText.get(R.string.card_access_probe_keycard),
                )
            }
        }, work = {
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
            val key = probe.identityPublicKey()
            val matched = if (matchRegistry && probe.status() == KeycardIdentityStatus.REGISTERED) {
                try { requireNotNull(keycardRegistry).read().single { it.key.contentEquals(key) } }
                catch (_: Exception) {
                    probe.cancel()
                    probe.close()
                    updateCardSession { it.copy(waitingForTap = false, message = CardText.get(R.string.card_access_record_missing)) }
                    return@submitCardFlow
                }
            } else null
            keycardProbe = probe
            val status = if (verifyOnly) probe.issuerStatus() else probe.status()
            updateCardSession {
                it.copy(
                    keycardIdentityStatus = status,
                    verifiedKey = authentikeyHex(key),
                    matchedRecord = matched,
                    canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    waitingForTap = false,
                )
            }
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
        updateCardSession {
            it.copy(
                pinAllowed = false,
                keycardIdentityStatus = null,
                canAcceptRisk = false,
                message = CardText.get(R.string.card_access_identity_ended),
            )
        }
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
        updateCardSession { it.copy(pinAllowed = false, keycardIdentityStatus = null) }
        applyCardTapResult(result)
    }
}

internal fun SessionController.handleSatochipTap(channel: CardChannel, token: Long) {
    val current = state.value
    val cs = current.cardSession
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || !cs.waitingForTap ||
        !cardAttemptGate.accepts(token)) {
        channel.close()
        return
    }
    keycardChannel = channel
    val closeChannel = {
        channel.close()
        if (keycardChannel === channel) keycardChannel = null
    }
    if (!cs.pinAllowed) {
        val expectedModel = satochipExpectedModel
        val matchRegistry = keycardMatchRegistry
        val verifyOnly = keycardVerifyOnly
        submitCardFlow(token, cleanup = closeChannel, discard = { it.close() }, onFailure = {
            updateCardSession {
                it.copy(
                    satochipIdentityStatus = null,
                    canAcceptRisk = false,
                    waitingForTap = false,
                    probeFailed = true,
                    message = CardText.get(R.string.card_access_probe_satochip),
                )
            }
        }, work = {
            CardChannelAdapter(channel).use { adapter ->
                if (verifyOnly) {
                    SatochipIdentityProbe.verifyOtherCard(
                        adapter, expectedModel, requireNotNull(keycardRegistry).readSatochip())
                } else {
                    SatochipIdentityProbe.probeAgainstRegistry(
                        adapter, expectedModel, requireNotNull(keycardRegistry).readSatochip())
                }
            }
        }) { probe ->
            val detectedModel = probe.model()
            cardModel = detectedModel
            cardVersionResolved = true
            val key = probe.identityPublicKey()
            val matched = if (matchRegistry && probe.status() == SatochipIdentityStatus.REGISTERED && key != null) {
                try {
                    requireNotNull(keycardRegistry).readFor(detectedModel).single { it.key.contentEquals(key) }
                } catch (_: Exception) {
                    probe.cancel()
                    probe.close()
                    updateCardSession { it.copy(waitingForTap = false, message = CardText.get(R.string.card_access_record_missing)) }
                    return@submitCardFlow
                }
            } else null
            satochipProbe = probe
            val status = probe.status()
            updateCardSession {
                it.copy(
                    satochipIdentityStatus = status,
                    keycardIdentityStatus = null,
                    verifiedKey = key?.let(::authentikeyHex),
                    matchedRecord = matched,
                    canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    waitingForTap = false,
                    message = null,
                )
            }
            if (!verifyOnly && status == SatochipIdentityStatus.REGISTERED) {
                confirmProbe(acceptUnknownRisk = false, afterRead = true)
            }
        }
        return
    }

    if (cs.satochipFirstUseFallback) {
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
            updateCardSession {
                it.copy(
                    pinAllowed = false,
                    satochipIdentityStatus = null,
                    satochipFirstUseFallback = false,
                )
            }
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
        updateCardSession {
            it.copy(
                pinAllowed = false,
                satochipIdentityStatus = null,
                canAcceptRisk = false,
                message = CardText.get(R.string.card_access_identity_ended),
            )
        }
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
        updateCardSession { it.copy(pinAllowed = false, satochipIdentityStatus = null) }
        applyCardTapResult(result)
    }
}

internal fun SessionController.checkCardProbeConfirmationImpl() {
    checkOwner()
    val cs = state.value.cardSession
    if (state.value.page == HostPage.CARD_FIRST_TAP && cs.pinAllowed &&
        !cs.satochipFirstUseFallback &&
        !cs.waitingForTap && !state.value.busy) {
        val valid = if (cardModel == CardModel.KEYCARD4) keycardProbe?.isConfirmed() == true
            else satochipProbe?.isConfirmed() == true
        if (!valid) expireCardConfirmation()
    }
}

internal fun SessionController.expireCardConfirmation() {
    clearKeycardProbe()
    clearPendingCardPin()
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                pinAllowed = false,
                keycardIdentityStatus = null,
                satochipIdentityStatus = null,
                satochipFirstUseFallback = false,
                verifiedKey = null,
                matchedRecord = null,
                canAcceptRisk = false,
                waitingForTap = false,
                message = CardText.get(R.string.card_access_identity_expired),
            ),
        )
    }
}

internal fun SessionController.handleCrossFamilyTap(channel: CardChannel, token: Long) {
    val current = state.value
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || !current.cardSession.waitingForTap ||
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
    val family = current.cardSession.selectedFamily
    val started = generation
    update { it.copy(busy = true, error = null) }
    scope.launch {
        val outcome = try {
            val probe = operations.withLock {
                withContext(Dispatchers.Default) {
                    val registry = requireNotNull(keycardRegistry)
                    val binding = selectedProfile?.binding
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
                        else if (family != null) CrossFamilyCardProbe.probeSelectedFamily(adapter, satochipRegistered, keycardRegistered, family)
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
                update {
                    it.copy(
                        error = errorFor(failure),
                        cardSession = it.cardSession.copy(waitingForTap = false, probeFailed = false),
                    )
                }
            } else {
                updateCardSession {
                    it.copy(
                        waitingForTap = false,
                        probeFailed = true,
                        blankGuide = null,
                        message = if (family != null && failure is SessionException.CardAppletUnavailable) {
                            val name = if (family == CardFamily.SATOCHIP) "Satochip" else "Keycard"
                            CardText.get(R.string.card_access_unsupported_applet, name)
                        } else identifyFailureMessage(failure),
                    )
                }
            }
            return@launch
        }
        val result = outcome.getOrThrow()
        val detectedModel = result.model()
        val expected = selectedProfile?.binding
        if (expected != null && (detectedModel != expected.cardModel || result.readiness() == CardReadiness.UNINITIALIZED)) {
            result.cancel(); result.close()
            updateCardSession {
                it.copy(
                    waitingForTap = false,
                    probeFailed = true,
                    message = CardText.get(R.string.card_access_binding_mismatch),
                )
            }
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
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        autoDetect = false,
                        waitingForTap = false,
                        probeFailed = false,
                        blankGuide = BlankCardGuide(
                            model = detectedModel,
                            satochipState = satoState,
                            keycardState = kcState,
                            keycardPendingReset = pendingReset,
                        ),
                        message = null,
                    ),
                    error = null,
                )
            }
            return@launch
        }

        if (detectedModel == CardModel.KEYCARD4) {
            if (!verifyOnly && !keycardResetResolved()) {
                result.cancel()
                result.close()
                clearCardIdentityFlow()
                updateCardSession { it.copy(waitingForTap = false, autoDetect = false) }
                return@launch
            }
            val probe = result.takeKeycardProbe()
            result.close()
            if (probe == null) {
                updateCardSession {
                    it.copy(
                        autoDetect = false,
                        waitingForTap = false,
                        probeFailed = false,
                        keycardIdentityStatus = null,
                        satochipIdentityStatus = null,
                        message = CardText.get(R.string.card_access_identity_missing),
                    )
                }
                return@launch
            }
            if (expected != null && probe.status() != KeycardIdentityStatus.REGISTERED) {
                probe.cancel(); probe.close()
                updateCardSession {
                    it.copy(
                        waitingForTap = false,
                        probeFailed = true,
                        message = CardText.get(R.string.card_access_binding_mismatch),
                    )
                }
                return@launch
            }
            val key = probe.identityPublicKey()
            val matched = if (probe.status() == KeycardIdentityStatus.REGISTERED) {
                try { requireNotNull(keycardRegistry).read().single { it.key.contentEquals(key) } }
                catch (_: Exception) {
                    probe.cancel()
                    probe.close()
                    updateCardSession {
                        it.copy(
                            waitingForTap = false,
                            autoDetect = false,
                            message = CardText.get(R.string.card_access_record_missing),
                        )
                    }
                    return@launch
                }
            } else null
            keycardProbe = probe
            val status = if (verifyOnly) probe.issuerStatus() else probe.status()
            updateCardSession {
                it.copy(
                    autoDetect = false,
                    blankGuide = null,
                    probeFailed = false,
                    keycardIdentityStatus = status,
                    satochipIdentityStatus = null,
                    verifiedKey = authentikeyHex(key),
                    matchedRecord = matched,
                    canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                    waitingForTap = false,
                    message = null,
                )
            }
            if (!verifyOnly && status == KeycardIdentityStatus.REGISTERED) {
                confirmProbe(acceptUnknownRisk = false, afterRead = true)
            }
            return@launch
        }

        val probe = result.takeSatochipProbe()
        result.close()
        if (probe == null) {
            updateCardSession {
                it.copy(
                    autoDetect = false,
                    waitingForTap = false,
                    probeFailed = false,
                    keycardIdentityStatus = null,
                    satochipIdentityStatus = null,
                    message = CardText.get(R.string.card_access_setup_incomplete, cardSessionLabel(detectedModel)),
                )
            }
            return@launch
        }
        if (expected != null && probe.status() != SatochipIdentityStatus.REGISTERED) {
            probe.cancel(); probe.close()
            updateCardSession {
                it.copy(
                    waitingForTap = false,
                    probeFailed = true,
                    message = CardText.get(R.string.card_access_binding_mismatch),
                )
            }
            return@launch
        }
        val key = probe.identityPublicKey()
        val matched = if (probe.status() == SatochipIdentityStatus.REGISTERED && key != null) {
            try { requireNotNull(keycardRegistry).readFor(detectedModel).single { it.key.contentEquals(key) } }
            catch (_: Exception) {
                probe.cancel()
                probe.close()
                updateCardSession {
                    it.copy(
                        waitingForTap = false,
                        autoDetect = false,
                        message = CardText.get(R.string.card_access_record_missing),
                    )
                }
                return@launch
            }
        } else null
        satochipProbe = probe
        val status = probe.status()
        updateCardSession {
            it.copy(
                autoDetect = false,
                blankGuide = null,
                probeFailed = false,
                satochipIdentityStatus = status,
                keycardIdentityStatus = null,
                verifiedKey = key?.let(::authentikeyHex),
                matchedRecord = matched,
                canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                waitingForTap = false,
                message = null,
            )
        }
        if (!verifyOnly && status == SatochipIdentityStatus.REGISTERED) {
            confirmProbe(acceptUnknownRisk = false, afterRead = true)
        }
    }
}
