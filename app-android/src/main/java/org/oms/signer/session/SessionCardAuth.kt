package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R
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
    val requestToken: Long,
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
        val cs = state.value.cardSession
        val probeFirstUse = state.value.page == HostPage.CARD_FIRST_TAP && !cs.satochipFirstUseFallback
        if (probeFirstUse && cs.pinAllowed) {
            val confirmed = if (cardModel == CardModel.KEYCARD4) keycardProbe?.isConfirmed() == true
                else satochipProbe?.isConfirmed() == true
            if (!confirmed) {
                expireCardConfirmation()
                return false
            }
        }
        val identityReady = when (state.value.page) {
            HostPage.CARD_FIRST_TAP -> wallet == null && state.value.wallet == null && when {
                cs.satochipFirstUseFallback -> cs.pinAllowed && supportsPinFirstTap(cardModel)
                cardModel == CardModel.KEYCARD4 -> cs.pinAllowed && keycardProbe != null &&
                    !cs.waitingForTap && cardAttemptGate.accepts(cs.attemptToken)
                else -> cs.pinAllowed && satochipProbe != null &&
                    !cs.waitingForTap && cardAttemptGate.accepts(cs.attemptToken)
            }
            HostPage.CARD_REAUTHORIZE -> if (wallet != null && state.value.wallet != null) {
                (pendingCardAccount != null || pendingCardSigning != null) && cs.identityKey != null
            } else {
                wallet == null && state.value.wallet == null &&
                    pendingCardAccount == null && pendingCardSigning == null &&
                    cardIdentity != null && cs.identityKey != null
            }
            else -> false
        }
        if (!available() || state.value.page !in SessionController.cardTapPages || !identityReady) return false
        nativeSessionStarted = true
        clearPendingCardPin()
        pendingCardPin = pendingCardPinClearing(bytes, cardModel)
        // A new NFC callback token rejects callbacks from the first tap; the confirmed probe stays bound to this flow.
        val token = cardAttemptGate.begin()
        updateCardSession {
            it.copy(
                waitingForTap = true,
                message = null,
                attemptToken = token,
                remainingPinTries = null,
                wrongCardRetry = false,
            )
        }
        return true
    } finally {
        bytes.fill(0)
    }
}

internal fun SessionController.authorizeCardFirstUseImpl(channel: CardChannel, attemptToken: Long) {
    checkOwner()
    val cs = state.value.cardSession
    if (cs.autoDetect && !cs.pinAllowed) {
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
                accountType = snapshot.accountType,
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
        update {
            it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardSession = it.cardSession.copy(
                    identityKey = result.identityKey,
                    waitingForTap = false,
                    pinRevision = it.cardSession.pinRevision + 1,
                    message = if (failure is SessionException.InvalidAccount)
                        CardText.get(R.string.card_access_unsupported_account)
                    else CardText.get(R.string.card_access_read_incomplete),
                ),
                error = if (failure is SessionException.InvalidAccount) null else errorFor(failure),
            )
        }
        return
    }
    update {
        it.copy(
            page = HostPage.CARD_FINGERPRINT,
            cardSession = it.cardSession.copy(
                identityKey = result.identityKey,
                fingerprintPreview = result.fingerprint,
                walletReference = result.reference,
                canRegisterOnFingerprint = false,
                registeredNotice = false,
                targetAccount = result.snapshot?.account,
                waitingForTap = false,
                message = null,
                pinRevision = it.cardSession.pinRevision + 1,
            ),
        )
    }
}

private data class CardAccountChangeResult(
    val snapshot: org.oms.signer.bindings.WalletSnapshot,
    val address: String?,
    val sessionPin: Boolean,
    val xpub: String?,
)

internal fun SessionController.authorizeCardIdentityImpl(channel: CardChannel, attemptToken: Long) {
    checkOwner()
    val cs = state.value.cardSession
    if (state.value.page != HostPage.CARD_REAUTHORIZE || !cs.waitingForTap ||
        !cardAttemptGate.accepts(attemptToken)) {
        channel.close()
        return
    }
    val network = requireSessionNetwork() ?: run { channel.close(); return }
    val pin = takePendingCardPin()
    val currentWallet = wallet
    val activeWallet = currentWallet != null && state.value.wallet != null
    val useSessionPin = pin == null && activeWallet && cs.sessionPin
    val target = pendingCardAccount
    val targetType = pendingCardAccountType
    if (target != null || targetType != null) {
        if (!activeWallet || target == null || targetType == null || pendingCardSigning != null ||
            (pin == null && !useSessionPin)) {
            pin?.cancel()
            channel.close()
            cancelCardTapAttempt()
            return
        }
        submitCardFlow(attemptToken, cleanup = { pin?.cancel() },
            onFailure = { failure ->
                val retained = cardSessionPinRetained(currentWallet)
                val rem = inlineRemainingPinTries(failure)
                updateCardSession {
                    it.copy(
                        sessionPin = retained,
                        remainingPinTries = rem,
                        wrongCardRetry = false,
                        message = if (rem != null) null else it.message,
                    )
                }
            },
            reportError = { failure -> inlineRemainingPinTries(failure) == null },
            then = {},
            work = {
            installCardTap(currentWallet, channel, pin)
            currentWallet.changeAccountType(target, targetType)
            val snapshot = currentWallet.snapshot()
            CardAccountChangeResult(
                snapshot = snapshot,
                address = if (snapshot.descriptor.isEmpty()) null else currentWallet.address(AddressChain.RECEIVE, 0u),
                sessionPin = cardSessionPinRetained(currentWallet),
                xpub = runCatching { currentWallet.exportAccount().xpub }.getOrNull(),
            )
        }) { result ->
            val snapshot = result.snapshot
            if (wallet !== currentWallet || pendingCardAccount != target || pendingCardAccountType != targetType) return@submitCardFlow
            if (!checkWalletNetwork(snapshot)) return@submitCardFlow
            transaction?.close()
            transaction = null
            pendingCardAccount = null
            pendingCardAccountType = null
            cardReturnPage = null
            update {
                it.copy(
                    page = HostPage.WALLET,
                    cardSession = it.cardSession.copy(
                        sessionPin = result.sessionPin,
                        targetAccount = null,
                        message = null,
                        waitingForTap = false,
                    ),
                    wallet = snapshot,
                    receiveAddress = result.address,
                    fingerprint = fingerprintHex(snapshot.fingerprint),
                    walletXpub = result.xpub,
                    editingAccount = false,
                    transaction = TransactionUiState(),
                    accountExport = null,
                    addressBook = AddressBookUiState(),
                    scanError = null,
                    scanRevision = it.scanRevision + 1,
                )
            }
        }
        return
    }
    val signing = pendingCardSigning
    val review = state.value.transaction.review
    val currentTransaction = transaction
    if (signing != null) {
        val pinMissing = if (signing.resume) pin == null && !useSessionPin else pin == null
        if (!activeWallet || pinMissing || currentTransaction == null || review == null ||
            review.sessionId != signing.sessionId || review.transactionId != signing.transactionId) {
            pin?.cancel()
            channel.close()
            cancelCardTapAttempt()
            return
        }
        val started = generation
        val observer = transactionObserver(review, started)
        update {
            it.copy(
                page = HostPage.SIGNING,
                cardSession = it.cardSession.copy(waitingForTap = false),
                transaction = it.transaction.copy(confirmSigningAbandon = false, signReason = null, signedPsbt = null),
                error = null,
            )
        }
        submitCardFlow(
            attemptToken,
            cleanup = { pin?.cancel() },
            discard = { currentWallet.closeCardAuthorization() },
            reportError = { failure ->
                shouldReportSigningFailure(failure, currentTransaction)
            },
            onFailure = { failure ->
                forgetSessionPinUnlessKept(currentWallet)
                val sessionPin = cardSessionPinRetained(currentWallet)
                val status = runCatching { currentTransaction.status() }.getOrNull()
                if (status == null || status.state == SignState.REJECTED || status.state == SignState.CLOSED) {
                    pendingCardSigning = null
                    cardReturnPage = null
                    update {
                        it.copy(
                            page = HostPage.REJECTED,
                            transaction = it.transaction.copy(
                                review = null,
                                reviewConfirmed = false,
                                confirmSigningAbandon = false,
                                rejection = RejectionView("signing_rejected",
                                    if (failure is SessionException.CardWalletMismatch)
                                        hostErrorMessage(HostError.CARD_WALLET_MISMATCH, cardModel)
                                    else status?.reason ?: CardText.get(R.string.card_access_signing_ended)),
                            ),
                            cardSession = it.cardSession.copy(
                                sessionPin = sessionPin,
                                remainingPinTries = null,
                                wrongCardRetry = false,
                            ),
                        )
                    }
                } else {
                    val rem = inlineRemainingPinTries(failure)
                    val savedWrongCard = state.value.savedProfile && failure is SessionException.InvalidCardIdentity
                    update {
                        it.copy(
                            page = HostPage.CARD_REAUTHORIZE,
                            transaction = it.transaction.copy(confirmSigningAbandon = false),
                            cardSession = it.cardSession.copy(
                                waitingForTap = false,
                                sessionPin = sessionPin,
                                remainingPinTries = rem,
                                wrongCardRetry = savedWrongCard,
                                message = when {
                                    savedWrongCard || rem != null -> null
                                    sessionPin -> CardText.get(R.string.card_access_resume_authorization)
                                    else -> CardText.get(R.string.card_access_repeat_authorization)
                                },
                            ),
                        )
                    }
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
            if (wallet !== currentWallet || transaction !== currentTransaction || pendingCardSigning != signing) return@submitCardFlow
            pendingCardSigning = null
            cardReturnPage = null
            updateCardSession { it.copy(sessionPin = sessionPin) }
            applyTransactionSigningResult(result)
        }
        return
    }
    val identity = cardIdentity
    if (activeWallet || currentWallet != null || state.value.wallet != null || pin == null || identity == null) {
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
    if (!cardSessionPinRetained(currentWallet)) updateCardSession { it.copy(sessionPin = false) }
}

internal fun SessionController.waitForCardWithSessionPinImpl() {
    checkOwner()
    val cs = state.value.cardSession
    if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || wallet == null ||
        state.value.wallet == null || !cs.sessionPin || cs.waitingForTap ||
        (pendingCardAccount == null && pendingCardSigning == null)) return
    clearPendingCardPin()
    val token = cardAttemptGate.begin()
    update {
        it.copy(
            cardSession = it.cardSession.copy(
                waitingForTap = true,
                message = null,
                attemptToken = token,
                remainingPinTries = null,
                wrongCardRetry = false,
            ),
            error = null,
        )
    }
}

internal fun SessionController.retryWrongCardTapImpl() {
    checkOwner()
    val cs = state.value.cardSession
    if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || wallet == null ||
        state.value.wallet == null || !cs.wrongCardRetry) return
    clearPendingCardPin()
    if (cs.sessionPin) {
        waitForCardWithSessionPinImpl()
    } else {
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    waitingForTap = false,
                    wrongCardRetry = false,
                    remainingPinTries = null,
                    message = null,
                    pinRevision = it.cardSession.pinRevision + 1,
                ),
                error = null,
            )
        }
    }
}

private fun inlineRemainingPinTries(failure: Exception): Int? = when {
    failure is SessionException.CardWrongPin && failure.remaining > 0u -> failure.remaining.toInt()
    failure is SessionException.CardPinRejected -> -1
    else -> null
}

private fun SessionController.shouldReportSigningFailure(
    failure: Exception,
    currentTransaction: org.oms.signer.bindings.Transaction,
): Boolean {
    val inlineWrongPin = inlineRemainingPinTries(failure) != null
    val savedWrongCard = state.value.savedProfile && failure is SessionException.InvalidCardIdentity
    if (!inlineWrongPin && !savedWrongCard) return true
    val status = runCatching { currentTransaction.status() }.getOrNull() ?: return true
    return status.state == SignState.REJECTED || status.state == SignState.CLOSED
}

internal fun SessionController.cancelCardIdentityFlowImpl() {
    checkOwner()
    val current = state.value
    val cs = current.cardSession
    val awaitingAccount = current.page == HostPage.ACCOUNT &&
        current.accountSelection?.returnPage == HostPage.CARD_FIRST_TAP
    if ((current.page !in SessionController.cardPages && !awaitingAccount) || accountCancelPending) return
    val cancelPage = when {
        keycardVerifyOnly -> keycardVerifyReturn
        cs.selectedFamily != null -> HostPage.CARD_FAMILY
        cs.autoDetect || keycardVerifyReturn == HostPage.HOME -> HostPage.HOME
        else -> HostPage.CARD_ACTIONS
    }
    clearCardIdentityFlow()
    val cardWalletActive = wallet != null && current.wallet != null
    if (!cardWalletActive) {
        nativeSessionStarted = false
        sessionNetwork = null
        cardIdentity = null
        update {
            it.copy(
                page = cancelPage,
                cardSession = CardSessionUiState(
                    attemptToken = cardAttemptGate.invalidate(),
                    pinRevision = it.cardSession.pinRevision + 1,
                ),
                error = null,
                busy = false,
            )
        }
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
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    waitingForTap = false,
                    attemptToken = cardAttemptGate.invalidate(),
                    pinRevision = it.cardSession.pinRevision + 1,
                ),
                error = null,
            )
        }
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
                    update {
                        it.copy(
                            page = returnPage,
                            busy = false,
                            cardSession = it.cardSession.copy(
                                message = null,
                                waitingForTap = false,
                                targetAccount = null,
                            ),
                            error = null,
                        )
                    }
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
        update {
            it.copy(
                busy = true,
                cardSession = it.cardSession.copy(
                    message = null,
                    waitingForTap = false,
                    fingerprintPreview = null,
                    targetAccount = null,
                    remainingPinTries = null,
                    wrongCardRetry = false,
                    attemptToken = cardAttemptGate.invalidate(),
                    pinRevision = it.cardSession.pinRevision + 1,
                ),
                transaction = it.transaction.copy(reviewConfirmed = false),
                error = null,
            )
        }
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
                    SignState.INTERRUPTED -> update {
                        it.copy(
                            page = HostPage.INTERRUPTED,
                            transaction = it.transaction.copy(
                                signProgress = status.progress,
                                signReason = status.reason,
                                reviewConfirmed = false,
                            ),
                            cardSession = it.cardSession.copy(sessionPin = sessionPin),
                            busy = false,
                        )
                    }
                    SignState.REJECTED -> update {
                        it.copy(
                            page = HostPage.REJECTED,
                            transaction = it.transaction.copy(
                                review = null,
                                reviewConfirmed = false,
                                rejection = RejectionView("signing_rejected", status.reason ?: CardText.get(R.string.card_access_signature_rejected)),
                            ),
                            cardSession = it.cardSession.copy(sessionPin = false),
                            busy = false,
                        )
                    }
                    SignState.REVIEW -> update {
                        it.copy(
                            page = HostPage.REVIEW,
                            transaction = it.transaction.copy(reviewConfirmed = false),
                            cardSession = it.cardSession.copy(sessionPin = false),
                            busy = false,
                        )
                    }
                    else -> update {
                        it.copy(
                            page = returnPage,
                            transaction = it.transaction.copy(reviewConfirmed = false),
                            cardSession = it.cardSession.copy(sessionPin = sessionPin),
                            busy = false,
                        )
                    }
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
    update {
        it.copy(
            page = returnPage,
            cardSession = it.cardSession.copy(
                message = null,
                waitingForTap = false,
                fingerprintPreview = null,
                targetAccount = null,
                attemptToken = cardAttemptGate.invalidate(),
                pinRevision = it.cardSession.pinRevision + 1,
            ),
            error = null,
            busy = false,
        )
    }
}

internal fun SessionController.onCardAttemptCancelledImpl() {
    checkOwner()
    clearPendingCardPin()
    if (state.value.page == HostPage.CARD_IDENTIFY && state.value.cardIdentify?.waitingForTap == true) {
        val token = cardAttemptGate.invalidate()
        update {
            it.copy(
                busy = false,
                cardIdentify = state.value.cardIdentify?.copy(
                    waitingForTap = false,
                    tapToken = token,
                    notice = CardText.get(R.string.card_access_tap_version),
                ),
            )
        }
        return
    }
    if (state.value.page == HostPage.CARD_INIT) cardInit.onTapCancelled()
    if (state.value.page == HostPage.CARD_RESET) cardReset.onTapCancelled()
    if (state.value.page == HostPage.KEYCARD_SETUP) activeKeycardSetup?.onTapCancelled()
    if (state.value.page == HostPage.KEYCARD_CREDENTIALS) activeKeycardCredentials?.onTapCancelled()
    if (state.value.page == HostPage.CARD_PIN_MANAGE) activeCardPinManage?.onTapCancelled()
    val cs = state.value.cardSession
    if (state.value.page == HostPage.CARD_FIRST_TAP && cs.waitingForTap && !cs.satochipFirstUseFallback) {
        val autoDetect = cs.autoDetect
        clearKeycardProbe()
        cancelCardTapAttempt()
        update {
            it.copy(
                cardSession = it.cardSession.copy(
                    pinAllowed = false,
                    keycardIdentityStatus = null,
                    satochipIdentityStatus = null,
                    canAcceptRisk = false,
                    probeFailed = autoDetect,
                    message = when {
                        cs.selectedFamily != null -> CardText.get(R.string.card_access_tap_family)
                        autoDetect -> CardText.get(R.string.card_access_tap_manual)
                        else -> CardText.get(R.string.card_access_tap_back)
                    },
                ),
                busy = false,
            )
        }
        return
    }
    if (state.value.page in SessionController.cardPages && cs.waitingForTap) {
        val token = cardAttemptGate.invalidate()
        updateCardSession { it.copy(waitingForTap = false, attemptToken = token, pinRevision = it.pinRevision + 1) }
    }
}

internal fun SessionController.cancelCardTapAttempt() {
    val token = cardAttemptGate.invalidate()
    clearPendingCardPin()
    updateCardSession { it.copy(waitingForTap = false, attemptToken = token, pinRevision = it.pinRevision + 1) }
}

internal fun SessionController.clearCardIdentityFlow() {
    cardAttemptGate.invalidate()
    clearKeycardProbe()
    keycardUnknownMode = false
    keycardMatchRegistry = false
    keycardVerifyOnly = false
    keycardVerifyReturn = HostPage.CARD_ACTIONS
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
}
