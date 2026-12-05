package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability

private class WriteReport(
    val completed: Boolean,
    val failure: Exception?,
    val retryTap: Boolean,
    val materialReturned: Boolean,
    val connected: Boolean,
    val outcome: CardInitOutcome?,
)

private data class SetupResult(
    val availability: CardRandomAvailability?,
    val pinRequired: Boolean,
    val identityKey: ByteArray? = null,
    val alreadyRegistered: Boolean = false,
)

internal fun CardInitFlow.prepareWrite() {
    val setup = setupSession ?: return
    val handle = material ?: return
    if (!setup.hasSessionPin()) {
        showPin(CardInitPinKind.EXISTING, null, null)
        return
    }
    launch(work = { handle.beginWithSetup(setup) }, discard = CardInitFlow::dispose) { result ->
        result.onSuccess {
            session = it
            sessionConnected = false
            publish(view.copy(stage = CardInitStage.CONFIRM, pinKind = CardInitPinKind.EXISTING, notice = null))
        }.onFailure(::stop)
    }
}

internal fun CardInitFlow.waitForTapImpl() {
    if (!(ready(CardInitStage.IDENTIFY) || ready(CardInitStage.WRITE) || ready(CardInitStage.VERIFY) ||
            (retryingRandom && (ready(CardInitStage.CARD_ENTROPY_NOTICE) || ready(CardInitStage.CARD_ENTROPY)))) || view.waitingForTap ||
        session == null && setupSession == null && wallet == null && view.stage == CardInitStage.WRITE) return
    tapCounter++
    publish(view.copy(waitingForTap = true, tapToken = tapCounter))
}

internal fun CardInitFlow.stopWaitingImpl() {
    host.checkOwner()
    if (closed || !view.waitingForTap || inFlight) return
    tapCounter++
    publish(view.copy(waitingForTap = false, tapToken = tapCounter))
}

internal fun CardInitFlow.onChannelImpl(channel: CardChannel, token: Long) {
    host.checkOwner()
    if (closed || inFlight || !view.waitingForTap || token != view.tapToken || !host.available() ||
        view.stage !in setOf(CardInitStage.IDENTIFY, CardInitStage.WRITE, CardInitStage.VERIFY, CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE)) {
        channel.close()
        return
    }
    tapCounter++
    if (view.stage == CardInitStage.IDENTIFY) identify(channel)
    else if (view.stage == CardInitStage.VERIFY && checkingInterruptedWrite) readInterruptedWrite(channel)
    else if (view.stage == CardInitStage.VERIFY) walletVerify(channel)
    else if (view.stage in setOf(CardInitStage.CARD_ENTROPY, CardInitStage.CARD_ENTROPY_NOTICE) && retryingRandom) {
        if (model == CardModel.KEYCARD4) keycardRandomTap(channel) else retryRandomTap(channel)
    }
    else if (!view.setupComplete && setupSession != null) setupCard(channel)
    else if (model == CardModel.KEYCARD4) walletWrite(channel)
    else write(channel)
}

private fun CardInitFlow.identify(channel: CardChannel) {
    publish(view.copy(waitingForTap = false, tapToken = tapCounter, notice = null))
    val expectedModel = if (modelResolved) model else null
    launch(work = { cardPorts.inspectWithIdentity(channel, expectedModel) }, refused = { channel.close() }) { result ->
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
                CardInitCardState.NEEDS_SETUP -> if (view.setupComplete || locked != null && recovery != null) {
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

internal fun CardInitFlow.showPin(kind: CardInitPinKind, state: CardInitCardState?, notice: CardInitNotice?) {
    clearFirstPin()
    publish(view.copy(model = model, stage = CardInitStage.PIN, pinKind = kind, cardState = state ?: view.cardState,
        pinConfirming = false, pinRevision = view.pinRevision + 1, waitingForTap = false, notice = notice))
}

internal fun CardInitFlow.identifyAgainImpl() {
    if (checkingInterruptedWrite) {
        host.leave()
        return
    }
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

internal fun CardInitFlow.submitPinImpl(bytes: ByteArray): Boolean {
    try {
        host.checkOwner()
        if (!ready(CardInitStage.PIN)) return false
        val kind = view.pinKind ?: return false
        if (checkingInterruptedWrite) {
            val pin = try { pendingCardPinClearing(bytes, model) } catch (_: Exception) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = CardInitNotice(CardInitProblem.INVALID_PIN)))
                return false
            }
            clearFirstPin()
            firstPin = pin
            publish(view.copy(stage = CardInitStage.VERIFY, notice = null))
            return false
        }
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
            launch(work = { cardPorts.setupForModelWithExpected(primary, confirmation, kind, model, expectedId) },
                cleanup = { primary.cancel(); confirmation?.cancel(); expectedId?.fill(0) }, discard = CardInitFlow::dispose) { result ->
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
            cleanup = { primary.cancel(); confirmation?.cancel(); expectedId?.fill(0) }, discard = CardInitFlow::dispose) { result ->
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

internal fun CardInitFlow.acceptRiskImpl() {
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

internal fun CardInitFlow.declineRiskImpl() {
    if (!ready(CardInitStage.CONFIRM)) return
    val setup = setupSession
    if (setup != null && !view.setupComplete) {
        setupSession = null
        CardInitFlow.dispose(setup)
        publish(view.copy(stage = CardInitStage.STOPPED, notice = CardInitNotice(CardInitProblem.RISK_DECLINED),
            outcome = CardInitOutcome.SEED_NOT_SENT))
        return
    }
    val current = session ?: return
    session = null
    setupSession = null
    launch(work = { current.cancel() }, discard = {}) { result ->
        CardInitFlow.dispose(current)
        setup?.let(CardInitFlow::dispose)
        discardMaterial()
        publish(view.copy(stage = CardInitStage.STOPPED, notice = CardInitNotice(CardInitProblem.RISK_DECLINED),
            outcome = result.getOrNull() ?: CardInitOutcome.SEED_NOT_SENT))
    }
}

private fun readSetupResult(current: CardSetupPort, step: CardInitStep): SetupResult {
    val availability = current.cardRandomAvailability()
    val pinRequired = availability == CardRandomAvailability.FAILED && current.cardRandomFailure() !is CardInitException.CardChannelFailed
    check(step == if (availability == CardRandomAvailability.COLLECTED) CardInitStep.COMPLETED
        else CardInitStep.AWAITING_RISK_CONFIRMATION)
    return SetupResult(availability, pinRequired)
}

private fun CardInitFlow.acceptSetupResult(result: SetupResult, afterRetry: Boolean) {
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
        else if (result.availability != null && !collected) CardInitStage.CARD_ENTROPY_NOTICE else CardInitStage.SOURCE,
        setupComplete = true, cardRandom = result.availability,
        cardRandomRetryPinRequired = result.pinRequired, writing = false, waitingForTap = false,
        cardState = CardInitCardState.NEEDS_SEED, pinKind = null, notice = null,
        lockedIdentityHex = expectedIdentity?.let(::initKeyHex) ?: view.lockedIdentityHex,
        setupIdentityKeyHex = activeKey?.let(::initKeyHex) ?: view.setupIdentityKeyHex,
        setupIdentityRegistered = result.alreadyRegistered || view.setupIdentityRegistered,
        setupIdentityRegisterError = null))
}

private fun CardInitFlow.setupCard(channel: CardChannel) {
    val current = setupSession ?: run { channel.close(); return }
    publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
    launch(work = {
        var step = current.connect(channel)
        if (step == CardInitStep.AWAITING_IDENTITY) step = current.verifyIdentity()
        check(step == CardInitStep.COMPLETED)
        val key = runCatching { current.identityPublicKey() }.getOrNull()
        val registered = if (key != null) {
            val existing = runCatching {
                cardPorts.satochipRegistry().any { it.model == model && it.identityPublicKey.contentEquals(key) }
            }.getOrDefault(false)
            if (existing) true else runCatching { cardPorts.registerSatochipSetup(model, key, null) }.getOrDefault(false)
        } else false
        SetupResult(null, false, key, registered)
    }, refused = { channel.close() }) { result ->
        result.onSuccess { acceptSetupResult(it, false) }.onFailure {
            val sent = current.setupSent()
            setupSession = null; CardInitFlow.dispose(current)
            publish(view.copy(stage = CardInitStage.STOPPED, writing = false,
                notice = if (sent) CardInitNotice(CardInitProblem.SETUP_RESULT_UNKNOWN) else noticeFor(it),
                outcome = CardInitOutcome.SEED_NOT_SENT))
        }
    }
}

private fun CardInitFlow.retryRandomTap(channel: CardChannel) {
    val current = setupSession ?: run { channel.close(); return }
    publish(view.copy(waitingForTap = false, writing = true, notice = null))
    launch(work = { readSetupResult(current, if (freshRandom) current.fetchCardRandom(channel) else current.retryCardRandom(channel)) },
        refused = { channel.close() }, generating = true) { result ->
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
private fun CardInitFlow.keycardRandomTap(channel: CardChannel) {
    publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
    launch(work = {
        val entropy = cardPorts.fetchCardEntropy(channel)
        try {
            check(!closed)
            cardPorts.generateMixed(entropy)
        } finally {
            entropy.discard()
        }
    }, discard = CardInitFlow::dispose, refused = { channel.close() }, generating = true) { result ->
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
private fun CardInitFlow.submitKeycardPin(bytes: ByteArray) {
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

private fun CardInitFlow.waitForWrite() {
    tapCounter++
    publish(view.copy(stage = CardInitStage.WRITE, pinRevision = view.pinRevision + 1, pinKind = CardInitPinKind.EXISTING,
        waitingForTap = true, tapToken = tapCounter, notice = null))
}

private fun CardInitFlow.walletWrite(channel: CardChannel) {
    val current = wallet ?: run { channel.close(); return }
    publish(view.copy(waitingForTap = false, tapToken = tapCounter, writing = true, notice = null))
    launch(work = { current.write(channel) }, refused = { channel.close() }) { result ->
        result.onSuccess { status -> walletSettled(status.hasWallet) }
            .onFailure { failure -> keycardWriteFailed(current, failure) }
    }
}

private fun CardInitFlow.keycardWriteFailed(current: KeycardWalletPort, failure: Throwable) {
    if (current.attempted()) {
        if (failure is CardInitException.CardChannelFailed) {
            // A transport interruption leaves the result unknown; only read-only checks remain.
            publish(view.copy(stage = CardInitStage.VERIFY, writing = false, waitingForTap = false,
                notice = noticeFor(failure)))
            waitForTap()
        } else {
            // Confirmed mismatches and other terminal failures clear the retained PIN.
            walletStop(failure)
        }
        return
    }
    when (failure) {
        // Nothing was sent, but the PIN was refused: the user must enter a different one.
        is CardInitException.WrongPin, is CardInitException.InvalidPin -> {
            if (failure is CardInitException.WrongPin && failure.remaining.toInt() == 0) {
                stop(failure)
            } else {
                publish(view.copy(stage = CardInitStage.PIN, writing = false, waitingForTap = false,
                    pinRevision = view.pinRevision + 1, notice = noticeFor(failure)))
            }
        }
        // Nothing was sent and the same PIN may be used with the right card.
        is CardInitException.InvalidCardIdentity, is CardInitException.CardChannelFailed -> publish(view.copy(
            stage = CardInitStage.WRITE, writing = false, waitingForTap = false, notice = noticeFor(failure)))
        else -> stop(failure)
    }
}

private fun CardInitFlow.walletVerify(channel: CardChannel) {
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
private fun CardInitFlow.walletStop(failure: Throwable) {
    val current = wallet
    wallet = null
    current?.let { runCatching { it.cancel() }; CardInitFlow.dispose(it) }
    discardMaterial()
    publish(view.copy(stage = CardInitStage.STOPPED, writing = false, waitingForTap = false,
        notice = noticeFor(failure), outcome = CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
}

private fun CardInitFlow.walletSettled(hasWallet: Boolean) {
    val current = wallet
    wallet = null
    current?.let(CardInitFlow::dispose)
    discardMaterial()
    if (!hasWallet) {
        publish(view.copy(stage = CardInitStage.STOPPED, writing = false, waitingForTap = false,
            notice = CardInitNotice(CardInitProblem.WALLET_NOT_WRITTEN), outcome = CardInitOutcome.SEED_NOT_SENT))
        return
    }
    publish(view.copy(stage = CardInitStage.RESULT, writing = false, waitingForTap = false,
        outcome = CardInitOutcome.READBACK_MATCHED, notice = null))
}

private fun CardInitFlow.write(channel: CardChannel) {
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

private fun CardInitFlow.applyWrite(current: CardInitSessionPort, report: WriteReport) {
    val failure = report.failure
    sessionConnected = report.connected
    when {
        report.completed -> {
            val handles = listOfNotNull(setupSession, current, material)
            setupSession = null
            session = null
            material = null
            if (!CardInitFlow.disposeAllChecked(handles)) {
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
            CardInitFlow.dispose(current)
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
            CardInitFlow.dispose(current)
            discardMaterial()
            publish(view.copy(stage = CardInitStage.STOPPED, writing = false,
                notice = noticeFor(failure ?: IllegalStateException()), outcome = report.outcome ?: CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP))
        }
    }
}
