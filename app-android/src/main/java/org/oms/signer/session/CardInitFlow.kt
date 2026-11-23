package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.parseSatochipIdentityBackup
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.input.WordPrefix

/**
 * Card initialization navigation (04 section 5.6, docs/design/页面流程.md). Rust owns every secret; this class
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
    internal var backupWords: EnteredWords? = null
    internal var inFlight = false
    internal var epoch = 0L
    internal var tapCounter = 0L
    internal var unicodeScalar = 0
    internal var unicodeLength = 0
    internal var closed = false
    /** Rust erases the retained material on the session's first successful connect. */
    internal var sessionConnected = false
    internal var expectedIdentity: ByteArray? = null
    internal var setupCompletedIdentity: ByteArray? = null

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

    /** Backup entry canvas read; -1 outside the entry page or past the entered words. */
    fun backupWord(position: Int): Int {
        val words = backupWords ?: return -1
        if (closed || view.stage != CardInitStage.BACKUP_WORDS || position !in 0 until view.enteredWords) return -1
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
            // before any word exists. A failed tap is retried; it never becomes phone-only.
            freshRandom = true
            retryingRandom = true
            publish(view.copy(stage = CardInitStage.CARD_ENTROPY, source = CardInitSource.GENERATE,
                cardRandom = null, notice = null))
            waitForTap()
        } else {
            val setup = setupSession ?: return
            freshRandom = true
            retryingRandom = true
            publish(view.copy(stage = CardInitStage.CARD_ENTROPY, source = CardInitSource.GENERATE,
                cardRandom = null, notice = null))
            if (setup.hasSessionPin()) waitForTap() else showPin(CardInitPinKind.EXISTING, null, null)
        }
    }

    internal fun generateSatochipMnemonic() {
        val setup = setupSession ?: return
        launch(work = { setup.generateMnemonic() }, discard = ::dispose) { result ->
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
            ports.backupEntry()
        }, discard = ::dispose) { result ->
            result.onSuccess {
                backup = it
                publish(view.copy(stage = CardInitStage.BACKUP_ENTRY, source = CardInitSource.BACKUP,
                    setupComplete = true, notice = null))
            }.onFailure(::stop)
        }
    }

    fun confirmPhoneOnly() {
        if (!ready(CardInitStage.CARD_ENTROPY_NOTICE) || view.waitingForTap) return
        val setup = setupSession ?: return
        launch(work = { check(setup.confirmPhoneOnly() == CardInitStep.COMPLETED) }) { result ->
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

    fun openIdentityScanner() {
        if (!ready(CardInitStage.IDENTIFY) || view.setupComplete || view.waitingForTap) return
        publish(view.copy(stage = CardInitStage.IDENTITY_SCAN, scanError = null, scanRevision = view.scanRevision + 1, notice = null))
    }

    fun restartIdentityScanner() {
        if (ready(CardInitStage.IDENTITY_SCAN)) publish(view.copy(scanError = null, scanRevision = view.scanRevision + 1))
    }

    fun identityScanFailed(message: String) {
        if (!closed && view.stage == CardInitStage.IDENTITY_SCAN) publish(view.copy(scanError = message))
    }

    fun acceptIdentityBackupText(text: String) {
        if (!ready(CardInitStage.IDENTITY_SCAN)) return
        val parsed = try {
            parseSatochipIdentityBackup(text)
        } catch (_: Exception) {
            publish(view.copy(scanError = "身份备份二维码无效或损坏，请确认是否为 PIGEON-SC1 格式。"))
            return
        }
        if (modelResolved && parsed.model != model) {
            publish(view.copy(scanError = "备份中的 Satochip 版本与当前已识别卡片不一致。"))
            return
        }
        if (!modelResolved) {
            model = parsed.model
            modelResolved = true
            host.resolveCardModel(model)
        }
        expectedIdentity?.fill(0)
        expectedIdentity = parsed.identityPublicKey.copyOf()
        publish(view.copy(stage = CardInitStage.IDENTIFY, model = model, scanError = null,
            scanRevision = view.scanRevision + 1, lockedIdentityHex = initKeyHex(parsed.identityPublicKey), notice = null))
    }

    fun clearExpectedIdentity() {
        if (!ready(CardInitStage.IDENTIFY) || view.waitingForTap || view.setupComplete) return
        expectedIdentity?.fill(0)
        expectedIdentity = null
        publish(view.copy(lockedIdentityHex = null, identityStatus = null, notice = null))
    }

    fun registerCompletedSetupIdentity(label: String? = null) {
        if (!ready(CardInitStage.SETUP_DONE) || view.setupIdentityRegistered) return
        val normalized = if (label == null) null else normalizeCardLabel(label) ?: run {
            publish(view.copy(setupIdentityRegisterError = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。"))
            return
        }
        val key = setupCompletedIdentity ?: return
        val started = epoch
        host.authenticateDevice(
            title = "确认登记卡片",
            description = "验证设备锁屏凭据后保存已登记卡片。",
        ) { authResult ->
            host.checkOwner()
            if (closed || epoch != started || view.stage != CardInitStage.SETUP_DONE || view.setupIdentityRegistered) {
                return@authenticateDevice
            }
            if (authResult != DeviceAuthResult.AUTHENTICATED) {
                publish(view.copy(setupIdentityRegisterError = if (authResult == DeviceAuthResult.UNAVAILABLE) {
                    "设备未设置安全锁屏，无法保存卡片登记。"
                } else {
                    "未通过设备锁屏凭据认证，尚未保存卡片登记。"
                }))
                return@authenticateDevice
            }
            val saved = try {
                ports.registerSatochipSetup(model, key, normalized)
            } catch (_: Exception) {
                false
            }
            if (saved) {
                publish(view.copy(setupIdentityRegistered = true, setupIdentityRegisterError = null))
            } else {
                publish(view.copy(setupIdentityRegisterError = "无法将这张卡写入本机登记库，请检查设备存储与 Keystore 状态。"))
            }
        }
    }

    fun continueToSeed() {
        if (ready(CardInitStage.SETUP_DONE)) publish(view.copy(stage = CardInitStage.SOURCE, notice = null))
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
    fun startBackupWords(count: Int) = startBackupWordsImpl(count)
    fun editBackupWord(position: Int) = editBackupWordImpl(position)
    fun cancelBackupEdit() = cancelBackupEditImpl()
    /** Switching with words entered waits for [confirmBackupWordCount]; the switch always clears them. */
    fun requestBackupWordCount(count: Int) = requestBackupWordCountImpl(count)
    fun confirmBackupWordCount() = confirmBackupWordCountImpl()
    fun cancelBackupWordCount() = cancelBackupWordCountImpl()
    /** Validation runs only on the user's request; a bad checksum keeps entered backup words for positional editing. */
    fun confirmBackupWords() = confirmBackupWordsImpl()
    fun resetBackupWords() = resetBackupWordsImpl()
    fun showScanner() = showScannerImpl()
    fun restartScanner() = restartScannerImpl()
    fun scanFailed(message: String) = scanFailedImpl(message)
    /** Takes ownership of a scanner's entry; a stale one is erased. */
    internal fun acceptScannedBackup(candidate: CardInitBackupPort) = acceptScannedBackupImpl(candidate)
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
            CardInitStage.SETUP_DONE -> if (setupSession != null) host.leave() else return false
            CardInitStage.CARD_ENTROPY_NOTICE -> {
                if (view.waitingForTap) stopWaiting() else returnToSource()
            }
            CardInitStage.SHOW_WORD -> previousWord()
            CardInitStage.COPY_GUIDE -> returnToSource()
            CardInitStage.CARD_ENTROPY -> {
                if (view.waitingForTap) stopWaiting()
                returnToSource()
            }
            CardInitStage.REENTER -> startDisplay()
            CardInitStage.BACKUP_WORDS -> {
                if (view.pendingWordCount != null) { cancelBackupWordCount(); return true }
                if (view.editingPosition != null) { cancelBackupEdit(); return true }
                val current = backup ?: return true
                closePrefix()
                launch(work = { current.clearWords() }) { result ->
                    result.onSuccess { publish(view.copy(stage = CardInitStage.BACKUP_ENTRY, enteredWords = 0, prefixLength = 0)) }
                        .onFailure(::stop)
                }
            }
            CardInitStage.BACKUP_SCAN -> publish(view.copy(stage = CardInitStage.BACKUP_ENTRY, scanError = null,
                scanRevision = view.scanRevision + 1))
            CardInitStage.IDENTITY_SCAN -> publish(view.copy(stage = CardInitStage.IDENTIFY, scanError = null,
                scanRevision = view.scanRevision + 1))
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
        generation != null || backup != null || material != null || session != null || wallet != null ||
            draft != null || repeatDraft != null || shownWords != null || backupWords != null || prefix != null ||
            view.stage in setOf(
                CardInitStage.COPY_GUIDE,
                CardInitStage.SHOW_WORD,
                CardInitStage.REENTER,
                CardInitStage.BACKUP_ENTRY,
                CardInitStage.BACKUP_WORDS,
                CardInitStage.BACKUP_SCAN,
                CardInitStage.PASSPHRASE_CHOICE,
                CardInitStage.PASSPHRASE,
                CardInitStage.PASSPHRASE_REPEAT,
                CardInitStage.FINGERPRINT,
                CardInitStage.WRITE,
            )

    internal fun hasSetupSessionPin(): Boolean =
        setupSession?.let { runCatching { it.hasSessionPin() }.getOrDefault(true) } == true

    internal fun hasPinSecret(): Boolean =
        !hasSeedMaterial() && !hasSetupSessionPin() && (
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
        tapCounter++
        epoch++
        inFlight = false
        clearFirstPin()
        val oldSetup = if (setupSession != null && !view.setupComplete) {
            setupSession.also { setupSession = null }
        } else null
        oldSetup?.let(::dispose)
        if (!view.setupComplete && view.stage in setOf(
                CardInitStage.PIN,
                CardInitStage.CONFIRM,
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
        closePrefix()
        closeDrafts()
        clearFirstPin()
        clearShownWords()
        expectedIdentity?.fill(0); expectedIdentity = null
        setupCompletedIdentity?.fill(0); setupCompletedIdentity = null
        backupWords?.close(); backupWords = null
        val handles = listOfNotNull<AutoCloseable>(session, wallet, setupSession, material, backup, generation)
        session = null; wallet = null; setupSession = null; material = null; backup = null; generation = null
        view = CardInitView()
        return handles
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier = when {
        hasSeedMaterial() || hasSetupSessionPin() -> LifecycleTier.TIER_A_SEED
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
        // Leaving backup entry by any route erases its display copy.
        if (next.stage != CardInitStage.BACKUP_WORDS) { backupWords?.close(); backupWords = null }
        view = next
        host.publish(next)
    }

    internal fun <T> launch(
        work: () -> T,
        cleanup: () -> Unit = {},
        refused: () -> Unit = {},
        discard: (T) -> Unit = {},
        done: (Result<T>) -> Unit,
    ) {
        if (closed || inFlight || !host.available()) {
            cleanup(); refused(); return
        }
        inFlight = true
        val started = epoch
        host.run(work = { try { work() } finally { cleanup() } }, discard = discard) { result ->
            if (closed || epoch != started) {
                result.onSuccess(discard)
                return@run
            }
            inFlight = false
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
