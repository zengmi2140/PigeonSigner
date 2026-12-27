package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.input.WordPrefix

/**
 * Card initialization navigation (docs/zh-CN/protocols/satochip.md initialization, docs/zh-CN/design/page-flow.md). Rust owns every secret; this class
 * holds only opaque handles, wipeable input buffers and public progress.
 */
class CardInitFlow internal constructor(
    private val ports: CardInitPorts,
    internal val host: CardInitHost,
    internal val network: AppNetwork,
    initialModel: CardModel? = null,
) : SessionSubflow {
    internal val cardPorts: CardInitPorts get() = ports
    internal var view = CardInitView()
    /** Placeholder until [modelResolved]; only pages shared by both Satochip versions may show before then. */
    internal var model: CardModel = initialModel ?: CardModel.SATOCHIP_V0_12
    /** True once the version was handed in or settled by the first read-only tap. */
    internal var modelResolved = initialModel != null
    internal var dictionary: List<String> = emptyList()
    internal var generation: CardInitGenerationPort? = null
    internal var backup: CardInitBackupPort? = null
    internal var material: CardInitMaterialPort? = null
    internal var session: CardInitSessionPort? = null
    internal var wallet: KeycardWalletPort? = null
    internal var setupSession: CardSetupPort? = null
    internal var retryingRandom = false
    internal var freshRandom = false
    internal var prefix: WordPrefix? = null
    internal var draft: SecretPassphrase? = null
    internal var repeatDraft: SecretPassphrase? = null
    internal var firstPin: PendingCardPin? = null
    internal var shownWords: ByteArray? = null
    internal var reentryWords: EnteredWords? = null
    internal var backupWords: EnteredWords? = null
    internal var inFlight = false
    private var generating = false
    internal var epoch = 0L
    internal var tapCounter = 0L
    internal var unicodeScalar = 0
    internal var unicodeLength = 0
    @Volatile internal var closed = false
    /** Rust erases the retained material on the session's first successful connect. */
    internal var sessionConnected = false
    internal var expectedIdentity: ByteArray? = null
    internal var setupCompletedIdentity: ByteArray? = null
    internal var recovery: CardSetupRecovery? = null
    private var recoveryChannel: CardChannel? = null
    internal val checkingInterruptedWrite get() = recovery?.step == CardSetupRecoveryStep.CHECK_SEED
    internal val restartingInterruptedSeed get() = recovery?.step == CardSetupRecoveryStep.RESTART_SEED

    val current: CardInitView get() = view

    internal fun verifiedSatochipIdentity(): String? =
        expectedIdentity?.takeIf { view.stage == CardInitStage.RESULT && view.outcome == org.oms.signer.bindings.CardInitOutcome.READBACK_MATCHED }
            ?.let(::initKeyHex)

    internal fun start(words: List<String>) {
        host.checkOwner()
        require(words.size == 2048)
        dictionary = words
        closed = false
        epoch++
        inFlight = false
        val keycard = model == CardModel.KEYCARD4
        publish(CardInitView(stage = if (keycard) CardInitStage.SOURCE else CardInitStage.IDENTIFY,
            model = model, setupComplete = keycard))
    }

    internal fun restore(words: List<String>, resume: CardSetupRecovery) {
        start(words)
        recovery = resume
        expectedIdentity = resume.identity?.copyOf()
        when (resume.step) {
            CardSetupRecoveryStep.CHECK_SEED -> publish(view.copy(stage = CardInitStage.PIN,
                setupComplete = true, account = resume.account, pinKind = CardInitPinKind.EXISTING,
                outcome = CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
            CardSetupRecoveryStep.UNKNOWN_SEED -> publish(view.copy(stage = CardInitStage.STOPPED,
                outcome = CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
            CardSetupRecoveryStep.UNKNOWN_SETUP -> publish(view.copy(stage = CardInitStage.STOPPED,
                notice = CardInitNotice(CardInitProblem.SETUP_RESULT_UNKNOWN), outcome = CardInitOutcome.SEED_NOT_SENT))
            else -> Unit
        }
    }

    internal fun recoveryAfterTeardown(): () -> CardSetupRecovery {
        val writeSession = session
        val keycardWallet = wallet
        val unfinishedSetup = setupSession.takeUnless { view.setupComplete }
        val account = view.account
        val identity = expectedIdentity?.copyOf()
        return {
            val mayHaveWritten = runCatching {
                (writeSession != null && writeSession.outcome() != CardInitOutcome.SEED_NOT_SENT) ||
                    keycardWallet?.attempted() == true
            }.getOrDefault(true)
            when {
                unfinishedSetup != null && runCatching { unfinishedSetup.setupSent() }.getOrDefault(true) ->
                    CardSetupRecovery(CardSetupRecoveryStep.UNKNOWN_SETUP, model, network)
                mayHaveWritten && identity != null && account != null ->
                    CardSetupRecovery(CardSetupRecoveryStep.CHECK_SEED, model, network, identity, account)
                mayHaveWritten -> CardSetupRecovery(CardSetupRecoveryStep.UNKNOWN_SEED, model, network)
                else -> CardSetupRecovery(CardSetupRecoveryStep.RESTART_SEED, model, network, identity)
            }
        }
    }

    internal fun readInterruptedWrite(channel: CardChannel) {
        val resume = recovery ?: run { channel.close(); return }
        val pin = firstPin ?: run { channel.close(); return }
        recoveryChannel = channel
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true))
        launch(work = { ports.verifyInterruptedWrite(channel, pin, resume) },
            cleanup = { pin.cancel(); channel.close() }) { result ->
            recoveryChannel = null
            firstPin = null
            result.onSuccess { matched ->
                publish(view.copy(stage = if (matched) CardInitStage.RESULT else CardInitStage.STOPPED,
                    writing = false, notice = if (matched) null else CardInitNotice(CardInitProblem.WALLET_NOT_WRITTEN),
                    outcome = if (matched) CardInitOutcome.READBACK_MATCHED else CardInitOutcome.SEED_NOT_SENT))
            }.onFailure { failure ->
                val problem = noticeFor(failure)
                val terminal = problem.problem in setOf(CardInitProblem.READBACK_MISMATCH, CardInitProblem.PIN_BLOCKED)
                publish(view.copy(stage = if (terminal) CardInitStage.STOPPED else CardInitStage.PIN,
                    writing = false, notice = problem, pinRevision = view.pinRevision + 1))
            }
        }
    }

    /** Backup entry canvas read; -1 outside the entry page or past the entered words. */
    fun backupWord(position: Int): Int {
        val words = backupWords ?: return -1
        if (closed || view.stage != CardInitStage.BACKUP_WORDS || position !in 0 until view.enteredWords) return -1
        return words[position]
    }

    /** Reentry confirmation canvas read; -1 outside the reentry page or past the entered words. */
    fun reentryWord(position: Int): Int {
        val words = reentryWords ?: return -1
        if (closed || view.stage != CardInitStage.REENTER || position !in 0 until view.enteredWords) return -1
        return words[position]
    }

    /** The canvas reads one index at a time; no indices are exposed outside the display page. */
    fun displayedWord(position: Int): Int {
        val bytes = shownWords ?: return -1
        if (closed || view.stage != CardInitStage.SHOW_WORD || position !in 0 until bytes.size / 2) return -1
        return (bytes[position * 2].toInt() and 0xff) or ((bytes[position * 2 + 1].toInt() and 0xff) shl 8)
    }

    // Source choice.
    fun chooseGenerate() {
        if (!ready(CardInitStage.SOURCE) || (!view.setupComplete && view.cardRandom == null)) return
        if (model == CardModel.KEYCARD4) {
            // Keycard always mixes card randomness, so the first tap of the round comes
            // before any word exists. Two-step P35: show ready overview, then tap on request.
            freshRandom = true
            retryingRandom = true
            publish(view.copy(stage = CardInitStage.CARD_ENTROPY, source = CardInitSource.GENERATE,
                cardRandom = null, waitingForTap = false, notice = null))
        } else {
            val setup = setupSession ?: return
            freshRandom = true
            retryingRandom = true
            publish(view.copy(stage = CardInitStage.CARD_ENTROPY, source = CardInitSource.GENERATE,
                cardRandom = null, waitingForTap = false, notice = null))
            if (!setup.hasSessionPin()) showPin(CardInitPinKind.EXISTING, null, null)
        }
    }

    internal fun generateSatochipMnemonic() {
        val setup = setupSession ?: return
        launch(work = { setup.generateMnemonic() }, discard = ::dispose, generating = true) { result ->
            result.onSuccess {
                generation = it
                retryingRandom = false
                publish(view.copy(stage = CardInitStage.COPY_GUIDE, source = CardInitSource.GENERATE,
                    setupComplete = true, wordCount = 24, position = 0, notice = null))
            }.onFailure(::stop)
        }
    }

    fun chooseBackup() {
        if (!ready(CardInitStage.SOURCE) || (!view.setupComplete && view.cardRandom == null)) return
        val setup = setupSession
        launch(work = {
            if (model != CardModel.KEYCARD4 && setup != null) {
                check(setup.finishSetupForImport() == CardInitStep.COMPLETED)
            }
            ports.backupEntry().also { it.beginWords(12) }
        }, discard = ::dispose) { result ->
            result.onSuccess {
                backup = it
                closePrefix()
                prefix = WordPrefix(dictionary)
                backupWords?.close()
                backupWords = EnteredWords()
                publish(view.copy(stage = CardInitStage.BACKUP_WORDS, source = CardInitSource.BACKUP,
                    setupComplete = true, wordCount = 12, enteredWords = 0,
                    editingPosition = null, pendingWordCount = null,
                    prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
            }.onFailure(::stop)
        }
    }

    fun confirmPhoneOnly() {
        if (!ready(CardInitStage.CARD_ENTROPY_NOTICE) || view.waitingForTap) return
        val setup = setupSession ?: return
        launch(work = { check(setup.confirmPhoneOnly() == CardInitStep.COMPLETED) }, generating = true) { result ->
            result.onSuccess { retryingRandom = false; generateSatochipMnemonic() }.onFailure(::stop)
        }
    }

    fun retryCardRandom() {
        if (!ready(CardInitStage.CARD_ENTROPY_NOTICE) || view.waitingForTap || view.cardRandom != CardRandomAvailability.FAILED) return
        retryingRandom = true
        freshRandom = false
        if (view.cardRandomRetryPinRequired) showPin(CardInitPinKind.EXISTING, null, null)
        else waitForTap()
    }

    // Seed display, verification, backup entry & passphrase forwarders.
    fun startDisplay() = startDisplayImpl()
    fun nextWord() = nextWordImpl()
    /** 「重新核对」: drop the answers entered so far and start again at the first word. */
    fun restartVerification() = restartVerificationImpl()
    fun previousWord() = previousWordImpl()
    fun canTypeLetter(letter: Char): Boolean = !closed && prefix?.canAppend(letter) == true
    fun matchesWord(publicWord: String): Boolean = !closed && prefix?.matches(publicWord) == true
    fun typeLetter(letter: Char) = typeLetterImpl(letter)
    fun deleteLetter() = deleteLetterImpl()
    /** [revision] stops a delayed candidate callback from selecting for a newer prefix. */
    fun selectWord(index: Int, revision: Long) = selectWordImpl(index, revision)
    fun undoWord() = undoWordImpl()
    fun editReentryWord(position: Int) = editReentryWordImpl(position)
    fun cancelReentryEdit() = cancelReentryEditImpl()
    fun confirmReentryWords() = confirmReentryWordsImpl()
    fun editBackupWord(position: Int) = editBackupWordImpl(position)
    fun cancelBackupEdit() = cancelBackupEditImpl()
    /** Switching with words entered waits for [confirmBackupWordCount]; the switch always clears them. */
    fun requestBackupWordCount(count: Int) = requestBackupWordCountImpl(count)
    fun confirmBackupWordCount() = confirmBackupWordCountImpl()
    fun cancelBackupWordCount() = cancelBackupWordCountImpl()
    /** Validation runs only on the user's request; a bad checksum keeps entered backup words for positional editing. */
    fun confirmBackupWords() = confirmBackupWordsImpl()
    fun skipPassphrase() = skipPassphraseImpl()
    fun enterPassphrase() = enterPassphraseImpl()
    fun typeScalar(point: Int) = typeScalarImpl(point)
    fun deleteScalar() = deleteScalarImpl()
    fun typeUnicodeDigit(digit: Int) = typeUnicodeDigitImpl(digit)
    fun deleteUnicodeDigit() = deleteUnicodeDigitImpl()
    fun commitUnicode() = commitUnicodeImpl()
    fun clearPassphrase() = clearPassphraseImpl()
    fun readPassphrase(position: Int, revision: ULong): Int = readPassphraseImpl(position, revision)
    fun submitPassphrase() = submitPassphraseImpl()
    fun resumePassphraseEditing() = resumePassphraseEditingImpl()
    fun confirmPassphrase() = confirmPassphraseImpl()
    fun submitAndConfirmRepeatPassphrase() = submitAndConfirmRepeatPassphraseImpl()
    fun backFromPassphrase() = backFromPassphraseImpl()
    fun confirmFingerprint() = confirmFingerprintImpl()
    /** The user's records disagree: erase the derived material and enter the backup again. */
    fun rejectFingerprint() = rejectFingerprintImpl()

    // Card tap & protocol forwarders.
    fun waitForTap() = waitForTapImpl()
    fun stopWaiting() = stopWaitingImpl()
    /** NFC stop or failure: the wait ends and the user starts the next one explicitly. */
    fun onTapCancelled() = stopWaiting()
    /** At most one card operation is in flight; duplicate or stale taps are closed unused. */
    fun onChannel(channel: CardChannel, token: Long) = onChannelImpl(channel, token)
    fun identifyAgain() = identifyAgainImpl()
    /** Ownership of [bytes] transfers on entry; Kotlin keeps no PIN bytes after this returns. */
    fun submitPin(bytes: ByteArray): Boolean = submitPinImpl(bytes)
    /** The unified risk prompt was accepted on the confirmation page; the next tap may write. */
    fun acceptRisk() = acceptRiskImpl()
    fun declineRisk() = declineRiskImpl()

    // Navigation.
    /** Back navigation inside the flow. Pages past the point of no return ask to end the session. */
    fun back(): Boolean {
        host.checkOwner()
        if (closed || inFlight || !host.available()) return true
        when (view.stage) {
            CardInitStage.SOURCE -> host.leave()
            CardInitStage.CARD_ENTROPY_NOTICE -> {
                if (view.waitingForTap) stopWaiting() else returnToSource()
            }
            CardInitStage.SHOW_WORD -> previousWord()
            CardInitStage.COPY_GUIDE -> returnToSource()
            CardInitStage.CARD_ENTROPY -> {
                if (view.waitingForTap) stopWaiting()
                returnToSource()
            }
            CardInitStage.REENTER -> {
                if (view.editingPosition != null) { cancelReentryEdit(); return true }
                startDisplay()
            }
            CardInitStage.BACKUP_WORDS -> {
                if (view.pendingWordCount != null) { cancelBackupWordCount(); return true }
                if (view.editingPosition != null) { cancelBackupEdit(); return true }
                returnToSource()
            }
            CardInitStage.PASSPHRASE, CardInitStage.PASSPHRASE_REPEAT -> backFromPassphrase()
            CardInitStage.PASSPHRASE_CHOICE -> if (view.source == CardInitSource.GENERATE) startReentry() else return false
            CardInitStage.PIN -> identifyAgain()
            CardInitStage.IDENTIFY -> if (view.waitingForTap) stopWaiting() else return false
            CardInitStage.WRITE, CardInitStage.VERIFY -> if (view.waitingForTap) stopWaiting() else return false
            else -> return false
        }
        return true
    }

    /** Owner-thread wipe of shell buffers; native handles are detached for the controller to revoke. */
    internal fun hasSeedMaterial(): Boolean =
        !checkingInterruptedWrite && (generating || generation != null || backup != null || material != null ||
            session != null || wallet != null ||
            draft != null || repeatDraft != null || shownWords != null || reentryWords != null ||
            backupWords != null || prefix != null ||
            (view.stage == CardInitStage.WRITE && view.setupComplete) ||
            view.stage in setOf(
                CardInitStage.COPY_GUIDE,
                CardInitStage.SHOW_WORD,
                CardInitStage.REENTER,
                CardInitStage.BACKUP_WORDS,
                CardInitStage.PASSPHRASE_CHOICE,
                CardInitStage.PASSPHRASE,
                CardInitStage.PASSPHRASE_REPEAT,
                CardInitStage.FINGERPRINT,
            ))

    private fun canClearSetupPin() = view.setupComplete && !inFlight &&
        (view.stage == CardInitStage.SOURCE || freshRandom && view.stage == CardInitStage.CARD_ENTROPY)

    internal fun hasSetupSessionPin(): Boolean =
        setupSession?.let { runCatching { it.hasSessionPin() }.getOrDefault(true) } == true

    internal fun hasPinSecret(): Boolean =
        !hasSeedMaterial() && (
            firstPin != null || setupSession != null ||
                view.stage in setOf(
                    CardInitStage.PIN,
                    CardInitStage.CONFIRM,
                    CardInitStage.CARD_ENTROPY,
                    CardInitStage.CARD_ENTROPY_NOTICE,
                )
        )

    internal fun clearPinOnBackground() {
        host.checkOwner()
        if (closed) return
        val clearSetupPin = canClearSetupPin() && hasSetupSessionPin()
        tapCounter++
        epoch++
        inFlight = false
        clearFirstPin()
        recoveryChannel?.close()
        recoveryChannel = null
        if (checkingInterruptedWrite && view.stage in setOf(CardInitStage.VERIFY, CardInitStage.PIN)) {
            publish(view.copy(stage = CardInitStage.PIN, waitingForTap = false, writing = false,
                tapToken = tapCounter, pinRevision = view.pinRevision + 1))
            return
        }
        val oldSetup = if (setupSession != null && !view.setupComplete) {
            setupSession.also { setupSession = null }
        } else null
        oldSetup?.let(::dispose)
        if (clearSetupPin) {
            if (runCatching { setupSession?.clearCompletedSetupPin() }.isFailure) {
                host.end()
            } else if (view.stage != CardInitStage.SOURCE) {
                retryingRandom = false
                freshRandom = false
                publish(view.copy(stage = CardInitStage.SOURCE, waitingForTap = false, tapToken = tapCounter))
            }
        } else if (!view.setupComplete && view.stage in setOf(
                CardInitStage.PIN,
                CardInitStage.CONFIRM,
                CardInitStage.WRITE,
                CardInitStage.CARD_ENTROPY,
                CardInitStage.CARD_ENTROPY_NOTICE,
            )
        ) {
            val resetStage = if (view.cardState != null && view.stage != CardInitStage.CARD_ENTROPY) {
                CardInitStage.PIN
            } else {
                CardInitStage.IDENTIFY
            }
            publish(
                view.copy(
                    stage = resetStage,
                    pinConfirming = false,
                    pinRevision = view.pinRevision + 1,
                    waitingForTap = false,
                    tapToken = tapCounter,
                    notice = null,
                )
            )
        } else if (view.waitingForTap || view.stage == CardInitStage.PIN) {
            publish(
                view.copy(
                    waitingForTap = false,
                    tapToken = tapCounter,
                    pinConfirming = false,
                    pinRevision = view.pinRevision + 1,
                )
            )
        }
    }

    internal fun close(): List<AutoCloseable> {
        closed = true
        epoch++
        inFlight = false
        generating = false
        recoveryChannel?.close()
        recoveryChannel = null
        closePrefix()
        closeDrafts()
        clearFirstPin()
        clearShownWords()
        clearReentryWords()
        expectedIdentity?.fill(0); expectedIdentity = null
        setupCompletedIdentity?.fill(0); setupCompletedIdentity = null
        backupWords?.close(); backupWords = null
        val handles = listOfNotNull<AutoCloseable>(session, wallet, setupSession, material, backup, generation)
        session = null; wallet = null; setupSession = null; material = null; backup = null; generation = null
        view = CardInitView()
        return handles
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier = when {
        hasSeedMaterial() ||
            (!view.setupComplete && view.stage == CardInitStage.WRITE && inFlight) ||
            (view.setupComplete && hasSetupSessionPin() && !canClearSetupPin()) -> LifecycleTier.TIER_A_SEED
        hasPinSecret() -> LifecycleTier.TIER_B_CARD_PIN
        else -> LifecycleTier.TIER_C_PUBLIC
    }

    override fun onTierBBackground(currentPage: HostPage) {
        if (currentPage == HostPage.CARD_INIT) clearPinOnBackground()
    }

    override fun detachForTeardown(): SubflowTeardown? {
        val handles = close()
        if (handles.isEmpty()) return null
        return object : SubflowTeardown {
            override fun revoke(): Boolean = runCatching { handles.forEach(CardInitFlow::revoke) }.isSuccess
            override fun close(): Boolean = disposeAllChecked(handles)
        }
    }

    internal fun discardMaterial() {
        val old = material
        material = null
        if (old != null) dispose(old)
    }

    internal fun closePrefix() { prefix?.close(); prefix = null }
    internal fun clearShownWords() { shownWords?.fill(0); shownWords = null }
    internal fun clearReentryWords() { reentryWords?.close(); reentryWords = null }
    internal fun closeDrafts() {
        draft?.close(); draft = null
        repeatDraft?.close(); repeatDraft = null
        resetUnicode()
    }
    internal fun clearFirstPin() { firstPin?.cancel(); firstPin = null }
    internal fun resetUnicode() { unicodeScalar = 0; unicodeLength = 0 }

    internal fun stop(failure: Throwable) {
        val outcome = if (session != null) null else view.outcome
        closePrefix(); closeDrafts(); clearFirstPin()
        clearShownWords()
        clearReentryWords()
        expectedIdentity?.fill(0); expectedIdentity = null
        setupCompletedIdentity?.fill(0); setupCompletedIdentity = null
        val generated = generation; generation = null
        val entered = backup; backup = null
        generated?.let(::dispose); entered?.let(::dispose)
        discardMaterial()
        val activeWallet = wallet; wallet = null
        activeWallet?.let { runCatching { it.cancel() }; dispose(it) }
        val active = session; session = null
        val setup = setupSession; setupSession = null
        setup?.let(::dispose)
        val ended = active?.let { runCatching { it.cancel() }.getOrNull().also { _ -> dispose(it) } }
        publish(view.copy(stage = CardInitStage.STOPPED, writing = false, waitingForTap = false,
            notice = noticeFor(failure), outcome = ended ?: outcome))
    }

    internal fun ready(stage: CardInitStage): Boolean {
        host.checkOwner()
        return !closed && !inFlight && view.stage == stage && host.available()
    }

    internal fun publish(next: CardInitView) {
        // Leaving backup entry or reentry by any route erases its display copy.
        if (next.stage != CardInitStage.BACKUP_WORDS) { backupWords?.close(); backupWords = null }
        if (next.stage != CardInitStage.REENTER) { clearReentryWords() }
        view = next
        host.publish(next)
    }

    internal fun <T> launch(
        work: () -> T,
        cleanup: () -> Unit = {},
        refused: () -> Unit = {},
        discard: (T) -> Unit = {},
        generating: Boolean = false,
        done: (Result<T>) -> Unit,
    ) {
        if (closed || inFlight || !host.available()) {
            cleanup(); refused(); return
        }
        inFlight = true
        this.generating = generating
        val started = epoch
        host.run(work = {
            try {
                if (generating && closed) {
                    refused()
                    error("Card initialization ended")
                }
                work()
            } finally {
                cleanup()
            }
        }, discard = discard) { result ->
            if (closed || epoch != started) {
                result.onSuccess(discard)
                return@run
            }
            inFlight = false
            this.generating = false
            done(result)
        }
    }

    companion object {
        /** Initialization is for fund-free tests (docs/02 section 5.1). */
        const val ACCOUNT = 0u

        /** Erases without freeing; safe while another call on the handle is still returning. */
        internal fun revoke(handle: AutoCloseable) {
            runCatching { revokeChecked(handle) }
        }

        private fun revokeChecked(handle: AutoCloseable) {
            when (handle) {
                is CardInitSessionPort -> handle.cancel()
                is KeycardWalletPort -> handle.cancel()
                is CardSetupPort -> handle.cancel()
                is CardInitMaterialPort -> handle.cancel()
                is CardInitBackupPort -> handle.cancel()
                is CardInitGenerationPort -> handle.cancel()
            }
        }

        internal fun disposeAllChecked(handles: List<AutoCloseable>): Boolean {
            var clean = true
            for (handle in handles) {
                if (runCatching { revokeChecked(handle) }.isFailure) clean = false
                if (runCatching { handle.close() }.isFailure) clean = false
            }
            return clean
        }

        internal fun dispose(handle: AutoCloseable) {
            revoke(handle)
            runCatching { handle.close() }
        }
    }
}
