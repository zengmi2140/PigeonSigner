package org.oms.signer.session

import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.SignState
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.input.WordPrefix

internal fun SessionController.beginImportImpl() {
    checkOwner()
    if (!available() || !cameraPermissionGranted || state.value.page !in SessionController.seedEntryPages ||
        state.value.wallet != null || !state.value.connectivity.offline) return
    if (state.value.page == HostPage.HOME) {
        if (!freezeNetwork()) return
    } else if (requireSessionNetwork() == null) return
    clearInputBuffers()
    fingerprint = null
    nativeSessionStarted = true
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = SeedEntry()
    }) {
        update {
            it.copy(
                page = HostPage.IMPORT,
                fingerprint = null,
                seedDraft = it.seedDraft.copy(
                    wordCount = 0,
                    prefixLength = 0,
                    inputRevision = it.seedDraft.inputRevision + 1,
                    passphraseLength = 0,
                    passphraseReviewing = false,
                    unicodeDigits = 0,
                    passphraseUsed = false,
                ),
                error = null,
            )
        }
    }
}

internal fun SessionController.showPassphraseEntryImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE_CHOICE) return
    typedPassphrase?.close()
    typedPassphrase = SecretPassphrase()
    resetUnicode()
    update {
        it.copy(
            page = HostPage.PASSPHRASE,
            seedDraft = it.seedDraft.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0),
        )
    }
}

internal fun SessionController.startWordsImpl(total: Int, words: List<String>) {
    checkOwner()
    require(total == 12 || total == 24)
    if (!available() || state.value.page != HostPage.IMPORT) return
    submit(work = { requireEntry().beginWords(total.toUInt()) }) {
        prefix?.close()
        prefix = WordPrefix(words)
        closeShownWords()
        shownWords = EnteredWords()
        update {
            it.copy(
                page = HostPage.WORDS,
                seedDraft = it.seedDraft.copy(
                    targetWords = total,
                    wordCount = 0,
                    editingWord = null,
                    pendingWordTarget = null,
                    wordsRejected = false,
                    prefixLength = 0,
                    inputRevision = it.seedDraft.inputRevision + 1,
                ),
            )
        }
    }
}

internal fun SessionController.displayedWordImpl(position: Int): Int {
    val words = shownWords ?: return -1
    val current = state.value
    if (closing || current.page != HostPage.WORDS || position !in 0 until current.seedDraft.wordCount) return -1
    return words[position]
}

internal fun SessionController.editWordImpl(position: Int) {
    checkOwner()
    val current = state.value
    val draft = current.seedDraft
    if (!available() || current.page != HostPage.WORDS || draft.pendingWordTarget != null ||
        position !in 0 until draft.wordCount) return
    prefix?.clear()
    update {
        it.copy(
            seedDraft = it.seedDraft.copy(
                editingWord = position,
                prefixLength = 0,
                inputRevision = it.seedDraft.inputRevision + 1,
                wordsRejected = false,
            ),
        )
    }
}

internal fun SessionController.cancelWordEditImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.WORDS || state.value.seedDraft.editingWord == null) return
    prefix?.clear()
    update {
        it.copy(
            seedDraft = it.seedDraft.copy(
                editingWord = null,
                prefixLength = 0,
                inputRevision = it.seedDraft.inputRevision + 1,
            ),
        )
    }
}

internal fun SessionController.requestWordTargetImpl(total: Int) {
    checkOwner()
    val current = state.value
    val draft = current.seedDraft
    if (!available() || current.page != HostPage.WORDS || (total != 12 && total != 24) || total == draft.targetWords) return
    if (draft.wordCount == 0) applyWordTarget(total)
    else update { it.copy(seedDraft = it.seedDraft.copy(pendingWordTarget = total)) }
}

internal fun SessionController.confirmWordTargetImpl() {
    checkOwner()
    val total = state.value.seedDraft.pendingWordTarget ?: return
    if (available() && state.value.page == HostPage.WORDS) applyWordTarget(total)
}

internal fun SessionController.cancelWordTargetImpl() {
    checkOwner()
    if (state.value.page == HostPage.WORDS) update { it.copy(seedDraft = it.seedDraft.copy(pendingWordTarget = null)) }
}

private fun SessionController.applyWordTarget(total: Int) {
    prefix?.clear()
    submit(work = { requireEntry().beginWords(total.toUInt()) }) {
        shownWords?.wipe()
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    targetWords = total,
                    wordCount = 0,
                    editingWord = null,
                    pendingWordTarget = null,
                    wordsRejected = false,
                    prefixLength = 0,
                    inputRevision = it.seedDraft.inputRevision + 1,
                ),
            )
        }
    }
}

internal fun SessionController.confirmWordsImpl() {
    checkOwner()
    val current = state.value
    val draft = current.seedDraft
    if (!available() || current.page != HostPage.WORDS || draft.wordCount != draft.targetWords ||
        draft.editingWord != null || draft.pendingWordTarget != null) return
    submit(work = {
        try {
            requireEntry().finishWords()
            true
        } catch (_: SessionException.InvalidChecksum) {
            false
        }
    }) { valid ->
        if (valid) {
            shownWords?.wipe()
            prefix?.close(); prefix = null
            update { it.copy(page = HostPage.PASSPHRASE_CHOICE, seedDraft = it.seedDraft.copy(wordsRejected = false)) }
        } else {
            prefix?.clear()
            update {
                it.copy(
                    seedDraft = it.seedDraft.copy(
                        wordsRejected = true,
                        prefixLength = 0,
                        inputRevision = it.seedDraft.inputRevision + 1,
                    ),
                )
            }
        }
    }
}

internal fun SessionController.typeLetterImpl(letter: Char) {
    checkOwner()
    if (available() && state.value.page == HostPage.WORDS && prefix?.appendLetter(letter) == true) {
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    prefixLength = requireNotNull(prefix).length,
                    inputRevision = it.seedDraft.inputRevision + 1,
                ),
            )
        }
    }
}

internal fun SessionController.deletePrefixImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.WORDS) {
        prefix?.deleteLast()
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    prefixLength = prefix?.length ?: 0,
                    inputRevision = it.seedDraft.inputRevision + 1,
                ),
            )
        }
    }
}

internal fun SessionController.selectWordImpl(index: Int, revision: Long = state.value.seedDraft.inputRevision) {
    checkOwner()
    if (!available() || state.value.page != HostPage.WORDS) return
    // A delayed view callback cannot select a word for a newer prefix.
    if (revision != state.value.seedDraft.inputRevision) return
    if (index !in 0..2047 || prefix?.matchesIndex(index) != true) {
        update { it.copy(error = HostError.INVALID_WORD) }
        return
    }
    val draft = state.value.seedDraft
    val editing = draft.editingWord
    if (draft.pendingWordTarget != null || (editing == null && draft.wordCount == draft.targetWords)) return
    prefix?.clear()
    update { it.copy(seedDraft = it.seedDraft.copy(prefixLength = 0, inputRevision = it.seedDraft.inputRevision + 1)) }
    val scratch = EnteredWords.scratch()
    // The display shows what Rust holds, read back after the change, never the tapped candidate.
    submit(cleanup = { scratch.fill(0) }, work = {
        val entry = requireEntry()
        val position = if (editing != null) {
            entry.replaceWord(editing.toUInt(), index.toUShort())
            editing
        } else {
            entry.pushWord(index.toUShort())
            entry.wordCount().toInt() - 1
        }
        EnteredWords.store(scratch, entry.wordAt(position.toUInt()).toInt())
        position
    }) { position ->
        shownWords?.take(position, scratch)
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    wordCount = if (editing == null) position + 1 else it.seedDraft.wordCount,
                    editingWord = null,
                    wordsRejected = false,
                ),
            )
        }
    }
}

internal fun SessionController.resetWordsImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.WORDS) return
    prefix?.clear()
    submit(work = { requireEntry().clearWords() }) {
        shownWords?.wipe()
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    wordCount = 0,
                    editingWord = null,
                    pendingWordTarget = null,
                    prefixLength = 0,
                    inputRevision = it.seedDraft.inputRevision + 1,
                ),
            )
        }
    }
}

internal fun SessionController.typeScalarImpl(point: Int) {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE) return
    val input = requireNotNull(typedPassphrase)
    if (state.value.seedDraft.passphraseReviewing) return
    if (input.appendScalar(point)) {
        update {
            it.copy(seedDraft = it.seedDraft.copy(passphraseLength = input.characterCount, passphraseRevision = input.revision))
        }
    } else update { it.copy(error = HostError.INVALID_CODEPOINT) }
}

internal fun SessionController.deleteScalarImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.PASSPHRASE && !state.value.seedDraft.passphraseReviewing) {
        typedPassphrase?.deleteLast()
        update {
            it.copy(
                seedDraft = it.seedDraft.copy(
                    passphraseLength = typedPassphrase?.characterCount ?: 0,
                    passphraseRevision = typedPassphrase?.revision ?: 0uL,
                ),
            )
        }
    }
}

internal fun SessionController.typeUnicodeDigitImpl(digit: Int) {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || state.value.seedDraft.passphraseReviewing || digit !in 0..15 || unicodeLength == 6) return
    unicodeScalar = (unicodeScalar shl 4) or digit
    unicodeLength++
    update { it.copy(seedDraft = it.seedDraft.copy(unicodeDigits = unicodeLength)) }
}

internal fun SessionController.deleteUnicodeDigitImpl() {
    checkOwner()
    if (available() && !state.value.seedDraft.passphraseReviewing && unicodeLength > 0) {
        unicodeScalar = unicodeScalar ushr 4
        unicodeLength--
        update { it.copy(seedDraft = it.seedDraft.copy(unicodeDigits = unicodeLength)) }
    }
}

internal fun SessionController.commitUnicodeImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || unicodeLength == 0) return
    typeScalar(unicodeScalar)
    resetUnicode()
    update { it.copy(seedDraft = it.seedDraft.copy(unicodeDigits = 0)) }
}

internal fun SessionController.clearPassphraseImpl() {
    checkOwner()
    if (!available()) return
    typedPassphrase?.clear()
    resetUnicode()
    update { it.copy(seedDraft = it.seedDraft.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0)) }
}

internal fun SessionController.backToPassphraseChoiceImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE) return
    typedPassphrase?.close(); typedPassphrase = null
    resetUnicode()
    update {
        it.copy(
            page = HostPage.PASSPHRASE_CHOICE,
            seedDraft = it.seedDraft.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0),
        )
    }
}

internal fun SessionController.readPassphraseImpl(position: Int, revision: ULong): Int {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE) return -1
    return typedPassphrase?.read(position, revision) ?: -1
}

internal fun SessionController.submitTypedPassphraseImpl() {
    checkOwner()
    val draft = state.value.seedDraft
    if (!available() || state.value.page != HostPage.PASSPHRASE || draft.passphraseLength == 0 || unicodeLength != 0 || draft.passphraseReviewing) return
    requireNotNull(typedPassphrase).beginReview()
    update { it.copy(seedDraft = it.seedDraft.copy(passphraseReviewing = true, passphraseRevision = typedPassphrase?.revision ?: 0uL)) }
}

internal fun SessionController.resumePassphraseEditingImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.seedDraft.passphraseReviewing) return
    typedPassphrase?.resumeEditing()
    update { it.copy(seedDraft = it.seedDraft.copy(passphraseReviewing = false, passphraseRevision = typedPassphrase?.revision ?: 0uL)) }
}

internal fun SessionController.confirmTypedPassphraseImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.seedDraft.passphraseReviewing) return
    val bytes = requireNotNull(typedPassphrase).takeBytes()
    typedPassphrase?.close(); typedPassphrase = null
    update { it.copy(seedDraft = it.seedDraft.copy(passphraseLength = 0, passphraseReviewing = false, passphraseRevision = 0uL)) }
    choosePassphrase(bytes)
}

internal fun SessionController.resetUnicode() { unicodeScalar = 0; unicodeLength = 0 }

internal fun SessionController.clearInputBuffers(): Boolean {
    var cleared = true
    secretCleanups.toList().forEach { if (runCatching { it() }.isFailure) cleared = false }
    closeShownWords()
    prefix?.close(); prefix = null
    typedPassphrase?.close(); typedPassphrase = null
    clearCardIdentityFlow()
    resetUnicode()
    return cleared
}

internal fun SessionController.cancelEmptyImportImpl() {
    checkOwner()
    if (state.value.page != HostPage.IMPORT) return
    if (state.value.seedOnDemandSigning) {
        cancelSeedProfileSigning()
        return
    }
    if (state.value.seedDraft.wordCount != 0) return
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = null
    }) {
        nativeSessionStarted = false
        sessionNetwork = null
        update { it.copy(page = HostPage.HOME) }
    }
}

internal fun SessionController.cancelWordsImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.WORDS) return
    closeShownWords()
    prefix?.close(); prefix = null
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = SeedEntry()
    }) {
        update {
            it.copy(
                page = HostPage.IMPORT,
                seedDraft = it.seedDraft.copy(
                    wordCount = 0,
                    targetWords = 0,
                    pendingWordTarget = null,
                    editingWord = null,
                    wordsRejected = false,
                    prefixLength = 0,
                ),
            )
        }
    }
}

internal fun SessionController.pushWordImpl(index: UShort) = submit(work = {
    requireEntry().pushWord(index)
    requireEntry().wordCount().toInt()
}) { count -> update { it.copy(seedDraft = it.seedDraft.copy(wordCount = count)) } }

internal fun SessionController.popWordImpl() {
    checkOwner()
    val draft = state.value.seedDraft
    if (!available() || draft.editingWord != null || draft.pendingWordTarget != null) return
    prefix?.clear()
    update { it.copy(seedDraft = it.seedDraft.copy(prefixLength = 0, inputRevision = it.seedDraft.inputRevision + 1)) }
    submit(work = {
        requireEntry().popWord()
        requireEntry().wordCount().toInt()
    }) { count ->
        shownWords?.clear(count)
        update { it.copy(seedDraft = it.seedDraft.copy(wordCount = count, wordsRejected = false)) }
    }
}

internal fun SessionController.finishWordsImpl() = submit(work = { requireEntry().finishWords() }) {
    update { it.copy(page = HostPage.PASSPHRASE_CHOICE) }
}

internal fun SessionController.choosePassphraseImpl(bytes: ByteArray) {
    if (state.value.seedOnDemandSigning) {
        signSavedSeedTransaction(bytes)
        return
    }
    submit(cleanup = { bytes.fill(0) }, work = {
        requireEntry().choosePassphraseClearing(bytes)
    }, then = {
        val profile = selectedProfile
        if (profile != null) establishSeedProfile(profile)
        else seedEnrollmentSelection?.let { (account, type) -> establishSeedWallet(account, type) }
    }) { publicFingerprint ->
        clearInputBuffers()
        fingerprint = publicFingerprint
        val text = publicFingerprint.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        update {
            it.copy(
                page = if (selectedProfile == null) HostPage.FINGERPRINT else HostPage.PROFILE_VERIFY,
                fingerprint = text,
                seedDraft = it.seedDraft.copy(
                    passphraseUsed = bytes.isNotEmpty(),
                    passphraseLength = 0,
                    passphraseReviewing = false,
                    unicodeDigits = 0,
                ),
            )
        }
    }
}

private fun SessionController.signSavedSeedTransaction(bytes: ByteArray) {
    try { checkOwner() } catch (failure: Exception) { bytes.fill(0); throw failure }
    val review = state.value.transaction.review
    val currentTransaction = transaction
    val currentEntry = entry
    if (!available() || !state.value.seedOnDemandSigning || review == null ||
        currentTransaction == null || currentEntry == null) {
        bytes.fill(0)
        return
    }
    val passphraseUsed = bytes.isNotEmpty()
    clearInputBuffers()
    val started = generation
    val observer = transactionObserver(review, started)
    update {
        it.copy(
            page = HostPage.SIGNING,
            seedDraft = it.seedDraft.copy(
                passphraseUsed = passphraseUsed,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
            ),
            transaction = it.transaction.copy(signProgress = null, signReason = null, signedPsbt = null),
            error = null,
        )
    }
    submit(cleanup = { bytes.fill(0) }, work = {
        val status = currentTransaction.signWithSeed(review.transactionId, currentEntry, bytes, observer)
        val signed = if (status.state == SignState.EXPORT) currentTransaction.signedPsbt() else null
        status to signed
    }) { result ->
        entry?.endImport()
        entry?.close()
        entry = null
        update { it.copy(seedOnDemandSigning = false) }
        applyTransactionSigningResult(result)
    }
}

private fun SessionController.establishSeedProfile(profile: WalletEnrollmentResult) {
    submit(work = {
        val established = requireEntry().confirmProfile(profile.account)
        wallet = established
        entry?.close()
        entry = null
        val snapshot = established.snapshot()
        Pair(snapshot, established.address(AddressChain.RECEIVE, 0u))
    }, then = ::showPsbtScanner) { (snapshot, address) ->
        if (checkWalletNetwork(snapshot)) update {
            it.copy(
                page = HostPage.WALLET,
                wallet = snapshot,
                fingerprint = profile.account.masterFingerprint,
                receiveAddress = address,
                seedDraft = it.seedDraft.copy(wordCount = 0),
                cardSession = it.cardSession.copy(cardMode = false, identityKey = null),
            )
        }
    }
}

internal fun SessionController.confirmFingerprintImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.FINGERPRINT) return
    if (requireSessionNetwork() == null) return
    showAccountSelection(HostPage.FINGERPRINT, SessionController.SEED_ACCOUNT_TYPES)
}

internal fun SessionController.establishSeedWallet(account: UInt, type: AccountType) {
    val network = requireSessionNetwork() ?: return
    submit(work = {
        val established = requireEntry().confirmWithType(requireNotNull(fingerprint), network, account, type)
        wallet = established
        entry?.close()
        entry = null
        val snapshot = established.snapshot()
        Triple(snapshot, if (snapshot.descriptor.isEmpty()) null else established.address(AddressChain.RECEIVE, 0u),
            publishEnrollmentAccount(established))
    }, then = ::previewImportedEnrollmentPolicy) { (snapshot, address, enrollment) ->
        if (checkWalletNetwork(snapshot)) {
            update {
                it.copy(
                    page = HostPage.WALLET,
                    accountSelection = null,
                    wallet = snapshot,
                    receiveAddress = address,
                    seedDraft = it.seedDraft.copy(wordCount = 0),
                    cardSession = it.cardSession.copy(cardMode = false, identityKey = null),
                    enrollmentAccount = enrollment,
                )
            }
            if (enrollmentPolicy == null) consumePendingInitialPsbt()
        }
    }
}
