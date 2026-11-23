package org.oms.signer.session

import kotlinx.coroutines.launch
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.MultisigPreview
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.SignSnapshot
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.Transaction
import org.oms.signer.bindings.TransactionObserver
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.qr.isMultisig

internal fun SessionController.showSeedScannerImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.IMPORT) update { it.copy(page = HostPage.SEED_SCAN, scanError = null, scanRevision = it.scanRevision + 1) }
}

internal fun SessionController.openPsbtScanner(allowUnverified: Boolean) {
    checkOwner()
    val current = state.value.wallet ?: return
    val unverified = current.accountType == AccountType.P2WSH && current.descriptor.isEmpty()
    if (!available() || state.value.page != HostPage.WALLET) return
    if (current.descriptor.isEmpty() && !(allowUnverified && unverified)) return
    update {
        it.copy(
            page = HostPage.PSBT_SCAN, unverifiedMultisigScan = unverified,
            scanError = null, scanPercent = 0, receivedPsbtBytes = 0, scanRevision = it.scanRevision + 1,
        )
    }
}

internal fun SessionController.restartScannerImpl() {
    checkOwner()
    if (available() && state.value.page in listOf(HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN, HostPage.KEYCARD_SCAN)) {
        update { it.copy(scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.leaveScannerImpl() {
    checkOwner()
    if (!available()) return
    if (state.value.page == HostPage.KEYCARD_SCAN && cardBackupReturnToSign) {
        cardBackupReturnToSign = false
        beginCardSign()
        return
    }
    val page = when (state.value.page) {
        HostPage.SEED_SCAN -> HostPage.IMPORT
        HostPage.PSBT_SCAN, HostPage.POLICY_SCAN -> HostPage.WALLET
        HostPage.ADDRESS_SCAN -> HostPage.ADDRESS
        HostPage.KEYCARD_SCAN -> keycardScanReturnPage
        else -> return
    }
    update { it.copy(page = page, scanError = null, scanPercent = 0, receivedPsbtBytes = 0, scanRevision = it.scanRevision + 1) }
}

internal fun SessionController.scanCameraRunningImpl(running: Boolean) {
    checkOwner()
    if (!closing) update { it.copy(scanCameraRunning = running) }
}

internal fun SessionController.scanFailedImpl(message: String) {
    checkOwner()
    if (available()) update { it.copy(scanError = message) }
}

internal fun SessionController.acceptScannedSeedImpl(candidate: SeedEntry) {
    checkOwner()
    if (!available() || state.value.page != HostPage.SEED_SCAN) {
        try { candidate.endImport() } finally { candidate.close() }
        return
    }
    try { entry?.endImport() } finally { entry?.close() }
    entry = candidate
    update { it.copy(page = HostPage.PASSPHRASE_CHOICE, wordCount = 0, scanError = null, passphraseUsed = false) }
}

internal fun SessionController.publicScanResultImpl(result: org.oms.signer.camera.PublicScanResult) {
    checkOwner()
    if (!available()) return
    if (state.value.page == HostPage.KEYCARD_SCAN) {
        when (result) {
            is org.oms.signer.camera.PublicScanResult.Address -> {
                val record = parseIdentityBackupRecord(result.text)
                if (record != null) {
                    val defaultLabel = nextDefaultCardLabel(record.model)
                    update {
                        it.copy(
                            page = HostPage.KEYCARD_RECOVERY, keycardSelected = record,
                            keycardRecoveryLabel = defaultLabel, keycardRegistryError = null,
                            scanError = null, scanRevision = it.scanRevision + 1,
                        )
                    }
                } else {
                    scanFailed("备份二维码无效或损坏，请检查后重新扫描。")
                }
            }
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> Unit
        }
        return
    }
    if (state.value.page == HostPage.POLICY_SCAN) {
        when (result) {
            is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent = result.percent) }
            is org.oms.signer.camera.PublicScanResult.Address -> previewMultisig(result.text)
            is org.oms.signer.camera.PublicScanResult.PolicyText -> previewMultisig(result.text)
            is org.oms.signer.camera.PublicScanResult.PolicyUrOutput -> previewMultisigUrOutput(result.cbor)
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> Unit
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

internal fun SessionController.importTransaction(bytes: ByteArray) {
    val unverified = state.value.unverifiedMultisigScan
    val strictUtxo = state.value.strictFeeVerification
    submit(work = {
        transaction?.close()
        val session = requireNotNull(wallet)
        val current = session.importTransactionWithPolicy(bytes, unverified, strictUtxo)
        transaction = current
        try { Pair(current.review(), null) }
        catch (failure: SessionException.ReviewRejected) {
            Pair<ReviewSnapshot?, RejectionView?>(null, RejectionView(failure.code, failure.reason))
        }
    }) { result ->
        update {
            it.copy(
                page = if (result.first != null) HostPage.REVIEW else HostPage.REJECTED,
                review = result.first, rejection = result.second, reviewConfirmed = false,
                detailAddress = null, signProgress = null, signReason = null, signedPsbt = null,
                scanError = null, scanRevision = it.scanRevision + 1, receivedPsbtBytes = bytes.size,
            )
        }
    }
}

internal fun SessionController.showTransactionAddressImpl(address: String) {
    checkOwner()
    val review = state.value.review ?: return
    if (!available() || state.value.page != HostPage.REVIEW) return
    val permitted = review.payments.any { (it.destination as? org.oms.signer.bindings.PaymentDestination.Address)?.address == address } ||
        review.change.any { it.address == address }
    if (permitted) update { it.copy(page = HostPage.ADDRESS_DETAIL, detailAddress = address) }
}

internal fun SessionController.returnToReviewImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.ADDRESS_DETAIL) update { it.copy(page = HostPage.REVIEW, detailAddress = null) }
}

internal fun SessionController.discardTransactionImpl() {
    checkOwner()
    if (!available() || state.value.page !in listOf(HostPage.REVIEW, HostPage.ADDRESS_DETAIL, HostPage.REJECTED, HostPage.SIGNED_QR)) return
    clearInputBuffers()
    submit(work = {
        entry?.endImport(); entry?.close(); entry = null
        val old = transaction; transaction = null
        try { old?.discardReview() } finally { old?.close() }
    }) {
        update {
            it.copy(
                page = HostPage.WALLET, seedOnDemandSigning = false, review = null, rejection = null,
                reviewConfirmed = false, detailAddress = null, receivedPsbtBytes = 0, signProgress = null,
                signReason = null, signedPsbt = null,
            )
        }
    }
}

internal fun SessionController.confirmAndSignImpl(sessionId: ULong, transactionId: ULong) {
    checkOwner()
    val shown = state.value.review ?: return
    if (!available() || state.value.page != HostPage.REVIEW ||
        shown.sessionId != sessionId || shown.transactionId != transactionId) return
    val visibleGeneration = state.value.visibilityGeneration
    submit(work = { requireNotNull(transaction).review() }, then = {
        if (state.value.reviewConfirmed) startSigning(sessionId, transactionId)
    }) { current ->
        if (state.value.foreground && state.value.visibilityGeneration == visibleGeneration &&
            current.sessionId == shown.sessionId && current.transactionId == shown.transactionId) {
            update { it.copy(reviewConfirmed = true) }
        }
    }
}

internal fun SessionController.signTransaction(sessionId: ULong, transactionId: ULong, resume: Boolean) {
    checkOwner()
    val shown = state.value.review ?: return
    if (!available() || shown.sessionId != sessionId || shown.transactionId != transactionId ||
        state.value.page != (if (resume) HostPage.INTERRUPTED else HostPage.REVIEW) ||
        (!resume && !state.value.reviewConfirmed)) return
    val current = transaction ?: return
    if (state.value.cardMode) {
        beginCardSigning(shown, resume)
        return
    }
    if (state.value.savedProfile) {
        if (!resume) beginSeedProfileSigning(shown)
        return
    }
    val started = generation
    val observer = transactionObserver(shown, started)
    update { it.copy(page = HostPage.SIGNING, signProgress = null, signReason = null, signedPsbt = null) }
    submit(work = {
        runTransactionSigning(current, transactionId, resume, observer)
    }) { result -> applyTransactionSigningResult(result) }
}

private fun SessionController.beginSeedProfileSigning(review: ReviewSnapshot) {
    val currentTransaction = transaction ?: return
    clearInputBuffers()
    submit(work = {
        currentTransaction.confirm(review.transactionId)
        entry?.endImport()
        entry?.close()
        entry = SeedEntry()
    }) {
        update {
            it.copy(
                page = HostPage.IMPORT,
                seedOnDemandSigning = true,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                reviewConfirmed = false,
                signProgress = null,
                signReason = null,
                signedPsbt = null,
                error = null,
            )
        }
    }
}

internal fun SessionController.retrySeedProfilePassphraseImpl() {
    checkOwner()
    if (!available() || !state.value.seedOnDemandSigning || state.value.error != HostError.WALLET_ACCOUNT_MISMATCH) return
    clearInputBuffers()
    update { it.copy(page = HostPage.PASSPHRASE_CHOICE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, error = null) }
}

internal fun SessionController.reenterSeedProfileWordsImpl() {
    checkOwner()
    if (!available() || !state.value.seedOnDemandSigning) return
    clearInputBuffers()
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = SeedEntry()
    }) {
        update {
            it.copy(
                page = HostPage.IMPORT,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                error = null,
            )
        }
    }
}

internal fun SessionController.cancelSeedProfileSigningImpl() {
    checkOwner()
    if (!available() || !state.value.seedOnDemandSigning) return
    val review = state.value.review
    val currentTx = transaction
    clearInputBuffers()
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = null
        if (review != null) {
            runCatching { currentTx?.cancelAuthorization(review.transactionId) }
        }
    }) {
        update {
            it.copy(
                page = HostPage.REVIEW,
                seedOnDemandSigning = false,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
                passphraseUsed = false,
                reviewConfirmed = false,
                error = null,
            )
        }
    }
}

private fun SessionController.beginCardSigning(review: ReviewSnapshot, resume: Boolean) {
    val currentWallet = wallet ?: return
    val currentTransaction = transaction ?: return
    val returnPage = if (resume) HostPage.INTERRUPTED else HostPage.REVIEW
    val request = PendingCardSigning(
        review.sessionId,
        review.transactionId,
        resume,
        returnPage,
    )
    pendingCardSigning = request
    cardReturnPage = returnPage
    val token = cardAttemptGate.begin()
    submit(work = {
        currentWallet.closeCardAuthorization()
        if (!resume) currentTransaction.confirm(review.transactionId)
        currentWallet.hasCardSessionPin()
    }) { sessionPin ->
        if (pendingCardSigning != request) return@submit
        update {
            it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardTargetAccount = null,
                cardWaitingForTap = sessionPin,
                cardSessionPin = sessionPin,
                cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1,
                cardMessage = cardSigningPrompt(resume, sessionPin),
                reviewConfirmed = false,
                signReason = null,
                signedPsbt = null,
            )
        }
    }
}

internal fun SessionController.transactionObserver(review: ReviewSnapshot, started: Long) = object : TransactionObserver {
    override fun onProgress(progress: SignProgress) {
        scope.launch {
            val active = state.value.review
            if (!closing && generation == started && state.value.page == HostPage.SIGNING &&
                active?.sessionId == review.sessionId && active.transactionId == review.transactionId &&
                progress.sessionId == review.sessionId && progress.transactionId == review.transactionId) {
                update { it.copy(signProgress = progress) }
            }
        }
    }
}

internal fun SessionController.runTransactionSigning(
    current: Transaction,
    transactionId: ULong,
    resume: Boolean,
    observer: TransactionObserver,
): Pair<SignSnapshot, ByteArray?> {
    var failure: Exception? = null
    try {
        if (resume) current.resume(transactionId, observer) else current.sign(transactionId, observer)
    } catch (caught: Exception) {
        failure = caught
    }
    val status = current.status()
    if (failure != null && (failure is SessionException.CardWalletMismatch ||
            status.state !in setOf(SignState.EXPORT, SignState.INTERRUPTED, SignState.REJECTED))) {
        throw failure
    }
    val signed = if (status.state == SignState.EXPORT) current.signedPsbt() else null
    return status to signed
}

internal fun SessionController.applyTransactionSigningResult(result: Pair<SignSnapshot, ByteArray?>) {
    val (status, signedPsbt) = result
    when (status.state) {
        SignState.EXPORT -> update {
            it.copy(
                page = HostPage.SIGNED_QR,
                signProgress = status.progress,
                signedPsbt = signedPsbt,
                cardMessage = null,
            )
        }
        SignState.INTERRUPTED -> update {
            it.copy(
                page = HostPage.INTERRUPTED,
                signProgress = status.progress,
                signReason = status.reason,
                reviewConfirmed = false,
                cardMessage = null,
            )
        }
        SignState.REJECTED -> update {
            it.copy(
                page = HostPage.REJECTED,
                review = null,
                reviewConfirmed = false,
                rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过安全核验"),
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
    val current = state.value.wallet
    if (current?.account == account && current.accountType == accountType) {
        update { it.copy(page = HostPage.WALLET, editingAccount = false, error = null) }
        return
    }
    if (state.value.cardMode && current != null) {
        if (!available() || state.value.page != HostPage.ACCOUNT) return
        pendingCardAccount = account
        pendingCardAccountType = accountType
        cardReturnPage = HostPage.ACCOUNT
        val currentWallet = wallet ?: return
        submit(work = {
            transaction?.close()
            transaction = null
            currentWallet.closeCardAuthorization()
            currentWallet.hasCardSessionPin()
        }) { sessionPin ->
            val token = cardAttemptGate.begin()
            update {
                it.copy(
                    page = HostPage.CARD_REAUTHORIZE,
                    cardTargetAccount = account,
                    cardMessage = null,
                    cardWaitingForTap = sessionPin,
                    cardSessionPin = sessionPin,
                    cardAttemptToken = token,
                    cardPinRevision = it.cardPinRevision + 1,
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
                    scanRevision = it.scanRevision + 1,
                )
            }
        }
        return
    }
    submit(work = {
        transaction?.close(); transaction = null
        requireNotNull(wallet).changeAccountType(account, accountType)
        val currentWallet = requireNotNull(wallet)
        val snapshot = currentWallet.snapshot()
        Pair(snapshot, if (snapshot.descriptor.isEmpty()) null else currentWallet.address(AddressChain.RECEIVE, 0u))
    }) { result ->
        if (checkWalletNetwork(result.first)) update {
            it.copy(
                page = HostPage.WALLET, wallet = result.first, receiveAddress = result.second, editingAccount = false,
                review = null, rejection = null, reviewConfirmed = false, detailAddress = null,
                signProgress = null, signReason = null, signedPsbt = null, accountExport = null,
                addressRows = emptyList(), addressQr = null, addressLookup = null, scanError = null, scanRevision = it.scanRevision + 1,
            )
        }
    }
}

internal fun SessionController.finishCardWalletFingerprint(temporary: Boolean) {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_FINGERPRINT || state.value.cardMode) return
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
            page = HostPage.WALLET, wallet = snapshot,
            fingerprint = result.fingerprint, cardMode = true, cardSessionPin = cardSessionPinRetained(requireNotNull(wallet)),
            cardFingerprintPreview = null, cardWalletReference = null, cardTargetAccount = null, cardWaitingForTap = false,
            canRegisterCardOnFingerprint = false, cardRegisteredNotice = false,
            enrollingWallet = it.enrollingWallet && !temporary, temporaryCard = it.temporaryCard || temporary,
        )
    }
    if (state.value.enrollingWallet && !snapshot.accountType.isMultisig) {
        submit(work = { requireNotNull(wallet).confirmedProfileAccount() }, then = ::saveWalletEnrollment) { account ->
            update { it.copy(enrollmentAccount = account) }
        }
    } else if (!temporary) {
        previewImportedEnrollmentPolicy()
    } else if (enrollmentPolicy == null) {
        consumePendingInitialPsbt()
    }
}

internal fun SessionController.showMultisigScannerImpl() {
    checkOwner()
    if (selectedProfile != null) return
    if (available() && state.value.page == HostPage.WALLET && state.value.wallet?.accountType?.isMultisig == true) {
        update { it.copy(page = HostPage.POLICY_SCAN, scanError = null, scanPercent = 0, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.previewMultisig(text: String) = submitMultisigPreview {
    requireNotNull(wallet).previewMultisig(text)
}

private fun SessionController.previewMultisigUrOutput(cbor: ByteArray) = submitMultisigPreview {
    requireNotNull(wallet).previewMultisigUrOutput(cbor)
}

private fun SessionController.submitMultisigPreview(load: () -> MultisigPreview) {
    submit(work = {
        try {
            val requested = enrollmentPolicy?.descriptor
            load().takeIf { requested == null || requested == it.descriptor }
        }
        catch (_: SessionException) { null }
    }) { preview ->
        if (preview == null) {
            update { it.copy(scanError = "配置无效，或与本机账户、脚本类型及网络不一致。", scanPercent = 0) }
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
                enrollmentAccount = enrollment,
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
        update { it.copy(page = HostPage.WALLET, multisigPreview = null, accountExport = null, addressRows = emptyList(), addressQr = null, addressLookup = null, scanError = null, scanRevision = it.scanRevision + 1) }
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
        update { it.copy(page = HostPage.ADDRESS, addressChain = chain, addressPage = page, addressRows = rows, addressQr = null, addressLookup = null) }
    }
}

internal fun SessionController.showAddressQrImpl(index: UInt) {
    checkOwner()
    val first = (state.value.addressPage * SessionController.ADDRESS_PAGE_SIZE).toUInt()
    if (available() && state.value.page == HostPage.ADDRESS && index >= first && index < first + state.value.addressRows.size.toUInt()) {
        update { it.copy(addressQr = index) }
    }
}

internal fun SessionController.hideAddressQrImpl() {
    checkOwner()
    update { it.copy(addressQr = null) }
}

internal fun SessionController.showAddressScannerImpl() {
    checkOwner()
    if (available() && state.value.page in listOf(HostPage.ADDRESS, HostPage.ADDRESS_RESULT)) {
        update { it.copy(page = HostPage.ADDRESS_SCAN, addressQr = null, addressLookup = null, scanError = null, scanRevision = it.scanRevision + 1) }
    }
}

internal fun SessionController.returnToAddressListImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.ADDRESS_RESULT) update { it.copy(page = HostPage.ADDRESS, addressLookup = null) }
}

private fun SessionController.lookupScannedAddress(text: String) {
    update { it.copy(page = HostPage.ADDRESS_RESULT, addressLookup = null) }
    submit(work = {
        try { AddressLookupView(text, requireNotNull(wallet).findAddress(text), false) }
        catch (failure: SessionException) {
            if (failure !is SessionException.InvalidAddress) throw failure
            AddressLookupView(text, null, true)
        }
    }) { result -> update { it.copy(addressLookup = result) } }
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
    if (!available() || !cameraPermissionGranted || state.value.page !in SessionController.cardEntryPages ||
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
    if (selection.returnPage == HostPage.IMPORT && state.value.enrollingWallet) {
        seedEnrollmentSelection = account to type
        update { it.copy(page = HostPage.HOME, accountSelection = null) }
        beginImport()
    } else if (selection.returnPage == HostPage.FINGERPRINT) {
        establishSeedWallet(account, type)
    } else {
        val activeProbe = when {
            selection.returnPage != HostPage.CARD_FIRST_TAP -> true
            state.value.satochipFirstUseFallback -> true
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
                        page = HostPage.CARD_FIRST_TAP, accountSelection = null,
                        keycardPinAllowed = true, cardWaitingForTap = false,
                    )
                }
            }
            HostPage.CARD_REAUTHORIZE -> {
                update {
                    it.copy(
                        page = HostPage.CARD_REAUTHORIZE, accountSelection = null,
                        cardWaitingForTap = false, cardMessage = null,
                    )
                }
            }
            else -> showCardFirstTap()
        }
    }
}

internal fun SessionController.reselectCardAccountImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.CARD_REAUTHORIZE || state.value.cardMode) return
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
    } else if (selection.returnPage == HostPage.IMPORT && state.value.enrollingWallet) {
        endSession()
    } else if (selection.returnPage == HostPage.CARD_FIRST_TAP) {
        // Leaving the account page revokes the confirmed probe instead of keeping it usable.
        cancelCardIdentityFlow()
    } else {
        update { it.copy(page = selection.returnPage, accountSelection = null) }
    }
}
