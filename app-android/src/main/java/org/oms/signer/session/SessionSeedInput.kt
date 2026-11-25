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
    if (!available() || state.value.page !in SessionController.seedEntryPages ||
        state.value.wallet != null || !state.value.connectivity.offline) return
    if (state.value.page == HostPage.HOME) {
        if (!freezeNetwork()) return
    } else if (requireSessionNetwork() == null) return
    directTemporaryImport = false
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

internal fun SessionController.beginWordsImportImpl(words: List<String>) {
    checkOwner()
    if (!available() || state.value.page !in SessionController.seedEntryPages ||
        state.value.wallet != null || !state.value.connectivity.offline) return
    if (state.value.page == HostPage.HOME) {
        if (!freezeNetwork()) return
    } else if (requireSessionNetwork() == null) return
    directTemporaryImport = true
    clearInputBuffers()
    fingerprint = null
    nativeSessionStarted = true
    submit(work = {
        entry?.endImport()
        entry?.close()
        SeedEntry().also {
            it.beginWords(12u)
            entry = it
        }
    }) {
        prefix?.close()
        prefix = WordPrefix(words)
        closeShownWords()
        shownWords = EnteredWords()
        update {
            it.copy(
                page = HostPage.WORDS,
                fingerprint = null,
                seedDraft = it.seedDraft.copy(
                    targetWords = 12,
                    wordCount = 0,
                    editingWord = null,
                    pendingWordTarget = null,
                    wordsRejected = false,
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

internal fun SessionController.beginSeedScanImportImpl() {
    checkOwner()
    if (!available() || state.value.page !in SessionController.seedEntryPages ||
        state.value.wallet != null || !state.value.connectivity.offline) return
    if (state.value.page == HostPage.HOME) {
        if (!freezeNetwork()) return
    } else if (requireSessionNetwork() == null) return
    directTemporaryImport = true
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
                page = HostPage.SEED_SCAN,
                fingerprint = null,
                scanError = null,
                scanPercent = 0,
                scanRevision = it.scanRevision + 1,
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
    updateSeedDraft(page = HostPage.PASSPHRASE) {
        it.copy(
            passphraseLength = 0,
            passphraseReviewing = false,
            unicodeDigits = 0,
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
        updateSeedDraft(page = HostPage.WORDS) {
            it.copy(
                targetWords = total,
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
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
    updateSeedDraft {
        it.copy(
            editingWord = position,
            prefixLength = 0,
            inputRevision = it.inputRevision + 1,
            wordsRejected = false,
        )
    }
}

internal fun SessionController.cancelWordEditImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.WORDS || state.value.seedDraft.editingWord == null) return
    prefix?.clear()
    updateSeedDraft { it.copy(editingWord = null, prefixLength = 0, inputRevision = it.inputRevision + 1) }
}

internal fun SessionController.requestWordTargetImpl(total: Int) {
    checkOwner()
    val current = state.value
    val draft = current.seedDraft
    if (!available() || current.page != HostPage.WORDS || (total != 12 && total != 24) || total == draft.targetWords) return
    if (total == 24 || draft.wordCount <= 12) applyWordTarget(total, preserveWords = true)
    else updateSeedDraft { it.copy(pendingWordTarget = total) }
}

internal fun SessionController.confirmWordTargetImpl() {
    checkOwner()
    val total = state.value.seedDraft.pendingWordTarget ?: return
    if (available() && state.value.page == HostPage.WORDS) applyWordTarget(total, preserveWords = false)
}

internal fun SessionController.cancelWordTargetImpl() {
    checkOwner()
    if (state.value.page == HostPage.WORDS) updateSeedDraft { it.copy(pendingWordTarget = null) }
}

private fun SessionController.applyWordTarget(total: Int, preserveWords: Boolean) {
    prefix?.clear()
    submit(work = {
        if (preserveWords) requireEntry().resizeWordTarget(total.toUInt())
        else requireEntry().beginWords(total.toUInt())
    }) {
        if (!preserveWords) shownWords?.wipe()
        updateSeedDraft {
            it.copy(
                targetWords = total,
                wordCount = if (preserveWords) it.wordCount else 0,
                editingWord = null,
                pendingWordTarget = null,
                wordsRejected = false,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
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
            updateSeedDraft(page = HostPage.PASSPHRASE_CHOICE) { it.copy(wordsRejected = false) }
        } else {
            prefix?.clear()
            updateSeedDraft { it.copy(wordsRejected = true, prefixLength = 0, inputRevision = it.inputRevision + 1) }
        }
    }
}

internal fun SessionController.typeLetterImpl(letter: Char) {
    checkOwner()
    if (available() && state.value.page == HostPage.WORDS && prefix?.appendLetter(letter) == true) {
        updateSeedDraft {
            it.copy(
                prefixLength = requireNotNull(prefix).length,
                inputRevision = it.inputRevision + 1,
            )
        }
    }
}

internal fun SessionController.deletePrefixImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.WORDS) {
        prefix?.deleteLast()
        updateSeedDraft { it.copy(prefixLength = prefix?.length ?: 0, inputRevision = it.inputRevision + 1) }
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
    updateSeedDraft { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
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
        updateSeedDraft {
            it.copy(
                wordCount = if (editing == null) position + 1 else it.wordCount,
                editingWord = null,
                wordsRejected = false,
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
        updateSeedDraft {
            it.copy(
                wordCount = 0,
                editingWord = null,
                pendingWordTarget = null,
                prefixLength = 0,
                inputRevision = it.inputRevision + 1,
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
        updateSeedDraft { it.copy(passphraseLength = input.characterCount, passphraseRevision = input.revision) }
    } else update { it.copy(error = HostError.INVALID_CODEPOINT) }
}

internal fun SessionController.deleteScalarImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.PASSPHRASE && !state.value.seedDraft.passphraseReviewing) {
        typedPassphrase?.deleteLast()
        updateSeedDraft {
            it.copy(
                passphraseLength = typedPassphrase?.characterCount ?: 0,
                passphraseRevision = typedPassphrase?.revision ?: 0uL,
            )
        }
    }
}

internal fun SessionController.typeUnicodeDigitImpl(digit: Int) {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || state.value.seedDraft.passphraseReviewing || digit !in 0..15 || unicodeLength == 6) return
    unicodeScalar = (unicodeScalar shl 4) or digit
    unicodeLength++
    updateSeedDraft { it.copy(unicodeDigits = unicodeLength) }
}

internal fun SessionController.deleteUnicodeDigitImpl() {
    checkOwner()
    if (available() && !state.value.seedDraft.passphraseReviewing && unicodeLength > 0) {
        unicodeScalar = unicodeScalar ushr 4
        unicodeLength--
        updateSeedDraft { it.copy(unicodeDigits = unicodeLength) }
    }
}

internal fun SessionController.commitUnicodeImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || unicodeLength == 0) return
    typeScalar(unicodeScalar)
    resetUnicode()
    updateSeedDraft { it.copy(unicodeDigits = 0) }
}

internal fun SessionController.clearPassphraseImpl() {
    checkOwner()
    if (!available()) return
    typedPassphrase?.clear()
    resetUnicode()
    updateSeedDraft { it.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0) }
}

internal fun SessionController.backToPassphraseChoiceImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE) return
    typedPassphrase?.close(); typedPassphrase = null
    resetUnicode()
    updateSeedDraft(page = HostPage.PASSPHRASE_CHOICE) {
        it.copy(
            passphraseLength = 0,
            passphraseReviewing = false,
            unicodeDigits = 0,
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
    updateSeedDraft { it.copy(passphraseReviewing = true, passphraseRevision = typedPassphrase?.revision ?: 0uL) }
}

internal fun SessionController.resumePassphraseEditingImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.seedDraft.passphraseReviewing) return
    typedPassphrase?.resumeEditing()
    updateSeedDraft { it.copy(passphraseReviewing = false, passphraseRevision = typedPassphrase?.revision ?: 0uL) }
}

internal fun SessionController.confirmTypedPassphraseImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.PASSPHRASE || !state.value.seedDraft.passphraseReviewing) return
    val (input, token) = requireNotNull(typedPassphrase).takeReviewed()
    typedPassphrase = null
    updateSeedDraft { it.copy(passphraseLength = 0, passphraseReviewing = false, passphraseRevision = 0uL) }
    choosePassphraseInputImpl(input, token)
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
    if (directTemporaryImport) {
        endSession()
        return
    }
    submit(work = {
        entry?.endImport()
        entry?.close()
        entry = SeedEntry()
    }) {
        updateSeedDraft(page = HostPage.IMPORT) {
            it.copy(
                wordCount = 0,
                targetWords = 0,
                pendingWordTarget = null,
                editingWord = null,
                wordsRejected = false,
                prefixLength = 0,
            )
        }
    }
}

internal fun SessionController.pushWordImpl(index: UShort) = submit(work = {
    requireEntry().pushWord(index)
    requireEntry().wordCount().toInt()
}) { count -> updateSeedDraft { it.copy(wordCount = count) } }

internal fun SessionController.popWordImpl() {
    checkOwner()
    val draft = state.value.seedDraft
    if (!available() || draft.editingWord != null || draft.pendingWordTarget != null) return
    prefix?.clear()
    updateSeedDraft { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
    submit(work = {
        requireEntry().popWord()
        requireEntry().wordCount().toInt()
    }) { count ->
        shownWords?.clear(count)
        updateSeedDraft { it.copy(wordCount = count, wordsRejected = false) }
    }
}

internal fun SessionController.finishWordsImpl() = submit(work = { requireEntry().finishWords() }) {
    update { it.copy(page = HostPage.PASSPHRASE_CHOICE) }
}

internal fun SessionController.chooseEmptyPassphraseImpl() {
    submit(work = {
        requireEntry().chooseEmptyPassphrase()
    }, then = {
        seedEnrollmentSelection?.let { (account, type) -> establishSeedWallet(account, type) }
    }) { publicFingerprint ->
        publishFingerprint(publicFingerprint, passphraseUsed = false)
    }
}

private fun SessionController.choosePassphraseInputImpl(
    input: org.oms.signer.bindings.PassphraseInput,
    token: ULong,
) {
    submit(cleanup = {
        input.endInput()
        input.destroy()
    }, work = {
        requireEntry().choosePassphraseInput(input, token)
    }, then = {
        seedEnrollmentSelection?.let { (account, type) -> establishSeedWallet(account, type) }
    }) { publicFingerprint ->
        publishFingerprint(publicFingerprint, passphraseUsed = true)
    }
}

private fun SessionController.publishFingerprint(publicFingerprint: ByteArray, passphraseUsed: Boolean) {
    clearInputBuffers()
    fingerprint = publicFingerprint
    val text = publicFingerprint.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
    update {
        it.copy(
            page = HostPage.FINGERPRINT,
            fingerprint = text,
            seedDraft = it.seedDraft.copy(
                passphraseUsed = passphraseUsed,
                passphraseLength = 0,
                passphraseReviewing = false,
                unicodeDigits = 0,
            ),
        )
    }
}

internal fun SessionController.confirmFingerprintImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.FINGERPRINT) return
    if (requireSessionNetwork() == null) return
    showAccountSelection(HostPage.FINGERPRINT, SessionController.SEED_ACCOUNT_TYPES)
}

private data class EstablishedSeedWallet(
    val snapshot: org.oms.signer.bindings.WalletSnapshot,
    val receiveAddress: String?,
    val enrollment: org.oms.signer.bindings.PublicWalletAccount?,
    val xpub: String?,
)

internal fun SessionController.establishSeedWallet(account: UInt, type: AccountType) {
    val network = requireSessionNetwork() ?: return
    submit(work = {
        val established = requireEntry().confirmWithType(requireNotNull(fingerprint), network, account, type)
        wallet = established
        entry?.close()
        entry = null
        val snapshot = established.snapshot()
        EstablishedSeedWallet(
            snapshot = snapshot,
            receiveAddress = if (snapshot.descriptor.isEmpty()) null else established.address(AddressChain.RECEIVE, 0u),
            enrollment = publishEnrollmentAccount(established),
            xpub = runCatching { established.exportAccount().xpub }.getOrNull(),
        )
    }, then = {
        previewImportedEnrollmentPolicy()
    }) { result ->
        if (checkWalletNetwork(result.snapshot)) {
            update {
                it.copy(
                    page = HostPage.WALLET,
                    accountSelection = null,
                    wallet = result.snapshot,
                    receiveAddress = result.receiveAddress,
                    walletXpub = result.xpub,
                    seedDraft = it.seedDraft.copy(wordCount = 0),
                    cardSession = it.cardSession.copy(cardMode = false, identityKey = null),
                    enrollmentAccount = result.enrollment,
                )
            }
        }
    }
}
