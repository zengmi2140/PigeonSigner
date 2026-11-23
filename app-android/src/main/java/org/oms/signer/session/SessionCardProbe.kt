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
    update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null, cardIdentityKey = null,
        cardFingerprintPreview = null, cardTargetAccount = null,
        cardMode = false, cardMessage = null, cardWaitingForTap = false,
        cardAttemptToken = token, cardPinRevision = it.cardPinRevision + 1) }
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
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.cardWaitingForTap ||
        !current.cardProbeFailed || !current.connectivity.offline) return
    val token = cardAttemptGate.begin()
    update { it.copy(cardWaitingForTap = true, cardProbeFailed = false, cardBlankGuide = null,
        cardAttemptToken = token, cardMessage = null, error = null) }
}

internal fun SessionController.startInitFromBlankCardImpl(words: List<String>) {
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
    update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
        cardWaitingForTap = true, cardAttemptToken = token,
        keycardIdentityStatus = null, satochipIdentityStatus = null,
        satochipFirstUseFallback = false, canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
        keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = recovery,
        keycardVerifiedKey = null, keycardMatchedRecord = null,
        keycardVerifyOnly = verifyOnly,
        cardMessage = null, error = null) }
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
    update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null,
        cardWaitingForTap = true, cardAttemptToken = token,
        keycardIdentityStatus = null, satochipIdentityStatus = null,
        satochipFirstUseFallback = false, canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
        keycardPinAllowed = false, keycardCanAcceptRisk = false, keycardRecovering = recovery,
        keycardVerifiedKey = null, keycardMatchedRecord = null,
        keycardVerifyOnly = verifyOnly,
        cardMessage = null, error = null) }
}

internal fun SessionController.acceptUnregisteredSatochip012FallbackImpl() {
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

internal fun SessionController.confirmProbe(acceptUnknownRisk: Boolean, afterRead: Boolean = false) {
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

private fun SessionController.selectSavedCardAccount() {
    val profile = selectedProfile ?: return
    cardSetupAccount = selectedAccountNumber
    cardSetupType = profile.account.accountType
    update { it.copy(keycardPinAllowed = true, cardWaitingForTap = false, accountSelection = null) }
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
    update { it.copy(keycardRecovering = false, keycardSelected = null, cardWaitingForTap = false) }
    return true
}

internal fun SessionController.handleKeycardTap(channel: CardChannel, token: Long) {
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

internal fun SessionController.handleSatochipTap(channel: CardChannel, token: Long) {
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

internal fun SessionController.checkCardProbeConfirmationImpl() {
    checkOwner()
    if (state.value.page == HostPage.CARD_FIRST_TAP && state.value.keycardPinAllowed &&
        !state.value.satochipFirstUseFallback &&
        !state.value.cardWaitingForTap && !state.value.busy) {
        val valid = if (cardModel == CardModel.KEYCARD4) keycardProbe?.isConfirmed() == true
            else satochipProbe?.isConfirmed() == true
        if (!valid) expireCardConfirmation()
    }
}

internal fun SessionController.expireCardConfirmation() {
    clearKeycardProbe()
    clearPendingCardPin()
    update { it.copy(page = HostPage.CARD_FIRST_TAP, accountSelection = null, keycardPinAllowed = false,
        keycardIdentityStatus = null, satochipIdentityStatus = null, satochipFirstUseFallback = false,
        keycardVerifiedKey = null, keycardMatchedRecord = null,
        keycardCanAcceptRisk = false, cardWaitingForTap = false,
        cardMessage = "本次身份核验已失效，请返回后重新贴卡。") }
}

internal fun SessionController.handleCrossFamilyTap(channel: CardChannel, token: Long) {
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
