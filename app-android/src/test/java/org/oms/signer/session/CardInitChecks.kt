package org.oms.signer.session

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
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
import org.oms.signer.bindings.PendingCardPin

private class FakeChannel : CardChannel {
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray = byteArrayOf(0x90.toByte(), 0x00)
    override fun isConnected(): Boolean = closes == 0
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

/** Queues work so checks can observe in-flight state; results are applied by [drain]. */
private class FakeHost : CardInitHost {
    var isAvailable = true
    val queue = ArrayDeque<() -> Unit>()
    var publishes = 0
    var leaves = 0
    var ends = 0
    var beforeResult: (() -> Unit)? = null
    var resolvedModel: CardModel? = null
    override fun checkOwner() = Unit
    override fun available() = isAvailable
    override fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit) {
        queue.add {
            val result = try { Result.success(work()) } catch (failure: Exception) { Result.failure(failure) }
            beforeResult?.invoke()
            done(result)
        }
    }
    override fun publish(view: CardInitView) { publishes++ }
    override fun resolveCardModel(model: CardModel) { resolvedModel = model }
    override fun leave() { leaves++ }
    override fun end() { ends++ }
    fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
}

private open class Handle : AutoCloseable {
    var cancels = 0
    var closes = 0
    override fun close() { closes++ }
    val erased get() = cancels > 0
}

private class FakeGeneration(var count: Int, private val expectedNetwork: AppNetwork) : Handle(), CardInitGenerationPort {
    var verificationResets = 0
    var words = wordsFor(count, 0)
    val entered = IntArray(24) { -1 }
    val passphrases = mutableListOf<ByteArray>()
    var material: FakeMaterial? = null
    /** Test probe: makes the material handed to the completion callback fail account(). */
    var materialAccountFailure: Exception? = null
    override fun wordAt(position: Int) = words[position]
    override fun setVerificationWord(position: Int, index: Int) { entered[position] = index }
    override fun resetVerification() {
        verificationResets++
        entered.fill(-1)
    }
    override fun verifyBackup() {
        val matches = (0 until count).all { entered[it] == words[it] }
        entered.fill(-1)
        if (!matches) throw CardInitException.BackupMismatch()
    }
    override fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort {
        passphrases += ByteArray(0)
        passphrases += ByteArray(0)
        check(network == expectedNetwork && account == 0u)
        return FakeMaterial(network).also { material = it; it.accountFailure = materialAccountFailure }
    }
    override fun finishWithPassphrase(
        passphrase: org.oms.signer.bindings.PassphraseInput,
        passphraseRevision: ULong,
        confirmation: org.oms.signer.bindings.PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort {
        val first = passphraseBytes(passphrase, passphraseRevision)
        val second = passphraseBytes(confirmation, confirmationRevision)
        passphrases += first
        passphrases += second
        check(network == expectedNetwork && account == 0u)
        val equal = first.contentEquals(second)
        first.fill(0)
        second.fill(0)
        if (!equal) throw CardInitException.PassphraseMismatch()
        return FakeMaterial(network).also { material = it; it.accountFailure = materialAccountFailure }
    }
    override fun cancel() { cancels++ }
    companion object {
        fun wordsFor(count: Int, salt: Int) = IntArray(count) { (it * 97 + 11 + salt * 13) % 2048 }
    }
}

private fun passphraseBytes(input: org.oms.signer.bindings.PassphraseInput, revision: ULong): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for (i in 0u until input.characterCount()) {
        val cp = input.readScalar(i, revision) ?: throw CardInitException.InvalidState()
        out.write(String(Character.toChars(cp.toInt())).toByteArray(Charsets.UTF_8))
    }
    return out.toByteArray()
}

/** Mirrors the Rust entry: fixed target, positional replace, read-back, and clearing on a checksum failure. */
private class FakeBackup(private val expectedNetwork: AppNetwork = AppNetwork.SIGNET) : Handle(), CardInitBackupPort {
    val words = mutableListOf<Int>()
    var target = 12
    val passphrases = mutableListOf<ByteArray>()
    val passphraseHandles = mutableListOf<org.oms.signer.bindings.PassphraseInput>()
    fun passphrasesReleased() = passphrases.all { array -> array.all { it == 0.toByte() } } &&
        passphraseHandles.all { runCatching { it.characterCount() }.exceptionOrNull() is IllegalStateException }
    var invalidEncoding = false
    var checksumFails = false
    var finishes = 0
    var material: FakeMaterial? = null
    /** Test probe: makes the material handed to the completion callback fail account(). */
    var materialAccountFailure: Exception? = null
    /** Shifts read-back values so checks can tell Rust's answer from the tapped candidate. */
    var readbackShift = 0
    var resultNetwork = expectedNetwork
    override fun beginWords(count: Int) { check(count == 12 || count == 24); words.clear(); target = count }
    override fun resizeWordTarget(count: Int) { check(count == 12 || count == 24); if (count == 12 && words.size > 12) words.clear(); target = count }
    override fun replaceWord(position: Int, index: Int) {
        if (position !in words.indices) throw CardInitException.InvalidPosition()
        words[position] = index
    }
    override fun wordAt(position: Int): Int {
        if (position !in words.indices) throw CardInitException.InvalidPosition()
        return (words[position] + readbackShift) % 2048
    }
    override fun pushWord(index: Int) { if (words.size == target) throw CardInitException.TooManyWords(); words += index }
    override fun popWord() { words.removeAt(words.lastIndex) }
    override fun finishWords() {
        finishes++
        if (words.size != target) throw CardInitException.InvalidWordCount()
        if (checksumFails) throw CardInitException.InvalidChecksum()
    }
    override fun wordCount() = words.size
    override fun chooseEmptyPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort {
        passphrases += ByteArray(0)
        check(network == expectedNetwork && account == 0u)
        return FakeMaterial(resultNetwork).also { material = it; it.accountFailure = materialAccountFailure }
    }
    override fun choosePassphraseInput(
        input: org.oms.signer.bindings.PassphraseInput,
        revision: ULong,
        confirmation: org.oms.signer.bindings.PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort {
        check(!erased) { "the entry must outlive a passphrase mismatch" }
        passphraseHandles += listOf(input, confirmation)
        val first = passphraseBytes(input, revision)
        val second = passphraseBytes(confirmation, confirmationRevision)
        passphrases += listOf(first, second)
        check(network == expectedNetwork && account == 0u)
        val equal = first.contentEquals(second)
        first.fill(0)
        second.fill(0)
        if (invalidEncoding) throw CardInitException.InvalidPassphrase()
        if (!equal) throw CardInitException.PassphraseMismatch()
        return FakeMaterial(resultNetwork).also { material = it; it.accountFailure = materialAccountFailure }
    }
    override fun cancel() { cancels++ }
}

private class FakeMaterial(private val network: AppNetwork = AppNetwork.SIGNET) : Handle(), CardInitMaterialPort {
    val kinds = mutableListOf<CardInitPinKind>()
    val confirmations = mutableListOf<Boolean>()
    val sessions = mutableListOf<FakeSession>()
    var nextSession: () -> FakeSession = { FakeSession() }
    var beginFailure: Exception? = null
    /** Test probe: stands in for an abnormal FFI failure of the infallible Rust `account()`. */
    var accountFailure: Exception? = null
    override fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort = nextSession().also { sessions += it }
    override fun account(): CardInitAccount {
        accountFailure?.let { failure -> throw failure }
        return CardInitAccount(network, 0u, if (network == AppNetwork.BITCOIN) "m/84h/0h/0h" else "m/84h/1h/0h",
            byteArrayOf(0x64, 0xd6.toByte(), 0xb6.toByte(), 0x90.toByte()), "tpub", ByteArray(33))
    }
    override fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardInitSessionPort {
        beginFailure?.let { beginFailure = null; throw it }
        kinds += kind
        confirmations += confirmation != null
        return nextSession().also { sessions += it }
    }
    override fun cancel() { cancels++ }
}

private class FakeSession : Handle(), CardInitSessionPort {
    var step = CardInitStep.AWAITING_CARD
    var connects = 0
    var identities = 0
    var risks = 0
    var writes = 0
    var outcome = CardInitOutcome.SEED_NOT_SENT
    val connectPlan = ArrayDeque<() -> CardInitStep>()
    var identity: () -> CardInitStep = { CardInitStep.AWAITING_RISK_CONFIRMATION }
    val writePlan = ArrayDeque<() -> CardInitStep>()
    var hold: (() -> Unit)? = null
    override fun progress() = step
    override fun connect(channel: CardChannel): CardInitStep {
        connects++
        channel.close()
        step = try {
            connectPlan.removeFirstOrNull()?.invoke() ?: CardInitStep.AWAITING_IDENTITY
        } catch (failure: CardInitException) {
            // Mirrors Rust: only a lost channel keeps the session waiting for another tap.
            step = if (failure is CardInitException.CardChannelFailed) CardInitStep.AWAITING_CARD else CardInitStep.ENDED
            throw failure
        }
        return step
    }
    override fun verifyIdentity(): CardInitStep { identities++; step = identity(); return step }
    override fun confirmRisk(accepted: Boolean): CardInitStep {
        check(accepted)
        risks++
        step = CardInitStep.READY_TO_WRITE
        return step
    }
    override fun writeAndVerify(): CardInitStep {
        writes++
        hold?.invoke()
        step = writePlan.removeFirstOrNull()?.invoke() ?: run {
            outcome = CardInitOutcome.READBACK_MATCHED
            CardInitStep.COMPLETED
        }
        return step
    }
    override fun outcome() = outcome
    override fun cancel(): CardInitOutcome { cancels++; step = CardInitStep.ENDED; return outcome }
}

private class FakeSetup : Handle(), CardSetupPort {
    var v16 = false
    var pin = true
    var fetches = 0
    var discards = 0
    var generator: () -> CardInitGenerationPort = { error("no generator") }
    override fun hasSessionPin() = pin
    override fun clearCompletedSetupPin() { check(step == CardInitStep.COMPLETED); pin = false }
    override fun generateMnemonic() = generator()
    override fun discardGeneration() { discards++ }
    override fun fetchCardRandom(channel: CardChannel): CardInitStep { fetches++; return randomResult(channel) }
    private fun randomResult(channel: CardChannel): CardInitStep {
        channel.close()
        retryFailure?.let { throw it }
        if (availability == CardRandomAvailability.FAILED && randomFailure !is CardInitException.CardChannelFailed) pin = false
        step = if (availability == CardRandomAvailability.COLLECTED) CardInitStep.COMPLETED else CardInitStep.AWAITING_RISK_CONFIRMATION
        return step
    }
    var availability: CardRandomAvailability? = null
    var randomFailure: CardInitException? = null
    var retries = 0
    var retryPins = 0
    var phoneConfirmed = 0
    var retryFailure: CardInitException? = null
    var imports = 0
    override fun cardRandomAvailability() = checkNotNull(availability)
    override fun cardRandomFailure() = randomFailure
    override fun confirmPhoneOnly(): CardInitStep { phoneConfirmed++; step = CardInitStep.COMPLETED; return step }
    override fun finishSetupForImport(): CardInitStep { imports++; step = CardInitStep.COMPLETED; return step }
    override fun retryCardRandom(channel: CardChannel): CardInitStep { retries++; return randomResult(channel) }
    override fun setCardRandomRetryPin(pin: PendingCardPin) { retryPins++; this.pin = true; pin.cancel() }
    var confirmed = false
    var sent = false
    var step = CardInitStep.AWAITING_CARD
    var failAfterSent = false
    override fun confirmRisk(accepted: Boolean) { check(accepted); confirmed = true }
    override fun progress() = step
    override fun connect(channel: CardChannel): CardInitStep {
        check(confirmed)
        sent = true
        channel.close()
        if (failAfterSent) throw CardInitException.CardChannelFailed()
        step = CardInitStep.AWAITING_IDENTITY
        return step
    }
    override fun verifyIdentity(): CardInitStep { step = CardInitStep.COMPLETED; return step }
    override fun setupSent() = sent
    override fun cancel() { cancels++; step = CardInitStep.ENDED }
}

private class FakePorts(private val network: AppNetwork = AppNetwork.SIGNET) : CardInitPorts {
    val generations = mutableListOf<FakeGeneration>()
    val backups = mutableListOf<FakeBackup>()
    var inspections = 0
    val inspectedModels = mutableListOf<CardModel>()
    val setupModels = mutableListOf<CardModel>()
    /** What the fake card reports when the flow does not expect a version yet. */
    var nextModel: CardModel = CardModel.SATOCHIP_V0_12
    /** Forces a reported model regardless of the expectation, to exercise the flow's own guard. */
    var reportModel: CardModel? = null
    var generateFailure: Exception? = null
    var nextState: () -> CardInitCardState = { CardInitCardState.NEEDS_SETUP }
    var setupFailure: Exception? = null
    val setups = mutableListOf<FakeSetup>()
    var nextAvailability: CardRandomAvailability? = null
    var nextRandomFailure: CardInitException? = null
    var v16Generations = 0
    var v16PhoneOnly = false
    fun generateV016(phoneOnly: Boolean): CardInitGenerationPort {
        generateFailure?.let { throw it }
        v16Generations++; v16PhoneOnly = phoneOnly
        return FakeGeneration(24, network).also { generations += it }
    }
    override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort {
        setupModels += model
        setupFailure?.let { setupFailure = null; throw it }
        return FakeSetup().also {
            it.v16 = model == CardModel.SATOCHIP_V0_16
            it.availability = nextAvailability ?: CardRandomAvailability.COLLECTED
            it.randomFailure = nextRandomFailure
            it.generator = { generateV016(it.availability != CardRandomAvailability.COLLECTED) }
            setups += it
        }
    }
    var mixedGenerations = 0
    override fun fetchCardEntropy(channel: CardChannel): CardEntropyPort {
        channel.close()
        return object : CardEntropyPort { override fun discard() = Unit }
    }
    override fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort {
        mixedGenerations++
        return FakeGeneration(24, network).also { generations += it }
    }
    override fun backupEntry(): CardInitBackupPort = FakeBackup(network).also { backups += it }
    override fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection {
        inspections++
        model?.let { inspectedModels += it }
        try { return CardInitInspection(reportModel ?: model ?: nextModel, nextState()) } finally { channel.close() }
    }
}

private fun prepareCard(flow: CardInitFlow, host: FakeHost) {
    check(flow.current.stage == CardInitStage.IDENTIFY)
    flow.chooseGenerate()
    check(flow.current.stage == CardInitStage.IDENTIFY)
    flow.chooseBackup()
    check(flow.current.stage == CardInitStage.IDENTIFY)
    flow.waitForTap()
    flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    check(flow.current.stage == CardInitStage.PIN)
    flow.submitPin("1234".toByteArray())
    if (flow.current.pinConfirming) flow.submitPin("1234".toByteArray())
    host.drain()
    check(flow.current.stage == CardInitStage.CONFIRM)
    flow.acceptRisk(); host.drain()
    flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    check(flow.current.stage == CardInitStage.SOURCE && flow.current.setupComplete)
}

private class Rig(val words: List<String>, prepare: Boolean = true, network: AppNetwork = AppNetwork.SIGNET) {
    val ports = FakePorts(network)
    val host = FakeHost()
    val flow = CardInitFlow(ports, host, network).also { it.start(words) }
    val view get() = flow.current
    init { if (prepare) { prepareCard(flow, host); ports.nextState = { CardInitCardState.NEEDS_SEED } } }
    fun generation() = ports.generations.last()

    fun enterWord(index: Int) {
        val word = words[index]
        for (letter in word.take(4)) flow.typeLetter(letter)
        flow.selectWord(index, view.inputRevision)
        host.drain()
    }

    fun typePassphrase(text: String) {
        for (letter in text) flow.typeScalar(letter.code)
        flow.submitPassphrase(); flow.confirmPassphrase()
    }

    fun generateAndVerify(count: Int = 24) {
        flow.chooseGenerate()
        check(view.stage == CardInitStage.CARD_ENTROPY && !view.waitingForTap)
        flow.waitForTap()
        check(view.stage == CardInitStage.CARD_ENTROPY && view.waitingForTap)
        flow.onChannel(FakeChannel(), view.tapToken); host.drain()
        check(view.stage == CardInitStage.COPY_GUIDE && view.wordCount == count)
        flow.startDisplay(); host.drain()
        for (position in 0 until count) {
            check(view.stage == CardInitStage.SHOW_WORD)
            check(flow.displayedWord(position) == generation().words[position])
        }
        check(flow.displayedWord(-1) == -1 && flow.displayedWord(count) == -1)
        val field = CardInitFlow::class.java.getDeclaredField("shownWords").apply { isAccessible = true }
        val displayed = field.get(flow) as ByteArray
        flow.nextWord(); host.drain()
        check(displayed.all { it == 0.toByte() }) { "display buffer must be erased after leaving the page" }
        check(view.stage == CardInitStage.REENTER && flow.displayedWord(0) == -1)
        for (index in generation().words) enterWord(index)
        check(view.stage == CardInitStage.REENTER && view.enteredWords == count) { "must wait for manual continue after filling words" }
        flow.confirmReentryWords(); host.drain()
        check(view.stage == CardInitStage.PASSPHRASE_CHOICE) { "full ordered reentry must unlock the passphrase choice" }
    }

    fun identify(state: CardInitCardState): FakeChannel {
        ports.nextState = { state }
        flow.waitForTap()
        val channel = FakeChannel()
        flow.onChannel(channel, view.tapToken)
        host.drain()
        return channel
    }

    fun pin(digits: String): ByteArray {
        val bytes = digits.toByteArray(Charsets.US_ASCII)
        flow.submitPin(bytes)
        check(bytes.all { it == 0.toByte() }) { "PIN bytes must be zeroed on every path" }
        host.drain()
        return bytes
    }

    fun toConfirm(state: CardInitCardState = CardInitCardState.NEEDS_SEED) {
        identify(state)
        check(view.stage == CardInitStage.PIN)
        pin("123456")
        if (state == CardInitCardState.NEEDS_SETUP) {
            check(view.pinConfirming && view.stage == CardInitStage.PIN)
            pin("123456")
        }
        check(view.stage == CardInitStage.CONFIRM) { "stage ${view.stage}" }
    }

    fun tapWrite(): FakeChannel {
        if (!view.waitingForTap) flow.waitForTap()
        val channel = FakeChannel()
        flow.onChannel(channel, view.tapToken)
        host.drain()
        return channel
    }
}

private fun dictionary(): List<String> = File("src/main/assets/bip39-english.txt").readLines().also { check(it.size == 2048) }

private fun generatedWriteCompletes(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    rig.flow.skipPassphrase(); rig.host.drain()
    val generation = rig.generation()
    check(rig.view.stage == CardInitStage.FINGERPRINT && generation.erased && generation.closes == 1)
    rig.flow.confirmFingerprint(); rig.host.drain()
    check(rig.view.stage == CardInitStage.CONFIRM)
    check(generation.passphrases.all { it.isEmpty() })
    val material = checkNotNull(generation.material)
    rig.flow.acceptRisk()
    rig.flow.acceptRisk()
    check(rig.view.stage == CardInitStage.WRITE && rig.view.waitingForTap)
    val token = rig.view.tapToken
    val first = FakeChannel()
    rig.flow.onChannel(first, token)
    check(rig.view.writing && !rig.view.waitingForTap)
    // A second callback while the write is in flight, and a stale token, are closed unused.
    val duplicate = FakeChannel()
    rig.flow.onChannel(duplicate, token)
    rig.flow.waitForTap()
    rig.flow.acceptRisk()
    check(duplicate.closes == 1)
    rig.host.drain()
    val stale = FakeChannel()
    rig.flow.onChannel(stale, token)
    check(stale.closes == 1)
    val session = material.sessions.single()
    check(session.connects == 1 && session.writes == 1 && session.risks == 1 && session.identities == 1)
    check(rig.view.stage == CardInitStage.RESULT && rig.view.outcome == CardInitOutcome.READBACK_MATCHED)
    check(session.erased && session.closes == 1 && material.erased && material.closes == 1)
    check(rig.flow.close().isEmpty())
}

private fun reentryMismatchBlocks(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    rig.flow.startDisplay(); rig.host.drain()
    rig.flow.nextWord(); rig.host.drain()
    val expected = rig.generation().words
    for (position in 0 until 24) rig.enterWord(if (position == 3) (expected[3] + 1) % 2048 else expected[position])
    rig.flow.confirmReentryWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.REENTER && rig.view.position == 0)
    check(rig.view.notice == CardInitNotice(CardInitProblem.BACKUP_MISMATCH))
    check(!cardInitNoticeMessage(checkNotNull(rig.view.notice)).contains("第 4"))
    rig.flow.skipPassphrase()
    check(rig.view.stage == CardInitStage.REENTER) { "mismatch must not continue" }
    // An unmatched candidate index is refused before reaching Rust.
    rig.flow.typeLetter(words[expected[0]][0]); rig.flow.typeLetter(words[expected[0]][1])
    val wrong = words.indexOfFirst { !it.startsWith(words[expected[0]].take(2)) }
    rig.flow.selectWord(wrong, rig.view.inputRevision)
    check(rig.view.notice?.problem == CardInitProblem.INVALID_WORD && rig.host.queue.isEmpty())
    // A delayed candidate callback for an older prefix revision is ignored.
    rig.flow.selectWord(expected[0], rig.view.inputRevision - 1)
    check(rig.host.queue.isEmpty())
}

private fun regenerationInvalidatesReentry(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    val old = rig.generation()
    check(rig.flow.back())
    rig.host.drain()
    rig.flow.startDisplay(); rig.host.drain()
    rig.flow.previousWord(); rig.host.drain()
    check(rig.view.stage == CardInitStage.SOURCE && old.erased && rig.flow.displayedWord(0) == -1)
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.ports.generations.size == 2 && rig.view.stage == CardInitStage.COPY_GUIDE && rig.view.wordCount == 24)
}

private fun randomFailureStops(words: List<String>) {
    val rig = Rig(words)
    rig.ports.generateFailure = CardInitException.RandomUnavailable()
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.view.stage == CardInitStage.STOPPED && rig.view.notice?.problem == CardInitProblem.RANDOM_UNAVAILABLE)
    check(rig.ports.generations.isEmpty() && rig.flow.displayedWord(0) == -1)
}

private fun passphraseIsDoubleEnteredAndZeroed(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    rig.flow.enterPassphrase()
    for (point in "Ab".map { it.code }) rig.flow.typeScalar(point)
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase()
    check(rig.view.stage == CardInitStage.PASSPHRASE_REPEAT && rig.view.passphraseLength == 0)
    rig.flow.typeScalar('A'.code); rig.flow.typeScalar('c'.code)
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE && rig.view.notice?.problem == CardInitProblem.PASSPHRASE_MISMATCH)
    check(rig.generation().passphrases.size == 2 && rig.generation().passphrases.all { array -> array.all { it == 0.toByte() } })
    rig.flow.typeUnicodeDigit(0xe); rig.flow.typeUnicodeDigit(9); rig.flow.commitUnicode()
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase()
    rig.flow.typeScalar(0xe9)
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT && rig.view.passphraseUsed)
    rig.flow.confirmFingerprint(); rig.host.drain()
    check(rig.view.stage == CardInitStage.CONFIRM && rig.view.passphraseUsed)
    check(rig.generation().passphrases.size == 4 && rig.generation().passphrases.all { array -> array.isNotEmpty() && array.all { it == 0.toByte() } })
}

private fun cardStatesRouteBeforePin(words: List<String>) {
    val rig = Rig(words, prepare = false)
    val seeded = rig.identify(CardInitCardState.SEEDED)
    check(seeded.closes == 1 && rig.view.stage == CardInitStage.SEEDED)
    rig.flow.submitPin("1234".toByteArray())
    check(rig.view.stage == CardInitStage.SEEDED && rig.host.queue.isEmpty())
    rig.flow.identifyAgain()
    // Unsupported profile, 2FA or a missing applet keep the identify page; no PIN has been asked for.
    for ((failure, problem) in listOf(
        CardInitException.CardTwoFactorEnabled() to CardInitProblem.TWO_FACTOR,
        CardInitException.CardUnsupportedVersion() to CardInitProblem.UNSUPPORTED_VERSION,
        CardInitException.CardAppletUnavailable() to CardInitProblem.APPLET_UNAVAILABLE,
    )) {
        rig.ports.nextState = { throw failure }
        rig.flow.waitForTap()
        val channel = FakeChannel()
        rig.flow.onChannel(channel, rig.view.tapToken); rig.host.drain()
        check(channel.closes == 1 && rig.view.stage == CardInitStage.IDENTIFY && rig.view.notice?.problem == problem)
    }
    rig.toConfirm(CardInitCardState.NEEDS_SEED)
    check(rig.ports.setups.size == 1 && rig.view.pinKind == CardInitPinKind.EXISTING)
}

private fun newPinMismatchAndInvalidPin(words: List<String>) {
    val rig = Rig(words, prepare = false)
    rig.identify(CardInitCardState.NEEDS_SETUP)
    rig.pin("123")
    check(rig.view.notice?.problem == CardInitProblem.INVALID_PIN && !rig.view.pinConfirming)
    rig.ports.setupFailure = CardInitException.PinMismatch()
    rig.pin("1234"); rig.pin("4321")
    check(rig.view.stage == CardInitStage.PIN && !rig.view.pinConfirming && rig.view.notice?.problem == CardInitProblem.PIN_MISMATCH)
    check(rig.ports.setups.isEmpty())
}

private fun lostSetupResponseDoesNotClaimCardWasUntouched(words: List<String>) {
    val rig = Rig(words, prepare = false)
    rig.identify(CardInitCardState.NEEDS_SETUP)
    rig.pin("1234"); rig.pin("1234")
    val setup = rig.ports.setups.single()
    setup.failAfterSent = true
    rig.flow.acceptRisk(); rig.host.drain()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.view.stage == CardInitStage.STOPPED && !rig.view.setupComplete)
    check(rig.view.notice?.problem == CardInitProblem.SETUP_RESULT_UNKNOWN)
    check(rig.view.outcome == CardInitOutcome.SEED_NOT_SENT && rig.ports.generations.isEmpty())
    check(setup.erased && setup.closes == 1)
}

private fun writeFailures(words: List<String>) {
    data class Case(val name: String, val problem: CardInitProblem, val outcome: CardInitOutcome, val taps: Int = 1,
        val setup: (FakeSession) -> Unit)
    val cases = listOf(
        Case("identity", CardInitProblem.IDENTITY_FAILED, CardInitOutcome.SEED_NOT_SENT) {
            it.identity = { throw CardInitException.InvalidCardIdentity() }
        },
        Case("locked identity", CardInitProblem.SECURITY_FAILURE, CardInitOutcome.SEED_NOT_SENT, taps = 2) { session ->
            session.writePlan.add { session.step = CardInitStep.AWAITING_CARD; throw CardInitException.CardChannelFailed() }
            session.connectPlan.add { CardInitStep.AWAITING_IDENTITY }
            session.connectPlan.add { throw CardInitException.CardSecurityFailure() }
        },
        Case("partial setup", CardInitProblem.PARTIAL_SETUP, CardInitOutcome.SEED_NOT_SENT) {
            it.connectPlan.add { throw CardInitException.PartialSetup() }
        },
        Case("readback", CardInitProblem.READBACK_MISMATCH, CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP) { session ->
            session.writePlan.add { session.outcome = CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP; throw CardInitException.ReadbackMismatch() }
        },
        Case("blocked", CardInitProblem.PIN_BLOCKED, CardInitOutcome.SEED_NOT_SENT) {
            it.connectPlan.add { throw CardInitException.WrongPin(0.toUByte()) }
        },
    )
    for (case in cases) {
        val rig = Rig(words)
        rig.generateAndVerify()
        rig.flow.skipPassphrase(); rig.host.drain()
        check(rig.view.stage == CardInitStage.FINGERPRINT)
        rig.flow.confirmFingerprint(); rig.host.drain()
        val material = checkNotNull(rig.generation().material)
        val session = material.sessions.single()
        case.setup(session)
        check(rig.view.stage == CardInitStage.CONFIRM)
        rig.flow.acceptRisk()
        repeat(case.taps) { rig.tapWrite() }
        check(session.connects == case.taps) { case.name }
        check(rig.view.stage == CardInitStage.STOPPED) { "${case.name}: ${rig.view.stage}" }
        check(rig.view.notice?.problem == case.problem && rig.view.outcome == case.outcome) { "${case.name}: ${rig.view}" }
        check(session.erased && session.closes == 1 && material.erased) { case.name }
        check(session.writes == if (case.name == "readback") 1 else case.taps - 1) { case.name }
    }
}

private fun firstConnectReturnsMaterial(words: List<String>) {
    // When a non-communication random failure erased the session PIN and the user fell back to
    // phone-only generation, write preparation prompts for the PIN before calling beginWithSetup.
    val rig = Rig(words)
    val setup = rig.ports.setups.single()
    rig.ports.nextAvailability = CardRandomAvailability.FAILED
    setup.availability = CardRandomAvailability.FAILED
    setup.randomFailure = CardInitException.CardSecurityFailure()
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.view.stage == CardInitStage.CARD_ENTROPY_NOTICE && rig.view.cardRandomRetryPinRequired)
    rig.flow.confirmPhoneOnly()
    check(rig.flow.lifecycleTier(HostPage.CARD_INIT) == LifecycleTier.TIER_A_SEED)
    rig.host.queue.removeFirst().invoke()
    check(rig.flow.lifecycleTier(HostPage.CARD_INIT) == LifecycleTier.TIER_A_SEED)
    rig.host.drain()
    check(rig.view.stage == CardInitStage.COPY_GUIDE && rig.view.wordCount == 24)
    rig.flow.startDisplay(); rig.host.drain()
    rig.flow.nextWord(); rig.host.drain()
    for (index in rig.generation().words) rig.enterWord(index)
    rig.flow.confirmReentryWords(); rig.host.drain()
    val material = checkNotNull(rig.generation()).let {
        rig.flow.skipPassphrase(); rig.host.drain()
        check(rig.view.stage == CardInitStage.FINGERPRINT)
        rig.flow.confirmFingerprint(); rig.host.drain()
        checkNotNull(it.material)
    }
    check(rig.view.stage == CardInitStage.PIN && rig.view.pinKind == CardInitPinKind.EXISTING)
    rig.pin("2468")
    check(setup.retryPins == 1 && rig.view.stage == CardInitStage.CONFIRM)
    rig.flow.acceptRisk(); rig.tapWrite()
    check(rig.view.stage == CardInitStage.RESULT && material.sessions.size == 1 && material.erased)
}

private fun interruptedWriteResumes(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    rig.flow.skipPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT)
    rig.flow.confirmFingerprint(); rig.host.drain()
    val material = checkNotNull(rig.generation().material)
    val session = material.sessions.single()
    session.writePlan.add { session.step = CardInitStep.AWAITING_CARD; throw CardInitException.CardChannelFailed() }
    check(rig.view.stage == CardInitStage.CONFIRM)
    rig.flow.acceptRisk(); rig.tapWrite()
    check(rig.view.stage == CardInitStage.WRITE && !rig.view.waitingForTap && rig.view.notice?.problem == CardInitProblem.CHANNEL_LOST)
    check(!session.erased && material.erased) { "after the first connect Rust no longer returns the material" }
    check(!rig.flow.back() && rig.view.stage == CardInitStage.WRITE) { "past the risk prompt back asks to end the session" }
    rig.tapWrite()
    check(session.connects == 2 && session.writes == 2 && rig.view.stage == CardInitStage.RESULT)
}

private fun declinedRiskStops(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    rig.flow.skipPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT)
    rig.flow.confirmFingerprint(); rig.host.drain()
    val material = checkNotNull(rig.generation().material)
    check(rig.view.stage == CardInitStage.CONFIRM)
    rig.flow.declineRisk(); rig.host.drain()
    val session = material.sessions.single()
    check(rig.view.stage == CardInitStage.STOPPED && rig.view.notice?.problem == CardInitProblem.RISK_DECLINED)
    check(rig.view.outcome == CardInitOutcome.SEED_NOT_SENT && session.connects == 0 && session.erased && material.erased)
}

private fun lateResultsAreDiscarded(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    rig.flow.skipPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT)
    rig.flow.confirmFingerprint(); rig.host.drain()
    val material = checkNotNull(rig.generation().material)
    check(rig.view.stage == CardInitStage.CONFIRM)
    rig.flow.acceptRisk()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken)
    check(rig.host.queue.size == 1)
    val handles = rig.flow.close()
    val session = material.sessions.single()
    check(handles.size == 3 && session in handles && material in handles && rig.ports.setups.single() in handles)
    rig.flow.start(words)
    rig.host.drain()
    check(session.writes == 1 && rig.view.stage == CardInitStage.IDENTIFY && rig.view.outcome == null)
    check(rig.flow.displayedWord(0) == -1)
    // A late channel for the old session's token is closed and changes nothing.
    val late = FakeChannel()
    rig.flow.onChannel(late, 1L)
    check(late.closes == 1 && rig.host.queue.isEmpty())
}

private fun foregroundLossIgnoresInput(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    rig.flow.startDisplay(); rig.host.drain()
    check(rig.flow.displayedWord(0) >= 0)
    rig.host.isAvailable = false
    rig.flow.nextWord()
    check(rig.host.queue.isEmpty() && rig.view.position == 0)
    val pin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    rig.flow.submitPin(pin)
    check(pin.all { it == 0.toByte() })
    val generation = rig.generation()
    rig.flow.close().forEach(CardInitFlow::dispose)
    check(generation.erased && generation.closes == 1 && rig.flow.displayedWord(0) == -1)
}

private fun backupEntryPaths(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseBackup(); rig.host.drain()
    check(rig.view.stage == CardInitStage.BACKUP_WORDS && rig.view.wordCount == 12)
    val entry = rig.ports.backups.single()
    entry.checksumFails = true
    for (position in 0 until 12) rig.enterWord(position * 3)
    check(rig.view.stage == CardInitStage.BACKUP_WORDS && rig.view.enteredWords == 12)
    val rejected = checkNotNull(backupDisplayBuffer(rig.flow))
    rig.flow.confirmBackupWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.BACKUP_WORDS && rig.view.enteredWords == 12 && rig.view.notice?.problem == CardInitProblem.INVALID_CHECKSUM)
    check(entry.words.size == 12 && rejected.any { it != 0.toByte() } && rig.flow.backupWord(0) == 0 && rig.flow.backupWord(11) == 33)
    // Fixing the mistyped slot in place clears the error and succeeds without re-entering all 12 words.
    entry.checksumFails = false
    rig.flow.editBackupWord(11)
    check(rig.view.editingPosition == 11 && rig.view.notice == null)
    rig.enterWord(33)
    check(rig.view.enteredWords == 12 && rig.view.editingPosition == null)
    val accepted = checkNotNull(backupDisplayBuffer(rig.flow))
    rig.flow.confirmBackupWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE_CHOICE && accepted.all { it == 0.toByte() } && backupDisplayBuffer(rig.flow) == null)
    rig.flow.enterPassphrase()
    rig.typePassphrase("x"); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE_REPEAT && rig.view.passphraseLength == 0) { "a restored wallet repeats its passphrase too" }
    check(entry.passphrases.isEmpty() && !entry.erased && entry.closes == 0)
    rig.typePassphrase("x"); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT && rig.view.passphraseUsed && entry.erased && entry.closes == 1)
    check(entry.passphrases.size == 2 && entry.passphrases.all { it.size == 1 } && entry.passphrasesReleased())
    rig.flow.rejectFingerprint(); rig.host.drain()
    check(rig.view.stage == CardInitStage.BACKUP_WORDS && rig.ports.backups.size == 2)
    repeat(11) { rig.enterWord(0) }
    rig.enterWord(3)
    rig.flow.confirmBackupWords(); rig.host.drain()
    val reentered = checkNotNull(rig.ports.backups.lastOrNull())
    check(rig.view.stage == CardInitStage.PASSPHRASE_CHOICE && rig.ports.backups[0].erased)
    rig.flow.skipPassphrase(); rig.host.drain()
    rig.flow.confirmFingerprint(); rig.host.drain()
    check(rig.view.stage == CardInitStage.CONFIRM && !rig.view.waitingForTap && reentered.erased)
    rig.flow.acceptRisk(); rig.host.drain()
    check(rig.view.stage == CardInitStage.WRITE && rig.view.waitingForTap && reentered.erased)
}

private fun backupAtPassphrase(words: List<String>): Pair<Rig, FakeBackup> {
    val rig = Rig(words)
    rig.flow.chooseBackup(); rig.host.drain()
    for (position in 0 until 12) rig.enterWord(position * 3)
    rig.flow.confirmBackupWords(); rig.host.drain()
    rig.flow.enterPassphrase()
    check(rig.view.stage == CardInitStage.PASSPHRASE)
    return rig to rig.ports.backups.single()
}

private fun backupPassphraseMismatchKeepsTheWords(words: List<String>) {
    val (rig, entry) = backupAtPassphrase(words)
    for (oneStep in listOf(false, true)) {
        rig.typePassphrase("Ab")
        if (oneStep) {
            for (letter in "Ac") rig.flow.typeScalar(letter.code)
            rig.flow.submitAndConfirmRepeatPassphrase()
        } else {
            rig.typePassphrase("Ac")
        }
        rig.host.drain()
        check(rig.view.stage == CardInitStage.PASSPHRASE && rig.view.passphraseLength == 0)
        check(rig.view.notice?.problem == CardInitProblem.PASSPHRASE_MISMATCH && rig.view.account == null)
        check(!entry.erased && entry.closes == 0 && entry.words == List(12) { it * 3 })
    }
    check(entry.passphrases.size == 4 && entry.passphrasesReleased())
    rig.typePassphrase("Ab"); rig.typePassphrase("Ab"); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT && rig.view.passphraseUsed && rig.view.notice == null)
    check(rig.ports.backups.size == 1 && entry.erased && entry.closes == 1)
    check(entry.passphrases.size == 6 && entry.passphrasesReleased())
    rig.flow.close().forEach(CardInitFlow::dispose)
}

private fun invalidBackupPassphraseEndsImport(words: List<String>) {
    val (rig, entry) = backupAtPassphrase(words)
    entry.invalidEncoding = true
    rig.typePassphrase("Ab"); rig.typePassphrase("Ab"); rig.host.drain()
    check(rig.view.stage == CardInitStage.STOPPED && rig.view.notice?.problem == CardInitProblem.INVALID_PASSPHRASE)
    check(entry.erased && entry.closes == 1 && entry.material == null)
    check(entry.passphraseHandles.size == 2 && entry.passphrasesReleased())
    rig.flow.close().forEach(CardInitFlow::dispose)
}

private fun leavingTheRepeatedBackupPassphraseClearsIt(words: List<String>) {
    val (rig, entry) = backupAtPassphrase(words)
    rig.typePassphrase("Ab")
    rig.flow.typeScalar('A'.code)
    check(rig.view.stage == CardInitStage.PASSPHRASE_REPEAT)
    check(rig.flow.lifecycleTier(HostPage.CARD_INIT) == LifecycleTier.TIER_A_SEED)
    val revision = rig.view.passphraseRevision
    check(rig.flow.back())
    check(rig.view.stage == CardInitStage.PASSPHRASE && rig.view.passphraseLength == 0)
    check(rig.flow.readPassphrase(0, revision) == -1 && entry.passphrases.isEmpty() && !entry.erased)
    check(rig.flow.back())
    check(rig.view.stage == CardInitStage.PASSPHRASE_CHOICE && !entry.erased)

    rig.flow.enterPassphrase()
    rig.typePassphrase("Ab")
    rig.flow.typeScalar('A'.code)
    rig.flow.close().forEach(CardInitFlow::dispose)
    check(entry.erased && entry.closes == 1 && !rig.flow.hasSeedMaterial())

    // The session ends while Rust is still comparing the two entries.
    val (late, lateEntry) = backupAtPassphrase(words)
    late.typePassphrase("Ab"); late.typePassphrase("Ab")
    val handles = late.flow.close()
    late.host.drain()
    check(lateEntry.passphraseHandles.size == 2 && lateEntry.passphrasesReleased())
    check(lateEntry.material?.erased == true && lateEntry.material?.closes == 1)
    handles.forEach(CardInitFlow::dispose)
    check(lateEntry.erased && lateEntry.closes == 1)
}

private fun sessionNetworksReachBothInitializationSources(words: List<String>) {
    for (network in listOf(AppNetwork.SIGNET, AppNetwork.BITCOIN)) {
        val expectedPath = if (network == AppNetwork.BITCOIN) "m/84h/0h/0h" else "m/84h/1h/0h"
        val generated = Rig(words, network = network)
        generated.generateAndVerify()
        generated.flow.skipPassphrase(); generated.host.drain()
        check(generated.view.account?.network == network && generated.view.account?.path == expectedPath)
        generated.flow.close().forEach(CardInitFlow::dispose)

        val imported = Rig(words, network = network)
        imported.flow.chooseBackup(); imported.host.drain()
        repeat(12) { imported.enterWord(it * 3) }
        imported.flow.confirmBackupWords(); imported.host.drain()
        imported.flow.skipPassphrase(); imported.host.drain()
        check(imported.view.account?.network == network && imported.view.account?.path == expectedPath)
        imported.flow.close().forEach(CardInitFlow::dispose)
    }
    val wrong = Rig(words, network = AppNetwork.BITCOIN)
    wrong.flow.chooseBackup(); wrong.host.drain()
    wrong.ports.backups.single().resultNetwork = AppNetwork.SIGNET
    repeat(12) { wrong.enterWord(it * 3) }
    wrong.flow.confirmBackupWords(); wrong.host.drain()
    wrong.flow.skipPassphrase(); wrong.host.drain()
    check(wrong.view.stage == CardInitStage.STOPPED && wrong.view.notice?.problem == CardInitProblem.INTERNAL)
}

/** The production ports over the host Rust library: public A-014 vector backup and a fresh generation. */
private fun rustPorts(words: List<String>) {
    val host = FakeHost()
    val ports = object : CardInitPorts by FfiCardInitPorts() {
        override fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection {
            channel.close()
            return CardInitInspection(model ?: CardModel.SATOCHIP_V0_12, CardInitCardState.NEEDS_SETUP)
        }
        override fun inspectWithIdentity(channel: CardChannel, model: CardModel?) =
            CardInitIdentityInspection(inspect(channel, model))
        override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort = FakeSetup().apply {
            availability = CardRandomAvailability.COLLECTED
            generator = {
                // 24-word fixture vector; real FFI derives the material via backupEntry().
                val fixture24 = intArrayOf(
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 102,
                )
                val entered = IntArray(24) { -1 }
                object : CardInitGenerationPort {
                    override fun wordAt(position: Int) = fixture24[position]
                    override fun setVerificationWord(position: Int, index: Int) { entered[position] = index }
                    override fun resetVerification() { entered.fill(-1) }
                    override fun verifyBackup() {
                        val ok = (0 until 24).all { entered[it] == fixture24[it] }
                        entered.fill(-1)
                        if (!ok) throw CardInitException.BackupMismatch()
                    }
                    private fun wrapMaterial(material: CardInitMaterialPort) = object : CardInitMaterialPort by material {
                        override fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort =
                            if (setup is FakeSetup) FakeSession() else material.beginWithSetup(setup)
                    }
                    override fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort {
                        val entry = FfiCardInitPorts().backupEntry()
                        return try {
                            entry.beginWords(24)
                            for (index in fixture24) entry.pushWord(index)
                            entry.finishWords()
                            wrapMaterial(entry.chooseEmptyPassphrase(network, account))
                        } finally {
                            entry.close()
                        }
                    }
                    override fun finishWithPassphrase(
                        passphrase: org.oms.signer.bindings.PassphraseInput,
                        passphraseRevision: ULong,
                        confirmation: org.oms.signer.bindings.PassphraseInput,
                        confirmationRevision: ULong,
                        network: AppNetwork,
                        account: UInt,
                    ): CardInitMaterialPort {
                        val entry = FfiCardInitPorts().backupEntry()
                        return try {
                            entry.beginWords(24)
                            for (index in fixture24) entry.pushWord(index)
                            entry.finishWords()
                            wrapMaterial(entry.choosePassphraseInput(passphrase, passphraseRevision, confirmation, confirmationRevision, network, account))
                        } finally {
                            entry.close()
                        }
                    }
                    override fun cancel() = entered.fill(-1)
                    override fun close() = entered.fill(-1)
                }
            }
        }
        override fun setupForModelWithExpected(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel, expectedIdentity: ByteArray?) =
            setupForModel(pin, confirmation, kind, model)
    }
    val flow = CardInitFlow(ports, host, AppNetwork.SIGNET)
    fun enter(index: Int) {
        for (letter in words[index].take(4)) flow.typeLetter(letter)
        flow.selectWord(index, flow.current.inputRevision)
        host.drain()
    }
    flow.start(words)
    prepareCard(flow, host)
    flow.chooseBackup(); host.drain()
    // Public A-014 backup, typed with a wrong sixth word and corrected in place through the real Rust entry.
    for (index in listOf(75, 1208, 900, 1383, 1207, 0, 929, 714, 513, 370, 1602, 1788)) enter(index)
    check(flow.current.stage == CardInitStage.BACKUP_WORDS && flow.backupWord(5) == 0)
    flow.editBackupWord(5); enter(1086)
    check(flow.backupWord(5) == 1086 && flow.backupWord(11) == 1788)
    flow.confirmBackupWords(); host.drain()
    check(flow.current.stage == CardInitStage.PASSPHRASE_CHOICE) { "${flow.current}" }
    flow.skipPassphrase(); host.drain()
    val account = checkNotNull(flow.current.account)
    check(flow.current.stage == CardInitStage.FINGERPRINT && account.path == "m/84h/1h/0h" && account.network == AppNetwork.SIGNET)
    check(account.masterFingerprint.joinToString("") { "%02x".format(it) } == "64d6b690")
    flow.close().forEach(CardInitFlow::dispose)

    // Official BIP39 vector (A-008, trezor-english-0): the words survive a mismatch inside Rust.
    flow.start(words)
    prepareCard(flow, host)
    flow.chooseBackup(); host.drain()
    repeat(11) { enter(0) }
    enter(3)
    flow.confirmBackupWords(); host.drain()
    fun passphrase(text: String) {
        for (letter in text) flow.typeScalar(letter.code)
        flow.submitPassphrase(); flow.confirmPassphrase(); host.drain()
    }
    flow.enterPassphrase()
    passphrase("TREZOR"); passphrase("TREZOr")
    check(flow.current.stage == CardInitStage.PASSPHRASE && flow.current.notice == CardInitNotice(CardInitProblem.PASSPHRASE_MISMATCH))
    passphrase("TREZOR"); passphrase("TREZOR")
    check(flow.current.stage == CardInitStage.FINGERPRINT && flow.current.passphraseUsed)
    check(flow.current.account?.masterFingerprint?.joinToString("") { "%02x".format(it) } == "b4e3f5ed")
    flow.close().forEach(CardInitFlow::dispose)

    flow.start(words)
    prepareCard(flow, host)
    flow.chooseGenerate(); flow.waitForTap()
    flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    flow.startDisplay(); host.drain()
    val shown = IntArray(24) { position ->
        flow.displayedWord(position).also { check(it in 0..2047) }
    }
    flow.nextWord(); host.drain()
    shown[0] = (shown[0] + 1) % 2048
    for (index in shown) enter(index)
    flow.confirmReentryWords(); host.drain()
    check(flow.current.stage == CardInitStage.REENTER && flow.current.notice == CardInitNotice(CardInitProblem.BACKUP_MISMATCH))
    shown[0] = (shown[0] + 2047) % 2048
    for (index in shown) enter(index)
    flow.confirmReentryWords(); host.drain()
    shown.fill(0)
    check(flow.current.stage == CardInitStage.PASSPHRASE_CHOICE)
    flow.skipPassphrase(); host.drain()
    check(flow.current.stage == CardInitStage.FINGERPRINT && flow.current.account?.masterFingerprint?.size == 4)
    flow.confirmFingerprint(); host.drain()
    check(flow.current.stage == CardInitStage.CONFIRM && flow.current.account?.masterFingerprint?.size == 4)
    flow.close().forEach(CardInitFlow::dispose)

    // Verify narrowed FFI boundary: unready setup cannot call generateMnemonic() and cancelled setup rejects it.
    val pinBytes = "123456".toByteArray()
    val pin = try { PendingCardPin.newForModel(pinBytes, CardModel.SATOCHIP_V0_16) } finally { pinBytes.fill(0) }
    val realSetup = org.oms.signer.bindings.CardSetupSession.newForModel(pin, null, CardInitPinKind.EXISTING, CardModel.SATOCHIP_V0_16)
    try {
        check(runCatching { realSetup.generateMnemonic() }.exceptionOrNull() is CardInitException.NotReady)
        realSetup.cancel()
        check(runCatching { realSetup.generateMnemonic() }.exceptionOrNull() is CardInitException.InvalidState)
    } finally {
        realSetup.close()
        pin.close()
    }
}

private fun sessionControllerEntry(words: List<String>) = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits = 0
    val controller = SessionController(dispatcher = dispatcher, exitProcess = { exits++ })
    controller.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    controller.foreground()
    controller.beginCardInit(words)
    check(controller.state.value.page == HostPage.CARD_INIT && controller.state.value.cardInit?.stage == CardInitStage.IDENTIFY)
    controller.cardInit.chooseGenerate()
    check(controller.state.value.cardInit?.stage == CardInitStage.IDENTIFY)
    controller.background()
    check(exits == 0 && controller.state.value.page == HostPage.CARD_INIT &&
        controller.state.value.cardInit?.stage == CardInitStage.IDENTIFY) {
        "Tier C pre-PIN identify stage must survive background"
    }
    controller.foreground()
    // Seed backup handle puts initialization into Tier A where background immediately terminates the session.
    val attachedBackup = FfiCardInitPorts().backupEntry()
    CardInitFlow::class.java.getDeclaredField("backup").apply { isAccessible = true }.set(controller.cardInit, attachedBackup)
    controller.background()
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(controller.cardInit.displayedWord(0) == -1 && controller.state.value.page == HostPage.ENDED)

    val keycard = SessionController(dispatcher = dispatcher, exitProcess = { exits++ })
    keycard.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    keycard.foreground()
    keycard.startKeycardWallet(ByteArray(33), words)
    val ports = FakePorts()
    val flow = CardInitFlow(ports, keycard.cardInitHost, AppNetwork.SIGNET, CardModel.KEYCARD4)
    keycard.activeCardInit = flow
    flow.start(words)
    flow.chooseGenerate()
    flow.waitForTap()
    val channel = FakeChannel()
    flow.onChannel(channel, flow.current.tapToken)
    keycard.background()
    check(keycard.state.value.page == HostPage.ENDED)
    withTimeout(5000) { while (exits < 2) delay(1) }
    check(channel.closes == 1 && ports.generations.isEmpty())
}


private fun finishInitializationChecks(words: List<String>) = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for (route in listOf("auto", "cleanup-fail", "button", "back", "background", "unknown", "cancel", "cancel-background", "cancel-offline")) {
        var exits = 0
        var completion: Triple<Boolean, CardModel?, Boolean>? = null
        val controller = SessionController(dispatcher = dispatcher, exitProcess = { exits++ },
            onSessionClosed = { cleaned, model, initializationFinished ->
                completion = Triple(cleaned, model, initializationFinished)
            })
        controller.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
        controller.foreground()
        controller.finishStartupRiskSave(true)
        // The session already knows the version here; late binding is covered separately above.
        controller.restoreCardActions(CardModel.SATOCHIP_V0_12)
        controller.beginCardInit(words)
        val flow = controller.cardInit
        val result = flow.current.copy(
            stage = when { route == "unknown" -> CardInitStage.STOPPED; route.startsWith("cancel") -> CardInitStage.IDENTIFY; else -> CardInitStage.RESULT },
            outcome = if (route == "unknown") CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP else CardInitOutcome.READBACK_MATCHED,
        )
        // Seed the cleanup boundary with public words and a real Rust PIN handle.
        val backup = FfiCardInitPorts().backupEntry()
        backup.beginWords(12)
        repeat(11) { backup.pushWord(0) }
        backup.pushWord(3)
        backup.finishWords()
        check(backup.wordCount() == 12)
        var backupCleared = false
        val observedBackup = object : CardInitBackupPort by backup {
            override fun cancel() {
                backup.cancel()
                backupCleared = backup.wordCount() == 0
                if (route == "cleanup-fail") error("injected cleanup failure")
            }
        }
        val displayedWords = ByteArray(24).apply { this[22] = 3 }
        val digits = byteArrayOf(49, 50, 51, 52)
        val pin = try { PendingCardPin.newForModel(digits, CardModel.SATOCHIP_V0_12) } finally { digits.fill(0) }
        fun attach(name: String, value: Any) {
            CardInitFlow::class.java.getDeclaredField(name).apply { isAccessible = true }.set(flow, value)
        }
        attach("shownWords", displayedWords)
        attach("backup", observedBackup)
        attach("firstPin", pin)
        // Only the result is synthetic. The host cleanup, camera drain and exit paths are real.
        CardInitFlow::class.java.getDeclaredField("view").apply { isAccessible = true }.set(flow, result)
        val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
        state.value = state.value.copy(cardInit = result)
        val drain = java.util.concurrent.CompletableFuture<Unit>()
        controller.trackCameraDrain(drain)
        if (route == "auto" || route == "cleanup-fail") controller.cardInitHost.publish(result)
        else if (route == "button") controller.finishCardInit() else controller.cancelCardInit()
        check(!state.value.cardInitFinished)
        if (route == "background" || route == "cancel-background") controller.background()
        if (route == "cancel-offline") controller.updateConnectivity(Connectivity(false, true, false))
        drain.complete(Unit)
        withTimeout(5000) {
            while (exits == 0) delay(1)
        }
        check(backupCleared && displayedWords.all { it == 0.toByte() }) { "initialization words survived teardown: $route" }
        try {
            val failure = runCatching {
                org.oms.signer.bindings.CardSetupSession.newForModel(
                    pin, null, org.oms.signer.bindings.CardInitPinKind.EXISTING, CardModel.SATOCHIP_V0_12,
                ).close()
            }.exceptionOrNull()
            check(failure is org.oms.signer.bindings.CardInitException.InvalidPin) {
                "initialization PIN remained consumable after teardown: $route"
            }
        } finally { pin.close() }
        if (route == "auto" || route == "button" || route == "back") {
            check(exits == 1 && completion == Triple(true, CardModel.SATOCHIP_V0_12, true)) {
                "a finished initialization must report the cleanup notice: $route -> $completion"
            }
            check(flow.displayedWord(0) == -1)
            check(controller.takeEnrollmentResult() == null)
        } else if (route == "cleanup-fail") {
            check(exits == 1 && completion == Triple(false, null, false) && state.value.page == HostPage.ENDED)
        } else {
            check(exits == 1 && completion == Triple(true, null, false) && state.value.page == HostPage.ENDED)
        }
    }
}

/** The entry process shows the cleanup notice only for a finished initialization, then clears it. */
private fun initializationReturnNotice() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val controller = SessionController(dispatcher = dispatcher, exitProcess = {})
    controller.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    controller.foreground()
    controller.returnFromSession(CardModel.SATOCHIP_V0_12, initializationFinished = true)
    check(controller.state.value.page == HostPage.HOME && controller.state.value.cardInitFinished)
    controller.dismissCardInitFinished()
    check(!controller.state.value.cardInitFinished)
    controller.returnFromSession(CardModel.SATOCHIP_V0_12, initializationFinished = false)
    check(controller.state.value.page == HostPage.CARD_ACTIONS && !controller.state.value.cardInitFinished)
    controller.returnFromSession(null)
    check(controller.state.value.page == HostPage.HOME && !controller.state.value.cardInitFinished)
    // A card session that ended before settling the version still returns to the action menu.
    controller.returnFromSession(null, cardFlow = true)
    check(controller.state.value.page == HostPage.CARD_ACTIONS && !controller.state.value.cardInitFinished)
    // Under SEC-02, returning to CARD_ACTIONS starts signing with the zero-PIN probe (passing a valid registry).
    val reg = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
    val unresolved = SessionController(dispatcher = dispatcher, exitProcess = {}, keycardRegistry = reg)
    unresolved.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    unresolved.foreground()
    unresolved.returnFromSession(null, cardFlow = true)
    check(unresolved.state.value.page == HostPage.CARD_ACTIONS)
    unresolved.beginCardAction(CardEntryAction.SIGN, emptyList())
    check(unresolved.state.value.page == HostPage.CARD_FIRST_TAP && unresolved.state.value.cardSession.waitingForTap) {
        "an unsettled Satochip version must probe identity without PIN before signing"
    }
}

private fun v16SetupOwnershipCheck(classpath: String) {
    for (releaseSetup in listOf(false, true)) {
        CardInitSimulator(classpath).use { simulator ->
            fun testPin(): PendingCardPin {
                val bytes = "123456".toByteArray()
                return try { PendingCardPin.newForModel(bytes, CardModel.SATOCHIP_V0_16) } finally { bytes.fill(0) }
            }
            val pin = testPin()
            val confirmation = testPin()
            val setup = try {
                FfiCardInitPorts().setupForModel(pin, confirmation, CardInitPinKind.NEW, CardModel.SATOCHIP_V0_16)
            } finally { pin.close(); confirmation.close() }
            val backup = FfiCardInitPorts().backupEntry()
            try {
                setup.confirmRisk(true)
                check(setup.connect(simulator.tap()) == CardInitStep.AWAITING_IDENTITY)
                check(setup.verifyIdentity() == CardInitStep.COMPLETED)
                repeat(11) { backup.pushWord(0) }
                backup.pushWord(3)
                backup.finishWords()
                val material = backup.chooseEmptyPassphrase(AppNetwork.SIGNET, 0u)
                try {
                    val child = material.beginWithSetup(setup)
                    try {
                        check(child.progress() == CardInitStep.AWAITING_CARD)
                        check(child.connect(simulator.tap()) == CardInitStep.AWAITING_RISK_CONFIRMATION)
                        if (releaseSetup) setup.close() else setup.cancel()
                        check(child.progress() == CardInitStep.ENDED)
                        var commands = 0
                        val channel = simulator.tap()
                        val counted = object : CardChannel by channel {
                            override fun transmit(apdu: ByteArray): ByteArray { commands++; return channel.transmit(apdu) }
                        }
                        check(runCatching { child.connect(counted) }.isFailure)
                        check(commands == 0) { "a revoked write session must not send card commands" }
                    } finally { child.close() }
                } finally { material.close() }
            } finally { backup.close(); if (!releaseSetup) setup.close() }
        }
    }
}

private fun v16SimulatorCheck(words: List<String>, classpath: String) {
    CardInitSimulator(classpath).use { simulator ->
        val host = FakeHost()
        val flow = CardInitFlow(FfiCardInitPorts(), host, AppNetwork.SIGNET, CardModel.SATOCHIP_V0_16)
        flow.start(words)
        flow.waitForTap(); flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.PIN)
        flow.submitPin("123456".toByteArray()); flow.submitPin("123456".toByteArray()); host.drain()
        check(flow.current.stage == CardInitStage.CONFIRM)
        flow.acceptRisk(); host.drain()
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.SOURCE && flow.current.cardRandom == null)
        flow.chooseGenerate(); host.drain()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY && !flow.current.waitingForTap)
        flow.waitForTap()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY && flow.current.waitingForTap)
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.COPY_GUIDE && flow.current.wordCount == 24)
        flow.startDisplay(); host.drain()
        flow.back(); host.drain()
        check(flow.current.stage == CardInitStage.SOURCE && flow.displayedWord(0) == -1)
        flow.chooseGenerate(); flow.waitForTap()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY && flow.current.waitingForTap)
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.COPY_GUIDE)
        flow.startDisplay(); host.drain()
        val indices = IntArray(24) { flow.displayedWord(it) }
        try {
            check(indices.all { it in 0..2047 })
            flow.nextWord()
            for (index in indices) {
                words[index].take(4).forEach(flow::typeLetter)
                flow.selectWord(index, flow.current.inputRevision); host.drain()
            }
            flow.confirmReentryWords(); host.drain()
        } finally { indices.fill(0) }
        check(flow.current.stage == CardInitStage.PASSPHRASE_CHOICE)
        flow.skipPassphrase(); host.drain()
        check(flow.current.stage == CardInitStage.FINGERPRINT)
        flow.confirmFingerprint(); host.drain()
        check(flow.current.stage == CardInitStage.CONFIRM)
        flow.acceptRisk(); host.drain()
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.RESULT && flow.current.outcome == CardInitOutcome.READBACK_MATCHED)
        flow.close().forEach(CardInitFlow::dispose)
        val resetHost = object : CardResetHost {
            val queue = ArrayDeque<() -> Unit>()
            override fun checkOwner() = Unit
            override fun available() = true
            override fun publish(view: CardResetView) = Unit
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) { queue.add { done(runCatching(work)) } }
            fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
        }
        val reset = CardResetFlow({ FfiCardResetPort(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16) }, resetHost)
        reset.start(); reset.waitForTap()
        var token = reset.view.tapToken
        reset.onChannel(simulator.tap(), byteArrayOf(1), token); reset.onRemoved(true, token); resetHost.drain()
        check(reset.view.stage == CardResetStage.CONFIRM && reset.view.totalSteps == 1)
        reset.setBackupConfirmed(true); reset.confirm(); resetHost.drain()
        reset.waitForTap(); token = reset.view.tapToken
        reset.onChannel(simulator.tap(), byteArrayOf(1), token); resetHost.drain()
        check(reset.view.stage == CardResetStage.RESULT && reset.view.outcome == org.oms.signer.bindings.CardResetOutcome.VERIFIED_BLANK)
        reset.close()?.let { it.cancel(); it.close() }
    }
    for (scenario in 0..2) {
        val disabled = scenario == 1
        val invalid = scenario == 2
        CardInitSimulator(classpath).use { simulator ->
            val host = FakeHost()
            val flow = CardInitFlow(FfiCardInitPorts(), host, AppNetwork.SIGNET, CardModel.SATOCHIP_V0_16)
            flow.start(words)
            flow.waitForTap(); flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
            flow.submitPin("123456".toByteArray()); flow.submitPin("123456".toByteArray()); host.drain()
            flow.acceptRisk(); host.drain()
            flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
            flow.chooseGenerate(); flow.waitForTap()
            flow.onChannel(simulator.tap(randomPolicy = if (disabled) 1 else null, loseRandomReply = !disabled && !invalid, invalidRandomReply = invalid), flow.current.tapToken); host.drain()
            check(flow.current.stage == CardInitStage.CARD_ENTROPY_NOTICE && flow.current.setupComplete)
            check(flow.current.cardRandom == if (disabled) CardRandomAvailability.DISABLED else CardRandomAvailability.FAILED)
            check(flow.current.stage == CardInitStage.CARD_ENTROPY_NOTICE)
            if (disabled) {
                flow.confirmPhoneOnly(); host.drain()
            } else {
                check(flow.current.cardRandomRetryPinRequired == invalid)
                flow.retryCardRandom()
                if (invalid) {
                    check(flow.current.stage == CardInitStage.PIN)
                    flow.submitPin("123456".toByteArray()); host.drain()
                }
                check(flow.current.waitingForTap)
                flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
                check(flow.current.cardRandom == CardRandomAvailability.COLLECTED)
                check(flow.current.stage == CardInitStage.COPY_GUIDE)
            }
            check(flow.current.stage == CardInitStage.COPY_GUIDE && flow.current.wordCount == 24)
            flow.close().forEach(CardInitFlow::dispose)
        }
    }
}

private fun v16InitializationChecks(words: List<String>) {
    fun rig(availability: CardRandomAvailability, failure: CardInitException? = null): Triple<CardInitFlow, FakePorts, FakeHost> {
        val ports = FakePorts().also { it.nextAvailability = availability; it.nextRandomFailure = failure }
        val host = FakeHost()
        val flow = CardInitFlow(ports, host, AppNetwork.SIGNET, CardModel.SATOCHIP_V0_16)
        flow.start(words)
        flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        flow.submitPin("1234".toByteArray()); flow.submitPin("1234".toByteArray()); host.drain()
        flow.acceptRisk(); host.drain()
        flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.SOURCE && flow.current.cardRandom == null)
        check(ports.setups.single().fetches == 0)
        return Triple(flow, ports, host)
    }
    run {
        val (flow, ports, host) = rig(CardRandomAvailability.COLLECTED)
        repeat(3) { round ->
            flow.chooseGenerate(); host.drain()
            check(flow.current.stage == CardInitStage.CARD_ENTROPY && !flow.current.waitingForTap)
            flow.waitForTap()
            check(flow.current.stage == CardInitStage.CARD_ENTROPY && flow.current.waitingForTap)
            check(ports.v16Generations == round && flow.displayedWord(0) == -1)
            flow.chooseGenerate(); check(ports.setups.single().fetches == round)
            flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
            check(flow.current.stage == CardInitStage.COPY_GUIDE && flow.current.wordCount == 24)
            check(ports.v16Generations == round + 1 && ports.setups.single().fetches == round + 1)
            flow.startDisplay(); host.drain()
            check(flow.displayedWord(0) >= 0)
            val old = ports.generations.last()
            check(flow.back()); host.drain()
            check(flow.current.stage == CardInitStage.SOURCE && flow.displayedWord(0) == -1)
            check(old.erased && !ports.setups.single().erased && ports.setups.single().retryPins == 0)
        }
        flow.chooseBackup(); host.drain()
        check(flow.current.stage == CardInitStage.BACKUP_WORDS && ports.setups.single().fetches == 3)
        flow.close().forEach(CardInitFlow::dispose)
        check(ports.setups.single().erased)
    }
    run {
        val (flow, _, host) = rig(CardRandomAvailability.COLLECTED)
        flow.chooseBackup(); host.drain()
        repeat(11) { flow.selectWord(0, flow.current.inputRevision); host.drain() }
        flow.selectWord(3, flow.current.inputRevision); host.drain()
        flow.confirmBackupWords(); host.drain()
        flow.skipPassphrase(); host.drain()
        check(flow.current.stage == CardInitStage.FINGERPRINT && !flow.current.waitingForTap)
        val previousToken = flow.current.tapToken
        flow.confirmFingerprint()
        flow.confirmFingerprint()
        host.drain()
        check(flow.current.stage == CardInitStage.CONFIRM && !flow.current.waitingForTap)
        val premature = FakeChannel()
        flow.onChannel(premature, flow.current.tapToken)
        check(premature.closes == 1 && flow.current.stage == CardInitStage.CONFIRM && !flow.current.waitingForTap)
        flow.acceptRisk()
        host.drain()
        check(flow.current.stage == CardInitStage.WRITE && flow.current.waitingForTap)
        check(flow.current.tapToken == previousToken + 1)
        flow.stopWaiting()
        val stale = FakeChannel()
        flow.onChannel(stale, previousToken)
        check(!flow.current.waitingForTap && stale.closes == 1)
        flow.close().forEach(CardInitFlow::dispose)
    }
    for (availability in listOf(CardRandomAvailability.DISABLED, CardRandomAvailability.BLOCKED, CardRandomAvailability.UNAVAILABLE)) {
        val (flow, ports, host) = rig(availability)
        flow.chooseGenerate(); flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY_NOTICE && ports.v16Generations == 0)
        flow.confirmPhoneOnly(); host.drain()
        check(ports.setups.single().phoneConfirmed == 1 && ports.v16Generations == 1 && ports.v16PhoneOnly)
        flow.back(); host.drain()
        flow.chooseGenerate(); check(flow.current.stage == CardInitStage.CARD_ENTROPY && !flow.current.waitingForTap)
        flow.close().forEach(CardInitFlow::dispose)
    }
    for (failure in listOf(CardInitException.CardChannelFailed(), CardInitException.CardSecurityFailure())) {
        val (flow, ports, host) = rig(CardRandomAvailability.FAILED, failure)
        flow.chooseGenerate(); flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY_NOTICE)
        flow.retryCardRandom()
        if (failure is CardInitException.CardChannelFailed) check(flow.current.waitingForTap)
        else {
            check(flow.current.stage == CardInitStage.PIN)
            flow.submitPin("1234".toByteArray()); host.drain()
            check(ports.setups.single().retryPins == 1 && flow.current.waitingForTap)
        }
        ports.setups.single().availability = CardRandomAvailability.COLLECTED
        flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(ports.setups.single().retries == 1 && flow.current.stage == CardInitStage.COPY_GUIDE)
        flow.close().forEach(CardInitFlow::dispose)
    }
    run {
        val (flow, ports, host) = rig(CardRandomAvailability.COLLECTED)
        flow.chooseGenerate(); flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken)
        flow.close().forEach(CardInitFlow::dispose)
        val published = host.publishes
        host.drain()
        check(host.publishes == published && ports.setups.single().erased && ports.generations.all { it.erased })
    }
}

private fun startupUseChecks() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val controller = SessionController(dispatcher, exitProcess = {})
    check(!startupNoticeConfirmed(0))
    check(startupNoticeConfirmed(STARTUP_NOTICE_REVISION))
    check(!startupNoticeConfirmed(1, 2))
    check(startupNoticeConfirmed(3, 2))
    check(!startupNoticeConfirmed(-1))
    controller.restoreCardActions(CardModel.SATOCHIP_V0_16)
    check(controller.state.value.page == HostPage.HOME && !controller.state.value.startupRiskAcknowledged)
    check(controller.beginStartupRiskSave())
    check(!controller.beginStartupRiskSave())
    controller.finishStartupRiskSave(false)
    check(!controller.state.value.startupRiskAcknowledged && controller.state.value.startupRiskSaveFailed)
    check(controller.beginStartupRiskSave())
    controller.finishStartupRiskSave(true)
    controller.backFromCardActions()
    check(controller.state.value.page == HostPage.HOME && controller.state.value.startupRiskAcknowledged)
    controller.restoreCardActions(CardModel.SATOCHIP_V0_16)
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.startupRiskAcknowledged)
    controller.background()
    check(controller.state.value.startupRiskAcknowledged)
    controller.foreground()
    check(controller.state.value.startupRiskAcknowledged)
    val fresh = SessionController(dispatcher, exitProcess = {}, startupNoticeRevision = STARTUP_NOTICE_REVISION)
    check(fresh.state.value.startupRiskAcknowledged)
    val outdated = SessionController(dispatcher, exitProcess = {}, startupNoticeRevision = 0)
    check(!outdated.state.value.startupRiskAcknowledged)
    outdated.saveStartupRisk { error("simulated preference failure") }
    withTimeout(5000) { while (outdated.state.value.startupRiskSavePending) delay(1) }
    check(outdated.state.value.startupRiskSaveFailed && !outdated.state.value.startupRiskAcknowledged)
    outdated.saveStartupRisk { true }
    outdated.background()
    withTimeout(5000) { while (outdated.state.value.startupRiskSavePending) delay(1) }
    check(outdated.state.value.startupRiskAcknowledged)
}

/** B04/A-154: an abnormal account() failure stops the flow instead of escaping the completion dispatch. */
private fun generationInFlightEndsWithTheSession(words: List<String>) {
    for (alreadyGenerated in listOf(false, true)) {
        val ports = FakePorts()
        val host = FakeHost()
        val flow = CardInitFlow(ports, host, AppNetwork.SIGNET, CardModel.KEYCARD4)
        val channel = FakeChannel()
        flow.start(words)
        flow.chooseGenerate()
        flow.waitForTap()
        check(flow.lifecycleTier(HostPage.CARD_INIT) != LifecycleTier.TIER_A_SEED)
        flow.onChannel(channel, flow.current.tapToken)
        check(flow.lifecycleTier(HostPage.CARD_INIT) == LifecycleTier.TIER_A_SEED)

        if (alreadyGenerated) host.beforeResult = { check(flow.detachForTeardown() == null) }
        else check(flow.detachForTeardown() == null)
        val publishes = host.publishes
        host.drain()
        if (alreadyGenerated) check(ports.generations.single().let { it.erased && it.closes == 1 })
        else check(ports.generations.isEmpty())
        check(channel.closes == 1)
        check(host.publishes == publishes && flow.displayedWord(0) == -1)
    }
}

private fun generationAccountFailureStopsTheFlow(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    val generation = rig.generation()
    generation.materialAccountFailure = IllegalStateException("account probe")
    rig.flow.skipPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.STOPPED && rig.view.notice?.problem == CardInitProblem.INTERNAL) { "the flow stops with an internal notice instead of letting the exception escape the dispatch" }
    check(rig.view.account == null) { "no account is published for the failing material" }
    check(generation.erased && generation.closes == 1) { "the generation entry is disposed before the failing callback" }
    val material = checkNotNull(generation.material)
    check(material.cancels == 1 && material.closes == 1) { "stop() revokes and closes the material handle" }
    check(!rig.flow.back()) { "back is a no-op on the stopped flow" }
    rig.flow.skipPassphrase()
    check(rig.host.queue.isEmpty()) { "a rerun on the stopped flow is a no-op" }
    check(rig.flow.close().isEmpty()) { "close() owns nothing after stop() discarded the material" }
}

/** B04/A-154: the backup path stops the flow the same way and still zeroes the passphrase scratch. */
private fun backupAccountFailureStopsTheFlow(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseBackup(); rig.host.drain()
    val entry = rig.ports.backups.single()
    for (position in 0 until 12) rig.enterWord(position * 3)
    rig.flow.confirmBackupWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE_CHOICE)
    entry.materialAccountFailure = IllegalStateException("account probe")
    rig.flow.skipPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.STOPPED && rig.view.notice?.problem == CardInitProblem.INTERNAL) { "the flow stops with an internal notice instead of letting the exception escape the dispatch" }
    check(rig.view.account == null) { "no account is published for the failing material" }
    check(entry.erased && entry.closes == 1) { "Rust ends the entry whether or not derivation succeeds" }
    check(entry.passphrases.isNotEmpty() && entry.passphrasesReleased()) { "the passphrase scratch is zeroed by cleanup even when the callback fails" }
    val material = checkNotNull(entry.material)
    check(material.cancels == 1 && material.closes == 1) { "stop() revokes and closes the material handle" }
    check(!rig.flow.back()) { "back is a no-op on the stopped flow" }
    rig.flow.skipPassphrase()
    check(rig.host.queue.isEmpty()) { "a rerun on the stopped flow is a no-op" }
    check(rig.flow.close().isEmpty()) { "close() owns nothing after stop() discarded the material" }
}

/** A result that arrives after the flow closed is discarded and disposed, never reaching account(). */
private fun accountFailureIsMootAfterTheFlowCloses(words: List<String>) {
    val rig = Rig(words)
    rig.generateAndVerify()
    val generation = rig.generation()
    generation.materialAccountFailure = IllegalStateException("account probe")
    rig.flow.skipPassphrase()
    val handles = rig.flow.close()
    check(generation in handles) { "the in-flight generation is handed to the controller" }
    check(CardInitFlow.disposeAllChecked(handles)) { "the controller revokes and closes the in-flight handles" }
    rig.host.drain()
    check(generation.material?.erased == true && generation.material?.closes == 1) { "the late material is disposed on the discard path" }
    check(rig.flow.close().isEmpty()) { "a second close owns nothing" }
}

/** Types one dictionary word through the shared keypad path and drains the queued result. */
private fun enterWord(flow: CardInitFlow, host: FakeHost, words: List<String>, index: Int) {
    for (letter in words[index].take(4)) flow.typeLetter(letter)
    flow.selectWord(index, flow.current.inputRevision)
    host.drain()
}

/**
 * The generated backup stays reviewable from verification, a wrong word fails without naming it,
 * and only a full ordered re-entry continues. Shared by every card family.
 */
private fun reviewAndRestart(flow: CardInitFlow, host: FakeHost, words: List<String>, count: Int, generation: FakeGeneration) {
    val expected = generation.words.copyOf()
    val field = CardInitFlow::class.java.getDeclaredField("shownWords").apply { isAccessible = true }
    try {
        check(flow.current.stage == CardInitStage.COPY_GUIDE && !flow.current.backupShown)
        flow.startDisplay(); host.drain()
        check(flow.current.stage == CardInitStage.SHOW_WORD && !flow.current.reviewing && flow.current.backupShown)
        check((0 until count).all { flow.displayedWord(it) == expected[it] })
        flow.nextWord(); host.drain()
        check(flow.current.stage == CardInitStage.REENTER && flow.current.position == 0)
        for (position in 0 until 3) enterWord(flow, host, words, expected[position])
        check(flow.current.position == 3)
        // Reviewing twice mid-verification shows the same words and erases the display buffer on the way out.
        repeat(2) {
            flow.startDisplay(); host.drain()
            val shown = field.get(flow) as ByteArray
            check(flow.current.stage == CardInitStage.SHOW_WORD && flow.current.reviewing)
            check((0 until count).all { flow.displayedWord(it) == expected[it] }) { "a review must show the generated words" }
            check(generation.entered.all { it == -1 }) { "a review must discard the previous answers before displaying the words" }
            flow.nextWord(); host.drain()
            check(shown.all { it == 0.toByte() }) { "the display buffer must be erased when leaving the review" }
            check(flow.current.stage == CardInitStage.REENTER && flow.current.position == 0 && flow.current.prefixLength == 0)
        }
        // 「重新核对」 clears both the typed prefix and the submitted answer.
        enterWord(flow, host, words, expected[0])
        flow.typeLetter(words[expected[1]][0]); flow.typeLetter(words[expected[1]][1])
        check(flow.current.prefixLength == 2)
        val revision = flow.current.inputRevision
        flow.restartVerification(); host.drain()
        check(flow.current.stage == CardInitStage.REENTER && flow.current.prefixLength == 0 &&
            flow.current.position == 0 && flow.current.inputRevision == revision + 1 && flow.current.notice == null)
        check(generation.entered.all { it == -1 })
        // A wrong last word fails without naming it, and the words stay available.
        for (position in 0 until count - 1) enterWord(flow, host, words, expected[position])
        enterWord(flow, host, words, (expected[count - 1] + 1) % 2048)
        flow.confirmReentryWords(); host.drain()
        check(flow.current.stage == CardInitStage.REENTER && flow.current.position == 0)
        check(generation.entered.all { it == -1 })
        val notice = checkNotNull(flow.current.notice)
        check(notice.problem == CardInitProblem.BACKUP_MISMATCH)
        val message = cardInitNoticeMessage(notice)
        check(message.contains("不一致") && message.contains("本轮输入已清空")) { message }
        check(!message.contains("第 ${count}") && !message.contains("第 4")) { "the notice must not name the word: $message" }
        flow.startDisplay(); host.drain()
        check(flow.current.stage == CardInitStage.SHOW_WORD && flow.current.reviewing &&
            (0 until count).all { flow.displayedWord(it) == expected[it] })
        flow.nextWord(); host.drain()
        // A partial attempt cannot pass, and a wrong word anywhere in the new attempt fails.
        for (position in 0 until count - 1) enterWord(flow, host, words, expected[position])
        check(flow.current.stage == CardInitStage.REENTER && flow.current.position == count - 1)
        flow.restartVerification(); host.drain()
        for (position in 0 until 5) enterWord(flow, host, words, expected[position])
        enterWord(flow, host, words, (expected[5] + 1) % 2048)
        for (position in 6 until count) enterWord(flow, host, words, expected[position])
        flow.confirmReentryWords(); host.drain()
        check(flow.current.notice?.problem == CardInitProblem.BACKUP_MISMATCH) { "the new attempt must be compared in full" }
        flow.restartVerification(); host.drain()
        for (position in 0 until count) enterWord(flow, host, words, expected[position])
        flow.confirmReentryWords(); host.drain()
        check(flow.current.stage == CardInitStage.PASSPHRASE_CHOICE) { "only a full ordered re-entry continues" }
        check(generation.entered.all { it == -1 })
        val resets = generation.verificationResets
        check(flow.back()); host.drain()
        check(flow.current.stage == CardInitStage.REENTER && flow.current.position == 0)
        check(generation.verificationResets == resets + 1) { "returning from passphrase selection must revoke backup approval" }
    } finally { expected.fill(0) }
}

private fun reviewChecks(words: List<String>) {
    // Satochip 0.12 & 0.16: a session PIN and one tap produce the fixed 24 words, then the same pages.
    for (model in listOf(CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16)) {
        val ports = FakePorts().also { it.nextAvailability = CardRandomAvailability.COLLECTED }
        val host = FakeHost()
        val flow = CardInitFlow(ports, host, AppNetwork.SIGNET, model)
        flow.start(words)
        flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        flow.submitPin("1234".toByteArray()); flow.submitPin("1234".toByteArray()); host.drain()
        flow.acceptRisk(); host.drain()
        flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.SOURCE)
        flow.chooseGenerate(); host.drain()
        check(flow.current.stage == CardInitStage.CARD_ENTROPY && !flow.current.waitingForTap)
        flow.waitForTap()
        flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.COPY_GUIDE && flow.current.wordCount == 24)
        reviewAndRestart(flow, host, words, 24, ports.generations.last())
        flow.close().forEach(CardInitFlow::dispose)
    }

    // Keycard: the mixed generator is the only source; the same pages follow.
    val keycardPorts = FakePorts()
    val keycardHost = FakeHost()
    val keycard = CardInitFlow(keycardPorts, keycardHost, AppNetwork.SIGNET, CardModel.KEYCARD4)
    keycard.start(words)
    check(keycard.current.stage == CardInitStage.SOURCE && keycard.current.setupComplete)
    keycard.chooseGenerate()
    check(keycard.current.stage == CardInitStage.CARD_ENTROPY && !keycard.current.waitingForTap)
    keycard.waitForTap()
    check(keycard.current.stage == CardInitStage.CARD_ENTROPY && keycard.current.waitingForTap)
    keycard.onChannel(FakeChannel(), keycard.current.tapToken); keycardHost.drain()
    check(keycard.current.stage == CardInitStage.COPY_GUIDE && keycard.current.wordCount == 24)
    reviewAndRestart(keycard, keycardHost, words, 24, keycardPorts.generations.last())
    keycard.close().forEach(CardInitFlow::dispose)
}

/** Ending the session or losing the foreground leaves no reviewable words behind. */
private fun reviewStopsWithTheSession(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    rig.flow.startDisplay(); rig.host.drain()
    rig.flow.nextWord(); rig.host.drain()
    enterWord(rig.flow, rig.host, words, rig.generation().words[0])
    check(rig.view.position == 1)
    rig.host.isAvailable = false
    rig.flow.startDisplay(); rig.flow.restartVerification()
    check(rig.host.queue.isEmpty() && rig.view.stage == CardInitStage.REENTER && rig.view.position == 1)
    rig.host.isAvailable = true
    val handles = rig.flow.close()
    check(rig.flow.displayedWord(0) == -1)
    rig.flow.startDisplay(); rig.flow.restartVerification()
    check(rig.host.queue.isEmpty()) { "a closed flow must not start review work" }
    handles.forEach(CardInitFlow::dispose)
}

/** Pages that can replace the backup warn that the written words are no longer this flow's. */
private fun regenerationWarnsAboutTheOldBackup(words: List<String>) {
    val rig = Rig(words)
    check(!rig.view.backupShown)
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.view.stage == CardInitStage.COPY_GUIDE && !rig.view.backupShown)
    rig.flow.startDisplay(); rig.host.drain()
    check(rig.view.backupShown) { "displaying the words must mark the backup as written" }
    rig.flow.previousWord(); rig.host.drain()
    check(rig.view.stage == CardInitStage.SOURCE && rig.view.backupShown) { "returning to source must keep the old-backup warning" }
    rig.flow.chooseGenerate(); rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    check(rig.view.stage == CardInitStage.COPY_GUIDE && rig.view.wordCount == 24 && rig.view.backupShown)
    rig.flow.close().forEach(CardInitFlow::dispose)

    // A card family that returns to the source page keeps the warning there.
    val ports = FakePorts()
    val host = FakeHost()
    val keycard = CardInitFlow(ports, host, AppNetwork.SIGNET, CardModel.KEYCARD4)
    keycard.start(words)
    keycard.chooseGenerate(); keycard.waitForTap(); keycard.onChannel(FakeChannel(), keycard.current.tapToken); host.drain()
    keycard.startDisplay(); host.drain()
    check(keycard.current.stage == CardInitStage.SHOW_WORD && keycard.current.backupShown)
    keycard.previousWord(); host.drain()
    check(keycard.current.stage == CardInitStage.SOURCE && keycard.current.backupShown) { "the source page must warn" }
    keycard.close().forEach(CardInitFlow::dispose)
}

private fun interruptedSeedRecovery(words: List<String>) {
    val idle = Rig(words)
    val setup = idle.ports.setups.single()
    check(idle.view.stage == CardInitStage.SOURCE && setup.pin)
    check(idle.flow.lifecycleTier(HostPage.CARD_INIT) == LifecycleTier.TIER_B_CARD_PIN)
    idle.flow.onTierBBackground(HostPage.CARD_INIT)
    check(!setup.pin && idle.view.setupComplete && idle.view.stage == CardInitStage.SOURCE)
    idle.flow.close().forEach(CardInitFlow::dispose)

    for (model in CardModel.entries) {
        val host = FakeHost()
        val delegate = FakePorts()
        var readbacks = 0
        val ports = object : CardInitPorts by delegate {
            override fun verifyInterruptedWrite(channel: CardChannel, pin: PendingCardPin, recovery: CardSetupRecovery): Boolean {
                check(recovery.model == model)
                readbacks++
                return true
            }
        }
        val flow = CardInitFlow(ports, host, AppNetwork.SIGNET, model)
        val account = FakeMaterial(AppNetwork.SIGNET).account()
        flow.restore(words, CardSetupRecovery(CardSetupRecoveryStep.CHECK_SEED, model, AppNetwork.SIGNET,
            ByteArray(33) { 2 }, account))
        val input = if (model == CardModel.KEYCARD4) "123456" else "1234"
        flow.submitPin(input.toByteArray())
        check(flow.current.stage == CardInitStage.VERIFY && !flow.current.waitingForTap)
        flow.waitForTap()
        val stale = flow.current.tapToken
        flow.onTierBBackground(HostPage.CARD_INIT)
        flow.onChannel(FakeChannel(), stale)
        check(flow.current.stage == CardInitStage.PIN && readbacks == 0 && flow.firstPin == null)
        flow.submitPin(input.toByteArray())
        flow.waitForTap()
        flow.onChannel(FakeChannel(), flow.current.tapToken)
        host.drain()
        check(flow.current.stage == CardInitStage.RESULT && readbacks == 1 && flow.firstPin == null)
        flow.close().forEach(CardInitFlow::dispose)
    }
}

private fun checkBilingualInitCopy() {
    for (english in listOf(false, true)) {
        org.oms.signer.i18n.installCardLanguage(english)
        for (problem in CardInitProblem.entries) {
            for (model in CardModel.entries) {
                for (detail in listOf(-1, 0, 1, 2, 3)) {
                    val message = cardInitNoticeMessage(CardInitNotice(problem, detail), model)
                    check(message.isNotBlank() && !message.contains("%1$"))
                }
            }
        }
        val single = cardInitNoticeMessage(CardInitNotice(CardInitProblem.WRONG_PIN, 1))
        val multiple = cardInitNoticeMessage(CardInitNotice(CardInitProblem.WRONG_PIN, 2))
        val unknown = cardInitNoticeMessage(CardInitNotice(CardInitProblem.WRONG_PIN, -1))
        val keycardUnknown = cardInitOutcomeMessage(CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP, CardModel.KEYCARD4)
        check((if (english) "read-only" else "只读") in keycardUnknown)
        check((if (english) "Do not write again" else "不要重写") in keycardUnknown)
        if (english) {
            check(keycardUnknown.contains("seed", ignoreCase = true) && keycardUnknown.contains("attempted to send", ignoreCase = true))
            check(keycardUnknown.contains("recovery phrase backup", ignoreCase = true))
            check(!keycardUnknown.contains("recovery phrase was sent", ignoreCase = true))
        } else {
            check("种子" in keycardUnknown && "尝试向卡片发送一次" in keycardUnknown && "助记词备份" in keycardUnknown)
            check("结果未知" in keycardUnknown && !keycardUnknown.contains("助记词已经发送"))
        }
        if (english) {
            check(single.contains("1 attempt remaining"))
            check(multiple.contains("2 attempts"))
            check(unknown.contains("No automatic retry") && !unknown.contains("attempts remain"))
            val unknownWrite = cardInitOutcomeMessage(CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP)
            check(unknownWrite.contains("backup", ignoreCase = true))
        } else {
            check(single.contains("剩余 1 次"))
            check(multiple.contains("剩余 2 次"))
            check(!unknown.contains("剩余"))
        }
    }
    org.oms.signer.i18n.installCardLanguage(false)
}

fun main() {
    org.oms.signer.i18n.installCardLanguage()
    checkBilingualInitCopy()
    startupUseChecks()
    interruptedSeedRecovery(File("src/main/assets/bip39-english.txt").readLines())
    val modelPorts = FakePorts()
    val modelHost = FakeHost()
    val modelFlow = CardInitFlow(modelPorts, modelHost, AppNetwork.SIGNET, CardModel.SATOCHIP_V0_16)
    modelFlow.start(File("src/main/assets/bip39-english.txt").readLines())
    check(modelFlow.current.model == CardModel.SATOCHIP_V0_16)
    modelFlow.waitForTap(); modelFlow.onChannel(FakeChannel(), modelFlow.current.tapToken); modelHost.drain()
    check(modelPorts.inspectedModels == listOf(CardModel.SATOCHIP_V0_16))
    modelFlow.submitPin("1234".toByteArray()); modelFlow.submitPin("1234".toByteArray()); modelHost.drain()
    check(modelPorts.setupModels == listOf(CardModel.SATOCHIP_V0_16))
    modelFlow.close().forEach(CardInitFlow::dispose)
    // Init late binding: the entry flow no longer knows the version; the first read-only tap settles it.
    val latePorts = FakePorts().apply { nextModel = CardModel.SATOCHIP_V0_16 }
    val lateHost = FakeHost()
    val lateFlow = CardInitFlow(latePorts, lateHost, AppNetwork.SIGNET)
    lateFlow.start(File("src/main/assets/bip39-english.txt").readLines())
    check(lateFlow.current.stage == CardInitStage.IDENTIFY) { "init starts at the shared identify page" }
    lateFlow.waitForTap(); lateFlow.onChannel(FakeChannel(), lateFlow.current.tapToken); lateHost.drain()
    check(lateFlow.current.model == CardModel.SATOCHIP_V0_16) { "the first tap's report wins" }
    check(lateHost.resolvedModel == CardModel.SATOCHIP_V0_16) { "the session controller learns the version" }
    check(latePorts.inspectedModels.isEmpty()) { "the first tap must not expect a version" }
    check(lateFlow.current.stage == CardInitStage.PIN && lateFlow.current.pinKind == CardInitPinKind.NEW)
    lateFlow.identifyAgain()
    latePorts.reportModel = CardModel.SATOCHIP_V0_12
    lateFlow.waitForTap(); lateFlow.onChannel(FakeChannel(), lateFlow.current.tapToken); lateHost.drain()
    check(lateFlow.current.notice?.problem == CardInitProblem.VERSION_MISMATCH) { "a different version is rejected" }
    check(latePorts.inspectedModels == listOf(CardModel.SATOCHIP_V0_16)) { "later taps expect the settled version" }
    lateFlow.close().forEach(CardInitFlow::dispose)
    check(noticeFor(CardInitException.CardVersionMismatch()).problem == CardInitProblem.VERSION_MISMATCH)
    check(noticeFor(CardInitException.CardNfcDisabled()).problem == CardInitProblem.NFC_DISABLED)
    check(cardInitNoticeMessage(noticeFor(CardInitException.CardVersionMismatch())).contains("没有发送 PIN"))
    check(cardInitNoticeMessage(noticeFor(CardInitException.CardNfcDisabled())).contains("读卡器"))
    val words = dictionary()
    v16InitializationChecks(words)
    System.getenv("OMS_SATOCHIP_SIM_CLASSPATH")?.let {
        v16SetupOwnershipCheck(it)
        v16SimulatorCheck(words, it)
        println("PASS: Android flow and FFI with 0.16 simulator")
    }
    generatedWriteCompletes(words)
    generationInFlightEndsWithTheSession(words)
    generationAccountFailureStopsTheFlow(words)
    backupAccountFailureStopsTheFlow(words)
    accountFailureIsMootAfterTheFlowCloses(words)
    reentryMismatchBlocks(words)
    regenerationInvalidatesReentry(words)
    reviewChecks(words)
    reviewStopsWithTheSession(words)
    regenerationWarnsAboutTheOldBackup(words)
    randomFailureStops(words)
    passphraseIsDoubleEnteredAndZeroed(words)
    cardStatesRouteBeforePin(words)
    newPinMismatchAndInvalidPin(words)
    lostSetupResponseDoesNotClaimCardWasUntouched(words)
    writeFailures(words)
    firstConnectReturnsMaterial(words)
    interruptedWriteResumes(words)
    declinedRiskStops(words)
    lateResultsAreDiscarded(words)
    foregroundLossIgnoresInput(words)
    backupEntryPaths(words)
    backupPassphraseMismatchKeepsTheWords(words)
    invalidBackupPassphraseEndsImport(words)
    leavingTheRepeatedBackupPassphraseClearsIt(words)
    backupCorrections(words)
    reentryGridEditAndOneStepRepeatChecks(words)
    s09SyncWipeClearsGridBeforeAsyncCompletes(words)
    sessionNetworksReachBothInitializationSources(words)
    sessionControllerEntry(words)
    finishInitializationChecks(words)
    initializationReturnNotice()
    sec03TargetLockingAndSetupBridgeChecks(words)
    rustPorts(words)
    println("PASS: card init flow routing, single write, stale taps, material return, failure notices, buffer zeroing and Rust ports")
}

private fun sec03TargetLockingAndSetupBridgeChecks(words: List<String>) {
    val gHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val g2Hex = "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5"
    fun hexBytes(s: String) = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    val gBytes = hexBytes(gHex)
    val g2Bytes = hexBytes(g2Hex)
    val regFile = MemoryRegistryFile()
    val registry = CardIdentityRegistry(regFile, TestCardIdentityCrypto())
    var setupExpected: ByteArray? = null
    var wroteWithSetup = false
    var reportedKey: ByteArray? = gBytes.copyOf()
    var reportedState = CardInitCardState.NEEDS_SETUP
    var failRegistration = false

    val host = FakeHost()
    val basePorts = FakePorts()
    val ports = object : CardInitPorts by basePorts {
        override fun satochipRegistry() = registry.readSatochip()
        override fun registerSatochipSetup(model: CardModel, key: ByteArray, label: String?): Boolean {
            if (failRegistration) return false
            registry.addSatochipConfirmed(model, key, CardIdentityRecordSource.NFC_SETUP, label)
            return true
        }
        override fun inspect(channel: CardChannel, model: CardModel?) = basePorts.inspect(channel, model)
        override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel) =
            basePorts.setupForModel(pin, confirmation, kind, model)
        override fun inspectWithIdentity(channel: CardChannel, model: CardModel?): CardInitIdentityInspection =
            CardInitIdentityInspection(
                CardInitInspection(model ?: CardModel.SATOCHIP_V0_12, reportedState),
                null,
                reportedKey?.copyOf(),
            )
        override fun setupForModelWithExpected(
            pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind,
            model: CardModel, expectedIdentity: ByteArray?,
        ): CardSetupPort {
            setupExpected = expectedIdentity?.copyOf()
            return object : CardSetupPort {
                private val delegate = basePorts.setupForModel(pin, confirmation, kind, model)
                override fun confirmRisk(accepted: Boolean) = delegate.confirmRisk(accepted)
                override fun progress() = delegate.progress()
                override fun connect(channel: CardChannel) = delegate.connect(channel)
                override fun verifyIdentity() = delegate.verifyIdentity()
                override fun hasSessionPin() = delegate.hasSessionPin()
                override fun fetchCardRandom(channel: CardChannel) = delegate.fetchCardRandom(channel)
                override fun cardRandomAvailability() = delegate.cardRandomAvailability()
                override fun cardRandomFailure() = delegate.cardRandomFailure()
                override fun generateMnemonic(): CardInitGenerationPort {
                    val base = delegate.generateMnemonic()
                    return object : CardInitGenerationPort by base {
                        override fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort {
                            val m = base.finishWithoutPassphrase(network, account)
                            return object : CardInitMaterialPort by m {
                                override fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort {
                                    wroteWithSetup = true
                                    return m.beginWithSetup(setup)
                                }
                            }
                        }
                        override fun finishWithPassphrase(
                            passphrase: org.oms.signer.bindings.PassphraseInput,
                            passphraseRevision: ULong,
                            confirmation: org.oms.signer.bindings.PassphraseInput,
                            confirmationRevision: ULong,
                            network: AppNetwork,
                            account: UInt,
                        ): CardInitMaterialPort {
                            val m = base.finishWithPassphrase(
                                passphrase, passphraseRevision, confirmation, confirmationRevision, network, account,
                            )
                            return object : CardInitMaterialPort by m {
                                override fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort {
                                    wroteWithSetup = true
                                    return m.beginWithSetup(setup)
                                }
                            }
                        }
                    }
                }
                override fun discardGeneration() = delegate.discardGeneration()
                override fun finishSetupForImport() = delegate.finishSetupForImport()
                override fun setupSent() = delegate.setupSent()
                override fun identityPublicKey(): ByteArray = gBytes.copyOf()
                override fun cancel() = delegate.cancel()
                override fun close() = delegate.close()
            }
        }
    }

    // 1. Identify reads card identity & locks expectedIdentity; setup silently persists NFC_SETUP and goes straight to SOURCE.
    val flow = CardInitFlow(ports, host, AppNetwork.SIGNET)
    flow.start(words)
    reportedKey = gBytes.copyOf()
    flow.waitForTap(); flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    check(flow.current.stage == CardInitStage.PIN && flow.current.pinKind == CardInitPinKind.NEW)
    flow.submitPin("1234".toByteArray()); flow.submitPin("1234".toByteArray()); host.drain()
    check(setupExpected?.contentEquals(gBytes) == true)
    flow.acceptRisk(); host.drain()
    flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    check(flow.current.stage == CardInitStage.SOURCE && flow.current.setupIdentityKeyHex == gHex && flow.current.setupIdentityRegistered)
    check(registry.readFor(CardModel.SATOCHIP_V0_12).single().let {
        it.key.contentEquals(gBytes) && it.source == CardIdentityRecordSource.NFC_SETUP && it.displayName == "Satochip #1"
    })

    // Seed generation fetches card entropy, generates 24 words, and moves directly to CONFIRM via beginWithSetup.
    flow.chooseGenerate(); flow.waitForTap()
    flow.onChannel(FakeChannel(), flow.current.tapToken); host.drain()
    check(flow.current.stage == CardInitStage.COPY_GUIDE && flow.current.wordCount == 24)
    flow.startDisplay(); host.drain()
    val shown = IntArray(24) { flow.displayedWord(it) }
    flow.nextWord()
    for (idx in shown) {
        words[idx].take(4).forEach(flow::typeLetter)
        flow.selectWord(idx, flow.current.inputRevision); host.drain()
    }
    flow.confirmReentryWords(); host.drain()
    flow.skipPassphrase(); host.drain()
    check(flow.current.stage == CardInitStage.FINGERPRINT)
    flow.confirmFingerprint(); host.drain()
    check(wroteWithSetup && flow.current.stage == CardInitStage.CONFIRM && flow.current.lockedIdentityHex == gHex)
    flow.close().forEach(CardInitFlow::dispose)
}

private fun backupDisplayBuffer(flow: CardInitFlow): ByteArray? {
    val display = CardInitFlow::class.java.getDeclaredField("backupWords").apply { isAccessible = true }.get(flow) ?: return null
    return display.javaClass.getDeclaredField("storage").apply { isAccessible = true }.get(display) as ByteArray
}

private fun reentryDisplayBuffer(flow: CardInitFlow): ByteArray? {
    val display = CardInitFlow::class.java.getDeclaredField("reentryWords").apply { isAccessible = true }.get(flow) ?: return null
    return display.javaClass.getDeclaredField("storage").apply { isAccessible = true }.get(display) as ByteArray
}

private fun backupCorrections(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseBackup(); rig.host.drain()
    val entry = rig.ports.backups.single()
    entry.readbackShift = 1
    for (position in 0 until 12) rig.enterWord(position * 3)
    check(rig.view.stage == CardInitStage.BACKUP_WORDS && rig.view.enteredWords == 12 && entry.finishes == 0) { "entry validated before confirmation" }
    check(rig.flow.backupWord(4) == 13 && rig.flow.backupWord(12) == -1) { "display must show the read-back value" }
    rig.flow.editBackupWord(12)
    check(rig.view.editingPosition == null)
    rig.flow.editBackupWord(4)
    rig.flow.undoWord(); rig.host.drain()
    check(rig.view.enteredWords == 12) { "undo ran while correcting a word" }
    rig.flow.confirmBackupWords(); rig.host.drain()
    check(entry.finishes == 0) { "validation ran while correcting a word" }
    rig.enterWord(100)
    check(rig.view.editingPosition == null && entry.words[4] == 100 && rig.flow.backupWord(4) == 101 && rig.view.enteredWords == 12)
    rig.flow.editBackupWord(0); rig.flow.cancelBackupEdit()
    check(rig.view.editingPosition == null && entry.words[0] == 0)
    val buffer = checkNotNull(backupDisplayBuffer(rig.flow))
    rig.flow.requestBackupWordCount(24); rig.host.drain()
    check(rig.view.wordCount == 24 && rig.view.enteredWords == 12 && entry.target == 24 &&
        rig.view.pendingWordCount == null && buffer.any { it != 0.toByte() }) {
        "12 -> 24 backup switch must keep entered words"
    }
    rig.flow.requestBackupWordCount(12); rig.host.drain()
    check(rig.view.wordCount == 12 && rig.view.enteredWords == 12 && rig.view.pendingWordCount == null) {
        "24 -> 12 backup switch with <= 12 words must not ask to confirm"
    }
    rig.flow.requestBackupWordCount(24); rig.host.drain()
    rig.enterWord(7)
    check(rig.view.enteredWords == 13)
    rig.flow.requestBackupWordCount(12)
    check(rig.view.pendingWordCount == 12 && entry.target == 24)
    rig.flow.cancelBackupWordCount()
    check(rig.view.pendingWordCount == null && rig.view.enteredWords == 13 && buffer.any { it != 0.toByte() })
    rig.flow.requestBackupWordCount(12); rig.flow.confirmBackupWordCount(); rig.host.drain()
    check(rig.view.wordCount == 12 && rig.view.enteredWords == 0 && entry.target == 12 && entry.words.isEmpty())
    check(buffer.all { it == 0.toByte() })
    for (position in 0 until 12) rig.enterWord(position * 3)
    val accepted = checkNotNull(backupDisplayBuffer(rig.flow))
    rig.flow.back()
    check(rig.view.stage == CardInitStage.BACKUP_WORDS) { "back leaves only after discarding generation" }
    rig.host.drain()
    check(rig.view.stage == CardInitStage.SOURCE && accepted.all { it == 0.toByte() } && backupDisplayBuffer(rig.flow) == null)
    rig.flow.chooseBackup(); rig.host.drain()
    for (position in 0 until 3) rig.enterWord(position)
    val closing = checkNotNull(backupDisplayBuffer(rig.flow))
    rig.flow.close().forEach(CardInitFlow::dispose)
    check(closing.all { it == 0.toByte() } && rig.flow.backupWord(0) == -1)
    // Public view state carries counts and positions only; no container could hold word indices.
    for (field in CardInitView::class.java.declaredFields) {
        check(field.type !in setOf(IntArray::class.java, ShortArray::class.java, ByteArray::class.java,
            List::class.java, Collection::class.java)) { "view field ${field.name} could carry words" }
    }
}

private fun reentryGridEditAndOneStepRepeatChecks(words: List<String>) {
    val rig = Rig(words)
    rig.flow.chooseGenerate()
    check(rig.view.stage == CardInitStage.CARD_ENTROPY && !rig.view.waitingForTap)
    rig.flow.waitForTap()
    rig.flow.onChannel(FakeChannel(), rig.view.tapToken); rig.host.drain()
    rig.flow.startDisplay(); rig.host.drain()
    rig.flow.nextWord(); rig.host.drain()
    val expected = rig.generation().words
    check(rig.view.stage == CardInitStage.REENTER && rig.flow.reentryWord(-1) == -1 && rig.flow.reentryWord(0) == -1)

    for (pos in 0 until 24) rig.enterWord(expected[pos])
    check(rig.view.stage == CardInitStage.REENTER && rig.view.enteredWords == 24)
    check(rig.flow.reentryWord(23) == expected[23] && rig.flow.reentryWord(24) == -1)

    // Editing a filled slot bumps inputRevision, ignores stale callbacks, and wipes reentryWords on mismatch.
    val revBeforeEdit = rig.view.inputRevision
    rig.flow.editReentryWord(3)
    check(rig.view.editingPosition == 3 && rig.view.inputRevision > revBeforeEdit)
    val wrong = (expected[3] + 1) % 2048
    rig.flow.typeLetter(words[wrong][0]); rig.flow.typeLetter(words[wrong][1])
    rig.flow.selectWord(wrong, revBeforeEdit)
    check(rig.view.editingPosition == 3) { "stale callback revision must be ignored" }
    rig.flow.selectWord(wrong, rig.view.inputRevision); rig.host.drain()
    check(rig.view.editingPosition == null && rig.flow.reentryWord(3) == wrong)

    val bufOnMismatch = checkNotNull(reentryDisplayBuffer(rig.flow))
    rig.flow.confirmReentryWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.REENTER && rig.view.notice?.problem == CardInitProblem.BACKUP_MISMATCH)
    check(rig.view.enteredWords == 0 && rig.flow.reentryWord(0) == -1 && bufOnMismatch.all { it == 0.toByte() })

    // Fixing an erroneous slot in place before confirmation succeeds and frees reentryWords.
    for (pos in 0 until 23) rig.enterWord(expected[pos])
    rig.enterWord((expected[23] + 1) % 2048)
    rig.flow.editReentryWord(23)
    rig.enterWord(expected[23])
    val bufBeforeConfirm = checkNotNull(reentryDisplayBuffer(rig.flow))
    rig.flow.confirmReentryWords(); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE_CHOICE && reentryDisplayBuffer(rig.flow) == null && bufBeforeConfirm.all { it == 0.toByte() })

    // P38 one-step repeat submit confirmation without intermediate review sheet.
    rig.flow.enterPassphrase()
    rig.flow.typeScalar('p'.code); rig.flow.typeScalar('w'.code)
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase()
    check(rig.view.stage == CardInitStage.PASSPHRASE_REPEAT)
    rig.flow.typeScalar('p'.code); rig.flow.typeScalar('x'.code)
    rig.flow.submitAndConfirmRepeatPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.PASSPHRASE && rig.view.notice?.problem == CardInitProblem.PASSPHRASE_MISMATCH)

    rig.flow.typeScalar('p'.code); rig.flow.typeScalar('w'.code)
    rig.flow.submitPassphrase(); rig.flow.confirmPassphrase()
    check(rig.view.stage == CardInitStage.PASSPHRASE_REPEAT)
    rig.flow.typeScalar('p'.code); rig.flow.typeScalar('w'.code)
    rig.flow.submitAndConfirmRepeatPassphrase(); rig.host.drain()
    check(rig.view.stage == CardInitStage.FINGERPRINT && rig.view.passphraseUsed)
    rig.flow.confirmFingerprint(); rig.host.drain()
    check(rig.view.stage == CardInitStage.CONFIRM && rig.view.passphraseUsed)
    rig.flow.close().forEach(CardInitFlow::dispose)
}

private fun s09SyncWipeClearsGridBeforeAsyncCompletes(words: List<String>) {
    // Generated REENTER back to SHOW_WORD: synchronously zero reentryWords & clear view BEFORE background work completes.
    val genRig = Rig(words)
    genRig.flow.chooseGenerate(); genRig.flow.waitForTap()
    genRig.flow.onChannel(FakeChannel(), genRig.view.tapToken); genRig.host.drain()
    genRig.flow.startDisplay(); genRig.host.drain()
    genRig.flow.nextWord(); genRig.host.drain()
    genRig.enterWord(0)
    genRig.enterWord(1)
    val reentryBuf = checkNotNull(reentryDisplayBuffer(genRig.flow))
    val revBeforeGenBack = genRig.view.inputRevision
    check(genRig.view.enteredWords == 2 && reentryBuf.any { it != 0.toByte() })
    genRig.flow.back()
    check(genRig.host.queue.isNotEmpty())
    check(reentryBuf.all { it == 0.toByte() } && reentryDisplayBuffer(genRig.flow) == null)
    check(genRig.flow.reentryWord(0) == -1 && genRig.view.enteredWords == 0 && genRig.view.inputRevision > revBeforeGenBack)
    genRig.host.drain()
    check(genRig.view.stage == CardInitStage.SHOW_WORD)
    genRig.flow.close().forEach(CardInitFlow::dispose)

    // Imported BACKUP_WORDS back to SOURCE: synchronously zero backupWords & clear view BEFORE background discard completes.
    val backupRig = Rig(words)
    backupRig.flow.chooseBackup(); backupRig.host.drain()
    backupRig.enterWord(0)
    backupRig.enterWord(3)
    val backupBuf = checkNotNull(backupDisplayBuffer(backupRig.flow))
    val revBeforeBackupBack = backupRig.view.inputRevision
    check(backupRig.view.enteredWords == 2 && backupBuf.any { it != 0.toByte() })
    backupRig.flow.back()
    check(backupRig.host.queue.isNotEmpty())
    check(backupBuf.all { it == 0.toByte() } && backupDisplayBuffer(backupRig.flow) == null)
    check(backupRig.flow.backupWord(0) == -1 && backupRig.view.enteredWords == 0 && backupRig.view.inputRevision > revBeforeBackupBack)
    backupRig.host.drain()
    check(backupRig.view.stage == CardInitStage.SOURCE)
    backupRig.flow.close().forEach(CardInitFlow::dispose)
}
