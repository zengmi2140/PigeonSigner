package org.oms.signer.session

import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardModel
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.input.WordPrefix

internal fun CardInitFlow.startDisplayImpl() {
    val reviewing = ready(CardInitStage.REENTER)
    if (!reviewing && !ready(CardInitStage.COPY_GUIDE)) return
    val current = generation ?: return
    val count = view.wordCount
    clearShownWords()
    clearReentryWords()
    closePrefix()
    publish(view.copy(position = 0, enteredWords = 0, editingPosition = null,
        prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
    launch(work = {
        current.resetVerification()
        val bytes = ByteArray(count * 2)
        try {
            for (position in 0 until count) {
                val index = current.wordAt(position)
                require(index in 0..2047)
                bytes[position * 2] = index.toByte()
                bytes[position * 2 + 1] = (index shr 8).toByte()
            }
            bytes
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }, discard = { it.fill(0) }) { result ->
        result.onSuccess {
            shownWords = it
            clearReentryWords()
            closePrefix()
            publish(view.copy(stage = CardInitStage.SHOW_WORD, position = 0, enteredWords = 0,
                editingPosition = null, reviewing = reviewing,
                backupShown = true, wordRevision = view.wordRevision + 1, notice = null))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.nextWordImpl() {
    if (!ready(CardInitStage.SHOW_WORD)) return
    showReentry()
}

internal fun CardInitFlow.restartVerificationImpl() {
    if (!ready(CardInitStage.REENTER)) return
    startReentry()
}

internal fun CardInitFlow.previousWordImpl() {
    if (!ready(CardInitStage.SHOW_WORD)) return
    returnToSource()
}

internal fun CardInitFlow.startReentry() {
    val current = generation ?: return
    closePrefix()
    launch(work = current::resetVerification) { result ->
        result.onSuccess { showReentry() }.onFailure(::stop)
    }
}

private fun CardInitFlow.showReentry(notice: CardInitNotice? = null) {
    clearShownWords()
    clearReentryWords()
    closePrefix()
    prefix = WordPrefix(dictionary)
    reentryWords = EnteredWords()
    publish(view.copy(stage = CardInitStage.REENTER, position = 0, enteredWords = 0,
        editingPosition = null, prefixLength = 0, reviewing = false,
        inputRevision = view.inputRevision + 1, wordRevision = view.wordRevision + 1, notice = notice))
}

internal fun CardInitFlow.typeLetterImpl(letter: Char) {
    if (!wordInput()) return
    if (prefix?.appendLetter(letter) == true) publishPrefix()
}

internal fun CardInitFlow.deleteLetterImpl() {
    if (!wordInput()) return
    prefix?.deleteLast()
    publishPrefix()
}

private fun CardInitFlow.publishPrefix() = publish(view.copy(prefixLength = prefix?.length ?: 0,
    inputRevision = view.inputRevision + 1, notice = null))

private fun CardInitFlow.wordInput() = ready(CardInitStage.REENTER) || ready(CardInitStage.BACKUP_WORDS)

internal fun CardInitFlow.selectWordImpl(index: Int, revision: Long) {
    if (!wordInput() || revision != view.inputRevision) return
    if (index !in 0..2047 || prefix?.matchesIndex(index) != true) {
        publish(view.copy(notice = CardInitNotice(CardInitProblem.INVALID_WORD)))
        return
    }
    prefix?.clear()
    publish(view.copy(prefixLength = 0, inputRevision = view.inputRevision + 1))
    if (view.stage == CardInitStage.REENTER) selectReentry(index) else selectBackupWord(index)
}

private fun CardInitFlow.selectReentry(index: Int) {
    val current = generation ?: return
    val editing = view.editingPosition
    if (editing == null && view.enteredWords >= view.wordCount) return
    val pos = editing ?: view.enteredWords
    launch(work = {
        current.setVerificationWord(pos, index)
        val scratch = EnteredWords.scratch()
        try {
            EnteredWords.store(scratch, index)
            scratch
        } catch (failure: Throwable) {
            scratch.fill(0)
            throw failure
        }
    }, discard = { it.fill(0) }) { result ->
        result.onSuccess { scratch ->
            reentryWords?.take(pos, scratch) ?: scratch.fill(0)
            val nextEntered = if (editing == null) pos + 1 else view.enteredWords
            publish(view.copy(enteredWords = nextEntered, editingPosition = null,
                position = nextEntered, prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.editReentryWordImpl(position: Int) {
    if (!ready(CardInitStage.REENTER) || view.notice?.problem == CardInitProblem.BACKUP_MISMATCH ||
        position !in 0 until view.enteredWords) return
    prefix?.clear()
    publish(view.copy(editingPosition = position, position = position, prefixLength = 0,
        inputRevision = view.inputRevision + 1, notice = null))
}

internal fun CardInitFlow.cancelReentryEditImpl() {
    if (!ready(CardInitStage.REENTER) || view.editingPosition == null) return
    prefix?.clear()
    publish(view.copy(editingPosition = null, position = view.enteredWords, prefixLength = 0,
        inputRevision = view.inputRevision + 1))
}

internal fun CardInitFlow.confirmReentryWordsImpl() {
    if (!ready(CardInitStage.REENTER) || view.enteredWords != view.wordCount ||
        view.editingPosition != null || view.notice?.problem == CardInitProblem.BACKUP_MISMATCH) return
    val current = generation ?: return
    launch(work = { current.verifyBackup() }) { result ->
        result.onSuccess {
            clearReentryWords()
            closePrefix()
            publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, enteredWords = 0,
                editingPosition = null, position = 0, prefixLength = 0, notice = null))
        }.onFailure { failure ->
            if (failure is CardInitException.BackupMismatch) {
                showReentry(CardInitNotice(CardInitProblem.BACKUP_MISMATCH))
            } else stop(failure)
        }
    }
}

internal fun CardInitFlow.undoWordImpl() {
    if (ready(CardInitStage.REENTER) && view.enteredWords > 0 && view.editingPosition == null) {
        val last = view.enteredWords - 1
        prefix?.clear()
        reentryWords?.clear(last)
        publish(view.copy(enteredWords = last, position = last, prefixLength = 0,
            inputRevision = view.inputRevision + 1, notice = null))
        return
    }
    if (!ready(CardInitStage.BACKUP_WORDS) || view.enteredWords == 0 || view.editingPosition != null ||
        view.pendingWordCount != null) return
    val current = backup ?: return
    prefix?.clear()
    launch(work = { current.popWord(); current.wordCount() }) { result ->
        result.onSuccess {
            backupWords?.clear(it)
            publish(view.copy(enteredWords = it, prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.startBackupWordsImpl(count: Int) {
    if (!ready(CardInitStage.BACKUP_ENTRY) || (count != 12 && count != 24)) return
    val current = backup ?: return
    launch(work = { current.beginWords(count) }) { result ->
        result.onSuccess {
            closePrefix()
            prefix = WordPrefix(dictionary)
            backupWords?.close()
            backupWords = EnteredWords()
            publish(view.copy(stage = CardInitStage.BACKUP_WORDS, wordCount = count, enteredWords = 0,
                editingPosition = null, pendingWordCount = null,
                prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
        }.onFailure(::stop)
    }
}

private fun CardInitFlow.selectBackupWord(index: Int) {
    val current = backup ?: return
    val editing = view.editingPosition
    if (view.pendingWordCount != null || (editing == null && view.enteredWords == view.wordCount)) return
    // The display shows what Rust holds, read back after the change, never the tapped candidate.
    launch(work = {
        val scratch = EnteredWords.scratch()
        try {
            val position = if (editing != null) {
                current.replaceWord(editing, index)
                editing
            } else {
                current.pushWord(index)
                current.wordCount() - 1
            }
            EnteredWords.store(scratch, current.wordAt(position))
            position to scratch
        } catch (failure: Throwable) {
            scratch.fill(0)
            throw failure
        }
    }, discard = { it.second.fill(0) }) { result ->
        result.onSuccess { (position, scratch) ->
            backupWords?.take(position, scratch) ?: scratch.fill(0)
            publish(view.copy(enteredWords = if (editing == null) position + 1 else view.enteredWords,
                editingPosition = null, notice = null))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.editBackupWordImpl(position: Int) {
    if (!ready(CardInitStage.BACKUP_WORDS) || view.pendingWordCount != null || position !in 0 until view.enteredWords) return
    prefix?.clear()
    publish(view.copy(editingPosition = position, prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
}

internal fun CardInitFlow.cancelBackupEditImpl() {
    if (!ready(CardInitStage.BACKUP_WORDS) || view.editingPosition == null) return
    prefix?.clear()
    publish(view.copy(editingPosition = null, prefixLength = 0, inputRevision = view.inputRevision + 1))
}

internal fun CardInitFlow.requestBackupWordCountImpl(count: Int) {
    if (!ready(CardInitStage.BACKUP_WORDS) || (count != 12 && count != 24) || count == view.wordCount) return
    if (count == 24 || view.enteredWords <= 12) applyBackupWordCount(count, preserveWords = true)
    else publish(view.copy(pendingWordCount = count))
}

internal fun CardInitFlow.confirmBackupWordCountImpl() {
    val count = view.pendingWordCount ?: return
    if (ready(CardInitStage.BACKUP_WORDS)) applyBackupWordCount(count, preserveWords = false)
}

internal fun CardInitFlow.cancelBackupWordCountImpl() {
    if (ready(CardInitStage.BACKUP_WORDS) && view.pendingWordCount != null) publish(view.copy(pendingWordCount = null))
}

private fun CardInitFlow.applyBackupWordCount(count: Int, preserveWords: Boolean) {
    val current = backup ?: return
    prefix?.clear()
    launch(work = {
        if (preserveWords) current.resizeWordTarget(count)
        else current.beginWords(count)
    }) { result ->
        result.onSuccess {
            if (!preserveWords) backupWords?.wipe()
            publish(view.copy(
                wordCount = count,
                enteredWords = if (preserveWords) view.enteredWords else 0,
                editingPosition = null,
                pendingWordCount = null,
                prefixLength = 0,
                inputRevision = view.inputRevision + 1,
                notice = null,
            ))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.confirmBackupWordsImpl() {
    if (!ready(CardInitStage.BACKUP_WORDS) || view.enteredWords != view.wordCount ||
        view.editingPosition != null || view.pendingWordCount != null) return
    val current = backup ?: return
    launch(work = {
        try {
            current.finishWords()
            true
        } catch (failure: CardInitException.InvalidChecksum) {
            false
        }
    }) { result ->
        result.onSuccess { valid ->
            if (valid) {
                backupWords?.wipe()
                closePrefix()
                publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, notice = null))
            } else {
                prefix?.clear()
                publish(view.copy(prefixLength = 0, inputRevision = view.inputRevision + 1,
                    notice = CardInitNotice(CardInitProblem.INVALID_CHECKSUM)))
            }
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.resetBackupWordsImpl() {
    if (!ready(CardInitStage.BACKUP_WORDS)) return
    val current = backup ?: return
    prefix?.clear()
    launch(work = { current.clearWords() }) { result ->
        result.onSuccess {
            backupWords?.wipe()
            publish(view.copy(enteredWords = 0, editingPosition = null, pendingWordCount = null, prefixLength = 0,
                inputRevision = view.inputRevision + 1))
        }.onFailure(::stop)
    }
}

// Passphrase & material.
internal fun CardInitFlow.skipPassphraseImpl() {
    if (!ready(CardInitStage.PASSPHRASE_CHOICE)) return
    if (view.source == CardInitSource.GENERATE) finishGenerationWithoutPassphrase()
    else chooseBackupEmptyPassphrase()
}

internal fun CardInitFlow.enterPassphraseImpl() {
    if (!ready(CardInitStage.PASSPHRASE_CHOICE)) return
    closeDrafts()
    draft = SecretPassphrase()
    publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
}

private fun CardInitFlow.activeDraft(): SecretPassphrase? = when (view.stage) {
    CardInitStage.PASSPHRASE -> draft
    CardInitStage.PASSPHRASE_REPEAT -> repeatDraft
    else -> null
}

private fun CardInitFlow.passphraseStage() = ready(CardInitStage.PASSPHRASE) || ready(CardInitStage.PASSPHRASE_REPEAT)
private fun CardInitFlow.passphraseInput() = passphraseStage() && !view.passphraseReviewing

internal fun CardInitFlow.typeScalarImpl(point: Int) {
    if (!passphraseInput()) return
    val input = activeDraft() ?: return
    if (input.appendScalar(point)) publish(view.copy(passphraseLength = input.characterCount, passphraseRevision = input.revision, notice = null))
    else publish(view.copy(notice = CardInitNotice(CardInitProblem.INVALID_CODEPOINT)))
}

internal fun CardInitFlow.deleteScalarImpl() {
    if (!passphraseInput()) return
    activeDraft()?.deleteLast()
    publish(view.copy(passphraseLength = activeDraft()?.characterCount ?: 0, passphraseRevision = activeDraft()?.revision ?: 0uL))
}

internal fun CardInitFlow.typeUnicodeDigitImpl(digit: Int) {
    if (!passphraseInput() || digit !in 0..15 || unicodeLength == 6) return
    unicodeScalar = (unicodeScalar shl 4) or digit
    unicodeLength++
    publish(view.copy(unicodeDigits = unicodeLength))
}

internal fun CardInitFlow.deleteUnicodeDigitImpl() {
    if (!passphraseInput() || unicodeLength == 0) return
    unicodeScalar = unicodeScalar ushr 4
    unicodeLength--
    publish(view.copy(unicodeDigits = unicodeLength))
}

internal fun CardInitFlow.commitUnicodeImpl() {
    if (!passphraseInput() || unicodeLength == 0) return
    val point = unicodeScalar
    resetUnicode()
    publish(view.copy(unicodeDigits = 0))
    typeScalar(point)
}

internal fun CardInitFlow.clearPassphraseImpl() {
    if (!passphraseInput()) return
    activeDraft()?.clear()
    resetUnicode()
    publish(view.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0))
}

internal fun CardInitFlow.readPassphraseImpl(position: Int, revision: ULong): Int {
    if (!passphraseStage()) return -1
    return activeDraft()?.read(position, revision) ?: -1
}

internal fun CardInitFlow.submitPassphraseImpl() {
    if (!passphraseInput() || view.passphraseLength == 0 || unicodeLength != 0) return
    activeDraft()?.beginReview() ?: return
    publish(view.copy(passphraseReviewing = true, passphraseRevision = activeDraft()?.revision ?: 0uL))
}

internal fun CardInitFlow.resumePassphraseEditingImpl() {
    if (!passphraseStage() || !view.passphraseReviewing) return
    activeDraft()?.resumeEditing()
    publish(view.copy(passphraseReviewing = false, passphraseRevision = activeDraft()?.revision ?: 0uL))
}

internal fun CardInitFlow.submitAndConfirmRepeatPassphraseImpl() {
    if (!ready(CardInitStage.PASSPHRASE_REPEAT) || view.passphraseLength == 0 || unicodeLength != 0) return
    val repeat = repeatDraft ?: return
    if (!view.passphraseReviewing) repeat.beginReview()
    val (first, firstToken) = requireNotNull(draft).takeReviewed()
    val (second, secondToken) = try {
        repeat.takeReviewed()
    } catch (failure: Exception) {
        first.endInput()
        first.destroy()
        throw failure
    }
    closeDrafts()
    publish(view.copy(passphraseLength = 0, passphraseReviewing = false))
    finishGenerationWithPassphrase(first, firstToken, second, secondToken)
}

internal fun CardInitFlow.confirmPassphraseImpl() {
    if (!passphraseStage() || !view.passphraseReviewing || view.passphraseLength == 0 || unicodeLength != 0) return
    if (view.stage == CardInitStage.PASSPHRASE && view.source == CardInitSource.GENERATE) {
        repeatDraft?.close()
        repeatDraft = SecretPassphrase()
        publish(view.copy(stage = CardInitStage.PASSPHRASE_REPEAT, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
        return
    }
    if (view.stage == CardInitStage.PASSPHRASE_REPEAT) {
        val (first, firstToken) = requireNotNull(draft).takeReviewed()
        val (second, secondToken) = try {
            requireNotNull(repeatDraft).takeReviewed()
        } catch (failure: Exception) {
            first.endInput()
            first.destroy()
            throw failure
        }
        closeDrafts()
        publish(view.copy(passphraseLength = 0, passphraseReviewing = false))
        finishGenerationWithPassphrase(first, firstToken, second, secondToken)
        return
    }
    val (input, token) = requireNotNull(draft).takeReviewed()
    closeDrafts()
    publish(view.copy(passphraseLength = 0, passphraseReviewing = false))
    chooseBackupPassphraseInput(input, token)
}

private fun CardInitFlow.finishGenerationWithoutPassphrase() {
    val current = generation ?: return
    launch(work = { current.finishWithoutPassphrase(network, CardInitFlow.ACCOUNT) },
        discard = CardInitFlow::dispose) { result ->
        handleGenerationFinishResult(current, used = false, result = result)
    }
}

private fun CardInitFlow.finishGenerationWithPassphrase(
    passphrase: org.oms.signer.bindings.PassphraseInput,
    passphraseToken: ULong,
    confirmation: org.oms.signer.bindings.PassphraseInput,
    confirmationToken: ULong,
) {
    val current = generation
    if (current == null) {
        passphrase.endInput(); passphrase.destroy()
        confirmation.endInput(); confirmation.destroy()
        return
    }
    launch(
        work = {
            current.finishWithPassphrase(
                passphrase, passphraseToken, confirmation, confirmationToken, network, CardInitFlow.ACCOUNT,
            )
        },
        cleanup = {
            passphrase.endInput(); passphrase.destroy()
            confirmation.endInput(); confirmation.destroy()
        },
        discard = CardInitFlow::dispose,
    ) { result ->
        handleGenerationFinishResult(current, used = true, result = result)
    }
}

private fun CardInitFlow.handleGenerationFinishResult(
    current: CardInitGenerationPort,
    used: Boolean,
    result: Result<CardInitMaterialPort>,
) {
    result.onSuccess { handle ->
        generation = null
        CardInitFlow.dispose(current)
        acceptMaterial(handle, used, CardInitStage.FINGERPRINT)
    }.onFailure { failure ->
        when (failure) {
            is CardInitException.PassphraseMismatch -> reenterPassphrase(CardInitProblem.PASSPHRASE_MISMATCH)
            is CardInitException.InvalidPassphrase -> reenterPassphrase(CardInitProblem.INVALID_PASSPHRASE)
            else -> stop(failure)
        }
    }
}

private fun CardInitFlow.reenterPassphrase(problem: CardInitProblem) {
    closeDrafts()
    draft = SecretPassphrase()
    publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0,
        notice = CardInitNotice(problem)))
}

private fun CardInitFlow.chooseBackupEmptyPassphrase() {
    val current = backup ?: return
    launch(work = { current.chooseEmptyPassphrase(network, CardInitFlow.ACCOUNT) },
        discard = CardInitFlow::dispose) { result ->
        backup = null
        CardInitFlow.dispose(current)
        result.onSuccess { acceptMaterial(it, false, CardInitStage.FINGERPRINT) }.onFailure(::stop)
    }
}

private fun CardInitFlow.chooseBackupPassphraseInput(
    input: org.oms.signer.bindings.PassphraseInput,
    token: ULong,
) {
    val current = backup
    if (current == null) {
        input.endInput(); input.destroy()
        return
    }
    launch(
        work = { current.choosePassphraseInput(input, token, network, CardInitFlow.ACCOUNT) },
        cleanup = { input.endInput(); input.destroy() },
        discard = CardInitFlow::dispose,
    ) { result ->
        // Rust ends the entry whether or not derivation succeeds.
        backup = null
        CardInitFlow.dispose(current)
        result.onSuccess { acceptMaterial(it, true, CardInitStage.FINGERPRINT) }.onFailure(::stop)
    }
}

private fun CardInitFlow.acceptMaterial(handle: CardInitMaterialPort, used: Boolean, next: CardInitStage) {
    material = handle
    // B04/A-154: account() is an infallible clone on the Rust side, so an exception here is an
    // abnormal FFI failure; stop the flow like the account mismatch branch instead of letting
    // the exception escape the completion dispatch.
    runCatching { handle.account() }
        .onFailure(::stop)
        .onSuccess { account ->
            if (account.network != network || account.account != CardInitFlow.ACCOUNT) {
                stop(IllegalStateException("Initialization account does not match the session"))
                return
            }
            publish(view.copy(stage = next, account = account, passphraseUsed = used, passphraseLength = 0, passphraseReviewing = false,
                unicodeDigits = 0, notice = null))
            if (next == CardInitStage.IDENTIFY && model != CardModel.KEYCARD4) prepareWrite()
        }
}

internal fun CardInitFlow.backFromPassphraseImpl() {
    when {
        passphraseStage() && view.passphraseReviewing -> resumePassphraseEditingImpl()
        ready(CardInitStage.PASSPHRASE_REPEAT) -> {
            closeDrafts()
            draft = SecretPassphrase()
            publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
        }
        ready(CardInitStage.PASSPHRASE) -> {
            closeDrafts()
            publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
        }
    }
}

internal fun CardInitFlow.confirmFingerprintImpl() {
    if (!ready(CardInitStage.FINGERPRINT)) return
    if (model == CardModel.KEYCARD4) showPin(CardInitPinKind.EXISTING, null, null)
    else prepareWrite()
}

internal fun CardInitFlow.returnToSource() {
    epoch++
    clearShownWords(); clearReentryWords(); closePrefix(); closeDrafts(); clearFirstPin()
    generation?.let(CardInitFlow::dispose); generation = null
    backup?.let(CardInitFlow::dispose); backup = null
    backupWords?.close(); backupWords = null
    discardMaterial()
    retryingRandom = false; freshRandom = false
    publish(view.copy(position = 0, enteredWords = 0, editingPosition = null, pendingWordCount = null,
        prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
    val setup = setupSession
    launch(work = { if (model != CardModel.KEYCARD4) setup?.discardGeneration() }) { result ->
        result.onSuccess {
            publish(CardInitView(stage = CardInitStage.SOURCE, model = model, setupComplete = true,
                backupShown = view.backupShown, wordRevision = view.wordRevision + 1, tapToken = ++tapCounter))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.rejectFingerprintImpl() {
    if (!ready(CardInitStage.FINGERPRINT)) return
    val old = material
    material = null
    if (old != null) CardInitFlow.dispose(old)
    launch(work = { cardPorts.backupEntry().also { it.beginWords(12) } }, discard = CardInitFlow::dispose) { result ->
        result.onSuccess {
            backup = it
            closePrefix()
            prefix = WordPrefix(dictionary)
            backupWords?.close()
            backupWords = EnteredWords()
            publish(view.copy(stage = CardInitStage.BACKUP_WORDS, account = null, passphraseUsed = false,
                wordCount = 12, enteredWords = 0, editingPosition = null, pendingWordCount = null,
                prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
        }.onFailure(::stop)
    }
}
