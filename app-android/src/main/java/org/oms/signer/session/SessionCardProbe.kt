package org.oms.signer.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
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
    if (!available() || !cameraPermissionGranted || (current.page !in SessionController.cardEntryPages && !selectingCard) ||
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
                cardMode = false,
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
        !cameraPermissionGranted || !current.connectivity.offline || wallet != null) return
    if (current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_FIRST_TAP, HostPage.KEYCARD_SCAN, HostPage.KEYCARD_RECOVERY)) return
    // A damaged registry must not degrade into an unregistered card; reuse its recovery page.
    if (runCatching { requireNotNull(keycardRegistry).readSatochip() }.isFailure) { showKeycardRegistry(); return }
    startSatochipTap(expectedModel = null, expectedIdentity = null, recovery = false, matchRegistry = true)
}

internal fun SessionController.beginKeycardSignImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.CARD_IDENTIFY) ||
        cardModel != CardModel.KEYCARD4 ||
        !cameraPermissionGranted || !current.connectivity.offline || wallet != null || !keycardResetResolved()) return
    // A damaged registry must not degrade into an unregistered card; reuse its recovery page.
    if (runCatching { requireNotNull(keycardRegistry).read() }.isFailure) { showKeycardRegistry(); return }
    startKeycardTap(expectedIdentity = null, recovery = false, matchRegistry = true)
}

internal fun SessionController.beginKeycardVerifyImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page !in setOf(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY) ||
        !cameraPermissionGranted || !current.connectivity.offline ||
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

private fun SessionController.startCrossFamilyTap(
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
    update {
        it.copy(
            page = HostPage.CARD_FIRST_TAP,
            accountSelection = null,
            cardSession = it.cardSession.copy(
                autoDetect = true,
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
                recovering = false,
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
                recovering = recovery,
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
                recovering = recovery,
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
        cs.recovering || cs.waitingForTap || keycardVerifyOnly ||
        cardModel != CardModel.SATOCHIP_V0_12 ||
        cs.satochipIdentityStatus != SatochipIdentityStatus.UNREGISTERED_V0_12 ||
        !cardAttemptGate.accepts(cs.attemptToken)) return
    clearKeycardProbe()
    keycardUnknownMode = true
    update { it.copy(cardSession = it.cardSession.copy(satochipFirstUseFallback = true, pinAllowed = false, canAcceptRisk = false)) }
    showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
}

internal fun SessionController.confirmProbe(acceptUnknownRisk: Boolean, afterRead: Boolean = false) {
    checkOwner()
    if (selectedProfile != null && acceptUnknownRisk) return
    val current = state.value
    val cs = current.cardSession
    // The read has released its operation lock when this runs from its success callback.
    if (closing || !current.foreground || (current.busy && !afterRead) || current.page != HostPage.CARD_FIRST_TAP || cs.pinAllowed ||
        cs.recovering || cs.waitingForTap || !cardAttemptGate.accepts(cs.attemptToken)) return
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
                update { it.copy(cardSession = it.cardSession.copy(pinAllowed = false, canAcceptRisk = false)) }
                if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
            } else {
                update { it.copy(cardSession = it.cardSession.copy(pinAllowed = true, canAcceptRisk = false)) }
            }
        } catch (_: SessionException) {
            clearKeycardProbe()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        keycardIdentityStatus = null,
                        canAcceptRisk = false,
                        message = "本次身份核验已失效，请返回后重新贴卡。",
                    ),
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
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    pinAllowed = false,
                    canAcceptRisk = false,
                    satochipFirstUseFallback = false,
                ),
            )
        }
        if (selectedProfile != null) selectSavedCardAccount() else showAccountSelection(HostPage.CARD_FIRST_TAP, cardModelInfo(cardModel).accountTypes)
    } catch (_: SessionException) {
        clearKeycardProbe()
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    satochipIdentityStatus = null,
                    canAcceptRisk = false,
                    message = "本次身份核验已失效，请返回后重新贴卡。",
                ),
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

private fun SessionController.useBackupWithoutRegistration(): Boolean {
    val current = state.value
    if (!cardBackupReturnToSign || !current.enrollingWallet && !current.temporaryCard) return false
    cardBackupReturnToSign = false
    keycardRecoveryKey = null
    keycardRecoveryPendingLabel = null
    keycardExpectedIdentity = null
    satochipExpectedModel = null
    keycardMatchRegistry = true
    update {
        it.copy(
            cardSession = it.cardSession.copy(recovering = false, waitingForTap = false),
            cardRegistry = it.cardRegistry.copy(selected = null),
        )
    }
    return true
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
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                keycardIdentityStatus = KeycardIdentityStatus.REGISTERED,
                                verifiedKey = authentikeyHex(recoveryKey),
                                canAcceptRisk = false,
                            ),
                        )
                    }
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
                            update {
                                it.copy(
                                    page = HostPage.KEYCARD_REGISTRY,
                                    cardRegistry = it.cardRegistry.copy(
                                        records = records.getOrDefault(emptyList()),
                                        selected = null,
                                        damaged = records.isFailure,
                                        error = deviceAuthFailureMessage(authResult, "尚未保存恢复的卡片记录。"),
                                    ),
                                    cardSession = it.cardSession.copy(recovering = false, waitingForTap = false),
                                )
                            }
                            return@authenticateRegistryWrite
                        }
                        try {
                            val registry = requireNotNull(keycardRegistry)
                            registry.addFromBackup(recoveryKey, CardModel.KEYCARD4, pendingLabel)
                            if (resumeSigning) {
                                beginCardSign()
                            } else {
                                val records = registry.readAll()
                                update {
                                    it.copy(
                                        page = HostPage.KEYCARD_REGISTRY,
                                        cardSession = it.cardSession.copy(recovering = false, waitingForTap = false),
                                        cardRegistry = it.cardRegistry.copy(
                                            selected = null,
                                            records = records,
                                            error = null,
                                            damaged = false,
                                        ),
                                    )
                                }
                            }
                        } catch (_: Exception) {
                            val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                            update {
                                it.copy(
                                    page = HostPage.KEYCARD_REGISTRY,
                                    cardRegistry = it.cardRegistry.copy(
                                        records = records.getOrDefault(emptyList()),
                                        selected = null,
                                        damaged = records.isFailure,
                                        error = "无法保存登记记录，或该卡已登记；请检查存储并重试。",
                                    ),
                                    cardSession = it.cardSession.copy(recovering = false, waitingForTap = false),
                                )
                            }
                        }
                    }
                } else {
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                keycardIdentityStatus = KeycardIdentityStatus.MISMATCH,
                                waitingForTap = false,
                                message = "卡片与备份不匹配，未保存记录。",
                            ),
                        )
                    }
                }
                return@submitCardFlow
            }
            val key = probe.identityPublicKey()
            val matched = if (matchRegistry && probe.status() == KeycardIdentityStatus.REGISTERED) {
                try { requireNotNull(keycardRegistry).read().single { it.key.contentEquals(key) } }
                catch (_: Exception) {
                    probe.cancel()
                    probe.close()
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                waitingForTap = false,
                                message = "无法读取匹配的登记记录，请返回后检查登记库。",
                            ),
                        )
                    }
                    return@submitCardFlow
                }
            } else null
            keycardProbe = probe
            val status = if (verifyOnly) probe.issuerStatus() else probe.status()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        keycardIdentityStatus = status,
                        verifiedKey = authentikeyHex(key),
                        matchedRecord = matched,
                        canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                        waitingForTap = false,
                    ),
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
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    pinAllowed = false,
                    keycardIdentityStatus = null,
                    canAcceptRisk = false,
                    message = "本次身份核验已结束，请返回后重新贴卡。",
                ),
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
        update { it.copy(cardSession = it.cardSession.copy(pinAllowed = false, keycardIdentityStatus = null)) }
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
        val recoveryKey = keycardRecoveryKey
        val matchRegistry = keycardMatchRegistry
        val verifyOnly = keycardVerifyOnly
        submitCardFlow(token, cleanup = closeChannel, discard = { it.close() }, onFailure = {
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        satochipIdentityStatus = null,
                        canAcceptRisk = false,
                        waitingForTap = false,
                        message = "未能完成 Satochip 身份探测，请重新贴卡或返回。",
                    ),
                )
            }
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
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                satochipIdentityStatus = SatochipIdentityStatus.REGISTERED,
                                verifiedKey = authentikeyHex(recoveryKey),
                                canAcceptRisk = false,
                            ),
                        )
                    }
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
                            update {
                                it.copy(
                                    page = HostPage.KEYCARD_REGISTRY,
                                    cardRegistry = it.cardRegistry.copy(
                                        records = records.getOrDefault(emptyList()),
                                        selected = null,
                                        damaged = records.isFailure,
                                        error = deviceAuthFailureMessage(authResult, "尚未保存恢复的卡片记录。"),
                                    ),
                                    cardSession = it.cardSession.copy(
                                        recovering = false,
                                        waitingForTap = false,
                                        satochipIdentityStatus = null,
                                    ),
                                )
                            }
                            return@authenticateRegistryWrite
                        }
                        try {
                            val registry = requireNotNull(keycardRegistry)
                            registry.addSatochipConfirmed(detectedModel, recoveryKey, CardIdentityRecordSource.BACKUP, pendingLabel)
                            if (resumeSigning) {
                                beginCardSign()
                            } else {
                                val records = registry.readAll()
                                update {
                                    it.copy(
                                        page = HostPage.KEYCARD_REGISTRY,
                                        cardSession = it.cardSession.copy(
                                            recovering = false,
                                            waitingForTap = false,
                                            satochipIdentityStatus = null,
                                        ),
                                        cardRegistry = it.cardRegistry.copy(
                                            selected = null,
                                            records = records,
                                            error = null,
                                            damaged = false,
                                        ),
                                    )
                                }
                            }
                        } catch (_: Exception) {
                            val records = runCatching { requireNotNull(keycardRegistry).readAll() }
                            update {
                                it.copy(
                                    page = HostPage.KEYCARD_REGISTRY,
                                    cardRegistry = it.cardRegistry.copy(
                                        records = records.getOrDefault(emptyList()),
                                        selected = null,
                                        damaged = records.isFailure,
                                        error = "无法保存登记记录，或该卡已登记；请检查存储并重试。",
                                    ),
                                    cardSession = it.cardSession.copy(
                                        recovering = false,
                                        waitingForTap = false,
                                        satochipIdentityStatus = null,
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                satochipIdentityStatus = SatochipIdentityStatus.MISMATCH,
                                waitingForTap = false,
                                message = "卡片与备份不匹配，未保存记录。",
                            ),
                        )
                    }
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
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                waitingForTap = false,
                                message = "无法读取匹配的登记记录，请返回后检查登记库。",
                            ),
                        )
                    }
                    return@submitCardFlow
                }
            } else null
            satochipProbe = probe
            val status = probe.status()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        satochipIdentityStatus = status,
                        keycardIdentityStatus = null,
                        verifiedKey = key?.let(::authentikeyHex),
                        matchedRecord = matched,
                        canAcceptRisk = !verifyOnly && probe.canConfirmUnknownRisk(),
                        waitingForTap = false,
                        message = null,
                    ),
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
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        pinAllowed = false,
                        satochipIdentityStatus = null,
                        satochipFirstUseFallback = false,
                    ),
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
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    pinAllowed = false,
                    satochipIdentityStatus = null,
                    canAcceptRisk = false,
                    message = "本次身份核验已结束，请返回后重新贴卡。",
                ),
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
        update { it.copy(cardSession = it.cardSession.copy(pinAllowed = false, satochipIdentityStatus = null)) }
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
                message = "本次身份核验已失效，请返回后重新贴卡。",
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
                update {
                    it.copy(
                        error = errorFor(failure),
                        cardSession = it.cardSession.copy(waitingForTap = false, probeFailed = false),
                    )
                }
            } else {
                update {
                    it.copy(
                        cardSession = it.cardSession.copy(
                            waitingForTap = false,
                            probeFailed = true,
                            blankGuide = null,
                            message = identifyFailureMessage(failure),
                        ),
                    )
                }
            }
            return@launch
        }
        val result = outcome.getOrThrow()
        val detectedModel = result.model()
        val expected = selectedProfile?.binding as? WalletSignerBinding.BoundCard
        if (expected != null && (detectedModel != expected.cardModel || result.readiness() == CardReadiness.UNINITIALIZED)) {
            result.cancel(); result.close()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        waitingForTap = false,
                        probeFailed = true,
                        message = "卡片与所选钱包绑定的记录不一致，请重新贴卡。",
                    ),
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
                update { it.copy(cardSession = it.cardSession.copy(waitingForTap = false, autoDetect = false)) }
                return@launch
            }
            val probe = result.takeKeycardProbe()
            result.close()
            if (probe == null) {
                update {
                    it.copy(
                        cardSession = it.cardSession.copy(
                            autoDetect = false,
                            waitingForTap = false,
                            probeFailed = false,
                            keycardIdentityStatus = null,
                            satochipIdentityStatus = null,
                            message = "这张 Keycard 尚未写入卡片身份，暂无可核验的卡片记录。",
                        ),
                    )
                }
                return@launch
            }
            if (expected != null && probe.status() != KeycardIdentityStatus.REGISTERED) {
                probe.cancel(); probe.close()
                update {
                    it.copy(
                        cardSession = it.cardSession.copy(
                            waitingForTap = false,
                            probeFailed = true,
                            message = "卡片与所选钱包绑定的记录不一致，请重新贴卡。",
                        ),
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
                    update {
                        it.copy(
                            cardSession = it.cardSession.copy(
                                waitingForTap = false,
                                autoDetect = false,
                                message = "无法读取匹配的登记记录，请返回后检查登记库。",
                            ),
                        )
                    }
                    return@launch
                }
            } else null
            keycardProbe = probe
            val status = if (verifyOnly) probe.issuerStatus() else probe.status()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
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
                    ),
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
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        autoDetect = false,
                        waitingForTap = false,
                        probeFailed = false,
                        keycardIdentityStatus = null,
                        satochipIdentityStatus = null,
                        message = "这张 ${cardSessionLabel(detectedModel)} 尚未完成初始化设置，暂无可核验的身份记录。",
                    ),
                )
            }
            return@launch
        }
        if (expected != null && probe.status() != SatochipIdentityStatus.REGISTERED) {
            probe.cancel(); probe.close()
            update {
                it.copy(
                    cardSession = it.cardSession.copy(
                        waitingForTap = false,
                        probeFailed = true,
                        message = "卡片与所选钱包绑定的记录不一致，请重新贴卡。",
                    ),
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
                update {
                    it.copy(
                        cardSession = it.cardSession.copy(
                            waitingForTap = false,
                            autoDetect = false,
                            message = "无法读取匹配的登记记录，请返回后检查登记库。",
                        ),
                    )
                }
                return@launch
            }
        } else null
        satochipProbe = probe
        val status = probe.status()
        update {
            it.copy(
                cardSession = it.cardSession.copy(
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
                ),
            )
        }
        if (!verifyOnly && status == SatochipIdentityStatus.REGISTERED) {
            confirmProbe(acceptUnknownRisk = false, afterRead = true)
        }
    }
}
