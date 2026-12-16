package org.oms.signer.session

import org.oms.signer.R
import org.oms.signer.i18n.CardText
import kotlinx.coroutines.launch
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.MultisigPreview
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.SignSnapshot
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.TransactionObserver
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.bindings.detectPsbtNetworkHint
import org.oms.signer.bindings.detectQrTextNetworkHint
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.bindings.inspectMultisigAuto
import org.oms.signer.qr.isMultisig

internal fun crossNetworkScanMessage(activeNetwork: AppNetwork, scannedNetwork: AppNetwork?): String? = when {
    activeNetwork == AppNetwork.BITCOIN && scannedNetwork == AppNetwork.SIGNET ->
        CardText.get(R.string.tx_signet)
    activeNetwork == AppNetwork.SIGNET && scannedNetwork == AppNetwork.BITCOIN ->
        CardText.get(R.string.tx_mainnet)
    else -> null
}

internal fun SessionController.openPsbtScanner(allowUnverified: Boolean) {
    checkOwner()
    val current = state.value.wallet ?: return
    val unverified = current.accountType == AccountType.P2WSH && current.descriptor.isEmpty()
    if (!available() || state.value.page != HostPage.WALLET) return
    if (current.descriptor.isEmpty() && !(allowUnverified && unverified)) return
    update {
        it.copy(
            page = HostPage.PSBT_SCAN,
            transaction = it.transaction.copy(unverifiedMultisigScan = unverified),
            scanError = null,
            scanPercent = 0,
            scanRevision = it.scanRevision + 1,
        )
    }
}

internal fun SessionController.restartScannerImpl() {
    checkOwner()
    if (available() && state.value.page in listOf(HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN)) {
        update { it.copy(scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.leaveScannerImpl() {
    checkOwner()
    if (!available()) return
    val page = when (state.value.page) {
        HostPage.PSBT_SCAN -> {
            if (state.value.savedProfile) {
                endSession()
                return
            }
            HostPage.WALLET
        }
        HostPage.POLICY_SCAN -> policyScanReturnPage
        HostPage.ADDRESS_SCAN -> HostPage.ADDRESS
        else -> return
    }
    update { it.copy(page = page, scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
}

internal fun SessionController.scanCameraRunningImpl(running: Boolean) {
    checkOwner()
    if (!closing) update { it.copy(scanCameraRunning = running) }
}

internal fun SessionController.scanFailedImpl(message: String) {
    checkOwner()
    if (available()) update { it.copy(scanError = ScanFailure.Scanner(message), scanPercent = if (it.page == HostPage.POLICY_SCAN) 0 else it.scanPercent) }
}

internal fun SessionController.publicScanResultImpl(result: org.oms.signer.camera.PublicScanResult) {
    checkOwner()
    if (!available()) return
    if (state.value.page == HostPage.POLICY_SCAN) {
        when (result) {
            is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent = result.percent) }
            is org.oms.signer.camera.PublicScanResult.PolicyText -> previewMultisig(result.text)
            is org.oms.signer.camera.PublicScanResult.PolicyUrOutput -> previewMultisigUrOutput(result.cbor)
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> scanFailed(CardText.get(R.string.tx_wrong_policy))
        }
        return
    }
    if (state.value.page == HostPage.ADDRESS_SCAN) {
        when (result) {
            is org.oms.signer.camera.PublicScanResult.Address -> lookupScannedAddress(result.text)
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> Unit
        }
        return
    }
    if (state.value.page != HostPage.PSBT_SCAN) return
    when (result) {
        is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent = result.percent) }
        is org.oms.signer.camera.PublicScanResult.Psbt -> importTransaction(result.bytes)
        is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
        else -> Unit
    }
}

private data class TransactionImport(val review: ReviewSnapshot? = null, val rejection: RejectionView? = null, val scanError: String? = null)

internal fun SessionController.importTransaction(bytes: ByteArray) {
    val unverified = state.value.transaction.unverifiedMultisigScan
    val strictUtxo = state.value.strictFeeVerification
    val activeNetwork = state.value.wallet?.network ?: state.value.homeNetwork
    submit(work = {
        transaction?.close()
        val session = requireNotNull(wallet)
        val current = session.importTransactionWithPolicy(bytes, unverified, strictUtxo)
        transaction = current
        try { TransactionImport(review = current.review()) }
        catch (failure: SessionException.ReviewRejected) {
            val crossMessage = runCatching { detectPsbtNetworkHint(bytes) }.getOrNull()
                ?.let { crossNetworkScanMessage(activeNetwork, it) }
            if (crossMessage != null) {
                current.close()
                transaction = null
                TransactionImport(scanError = crossMessage)
            } else {
                TransactionImport(rejection = transactionRejection(failure.code, failure.reason))
            }
        }
    }) { result ->
        update {
            it.copy(
                page = when {
                    result.scanError != null -> HostPage.PSBT_SCAN
                    result.review != null -> HostPage.REVIEW
                    else -> HostPage.REJECTED
                },
                transaction = it.transaction.copy(
                    review = result.review,
                    rejection = result.rejection,
                    reviewConfirmed = false,
                    detailAddress = null,
                    detailAddressIsChange = false,
                    signProgress = null,
                    signReason = null,
                    signedPsbt = null,
                ),
                scanError = result.scanError?.let(ScanFailure::Scanner),
                scanPercent = 0,
                scanRevision = it.scanRevision + 1,
            )
        }
    }
}

internal fun SessionController.showTransactionAddressImpl(address: String, isChange: Boolean) {
    checkOwner()
    val review = state.value.transaction.review ?: return
    if (!available() || state.value.page != HostPage.REVIEW) return
    val permitted = if (isChange) review.change.any { it.address == address }
    else review.payments.any { (it.destination as? org.oms.signer.bindings.PaymentDestination.Address)?.address == address }
    if (permitted) updateTransaction(page = HostPage.ADDRESS_DETAIL) {
        it.copy(detailAddress = address, detailAddressIsChange = isChange)
    }
}

internal fun SessionController.returnToReviewImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.ADDRESS_DETAIL) {
        updateTransaction(page = HostPage.REVIEW) { it.copy(detailAddress = null, detailAddressIsChange = false) }
    }
}

internal fun SessionController.discardTransactionImpl() {
    checkOwner()
    if (!available() || state.value.page !in listOf(HostPage.REVIEW, HostPage.ADDRESS_DETAIL, HostPage.REJECTED, HostPage.SIGNED_QR)) return
    val returnToSavedWallet = state.value.savedProfile
    clearInputBuffers()
    submit(work = {
        val old = transaction; transaction = null
        try { old?.discardReview() } finally { old?.close() }
    }) {
        if (returnToSavedWallet) {
            endSession()
        } else {
            update {
                it.copy(
                    page = HostPage.WALLET,
                    transaction = TransactionUiState(),
                )
            }
        }
    }
}

internal fun SessionController.abandonInterruptedTransactionImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.INTERRUPTED) return
    if (state.value.savedProfile) {
        endSession()
        return
    }
    submit(work = {
        val currentWallet = wallet
        val old = transaction
        transaction = null
        runCatching { currentWallet?.forgetCardSessionPin() }
        try { old?.discardReview() } finally { old?.close() }
    }) {
        update {
            it.copy(
                page = HostPage.WALLET,
                transaction = TransactionUiState(),
                cardSession = it.cardSession.copy(sessionPin = false, message = null),
            )
        }
    }
}

internal fun SessionController.confirmAndSignImpl(sessionId: ULong, transactionId: ULong) {
    checkOwner()
    val shown = state.value.transaction.review ?: return
    if (!available() || state.value.page != HostPage.REVIEW ||
        shown.sessionId != sessionId || shown.transactionId != transactionId) return
    val visibleGeneration = visibilityGeneration
    submit(work = { requireNotNull(transaction).review() }, then = {
        if (state.value.transaction.reviewConfirmed) startSigning(sessionId, transactionId)
    }) { current ->
        if (state.value.foreground && visibilityGeneration == visibleGeneration &&
            current.sessionId == shown.sessionId && current.transactionId == shown.transactionId) {
            updateTransaction { it.copy(reviewConfirmed = true) }
        }
    }
}

internal fun SessionController.signTransaction(sessionId: ULong, transactionId: ULong, resume: Boolean) {
    checkOwner()
    val shown = state.value.transaction.review ?: return
    if (!available() || shown.sessionId != sessionId || shown.transactionId != transactionId ||
        state.value.page != (if (resume) HostPage.INTERRUPTED else HostPage.REVIEW) ||
        (!resume && !state.value.transaction.reviewConfirmed)) return
    if (wallet == null || state.value.wallet == null || transaction == null) return
    beginCardSigning(shown, resume)
}

private fun SessionController.beginCardSigning(review: ReviewSnapshot, resume: Boolean) {
    val currentWallet = wallet ?: return
    val currentTransaction = transaction ?: return
    val returnPage = if (resume) HostPage.INTERRUPTED else HostPage.REVIEW
    val token = cardAttemptGate.begin()
    val request = PendingCardSigning(
        review.sessionId,
        review.transactionId,
        resume,
        returnPage,
        token,
    )
    pendingCardSigning = request
    pendingCardAccount = null
    pendingCardAccountType = null
    cardReturnPage = returnPage
    submit(work = {
        currentWallet.closeCardAuthorization()
        if (!resume) currentTransaction.confirm(review.transactionId)
        currentWallet.hasCardSessionPin()
    }) { sessionPin ->
        if (pendingCardSigning != request || wallet !== currentWallet || transaction !== currentTransaction ||
            !cardAttemptGate.accepts(token)) return@submit
        update {
            it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardSession = it.cardSession.copy(
                    targetAccount = null,
                    waitingForTap = sessionPin,
                    sessionPin = sessionPin,
                    attemptToken = token,
                    pinRevision = it.cardSession.pinRevision + 1,
                    remainingPinTries = null,
                    wrongCardRetry = false,
                    message = if (resume || sessionPin) cardSigningPrompt(resume, sessionPin) else null,
                ),
                transaction = it.transaction.copy(reviewConfirmed = false, signReason = null, signedPsbt = null),
            )
        }
    }
}

internal fun SessionController.transactionObserver(review: ReviewSnapshot, started: Long) = object : TransactionObserver {
    override fun onProgress(progress: SignProgress) {
        scope.launch {
            val active = state.value.transaction.review
            if (!closing && generation == started && state.value.page == HostPage.SIGNING &&
                active?.sessionId == review.sessionId && active.transactionId == review.transactionId &&
                progress.sessionId == review.sessionId && progress.transactionId == review.transactionId) {
                updateTransaction { it.copy(signProgress = progress) }
            }
        }
    }
}

internal fun SessionController.applyTransactionSigningResult(result: Pair<SignSnapshot, ByteArray?>) {
    val (status, signedPsbt) = result
    when (status.state) {
        SignState.EXPORT -> update {
            it.copy(
                page = HostPage.SIGNED_QR,
                transaction = it.transaction.copy(signProgress = status.progress, signedPsbt = signedPsbt, confirmSigningAbandon = false),
                cardSession = it.cardSession.copy(message = null),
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
                cardSession = it.cardSession.copy(message = null),
            )
        }
        SignState.REJECTED -> updateTransaction(page = HostPage.REJECTED) {
            it.copy(
                review = null,
                reviewConfirmed = false,
                rejection = RejectionView("signing_rejected", signingRejection(status.reason)),
                confirmSigningAbandon = false,
            )
        }
        else -> endSession()
    }
}

internal fun SessionController.finishTransactionImpl() {
    checkOwner()
    if (state.value.page == HostPage.SIGNED_QR) discardTransaction()
}

internal fun SessionController.changeAccountImpl(
    account: UInt,
    accountType: AccountType = state.value.wallet?.accountType ?: AccountType.P2WPKH,
) {
    checkOwner()
    if (selectedProfile != null) return
    if (!available() || requireSessionNetwork() == null) return
    if (account >= 0x80000000u || (accountType == AccountType.P2SH_MULTISIG && account != 0u)) {
        update { it.copy(error = HostError.INVALID_ACCOUNT) }
        return
    }
    val currentWallet = wallet ?: return
    val current = state.value.wallet ?: return
    if (current.account == account && current.accountType == accountType) {
        update { it.copy(page = HostPage.WALLET, editingAccount = false, error = null) }
        return
    }
    if (state.value.page != HostPage.ACCOUNT) return
    val token = cardAttemptGate.begin()
    pendingCardAccount = account
    pendingCardAccountType = accountType
    pendingCardSigning = null
    cardReturnPage = HostPage.ACCOUNT
    submit(work = {
        transaction?.close()
        transaction = null
        currentWallet.closeCardAuthorization()
        currentWallet.hasCardSessionPin()
    }) { sessionPin ->
        if (pendingCardAccount != account || pendingCardAccountType != accountType || wallet !== currentWallet ||
            !cardAttemptGate.accepts(token)) return@submit
        update {
            it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardSession = it.cardSession.copy(
                    targetAccount = account,
                    message = null,
                    waitingForTap = sessionPin,
                    sessionPin = sessionPin,
                    attemptToken = token,
                    pinRevision = it.cardSession.pinRevision + 1,
                    remainingPinTries = null,
                    wrongCardRetry = false,
                ),
                transaction = TransactionUiState(),
                accountExport = null,
                addressBook = AddressBookUiState(),
                scanError = null,
                scanRevision = it.scanRevision + 1,
            )
        }
    }
}

internal fun SessionController.finishCardWalletFingerprint(temporary: Boolean) {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_FINGERPRINT || wallet != null || state.value.wallet != null) return
    val result = cardCandidate ?: return
    val snapshot = result.snapshot ?: return
    if (!checkWalletNetwork(snapshot)) return
    wallet = checkNotNull(result.candidate)
    cardCandidate = null
    cardIdentity?.close()
    cardIdentity = null
    if (temporary) enrollmentPolicy = null
    update {
        it.copy(
            page = HostPage.WALLET,
            wallet = snapshot,
            fingerprint = result.fingerprint,
            walletXpub = result.reference?.xpub,
            cardSession = it.cardSession.copy(
                sessionPin = cardSessionPinRetained(requireNotNull(wallet)),
                fingerprintPreview = null,
                walletReference = null,
                targetAccount = null,
                waitingForTap = false,
                canRegisterOnFingerprint = false,
                registeredNotice = false,
            ),
            enrollingWallet = it.enrollingWallet && !temporary,
            temporaryCard = it.temporaryCard || temporary,
        )
    }
    if (state.value.enrollingWallet && enrollmentPolicy == null) {
        submit(work = { requireNotNull(wallet).confirmedProfileAccount() }, then = ::saveWalletEnrollment) { account ->
            update { it.copy(enrollmentAccount = account) }
        }
    } else if (!temporary) {
        previewImportedEnrollmentPolicy()
    }
}

internal fun SessionController.showMultisigScannerImpl() {
    checkOwner()
    val current = state.value
    if (selectedProfile != null || current.wallet?.accountType != AccountType.P2WSH || current.wallet.descriptor.isNotEmpty()) return
    if (available() && current.page in setOf(HostPage.WALLET, HostPage.ACCOUNT_QR)) {
        policyScanReturnPage = current.page
        update { it.copy(page = HostPage.POLICY_SCAN, scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.returnToMultisigScannerImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.POLICY_REVIEW) {
        update { it.copy(page = HostPage.POLICY_SCAN, multisigPreview = null, scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.previewMultisig(text: String) = submitMultisigPreview(
    crossNetworkHint = { runCatching { detectQrTextNetworkHint(text) }.getOrNull() },
    isValidPolicy = { network -> runCatching { inspectMultisig(network, text, byteArrayOf()) }.isSuccess },
) {
    requireNotNull(wallet).previewMultisig(text)
}

private fun SessionController.previewMultisigUrOutput(cbor: ByteArray) = submitMultisigPreview(
    crossNetworkHint = { runCatching { inspectMultisigAuto("", cbor).network }.getOrNull() },
    isValidPolicy = { network -> runCatching { inspectMultisig(network, "", cbor) }.isSuccess },
) {
    requireNotNull(wallet).previewMultisigUrOutput(cbor)
}

private fun SessionController.submitMultisigPreview(
    crossNetworkHint: () -> AppNetwork?,
    isValidPolicy: (AppNetwork) -> Boolean,
    load: () -> MultisigPreview,
) {
    if (state.value.page != HostPage.POLICY_SCAN) return
    val activeNetwork = state.value.wallet?.network ?: state.value.homeNetwork
    submit(work = {
        try {
            val requested = enrollmentPolicy?.descriptor
            Pair(load().takeIf { requested == null || requested == it.descriptor }, null)
        } catch (_: SessionException) {
            val message = crossNetworkScanMessage(activeNetwork, crossNetworkHint())?.let(ScanFailure::Scanner) ?: if (isValidPolicy(activeNetwork)) {
                ScanFailure.Policy(R.string.common_policy_missing_key)
            } else {
                ScanFailure.Policy(R.string.common_policy_invalid)
            }
            Pair(null, message)
        }
    }) { (preview, crossMessage) ->
        if (preview == null) {
            update { it.copy(scanError = crossMessage ?: ScanFailure.Policy(R.string.common_policy_incompatible), scanPercent = 0) }
        } else {
            update { it.copy(page = HostPage.POLICY_REVIEW, multisigPreview = preview, scanError = null, scanPercent = 0) }
        }
    }
}

internal fun SessionController.confirmMultisigImpl() {
    checkOwner()
    if (selectedProfile != null) return
    val preview = state.value.multisigPreview ?: return
    if (!available() || state.value.page != HostPage.POLICY_REVIEW) return
    submit(work = {
        val current = requireNotNull(wallet)
        current.confirmMultisig(preview)
        transaction?.close()
        transaction = null
        Triple(current.snapshot(), current.address(AddressChain.RECEIVE, 0u), publishEnrollmentAccount(current))
    }) { (snapshot, address, enrollment) ->
        update {
            it.copy(
                page = HostPage.WALLET, wallet = snapshot, receiveAddress = address, multisigPreview = null,
                enrollmentAccount = enrollment, accountExport = null,
            )
        }
    }
}

internal fun SessionController.showAccountQrImpl() {
    checkOwner()
    if (state.value.page != HostPage.WALLET) return
    submit(work = { requireNotNull(wallet).exportAccount() }) { data ->
        update { it.copy(page = HostPage.ACCOUNT_QR, accountExport = data) }
    }
}

internal fun SessionController.returnToWalletImpl() {
    checkOwner()
    if (available() && state.value.page in listOf(HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW, HostPage.ADDRESS, HostPage.ADDRESS_SCAN, HostPage.ADDRESS_RESULT)) {
        update {
            it.copy(
                page = HostPage.WALLET,
                multisigPreview = null,
                accountExport = null,
                addressBook = AddressBookUiState(),
                scanError = null,
                scanRevision = it.scanRevision + 1,
            )
        }
    }
}

internal fun SessionController.showAddressImpl() {
    checkOwner()
    if (state.value.page == HostPage.WALLET && !state.value.wallet?.descriptor.isNullOrEmpty()) loadAddressPage(AddressChain.RECEIVE, 0)
}

internal fun SessionController.showAddressPageImpl(chain: AddressChain, page: Int) {
    checkOwner()
    if (state.value.page == HostPage.ADDRESS && page in 0 until SessionController.ADDRESS_PAGES) loadAddressPage(chain, page)
}

private fun SessionController.loadAddressPage(chain: AddressChain, page: Int) {
    submit(work = {
        val current = requireNotNull(wallet)
        List(SessionController.ADDRESS_PAGE_SIZE) { current.address(chain, (page * SessionController.ADDRESS_PAGE_SIZE + it).toUInt()) }
    }) { rows ->
        updateAddressBook(page = HostPage.ADDRESS) {
            it.copy(
                chain = chain,
                page = page,
                rows = rows,
                qrIndex = null,
                lookup = null,
            )
        }
    }
}

internal fun SessionController.showAddressQrImpl(index: UInt) {
    checkOwner()
    val first = (state.value.addressBook.page * SessionController.ADDRESS_PAGE_SIZE).toUInt()
    if (available() && state.value.page == HostPage.ADDRESS && index >= first && index < first + state.value.addressBook.rows.size.toUInt()) {
        updateAddressBook { it.copy(qrIndex = index) }
    }
}

internal fun SessionController.hideAddressQrImpl() {
    checkOwner()
    updateAddressBook { it.copy(qrIndex = null) }
}

internal fun SessionController.showAddressScannerImpl() {
    checkOwner()
    if (available() && state.value.page in listOf(HostPage.ADDRESS, HostPage.ADDRESS_RESULT)) {
        update {
            it.copy(
                page = HostPage.ADDRESS_SCAN,
                addressBook = it.addressBook.copy(qrIndex = null, lookup = null),
                scanError = null,
                scanRevision = it.scanRevision + 1,
            )
        }
    }
}

internal fun SessionController.returnToAddressListImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.ADDRESS_RESULT) {
        updateAddressBook(page = HostPage.ADDRESS) { it.copy(lookup = null) }
    }
}

private fun SessionController.lookupScannedAddress(address: String) {
    updateAddressBook(page = HostPage.ADDRESS_RESULT) { it.copy(lookup = null) }
    submit(work = {
        try {
            val match = requireNotNull(wallet).findAddress(address)
            val networkHint = if (match == null) runCatching { detectQrTextNetworkHint(address) }.getOrNull() else null
            AddressLookupView(address, match, false, networkHint)
        } catch (failure: SessionException) {
            if (failure !is SessionException.InvalidAddress) throw failure
            AddressLookupView(null, null, true)
        }
    }) { result -> updateAddressBook { it.copy(lookup = result) } }
}

internal fun SessionController.showAccountSettingsImpl() {
    checkOwner()
    if (selectedProfile != null) return
    if (available() && state.value.page == HostPage.WALLET) update { it.copy(page = HostPage.ACCOUNT, editingAccount = true) }
}

internal fun SessionController.keepAccountImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.ACCOUNT && state.value.editingAccount) {
        update { it.copy(page = HostPage.WALLET, editingAccount = false) }
    }
}

internal fun SessionController.showCardAccountSelectionImpl() {
    checkOwner()
    if (!available() || state.value.page !in SessionController.cardEntryPages ||
        !state.value.connectivity.offline || state.value.wallet != null || !supportsPinFirstTap(cardModel)) return
    // Pre-tap upper bound from Rust; the tapped card's capabilities still decide the account read.
    showAccountSelection(HostPage.CARD_ACTIONS, cardModelInfo(cardModel).accountTypes)
}

internal fun SessionController.showAccountSelection(returnPage: HostPage, types: List<AccountType>) {
    val fixed = enrollmentPolicy?.accountNumber
    update {
        it.copy(
            page = HostPage.ACCOUNT,
            accountSelection = AccountSelection(returnPage, if (fixed == null) types else types.filter { it == AccountType.P2WSH }, fixed),
            cardInitFinished = false,
        )
    }
}

internal fun SessionController.applyAccountSelectionImpl(account: UInt, type: AccountType) {
    checkOwner()
    if (!available() || state.value.page != HostPage.ACCOUNT) return
    val selection = state.value.accountSelection ?: return
    if (type !in selection.types || account >= 0x80000000u ||
        (selection.fixedAccount != null && account != selection.fixedAccount)) return
    val activeProbe = when {
        selection.returnPage != HostPage.CARD_FIRST_TAP -> true
        state.value.cardSession.satochipFirstUseFallback -> true
        cardModel == CardModel.KEYCARD4 -> keycardProbe?.isConfirmed() == true
        else -> satochipProbe?.isConfirmed() == true
    }
    if (!activeProbe) {
        expireCardConfirmation()
        return
    }
    cardSetupAccount = account
    cardSetupType = type
    when (selection.returnPage) {
        HostPage.CARD_FIRST_TAP -> {
            // The signing entry picks the account after the identity check; the next tap sends PIN.
            update {
                it.copy(
                    page = HostPage.CARD_FIRST_TAP,
                    accountSelection = null,
                    cardSession = it.cardSession.copy(pinAllowed = true, waitingForTap = false),
                )
            }
        }
        HostPage.CARD_REAUTHORIZE -> {
            update {
                it.copy(
                    page = HostPage.CARD_REAUTHORIZE,
                    accountSelection = null,
                    cardSession = it.cardSession.copy(waitingForTap = false, message = null),
                )
            }
        }
        else -> showCardFirstTap()
    }
}

internal fun SessionController.reselectCardAccountImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE ||
        wallet != null || state.value.wallet != null || cardModel == CardModel.KEYCARD4) return
    if (cardIdentity != null) {
        showAccountSelection(HostPage.CARD_REAUTHORIZE, cardModelInfo(cardModel).accountTypes)
    } else {
        cancelCardIdentityFlow()
        showCardAccountSelection()
    }
}

internal fun SessionController.leaveAccountSelectionImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.ACCOUNT) return
    val selection = state.value.accountSelection
    if (selection == null) {
        keepAccount()
    } else if (selection.returnPage == HostPage.CARD_FIRST_TAP) {
        // Leaving the account page revokes the confirmed probe instead of keeping it usable.
        cancelCardIdentityFlow()
    } else {
        update { it.copy(page = selection.returnPage, accountSelection = null) }
    }
}
