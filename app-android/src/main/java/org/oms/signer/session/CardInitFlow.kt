package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitInspection
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.KeycardWalletStatus
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.parseSatochipIdentityBackup
import org.oms.signer.input.EnteredWords
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.input.WordPrefix

internal data class CardInitIdentityInspection(
    val inspection: CardInitInspection,
    val identityStatus: SatochipIdentityStatus? = null,
    val identityPublicKey: ByteArray? = null,
)

/** Narrow seams over the generated initialization objects; the JVM checks drive the flow with fakes. */
internal interface CardInitPorts {
    fun generate(wordCount: Int): CardInitGenerationPort
    /** Reads the card's 32 bytes; Keycard only, and a failure never falls back to phone. */
    fun fetchCardEntropy(channel: CardChannel): CardEntropyPort = error("unsupported profile")
    /** Mixed generation from those bytes; the handle is consumed and fixed at 24 words. */
    fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort = error("unsupported profile")
    fun backupEntry(): CardInitBackupPort
    fun satochipRegistry(): List<SatochipRegistration> = emptyList()
    fun registerSatochipSetup(model: CardModel, key: ByteArray, label: String? = null): Boolean = false
    /** SELECT, plus GET_STATUS on 0.12; no PIN is sent and the channel is closed afterwards. */
    fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection
    fun inspectWithIdentity(channel: CardChannel, model: CardModel?): CardInitIdentityInspection =
        CardInitIdentityInspection(inspect(channel, model))
    fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort
    fun setupForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardSetupPort = setupForModel(pin, confirmation, kind, model)
}

internal interface CardSetupPort : AutoCloseable {
    fun fetchCardRandom(channel: CardChannel): CardInitStep = error("unsupported profile")
    fun hasSessionPin(): Boolean = error("unsupported profile")
    fun generateMnemonic(): CardInitGenerationPort = error("unsupported profile")
    fun discardGeneration(): Unit = error("unsupported profile")
    fun cardRandomAvailability(): CardRandomAvailability = error("unsupported profile")
    fun cardRandomFailure(): CardInitException? = error("unsupported profile")
    fun confirmPhoneOnly(): CardInitStep = error("unsupported profile")
    fun finishSetupForImport(): CardInitStep = error("unsupported profile")
    fun retryCardRandom(channel: CardChannel): CardInitStep = error("unsupported profile")
    fun setCardRandomRetryPin(pin: PendingCardPin): Unit = error("unsupported profile")
    fun confirmRisk(accepted: Boolean)
    fun progress(): CardInitStep
    fun connect(channel: CardChannel): CardInitStep
    fun verifyIdentity(): CardInitStep
    fun setupSent(): Boolean
    fun identityPublicKey(): ByteArray? = null
    fun cancel()
}

/** One-use card bytes; discarding before consumption ends that generation round. */
internal interface CardEntropyPort {
    fun discard()
}

internal interface CardInitGenerationPort : AutoCloseable {
    fun regenerate(wordCount: Int)
    fun wordAt(position: Int): Int
    fun setVerificationWord(position: Int, index: Int)
    fun verifyBackup()
    fun finish(passphrase: ByteArray, confirmation: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort
    fun cancel()
}

internal interface CardInitBackupPort : AutoCloseable {
    fun beginWords(count: Int)
    fun replaceWord(position: Int, index: Int)
    fun wordAt(position: Int): Int
    fun pushWord(index: Int)
    fun popWord()
    fun clearWords()
    fun finishWords()
    fun wordCount(): Int
    fun choosePassphrase(passphrase: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort
    fun cancel()
}

/** One Keycard wallet write; the FFI holds the seed, PIN and public expectation. */
internal interface KeycardWalletPort : AutoCloseable {
    fun attempted(): Boolean
    fun write(channel: CardChannel): KeycardWalletStatus
    fun verify(channel: CardChannel): KeycardWalletStatus
    fun retry(pin: ByteArray)
    fun cancel()
}

internal interface CardInitMaterialPort : AutoCloseable {
    fun keycardWallet(pin: ByteArray): KeycardWalletPort = error("unsupported profile")
    fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort = error("unsupported profile")
    fun account(): CardInitAccount
    fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardInitSessionPort
    fun beginForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardInitSessionPort {
        check(model == CardModel.SATOCHIP_V0_12)
        return begin(pin, confirmation, kind)
    }
    fun beginForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardInitSessionPort = beginForModel(pin, confirmation, kind, model)
    fun cancel()
}

internal interface CardInitSessionPort : AutoCloseable {
    fun progress(): CardInitStep
    fun connect(channel: CardChannel): CardInitStep
    fun verifyIdentity(): CardInitStep
    fun confirmRisk(accepted: Boolean): CardInitStep
    fun writeAndVerify(): CardInitStep
    fun outcome(): CardInitOutcome
    fun identityPublicKey(): ByteArray? = null
    fun cancel(): CardInitOutcome
}

/** Owner-thread services the flow borrows from the session controller. */
internal interface CardInitHost {
    fun checkOwner()
    fun available(): Boolean
    /** Runs [work] off the owner thread, one operation at a time; a stale result goes to [discard]. */
    fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit)
    fun publish(view: CardInitView)
    /** The first read-only tap settled the Satochip protocol version for this session. */
    fun resolveCardModel(model: CardModel) = Unit
    fun authenticateDevice(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) =
        onResult(DeviceAuthResult.AUTHENTICATED)
    fun leave()
    fun end()
}

enum class CardInitSource { GENERATE, BACKUP }

enum class CardInitStage {
    SOURCE, SETUP_DONE, CARD_ENTROPY, CARD_ENTROPY_NOTICE, COPY_GUIDE, SHOW_WORD, REENTER,
    BACKUP_ENTRY, BACKUP_WORDS, BACKUP_SCAN, IDENTITY_SCAN,
    PASSPHRASE_CHOICE, PASSPHRASE, PASSPHRASE_REPEAT, FINGERPRINT,
    IDENTIFY, SEEDED, PIN, CONFIRM, WRITE, VERIFY, RESULT, STOPPED,
}

enum class CardInitProblem {
    RANDOM_UNAVAILABLE, BACKUP_MISMATCH, INVALID_CHECKSUM, INVALID_WORD, INVALID_CODEPOINT,
    INVALID_PASSPHRASE, PASSPHRASE_MISMATCH, INVALID_PIN, PIN_MISMATCH, WRONG_PIN, PIN_BLOCKED,
    CARD_STATE_CHANGED, CHANNEL_LOST, ALREADY_SEEDED, PARTIAL_SETUP, READBACK_MISMATCH,
    WALLET_NOT_WRITTEN,
    IDENTITY_FAILED, APPLET_UNAVAILABLE, UNSUPPORTED_VERSION, VERSION_MISMATCH, NFC_DISABLED, TWO_FACTOR, SECURITY_FAILURE,
    RISK_DECLINED, SETUP_RESULT_UNKNOWN, INTERNAL,
}

/** [detail] is a public count, such as remaining PIN tries. */
data class CardInitNotice(val problem: CardInitProblem, val detail: Int = 0)

/** Public navigation state only. Word indices, PIN and passphrase bytes never appear here. */
data class CardInitView(
    val stage: CardInitStage = CardInitStage.SOURCE,
    val model: CardModel = CardModel.SATOCHIP_V0_12,
    val source: CardInitSource? = null,
    val setupComplete: Boolean = false,
    val cardRandom: CardRandomAvailability? = null,
    val cardRandomRetryPinRequired: Boolean = false,
    val wordCount: Int = 12,
    val position: Int = 0,
    val wordRevision: Long = 0,
    /** The word display was opened from verification; the same words are only being reviewed. */
    val reviewing: Boolean = false,
    /** This round already displayed words, so regenerating replaces what the user wrote down. */
    val backupShown: Boolean = false,
    val enteredWords: Int = 0,
    /** Public position being corrected in backup entry. */
    val editingPosition: Int? = null,
    /** A word-count switch waiting for confirmation because words are entered. */
    val pendingWordCount: Int? = null,
    val prefixLength: Int = 0,
    val inputRevision: Long = 0,
    val passphraseLength: Int = 0,
    val passphraseRevision: ULong = 0uL,
    val passphraseReviewing: Boolean = false,
    val unicodeDigits: Int = 0,
    val passphraseUsed: Boolean = false,
    val account: CardInitAccount? = null,
    val cardState: CardInitCardState? = null,
    val pinKind: CardInitPinKind? = null,
    val pinConfirming: Boolean = false,
    val pinRevision: Int = 0,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val writing: Boolean = false,
    val notice: CardInitNotice? = null,
    val outcome: CardInitOutcome? = null,
    val scanRevision: Long = 0,
    val scanError: String? = null,
    val lockedIdentityHex: String? = null,
    val identityStatus: SatochipIdentityStatus? = null,
    val setupIdentityKeyHex: String? = null,
    val setupIdentityRegistered: Boolean = false,
    val setupIdentityRegisterError: String? = null,
)

private class WriteReport(
    val completed: Boolean,
    val failure: Exception?,
    val retryTap: Boolean,
    val materialReturned: Boolean,
    val connected: Boolean,
    val outcome: CardInitOutcome?,
)

/**
 * Card initialization navigation (04 section 5.6, docs/design/页面流程.md). Rust owns every secret; this class
 * holds only opaque handles, wipeable input buffers and public progress.
 */
class CardInitFlow internal constructor(
    private val ports: CardInitPorts,
    private val host: CardInitHost,
    private val network: AppNetwork,
    initialModel: CardModel? = null,
) : SessionSubflow {
    private var view = CardInitView()
    /** Placeholder until [modelResolved]; only pages shared by both Satochip versions may show before then. */
    private var model: CardModel = initialModel ?: CardModel.SATOCHIP_V0_12
    /** True once the version was handed in or settled by the first read-only tap. */
    private var modelResolved = initialModel != null
    private var dictionary: List<String> = emptyList()
    private var generation: CardInitGenerationPort? = null
    private var backup: CardInitBackupPort? = null
    private var material: CardInitMaterialPort? = null
    private var session: CardInitSessionPort? = null
    private var wallet: KeycardWalletPort? = null
    private var setupSession: CardSetupPort? = null
    private var retryingRandom = false
    private var freshRandom = false
    private var prefix: WordPrefix? = null
    private var draft: SecretPassphrase? = null
    private var repeatDraft: SecretPassphrase? = null
    private var firstPin: PendingCardPin? = null
    private var shownWords: ByteArray? = null
    private var backupWords: EnteredWords? = null
    private var inFlight = false
    private var epoch = 0L
    private var tapCounter = 0L
    private var unicodeScalar = 0
    private var unicodeLength = 0
    private var closed = false
    /** Rust erases the retained material on the session's first successful connect. */
    private var sessionConnected = false
    private var expectedIdentity: ByteArray? = null
    private var setupCompletedIdentity: ByteArray? = null

    val current: CardInitView get() = view

    internal fun verifiedSatochipIdentity(): String? =
        expectedIdentity?.takeIf { view.stage == CardInitStage.RESULT && view.outcome == CardInitOutcome.READBACK_MATCHED }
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

    private fun generateSatochipMnemonic() {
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

    fun startDisplay() {
        val reviewing = ready(CardInitStage.REENTER)
        if (!reviewing && !ready(CardInitStage.COPY_GUIDE)) return
        val current = generation ?: return
        val count = view.wordCount
        clearShownWords()
        launch(work = {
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
                closePrefix()
                publish(view.copy(stage = CardInitStage.SHOW_WORD, position = 0, reviewing = reviewing,
                    backupShown = true, wordRevision = view.wordRevision + 1, notice = null))
            }.onFailure(::stop)
        }
    }

    fun nextWord() {
        if (!ready(CardInitStage.SHOW_WORD)) return
        startReentry()
    }

    /** 「重新核对」: drop the answers entered so far and start again at the first word. */
    fun restartVerification() {
        if (!ready(CardInitStage.REENTER)) return
        startReentry()
    }

    fun previousWord() {
        if (!ready(CardInitStage.SHOW_WORD)) return
        returnToSource()
    }

    private fun startReentry(notice: CardInitNotice? = null) {
        clearShownWords()
        closePrefix()
        prefix = WordPrefix(dictionary)
        publish(view.copy(stage = CardInitStage.REENTER, position = 0, prefixLength = 0, reviewing = false,
            inputRevision = view.inputRevision + 1, wordRevision = view.wordRevision + 1, notice = notice))
    }

    fun canTypeLetter(letter: Char): Boolean = !closed && prefix?.canAppend(letter) == true
    fun matchesWord(publicWord: String): Boolean = !closed && prefix?.matches(publicWord) == true

    fun typeLetter(letter: Char) {
        if (!wordInput()) return
        if (prefix?.appendLetter(letter) == true) publishPrefix()
    }

    fun deleteLetter() {
        if (!wordInput()) return
        prefix?.deleteLast()
        publishPrefix()
    }

    private fun publishPrefix() = publish(view.copy(prefixLength = prefix?.length ?: 0,
        inputRevision = view.inputRevision + 1, notice = null))

    private fun wordInput() = ready(CardInitStage.REENTER) || ready(CardInitStage.BACKUP_WORDS)

    /** [revision] stops a delayed candidate callback from selecting for a newer prefix. */
    fun selectWord(index: Int, revision: Long) {
        if (!wordInput() || revision != view.inputRevision) return
        if (index !in 0..2047 || prefix?.matchesIndex(index) != true) {
            publish(view.copy(notice = CardInitNotice(CardInitProblem.INVALID_WORD)))
            return
        }
        prefix?.clear()
        publish(view.copy(prefixLength = 0, inputRevision = view.inputRevision + 1))
        if (view.stage == CardInitStage.REENTER) selectReentry(index) else selectBackupWord(index)
    }

    private fun selectReentry(index: Int) {
        val current = generation ?: return
        val position = view.position
        val last = position + 1 == view.wordCount
        launch(work = {
            current.setVerificationWord(position, index)
            if (last) current.verifyBackup()
        }) { result ->
            result.onSuccess {
                if (last) {
                    closePrefix()
                    publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, position = 0, notice = null))
                } else publish(view.copy(position = position + 1, notice = null))
            }.onFailure { failure ->
                if (failure is CardInitException.BackupMismatch) {
                    startReentry(CardInitNotice(CardInitProblem.BACKUP_MISMATCH))
                } else stop(failure)
            }
        }
    }

    fun undoWord() {
        if (ready(CardInitStage.REENTER) && view.position > 0) {
            prefix?.clear()
            publish(view.copy(position = view.position - 1, prefixLength = 0, inputRevision = view.inputRevision + 1))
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

    // Backup entry.
    fun startBackupWords(count: Int) {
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

    private fun selectBackupWord(index: Int) {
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

    fun editBackupWord(position: Int) {
        if (!ready(CardInitStage.BACKUP_WORDS) || view.pendingWordCount != null || position !in 0 until view.enteredWords) return
        prefix?.clear()
        publish(view.copy(editingPosition = position, prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
    }

    fun cancelBackupEdit() {
        if (!ready(CardInitStage.BACKUP_WORDS) || view.editingPosition == null) return
        prefix?.clear()
        publish(view.copy(editingPosition = null, prefixLength = 0, inputRevision = view.inputRevision + 1))
    }

    /** Switching with words entered waits for [confirmBackupWordCount]; the switch always clears them. */
    fun requestBackupWordCount(count: Int) {
        if (!ready(CardInitStage.BACKUP_WORDS) || (count != 12 && count != 24) || count == view.wordCount) return
        if (view.enteredWords == 0) applyBackupWordCount(count) else publish(view.copy(pendingWordCount = count))
    }

    fun confirmBackupWordCount() {
        val count = view.pendingWordCount ?: return
        if (ready(CardInitStage.BACKUP_WORDS)) applyBackupWordCount(count)
    }

    fun cancelBackupWordCount() {
        if (ready(CardInitStage.BACKUP_WORDS) && view.pendingWordCount != null) publish(view.copy(pendingWordCount = null))
    }

    private fun applyBackupWordCount(count: Int) {
        val current = backup ?: return
        prefix?.clear()
        launch(work = { current.beginWords(count) }) { result ->
            result.onSuccess {
                backupWords?.wipe()
                publish(view.copy(wordCount = count, enteredWords = 0, editingPosition = null, pendingWordCount = null,
                    prefixLength = 0, inputRevision = view.inputRevision + 1, notice = null))
            }.onFailure(::stop)
        }
    }

    /** Validation runs only on the user's request; a bad checksum keeps entered backup words for positional editing. */
    fun confirmBackupWords() {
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

    fun resetBackupWords() {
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

    fun showScanner() {
        if (ready(CardInitStage.BACKUP_ENTRY)) {
            publish(view.copy(stage = CardInitStage.BACKUP_SCAN, scanError = null, scanRevision = view.scanRevision + 1))
        }
    }

    fun restartScanner() {
        if (ready(CardInitStage.BACKUP_SCAN)) publish(view.copy(scanError = null, scanRevision = view.scanRevision + 1))
    }

    fun scanFailed(message: String) {
        host.checkOwner()
        if (!closed && view.stage == CardInitStage.BACKUP_SCAN) publish(view.copy(scanError = message))
    }

    /** Takes ownership of a scanner's entry; a stale one is erased. */
    internal fun acceptScannedBackup(candidate: CardInitBackupPort) {
        host.checkOwner()
        if (!ready(CardInitStage.BACKUP_SCAN)) {
            dispose(candidate)
            return
        }
        val old = backup
        backup = candidate
        if (old != null) dispose(old)
        publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, scanError = null, enteredWords = 0,
            scanRevision = view.scanRevision + 1, notice = null))
    }

    // Passphrase.
    fun skipPassphrase() {
        if (!ready(CardInitStage.PASSPHRASE_CHOICE)) return
        if (view.source == CardInitSource.GENERATE) finishGeneration(ByteArray(0), ByteArray(0))
        else chooseBackupPassphrase(ByteArray(0))
    }

    fun enterPassphrase() {
        if (!ready(CardInitStage.PASSPHRASE_CHOICE)) return
        closeDrafts()
        draft = SecretPassphrase()
        publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
    }

    private fun activeDraft(): SecretPassphrase? = when (view.stage) {
        CardInitStage.PASSPHRASE -> draft
        CardInitStage.PASSPHRASE_REPEAT -> repeatDraft
        else -> null
    }

    private fun passphraseStage() = ready(CardInitStage.PASSPHRASE) || ready(CardInitStage.PASSPHRASE_REPEAT)
    private fun passphraseInput() = passphraseStage() && !view.passphraseReviewing

    fun typeScalar(point: Int) {
        if (!passphraseInput()) return
        val input = activeDraft() ?: return
        if (input.appendScalar(point)) publish(view.copy(passphraseLength = input.characterCount, passphraseRevision = input.revision, notice = null))
        else publish(view.copy(notice = CardInitNotice(CardInitProblem.INVALID_CODEPOINT)))
    }

    fun deleteScalar() {
        if (!passphraseInput()) return
        activeDraft()?.deleteLast()
        publish(view.copy(passphraseLength = activeDraft()?.characterCount ?: 0, passphraseRevision = activeDraft()?.revision ?: 0uL))
    }

    fun typeUnicodeDigit(digit: Int) {
        if (!passphraseInput() || digit !in 0..15 || unicodeLength == 6) return
        unicodeScalar = (unicodeScalar shl 4) or digit
        unicodeLength++
        publish(view.copy(unicodeDigits = unicodeLength))
    }

    fun deleteUnicodeDigit() {
        if (!passphraseInput() || unicodeLength == 0) return
        unicodeScalar = unicodeScalar ushr 4
        unicodeLength--
        publish(view.copy(unicodeDigits = unicodeLength))
    }

    fun commitUnicode() {
        if (!passphraseInput() || unicodeLength == 0) return
        val point = unicodeScalar
        resetUnicode()
        publish(view.copy(unicodeDigits = 0))
        typeScalar(point)
    }

    fun clearPassphrase() {
        if (!passphraseInput()) return
        activeDraft()?.clear()
        resetUnicode()
        publish(view.copy(passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0))
    }

    fun readPassphrase(position: Int, revision: ULong): Int {
        if (!passphraseStage()) return -1
        return activeDraft()?.read(position, revision) ?: -1
    }
    fun submitPassphrase() {
        if (!passphraseInput() || view.passphraseLength == 0 || unicodeLength != 0) return
        activeDraft()?.beginReview() ?: return
        publish(view.copy(passphraseReviewing = true, passphraseRevision = activeDraft()?.revision ?: 0uL))
    }
    fun resumePassphraseEditing() {
        if (!passphraseStage() || !view.passphraseReviewing) return
        activeDraft()?.resumeEditing()
        publish(view.copy(passphraseReviewing = false, passphraseRevision = activeDraft()?.revision ?: 0uL))
    }
    fun confirmPassphrase() {
        if (!passphraseStage() || !view.passphraseReviewing || view.passphraseLength == 0 || unicodeLength != 0) return
        if (view.stage == CardInitStage.PASSPHRASE && view.source == CardInitSource.GENERATE) {
            repeatDraft?.close()
            repeatDraft = SecretPassphrase()
            publish(view.copy(stage = CardInitStage.PASSPHRASE_REPEAT, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0, notice = null))
            return
        }
        if (view.stage == CardInitStage.PASSPHRASE_REPEAT) {
            val first = requireNotNull(draft).takeBytes()
            val second = try { requireNotNull(repeatDraft).takeBytes() } catch (failure: Exception) { first.fill(0); throw failure }
            closeDrafts()
            publish(view.copy(passphraseLength = 0, passphraseReviewing = false))
            finishGeneration(first, second)
            return
        }
        val bytes = requireNotNull(draft).takeBytes()
        closeDrafts()
        publish(view.copy(passphraseLength = 0, passphraseReviewing = false))
        chooseBackupPassphrase(bytes)
    }

    /** Ownership of both arrays transfers on entry; they are zeroed on every path. */
    private fun finishGeneration(passphrase: ByteArray, confirmation: ByteArray) {
        val current = generation
        if (current == null) { passphrase.fill(0); confirmation.fill(0); return }
        val used = passphrase.isNotEmpty()
        launch(work = { current.finish(passphrase, confirmation, network, ACCOUNT) },
            cleanup = { passphrase.fill(0); confirmation.fill(0) }, discard = ::dispose) { result ->
            result.onSuccess { handle ->
                generation = null
                dispose(current)
                acceptMaterial(handle, used,
                    if (model == CardModel.KEYCARD4) CardInitStage.FINGERPRINT else CardInitStage.IDENTIFY)
            }.onFailure { failure ->
                when (failure) {
                    is CardInitException.PassphraseMismatch -> reenterPassphrase(CardInitProblem.PASSPHRASE_MISMATCH)
                    is CardInitException.InvalidPassphrase -> reenterPassphrase(CardInitProblem.INVALID_PASSPHRASE)
                    else -> stop(failure)
                }
            }
        }
    }

    private fun reenterPassphrase(problem: CardInitProblem) {
        closeDrafts()
        draft = SecretPassphrase()
        publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0,
            notice = CardInitNotice(problem)))
    }

    private fun chooseBackupPassphrase(passphrase: ByteArray) {
        val current = backup
        if (current == null) { passphrase.fill(0); return }
        val used = passphrase.isNotEmpty()
        launch(work = { current.choosePassphrase(passphrase, network, ACCOUNT) },
            cleanup = { passphrase.fill(0) }, discard = ::dispose) { result ->
            // Rust ends the entry whether or not derivation succeeds.
            backup = null
            dispose(current)
            result.onSuccess { acceptMaterial(it, used, CardInitStage.FINGERPRINT) }.onFailure(::stop)
        }
    }

    private fun acceptMaterial(handle: CardInitMaterialPort, used: Boolean, next: CardInitStage) {
        material = handle
        // B04/A-154: account() is an infallible clone on the Rust side, so an exception here is an
        // abnormal FFI failure; stop the flow like the account mismatch branch instead of letting
        // the exception escape the completion dispatch.
        runCatching { handle.account() }
            .onFailure(::stop)
            .onSuccess { account ->
                if (account.network != network || account.account != ACCOUNT) {
                    stop(IllegalStateException("Initialization account does not match the session"))
                    return
                }
                publish(view.copy(stage = next, account = account, passphraseUsed = used, passphraseLength = 0, passphraseReviewing = false,
                    unicodeDigits = 0, notice = null))
                if (next == CardInitStage.IDENTIFY && model != CardModel.KEYCARD4) prepareWrite()
            }
    }

    fun backFromPassphrase() {
        when {
            ready(CardInitStage.PASSPHRASE_REPEAT) -> {
                closeDrafts()
                draft = SecretPassphrase()
                publish(view.copy(stage = CardInitStage.PASSPHRASE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0))
            }
            ready(CardInitStage.PASSPHRASE) -> {
                closeDrafts()
                publish(view.copy(stage = CardInitStage.PASSPHRASE_CHOICE, passphraseLength = 0, passphraseReviewing = false, unicodeDigits = 0))
            }
        }
    }

    fun confirmFingerprint() {
        if (!ready(CardInitStage.FINGERPRINT)) return
        if (model == CardModel.KEYCARD4) showPin(CardInitPinKind.EXISTING, null, null)
        else prepareWrite(confirmedWrite = true)
    }

    private fun prepareWrite(confirmedWrite: Boolean = false) {
        val setup = setupSession ?: return
        val handle = material ?: return
        if (!setup.hasSessionPin()) {
            showPin(CardInitPinKind.EXISTING, null, null)
            return
        }
        launch(work = { handle.beginWithSetup(setup) }, discard = ::dispose) { result ->
            result.onSuccess {
                session = it
                sessionConnected = false
                if (confirmedWrite) {
                    tapCounter++
                    publish(view.copy(stage = CardInitStage.WRITE, waitingForTap = true, tapToken = tapCounter,
                        pinKind = CardInitPinKind.EXISTING, notice = null))
                } else {
                    publish(view.copy(stage = CardInitStage.CONFIRM, pinKind = CardInitPinKind.EXISTING, notice = null))
                }
            }.onFailure(::stop)
        }
    }

    private fun returnToSource() {
        epoch++
        clearShownWords(); closePrefix(); closeDrafts(); clearFirstPin()
        generation?.let(::dispose); generation = null
        backup?.let(::dispose); backup = null
        discardMaterial()
        retryingRandom = false; freshRandom = false
        val setup = setupSession
        launch(work = { if (model != CardModel.KEYCARD4) setup?.discardGeneration() }) { result ->
            result.onSuccess {
                publish(CardInitView(stage = CardInitStage.SOURCE, model = model, setupComplete = true,
                    backupShown = view.backupShown, wordRevision = view.wordRevision + 1, tapToken = ++tapCounter))
            }.onFailure(::stop)
        }
    }

    /** The user's records disagree: erase the derived material and enter the backup again. */
    fun rejectFingerprint() {
        if (!ready(CardInitStage.FINGERPRINT)) return
        val old = material
        material = null
        if (old != null) dispose(old)
        launch(work = { ports.backupEntry() }, discard = ::dispose) { result ->
            result.onSuccess {
                backup = it
                publish(view.copy(stage = CardInitStage.BACKUP_ENTRY, account = null, passphraseUsed = false, notice = null))
            }.onFailure(::stop)
        }
    }

    // Card taps.
    fun waitForTap() {
        if (!(ready(CardInitStage.IDENTIFY) || ready(CardInitStage.WRITE) || ready(CardInitStage.VERIFY) ||
                (retryingRandom && (ready(CardInitStage.CARD_ENTROPY_NOTICE) || ready(CardInitStage.CARD_ENTROPY)))) || view.waitingForTap ||
            session == null && setupSession == null && wallet == null && view.stage == CardInitStage.WRITE) return
        tapCounter++
        publish(view.copy(waitingForTap = true, tapToken = tapCounter))
    }

    fun stopWaiting() {
        host.checkOwner()
        if (closed || !view.waitingForTap || inFlight) return
        tapCounter++
        publish(view.copy(waitingForTap = false, tapToken = tapCounter))
    }

    /** NFC stop or failure: the wait ends and the user starts the next one explicitly. */
    fun onTapCancelled() = stopWaiting()

    /** At most one card operation is in flight; duplicate or stale taps are closed unused. */
    fun onChannel(channel: CardChannel, token: Long) {
        host.checkOwner()
        if (closed || inFlight || !view.waitingForTap || token != view.tapToken || !host.available() ||
            view.stage !in setOf(CardInitStage.IDENTIFY, CardInitStage.WRITE, CardInitStage.VERIFY, CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE)) {
            channel.close()
            return
        }
        tapCounter++
        if (view.stage == CardInitStage.IDENTIFY) identify(channel)
        else if (view.stage == CardInitStage.VERIFY) walletVerify(channel)
        else if (view.stage in setOf(CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE) && retryingRandom) {
            if (model == CardModel.KEYCARD4) keycardRandomTap(channel) else retryRandomTap(channel)
        }
        else if (!view.setupComplete && setupSession != null) setupCard(channel)
        else if (model == CardModel.KEYCARD4) walletWrite(channel)
        else write(channel)
    }

    private fun identify(channel: CardChannel) {
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, notice = null))
        val expectedModel = if (modelResolved) model else null
        launch(work = { ports.inspectWithIdentity(channel, expectedModel) }, refused = { channel.close() }) { result ->
            result.onSuccess { res ->
                val inspection = res.inspection
                if (modelResolved && inspection.model != model) {
                    publish(view.copy(notice = CardInitNotice(CardInitProblem.VERSION_MISMATCH)))
                    return@onSuccess
                }
                val locked = expectedIdentity
                val observed = res.identityPublicKey
                if (locked != null && observed != null && !locked.contentEquals(observed)) {
                    publish(view.copy(notice = CardInitNotice(CardInitProblem.IDENTITY_FAILED)))
                    return@onSuccess
                }
                if (locked == null && observed != null) {
                    expectedIdentity = observed.copyOf()
                }
                if (!modelResolved) {
                    model = inspection.model
                    modelResolved = true
                    host.resolveCardModel(model)
                }
                val activeHex = expectedIdentity?.let(::initKeyHex) ?: view.lockedIdentityHex
                when (inspection.state) {
                    CardInitCardState.SEEDED -> publish(view.copy(model = model, stage = CardInitStage.SEEDED,
                        cardState = inspection.state, lockedIdentityHex = activeHex, identityStatus = res.identityStatus))
                    CardInitCardState.NEEDS_SETUP -> if (view.setupComplete) {
                        publish(view.copy(model = model, cardState = inspection.state,
                            lockedIdentityHex = activeHex, identityStatus = res.identityStatus,
                            notice = CardInitNotice(CardInitProblem.CARD_STATE_CHANGED)))
                    } else {
                        publish(view.copy(lockedIdentityHex = activeHex, identityStatus = res.identityStatus))
                        showPin(CardInitPinKind.NEW, inspection.state, null)
                    }
                    CardInitCardState.NEEDS_SEED -> {
                        publish(view.copy(lockedIdentityHex = activeHex, identityStatus = res.identityStatus))
                        showPin(CardInitPinKind.EXISTING, inspection.state, null)
                    }
                }
            }.onFailure { publish(view.copy(notice = noticeFor(it))) }
        }
    }

    private fun showPin(kind: CardInitPinKind, state: CardInitCardState?, notice: CardInitNotice?) {
        clearFirstPin()
        publish(view.copy(model = model, stage = CardInitStage.PIN, pinKind = kind, cardState = state ?: view.cardState,
            pinConfirming = false, pinRevision = view.pinRevision + 1, waitingForTap = false, notice = notice))
    }

    fun identifyAgain() {
        if (ready(CardInitStage.PIN) && retryingRandom) {
            retryingRandom = false
            publish(view.copy(stage = if (freshRandom) CardInitStage.CARD_ENTROPY else CardInitStage.CARD_ENTROPY_NOTICE, pinRevision = view.pinRevision + 1, notice = null))
            return
        }
        if (ready(CardInitStage.SEEDED) || ready(CardInitStage.PIN)) {
            clearFirstPin()
            publish(view.copy(stage = CardInitStage.IDENTIFY, cardState = null, pinKind = null, pinConfirming = false,
                pinRevision = view.pinRevision + 1, notice = null))
        }
    }

    /** Ownership of [bytes] transfers on entry; Kotlin keeps no PIN bytes after this returns. */
    fun submitPin(bytes: ByteArray): Boolean {
        try {
            host.checkOwner()
            if (!ready(CardInitStage.PIN)) return false
            val kind = view.pinKind ?: return false
            if (model == CardModel.KEYCARD4) {
                submitKeycardPin(bytes)
                return false
            }
            val pin = try { pendingCardPinClearing(bytes, model) } catch (_: Exception) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = CardInitNotice(CardInitProblem.INVALID_PIN)))
                return false
            }
            if (retryingRandom) {
                val setup = setupSession ?: run { pin.cancel(); return false }
                launch(work = { setup.setCardRandomRetryPin(pin) }, cleanup = { pin.cancel() }) { result ->
                    result.onSuccess {
                        publish(view.copy(stage = if (freshRandom) CardInitStage.CARD_ENTROPY else CardInitStage.CARD_ENTROPY_NOTICE, pinRevision = view.pinRevision + 1,
                            cardRandomRetryPinRequired = false, notice = null))
                        waitForTap()
                    }.onFailure(::stop)
                }
                return false
            }
            if (model != CardModel.KEYCARD4 && view.setupComplete && material != null) {
                val setup = setupSession ?: run { pin.cancel(); return false }
                launch(work = { setup.setCardRandomRetryPin(pin) }, cleanup = { pin.cancel() }) { result ->
                    result.onSuccess { prepareWrite() }.onFailure(::stop)
                }
                return false
            }
            if (kind == CardInitPinKind.NEW && !view.pinConfirming) {
                clearFirstPin()
                firstPin = pin
                publish(view.copy(pinConfirming = true, pinRevision = view.pinRevision + 1, notice = null))
                return false
            }
            val primary = if (kind == CardInitPinKind.NEW) firstPin else pin
            val confirmation = if (kind == CardInitPinKind.NEW) pin else null
            firstPin = null
            val handle = material
            if (primary == null || (view.setupComplete && handle == null)) {
                pin.cancel()
                showPin(kind, null, CardInitNotice(CardInitProblem.PIN_MISMATCH))
                return false
            }
            publish(view.copy(pinRevision = view.pinRevision + 1))
            if (!view.setupComplete) {
                val expectedId = expectedIdentity?.copyOf()
                launch(work = { ports.setupForModelWithExpected(primary, confirmation, kind, model, expectedId) },
                    cleanup = { primary.cancel(); confirmation?.cancel(); expectedId?.fill(0) }, discard = ::dispose) { result ->
                    result.onSuccess {
                        setupSession = it
                        publish(view.copy(stage = CardInitStage.CONFIRM, pinConfirming = false, notice = null))
                    }.onFailure { failure ->
                        when (failure) {
                            is CardInitException.PinMismatch -> showPin(kind, null, CardInitNotice(CardInitProblem.PIN_MISMATCH))
                            is CardInitException.InvalidPin -> showPin(kind, null, CardInitNotice(CardInitProblem.INVALID_PIN))
                            else -> stop(failure)
                        }
                    }
                }
                return false
            }
            val expectedId = expectedIdentity?.copyOf()
            launch(work = { requireNotNull(handle).beginForModelWithExpected(primary, confirmation, kind, model, expectedId) },
                cleanup = { primary.cancel(); confirmation?.cancel(); expectedId?.fill(0) }, discard = ::dispose) { result ->
                result.onSuccess {
                    session = it
                    sessionConnected = false
                    publish(view.copy(stage = CardInitStage.CONFIRM, pinConfirming = false, notice = null))
                }.onFailure { failure ->
                    when (failure) {
                        is CardInitException.PinMismatch -> showPin(kind, null, CardInitNotice(CardInitProblem.PIN_MISMATCH))
                        is CardInitException.InvalidPin -> showPin(kind, null, CardInitNotice(CardInitProblem.INVALID_PIN))
                        else -> stop(failure)
                    }
                }
            }
            return false
        } finally {
            bytes.fill(0)
        }
    }

    /** The unified risk prompt was accepted on the confirmation page; the next tap may write. */
    fun acceptRisk() {
        if (!ready(CardInitStage.CONFIRM)) return
        val setup = setupSession
        if (setup != null && !view.setupComplete) {
            launch(work = { setup.confirmRisk(true) }) { result ->
                result.onSuccess {
                    tapCounter++
                    publish(view.copy(stage = CardInitStage.WRITE, waitingForTap = true, tapToken = tapCounter, notice = null))
                }.onFailure(::stop)
            }
            return
        }
        if (session == null) return
        tapCounter++
        publish(view.copy(stage = CardInitStage.WRITE, waitingForTap = true, tapToken = tapCounter, notice = null))
    }

    fun declineRisk() {
        if (!ready(CardInitStage.CONFIRM)) return
        val setup = setupSession
        if (setup != null && !view.setupComplete) {
            setupSession = null
            dispose(setup)
            publish(view.copy(stage = CardInitStage.STOPPED, notice = CardInitNotice(CardInitProblem.RISK_DECLINED),
                outcome = CardInitOutcome.SEED_NOT_SENT))
            return
        }
        val current = session ?: return
        session = null
        setupSession = null
        launch(work = { current.cancel() }, discard = {}) { result ->
            dispose(current)
            setup?.let(::dispose)
            discardMaterial()
            publish(view.copy(stage = CardInitStage.STOPPED, notice = CardInitNotice(CardInitProblem.RISK_DECLINED),
                outcome = result.getOrNull() ?: CardInitOutcome.SEED_NOT_SENT))
        }
    }

    private data class SetupResult(
        val availability: CardRandomAvailability?,
        val pinRequired: Boolean,
        val identityKey: ByteArray? = null,
        val alreadyRegistered: Boolean = false,
    )

    private fun readSetupResult(current: CardSetupPort, step: CardInitStep): SetupResult {
        val availability = current.cardRandomAvailability()
        val pinRequired = availability == CardRandomAvailability.FAILED && current.cardRandomFailure() !is CardInitException.CardChannelFailed
        check(step == if (availability == CardRandomAvailability.COLLECTED) CardInitStep.COMPLETED
            else CardInitStep.AWAITING_RISK_CONFIRMATION)
        return SetupResult(availability, pinRequired)
    }

    private fun acceptSetupResult(result: SetupResult, afterRetry: Boolean) {
        retryingRandom = false
        val collected = result.availability == CardRandomAvailability.COLLECTED
        result.identityKey?.let { key ->
            setupCompletedIdentity?.fill(0)
            setupCompletedIdentity = key.copyOf()
            if (expectedIdentity == null) {
                expectedIdentity = key.copyOf()
            }
        }
        val activeKey = result.identityKey ?: setupCompletedIdentity
        publish(view.copy(stage = if (afterRetry && !collected) CardInitStage.CARD_ENTROPY_NOTICE
            else if (result.availability != null && !collected) CardInitStage.CARD_ENTROPY_NOTICE else CardInitStage.SETUP_DONE,
            setupComplete = true, cardRandom = result.availability,
            cardRandomRetryPinRequired = result.pinRequired, writing = false, waitingForTap = false,
            cardState = CardInitCardState.NEEDS_SEED, pinKind = null, notice = null,
            lockedIdentityHex = expectedIdentity?.let(::initKeyHex) ?: view.lockedIdentityHex,
            setupIdentityKeyHex = activeKey?.let(::initKeyHex) ?: view.setupIdentityKeyHex,
            setupIdentityRegistered = result.alreadyRegistered || view.setupIdentityRegistered,
            setupIdentityRegisterError = null))
    }

    private fun setupCard(channel: CardChannel) {
        val current = setupSession ?: run { channel.close(); return }
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
        launch(work = {
            var step = current.connect(channel)
            if (step == CardInitStep.AWAITING_IDENTITY) step = current.verifyIdentity()
            check(step == CardInitStep.COMPLETED)
            val key = runCatching { current.identityPublicKey() }.getOrNull()
            val registered = if (key != null) {
                runCatching { ports.satochipRegistry().any { it.model == model && it.identityPublicKey.contentEquals(key) } }
                    .getOrDefault(false)
            } else false
            SetupResult(null, false, key, registered)
        }, refused = { channel.close() }) { result ->
            result.onSuccess { acceptSetupResult(it, false) }.onFailure {
                val sent = current.setupSent()
                setupSession = null; dispose(current)
                publish(view.copy(stage = CardInitStage.STOPPED, writing = false,
                    notice = if (sent) CardInitNotice(CardInitProblem.SETUP_RESULT_UNKNOWN) else noticeFor(it),
                    outcome = CardInitOutcome.SEED_NOT_SENT))
            }
        }
    }

    private fun retryRandomTap(channel: CardChannel) {
        val current = setupSession ?: run { channel.close(); return }
        publish(view.copy(waitingForTap = false, writing = true, notice = null))
        launch(work = { readSetupResult(current, if (freshRandom) current.fetchCardRandom(channel) else current.retryCardRandom(channel)) },
            refused = { channel.close() }) { result ->
            result.onSuccess {
                freshRandom = false
                acceptSetupResult(it, true)
                if (it.availability == CardRandomAvailability.COLLECTED) generateSatochipMnemonic()
            }.onFailure { failure ->
                if (failure is CardInitException.CardChannelFailed) {
                    retryingRandom = false
                    publish(view.copy(stage = CardInitStage.CARD_ENTROPY_NOTICE, writing = false,
                        waitingForTap = false, cardRandom = CardRandomAvailability.FAILED,
                        cardRandomRetryPinRequired = false, notice = noticeFor(failure)))
                } else stop(failure)
            }
        }
    }

    /**
     * One Keycard tap: 32 card bytes and the phone input become the fixed 24 words.
     *
     * The card bytes are consumed by the mixed generator. A failure keeps this page open
     * for another tap, because this card family has no phone-only fallback.
     */
    private fun keycardRandomTap(channel: CardChannel) {
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
        launch(work = {
            val entropy = ports.fetchCardEntropy(channel)
            try {
                ports.generateMixed(entropy)
            } finally {
                entropy.discard()
            }
        }, discard = ::dispose, refused = { channel.close() }) { result ->
            result.onSuccess {
                generation = it
                retryingRandom = false
                freshRandom = false
                publish(view.copy(stage = CardInitStage.COPY_GUIDE, source = CardInitSource.GENERATE,
                    setupComplete = true, wordCount = 24, position = 0, writing = false, notice = null))
            }.onFailure { failure ->
                publish(view.copy(writing = false, waitingForTap = false, notice = noticeFor(failure)))
            }
        }
    }

    /** Creates the one wallet setup for the entered PIN, or replaces a PIN the card refused. */
    private fun submitKeycardPin(bytes: ByteArray) {
        val handle = material
        if (handle == null) {
            showPin(CardInitPinKind.EXISTING, null, CardInitNotice(CardInitProblem.PIN_MISMATCH))
            return
        }
        val existing = wallet
        if (existing != null) {
            val pin = bytes.copyOf()
            launch(work = { existing.retry(pin) }, cleanup = { pin.fill(0) }) { result ->
                result.onSuccess { waitForWrite() }.onFailure { failure ->
                    if (failure is CardInitException.InvalidPin) showPin(CardInitPinKind.EXISTING, null, CardInitNotice(CardInitProblem.INVALID_PIN))
                    else stop(failure)
                }
            }
            return
        }
        // The FFI constructor validates the PIN and takes the seed synchronously; no I/O here.
        val port = try {
            handle.keycardWallet(bytes)
        } catch (failure: Exception) {
            if (failure is CardInitException.InvalidPin) showPin(CardInitPinKind.EXISTING, null, CardInitNotice(CardInitProblem.INVALID_PIN))
            else stop(failure)
            return
        }
        wallet = port
        waitForWrite()
    }

    private fun waitForWrite() {
        tapCounter++
        publish(view.copy(stage = CardInitStage.WRITE, pinRevision = view.pinRevision + 1, pinKind = CardInitPinKind.EXISTING,
            waitingForTap = true, tapToken = tapCounter, notice = null))
    }

    private fun walletWrite(channel: CardChannel) {
        val current = wallet ?: run { channel.close(); return }
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
        launch(work = { current.write(channel) }, refused = { channel.close() }) { result ->
            result.onSuccess { status -> walletSettled(status.hasWallet) }
                .onFailure { failure -> keycardWriteFailed(current, failure) }
        }
    }

    private fun keycardWriteFailed(current: KeycardWalletPort, failure: Throwable) {
        if (current.attempted()) {
            // The seed was sent once; only a new read-only authorization may prove the result.
            publish(view.copy(stage = CardInitStage.VERIFY, writing = false, waitingForTap = false,
                notice = CardInitNotice(CardInitProblem.CHANNEL_LOST)))
            waitForTap()
            return
        }
        when (failure) {
            // Nothing was sent, but the PIN was refused: the user must enter a different one.
            is CardInitException.WrongPin, is CardInitException.InvalidPin -> publish(view.copy(
                stage = CardInitStage.PIN, writing = false, waitingForTap = false,
                pinRevision = view.pinRevision + 1, notice = noticeFor(failure)))
            // Nothing was sent and the same PIN may be used with the right card.
            is CardInitException.InvalidCardIdentity, is CardInitException.CardChannelFailed -> publish(view.copy(
                stage = CardInitStage.WRITE, writing = false, waitingForTap = false, notice = noticeFor(failure)))
            else -> stop(failure)
        }
    }

    private fun walletVerify(channel: CardChannel) {
        val current = wallet ?: run { channel.close(); return }
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
        launch(work = { current.verify(channel) }, refused = { channel.close() }) { result ->
            result.onSuccess { status -> walletSettled(status.hasWallet) }
                .onFailure { failure ->
                    if (failure is CardInitException.CardChannelFailed) {
                        publish(view.copy(stage = CardInitStage.VERIFY, writing = false, waitingForTap = false,
                            notice = noticeFor(failure)))
                    } else walletStop(failure)
                }
        }
    }

    /** The seed was sent once and the read-only check did not prove it: keep the backup. */
    private fun walletStop(failure: Throwable) {
        val current = wallet
        wallet = null
        current?.let { runCatching { it.cancel() }; dispose(it) }
        discardMaterial()
        publish(view.copy(stage = CardInitStage.STOPPED, writing = false, waitingForTap = false,
            notice = noticeFor(failure), outcome = CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
    }

    private fun walletSettled(hasWallet: Boolean) {
        val current = wallet
        wallet = null
        current?.let(::dispose)
        discardMaterial()
        if (!hasWallet) {
            publish(view.copy(stage = CardInitStage.STOPPED, writing = false, waitingForTap = false,
                notice = CardInitNotice(CardInitProblem.WALLET_NOT_WRITTEN), outcome = CardInitOutcome.SEED_NOT_SENT))
            return
        }
        publish(view.copy(stage = CardInitStage.RESULT, writing = false, waitingForTap = false,
            outcome = CardInitOutcome.READBACK_MATCHED, notice = null))
    }

    private fun write(channel: CardChannel) {
        val current = session ?: run { channel.close(); return }
        val connectedBefore = sessionConnected
        publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
        launch(work = { drive(current, channel, connectedBefore) }, refused = { channel.close() }) { result ->
            val report = result.getOrElse { failure -> WriteReport(false, failure as? Exception, false, false, connectedBefore, runCatching { current.cancel() }.getOrNull()) }
            applyWrite(current, report)
        }
    }

    private fun drive(current: CardInitSessionPort, channel: CardChannel, connectedBefore: Boolean): WriteReport {
        var connected = connectedBefore
        return try {
        var step = current.connect(channel)
        connected = true
        while (true) {
            step = when (step) {
                CardInitStep.AWAITING_IDENTITY -> current.verifyIdentity()
                CardInitStep.AWAITING_RISK_CONFIRMATION -> current.confirmRisk(true)
                CardInitStep.READY_TO_WRITE -> current.writeAndVerify()
                else -> break
            }
        }
        if (step == CardInitStep.COMPLETED) WriteReport(true, null, false, false, true, current.cancel())
        else WriteReport(false, null, step == CardInitStep.AWAITING_CARD, false, true,
            if (step == CardInitStep.AWAITING_CARD) null else current.cancel())
    } catch (failure: Exception) {
        val progress = runCatching { current.progress() }.getOrNull()
        val retry = progress == CardInitStep.AWAITING_CARD
        WriteReport(false, failure, retry, false, connected, if (retry) null else current.cancel())
    }
    }

    private fun applyWrite(current: CardInitSessionPort, report: WriteReport) {
        val failure = report.failure
        sessionConnected = report.connected
        when {
            report.completed -> {
                val handles = listOfNotNull(setupSession, current, material)
                setupSession = null
                session = null
                material = null
                if (!disposeAllChecked(handles)) {
                    host.end()
                    return
                }
                publish(view.copy(stage = CardInitStage.RESULT, writing = false, outcome = report.outcome, notice = null))
            }
            report.retryTap -> {
                // Rust already erased its retained copy on the first successful connect.
                if (report.connected) discardMaterial()
                publish(view.copy(writing = false, waitingForTap = false, notice = CardInitNotice(CardInitProblem.CHANNEL_LOST)))
            }
            report.materialReturned -> {
                session = null
                dispose(current)
                publish(view.copy(writing = false))
                if (failure is CardInitException.WrongPin && view.pinKind == CardInitPinKind.EXISTING) {
                    showPin(CardInitPinKind.EXISTING, null, noticeFor(failure))
                } else {
                    publish(view.copy(stage = CardInitStage.IDENTIFY, cardState = null, pinKind = null,
                        pinConfirming = false, pinRevision = view.pinRevision + 1, notice = noticeFor(failure ?: IllegalStateException())))
                }
            }
            else -> {
                session = null
                dispose(current)
                discardMaterial()
                publish(view.copy(stage = CardInitStage.STOPPED, writing = false,
                    notice = noticeFor(failure ?: IllegalStateException()), outcome = report.outcome ?: CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
            }
        }
    }

    // Navigation.
    /** Back navigation inside the flow. Pages past the point of no return ask to end the session. */
    fun back(): Boolean {
        host.checkOwner()
        if (closed || inFlight || !host.available()) return true
        when (view.stage) {
            CardInitStage.SOURCE -> host.leave()
            CardInitStage.SETUP_DONE -> if (setupSession != null) host.leave() else return false
            CardInitStage.CARD_ENTROPY_NOTICE -> {
                if (view.waitingForTap) stopWaiting() else {
                    returnToSource()
                }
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

    private fun discardMaterial() {
        val old = material
        material = null
        if (old != null) dispose(old)
    }

    private fun closePrefix() { prefix?.close(); prefix = null }
    private fun clearShownWords() { shownWords?.fill(0); shownWords = null }
    private fun closeDrafts() {
        draft?.close(); draft = null
        repeatDraft?.close(); repeatDraft = null
        resetUnicode()
    }
    private fun clearFirstPin() { firstPin?.cancel(); firstPin = null }
    private fun resetUnicode() { unicodeScalar = 0; unicodeLength = 0 }

    private fun stop(failure: Throwable) {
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

    private fun ready(stage: CardInitStage): Boolean {
        host.checkOwner()
        return !closed && !inFlight && view.stage == stage && host.available()
    }

    private fun publish(next: CardInitView) {
        // Leaving backup entry by any route erases its display copy.
        if (next.stage != CardInitStage.BACKUP_WORDS) { backupWords?.close(); backupWords = null }
        view = next
        host.publish(next)
    }

    private fun <T> launch(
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

private fun initKeyHex(key: ByteArray): String = key.joinToString("") { "%02x".format(it) }

internal fun noticeFor(failure: Throwable): CardInitNotice = when (failure) {
    is CardInitException.RandomUnavailable -> CardInitNotice(CardInitProblem.RANDOM_UNAVAILABLE)
    is CardInitException.BackupMismatch -> CardInitNotice(CardInitProblem.BACKUP_MISMATCH)
    is CardInitException.InvalidChecksum, is CardInitException.InvalidWordCount -> CardInitNotice(CardInitProblem.INVALID_CHECKSUM)
    is CardInitException.WordOutOfRange, is CardInitException.TooManyWords -> CardInitNotice(CardInitProblem.INVALID_WORD)
    is CardInitException.InvalidPassphrase -> CardInitNotice(CardInitProblem.INVALID_PASSPHRASE)
    is CardInitException.PassphraseMismatch -> CardInitNotice(CardInitProblem.PASSPHRASE_MISMATCH)
    is CardInitException.InvalidPin -> CardInitNotice(CardInitProblem.INVALID_PIN)
    is CardInitException.PinMismatch -> CardInitNotice(CardInitProblem.PIN_MISMATCH)
    is CardInitException.WrongPin -> if (failure.remaining.toInt() == 0) CardInitNotice(CardInitProblem.PIN_BLOCKED)
        else CardInitNotice(CardInitProblem.WRONG_PIN, failure.remaining.toInt())
    is CardInitException.CardPinRejected -> CardInitNotice(CardInitProblem.WRONG_PIN, -1)
    is CardInitException.CardPinBlocked -> CardInitNotice(CardInitProblem.PIN_BLOCKED)
    is CardInitException.CardStateChanged -> CardInitNotice(CardInitProblem.CARD_STATE_CHANGED)
    is CardInitException.CardChannelFailed -> CardInitNotice(CardInitProblem.CHANNEL_LOST)
    is CardInitException.AlreadySeeded -> CardInitNotice(CardInitProblem.ALREADY_SEEDED)
    is CardInitException.PartialSetup -> CardInitNotice(CardInitProblem.PARTIAL_SETUP)
    is CardInitException.ReadbackMismatch -> CardInitNotice(CardInitProblem.READBACK_MISMATCH)
    is CardInitException.InvalidCardIdentity -> CardInitNotice(CardInitProblem.IDENTITY_FAILED)
    is CardInitException.CardAppletUnavailable -> CardInitNotice(CardInitProblem.APPLET_UNAVAILABLE)
    is CardInitException.CardUnsupportedVersion -> CardInitNotice(CardInitProblem.UNSUPPORTED_VERSION)
    is CardInitException.CardVersionMismatch -> CardInitNotice(CardInitProblem.VERSION_MISMATCH)
    is CardInitException.CardNfcDisabled -> CardInitNotice(CardInitProblem.NFC_DISABLED)
    is CardInitException.CardTwoFactorEnabled -> CardInitNotice(CardInitProblem.TWO_FACTOR)
    is CardInitException.CardSecurityFailure -> CardInitNotice(CardInitProblem.SECURITY_FAILURE)
    is CardInitException.RiskDeclined -> CardInitNotice(CardInitProblem.RISK_DECLINED)
    else -> CardInitNotice(CardInitProblem.INTERNAL)
}

internal fun cardInitNoticeMessage(notice: CardInitNotice, model: CardModel = CardModel.SATOCHIP_V0_12): String = when (notice.problem) {
    CardInitProblem.RANDOM_UNAVAILABLE -> "系统随机数不可用，没有生成助记词。请结束会话后重试。"
    CardInitProblem.BACKUP_MISMATCH -> "输入的助记词与生成的助记词不一致。请查看完整助记词核对，然后重新完整输入。"
    CardInitProblem.INVALID_CHECKSUM -> "助记词校验和无效。请对照你的纸质备份检查，点击输错的单词即可直接修改。"
    CardInitProblem.INVALID_WORD -> "所选词与输入的字母不符，请重新选择。"
    CardInitProblem.INVALID_CODEPOINT -> "不是有效的 Unicode 码点，请重新输入。"
    CardInitProblem.INVALID_PASSPHRASE -> "密码短语编码无效，请使用内置键盘重新输入。"
    CardInitProblem.PASSPHRASE_MISMATCH -> "两次输入的密码短语不一致，已清除。请重新输入两次。"
    CardInitProblem.INVALID_PIN -> if (model == CardModel.KEYCARD4) "PIN 必须是 6 位数字，请重新输入。"
        else "PIN 必须是 4 到 16 位数字，请重新输入。"
    CardInitProblem.PIN_MISMATCH -> "两次输入的新 PIN 不一致，已清除。请重新设置。"
    CardInitProblem.WRONG_PIN -> if (notice.detail >= 0) "卡片拒绝了这个 PIN，没有自动重试。剩余 ${notice.detail} 次机会；次数用完卡片会锁定。"
        else "卡片拒绝了这个 PIN，没有自动重试。"
    CardInitProblem.PIN_BLOCKED -> "卡片报告 PIN 已锁定。请停止尝试；本应用不提供解锁。"
    CardInitProblem.CARD_STATE_CHANGED -> if (model == CardModel.KEYCARD4)
        "卡片状态与预期不符：可能尚未设置 PIN，或已有钱包。本次没有发送 PIN 或助记词。"
        else "卡片状态与识别时不同，没有写入种子，已输入的 PIN 不会用于另一种情况。请重新贴卡识别。"
    CardInitProblem.CHANNEL_LOST -> if (model == CardModel.KEYCARD4) "卡片连接中断。请重新贴同一张卡继续；会先核对卡片识别码。"
        else "卡片连接中断。请重新贴同一张卡继续；会先核对本会话锁定的卡片识别码。"
    CardInitProblem.ALREADY_SEEDED -> if (model == CardModel.KEYCARD4) "卡片已有钱包，拒绝写入，也不会覆盖。"
        else "卡片已有种子，拒绝写入。"
    CardInitProblem.PARTIAL_SETUP -> "SETUP 结果不明且卡片仍显示未设置，已停止。不会重发 SETUP，也不会轮试 PIN；请用外部工具诊断这张卡。"
    CardInitProblem.READBACK_MISMATCH -> "卡片读回的账户与备份派生的不一致。请不要使用这张卡。"
    CardInitProblem.IDENTITY_FAILED -> "卡片身份核验失败，没有写入种子，通道已关闭。"
    CardInitProblem.WALLET_NOT_WRITTEN -> "只读核对显示卡片仍没有钱包。本次没有重发助记词；如需继续，请重新开始流程。"
    CardInitProblem.APPLET_UNAVAILABLE -> if (model == CardModel.KEYCARD4) "没有检测到兼容的 Keycard Applet，没有发送 PIN。"
        else "没有检测到兼容的 Satochip Applet，没有发送 PIN。"
    CardInitProblem.UNSUPPORTED_VERSION -> if (model == CardModel.KEYCARD4)
        "卡片 Applet 版本或安全通道不受支持（需要 Keycard Applet 4.0 或 4.0.1），没有发送 PIN。"
        else "卡片协议版本或安全通道要求不受支持（需要协议 0.12 / Applet 0.5 或协议 0.16 / Applet 0.1），没有发送 PIN。"
    CardInitProblem.VERSION_MISMATCH -> "卡片版本与所选版本不符，通道已关闭，没有发送 PIN。"
    CardInitProblem.NFC_DISABLED -> "卡片的 NFC 功能不可用，请使用读卡器和外部工具处理。"
    CardInitProblem.TWO_FACTOR -> "卡片启用了 2FA，本应用不支持，没有发送 PIN。"
    CardInitProblem.SECURITY_FAILURE -> "卡片响应或安全通道校验失败，通道已关闭。"
    CardInitProblem.RISK_DECLINED -> "没有确认风险提示，没有写入种子。"
    CardInitProblem.SETUP_RESULT_UNKNOWN -> "卡片设置命令已发送，结果未知，卡片可能已被修改。请停止操作并使用外部工具诊断；没有发送种子。"
    CardInitProblem.INTERNAL -> "当前操作未成功。请结束会话后重新开始。"
}

internal fun cardInitOutcomeMessage(outcome: CardInitOutcome?, model: CardModel = CardModel.SATOCHIP_V0_12): String = when (outcome) {
    CardInitOutcome.SEED_NOT_SENT -> if (model == CardModel.KEYCARD4)
        "可以确认本流程没有向卡片写入钱包；卡片上已执行的命令不会撤销。"
        else "可以确认本流程没有向卡片写入种子。卡片可能已停在“已设置、未写种子”状态，继续时需要本次设置的 PIN。"
    CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP -> if (model == CardModel.KEYCARD4)
        "助记词已经发送一次，但没有完成读回或读回不符。必须保留助记词备份；请贴卡只读核对账户，不要重写。"
        else "种子写入命令已经发出，但没有完成读回，结果未知。必须保留助记词备份；重新打开后卡片若显示已有种子，请用卡片模式导出账户与备份核对。"
    CardInitOutcome.READBACK_MATCHED -> "卡片读回的账户与备份派生的一致。"
    null -> "还没有与卡片通信。"
}


/** Shown wherever the user can cancel: ending the phone session never undoes card commands. */
internal const val CARD_INIT_CANCEL_NOTE = "取消或结束只结束手机上的会话，不会撤销卡片上已经执行的命令。如种子写入命令已发出但尚未完成读回，结果未知，必须保留备份；重新打开后若卡片已有种子，请从卡片模式导出账户并与备份核对。"
