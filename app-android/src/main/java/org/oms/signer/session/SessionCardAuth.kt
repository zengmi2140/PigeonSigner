package org.oms.signer.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardSessionIdentity
import org.oms.signer.bindings.CardTapAuthorization
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.qr.isMultisig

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

internal fun SessionController.submitCardPinImpl(bytes: ByteArray): Boolean {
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
        } else cardIdentity != null
        if (!available() || state.value.page !in SessionController.cardTapPages || !identityReady) return false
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

internal fun SessionController.authorizeCardFirstUseImpl(channel: CardChannel, attemptToken: Long) {
    checkOwner()
    if (state.value.cardAutoDetect && !state.value.keycardPinAllowed) {
        return handleCrossFamilyTap(channel, attemptToken)
    }
    if (cardModel == CardModel.KEYCARD4) return handleKeycardTap(channel, attemptToken)
    handleSatochipTap(channel, attemptToken)
}

internal fun SessionController.readCardTap(
    authorization: CardTapAuthorization,
    identity: CardSessionIdentity,
    network: AppNetwork,
    account: UInt,
    type: AccountType,
    unknownKeycard: Boolean = false,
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

internal fun SessionController.applyCardTapResult(result: CardTapResult) {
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

internal fun SessionController.registerCurrentCardIdentityImpl(label: String? = null) {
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

internal fun SessionController.authorizeCardIdentityImpl(channel: CardChannel, attemptToken: Long) {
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
private fun SessionController.installCardTap(currentWallet: WalletSession, channel: CardChannel, pin: PendingCardPin?) {
    if (pin != null) currentWallet.installCardAuthorization(CardChannelAdapter(channel), pin)
    else currentWallet.installCardAuthorizationWithSessionPin(CardChannelAdapter(channel))
}

private fun SessionController.forgetSessionPinUnlessKept(currentWallet: WalletSession) {
    if (!cardSessionPinRetained(currentWallet)) update { it.copy(cardSessionPin = false) }
}

internal fun SessionController.waitForCardWithSessionPinImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || !state.value.cardMode ||
        !state.value.cardSessionPin || state.value.cardWaitingForTap ||
        (pendingCardAccount == null && pendingCardSigning == null)) return
    clearPendingCardPin()
    val token = cardAttemptGate.begin()
    update { it.copy(cardWaitingForTap = true, cardMessage = null, cardAttemptToken = token, error = null) }
}

internal fun SessionController.cancelCardIdentityFlowImpl() {
    checkOwner()
    val current = state.value
    val awaitingAccount = current.page == HostPage.ACCOUNT &&
        current.accountSelection?.returnPage == HostPage.CARD_FIRST_TAP
    if ((current.page !in SessionController.cardPages && !awaitingAccount) || accountCancelPending) return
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

internal fun SessionController.onCardAttemptCancelledImpl() {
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
    if (state.value.page in SessionController.cardPages && state.value.cardWaitingForTap) {
        val token = cardAttemptGate.invalidate()
        update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
            cardPinRevision = it.cardPinRevision + 1) }
    }
}

internal fun SessionController.cancelCardTapAttempt() {
    val token = cardAttemptGate.invalidate()
    clearPendingCardPin()
    update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
        cardPinRevision = it.cardPinRevision + 1) }
}

internal fun SessionController.clearCardIdentityFlow() {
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

internal fun SessionController.clearKeycardProbe() {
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
