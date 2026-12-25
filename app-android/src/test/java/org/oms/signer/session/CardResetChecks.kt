package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardResetException
import org.oms.signer.bindings.CardResetOutcome
import org.oms.signer.bindings.CardResetProgress
import org.oms.signer.bindings.CardResetStep

internal class MemoryPendingReset : KeycardPendingResetStore {
    private var key: ByteArray? = null
    var failRead = false
    override fun read(): ByteArray? { check(!failRead); return key?.copyOf() }
    override fun write(key: ByteArray) { this.key = key.copyOf() }
    override fun clear() { key = null }
}

private class ResetChannel : CardChannel {
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray = error("fake port must not send APDUs")
    override fun isConnected() = closes == 0
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

private class ResetHost : CardResetHost {
    val queue = ArrayDeque<() -> Unit>()
    var publishes = 0
    var marker = false
    var failPrepare = false
    var resolvedModel: org.oms.signer.bindings.CardModel? = null
    override fun checkOwner() = Unit
    override fun available() = true
    override fun publish(view: CardResetView) { publishes++ }
    override fun resolveCardModel(model: org.oms.signer.bindings.CardModel) { resolvedModel = model }
    override fun prepareKeycardReset() { check(!failPrepare && !marker); marker = true }
    override fun finishKeycardReset(outcome: CardResetOutcome) { check(marker); marker = false }
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        queue.add { done(runCatching(work)) }
    }
    fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
}

/** Resolves the protocol version on the inspect tap, like the FFI auto session. */
private class AutoResetPort : CardResetPort {
    private var step = CardResetStep.AWAITING_INSPECTION
    private var resolved: org.oms.signer.bindings.CardModel? = null
    private fun current() = CardResetProgress(step, 0u, CardResetOutcome.NOT_SENT, resolved,
        if (resolved == null) 0u else 1u)
    override fun inspect(channel: CardChannel, tagId: ByteArray): CardResetProgress {
        channel.close()
        resolved = org.oms.signer.bindings.CardModel.SATOCHIP_V0_16
        step = CardResetStep.AWAITING_CONFIRMATION
        return current()
    }
    override fun confirm(backupConfirmed: Boolean): CardResetProgress {
        check(backupConfirmed && step == CardResetStep.AWAITING_CONFIRMATION)
        step = CardResetStep.AWAITING_RESET
        return current()
    }
    override fun resetTap(channel: CardChannel, tagId: ByteArray) = current()
    override fun verify(channel: CardChannel, tagId: ByteArray) = current()
    override fun progress() = current()
    override fun outcome() = CardResetOutcome.NOT_SENT
    override fun cancel() = CardResetOutcome.NOT_SENT
    override fun close() = Unit
}

private class ResetPort(private val model: org.oms.signer.bindings.CardModel = org.oms.signer.bindings.CardModel.SATOCHIP_V0_12) : CardResetPort {
    private val keycard = model == org.oms.signer.bindings.CardModel.KEYCARD4
    private val total = if (model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16 || keycard) 1 else 5
    var step = CardResetStep.AWAITING_INSPECTION
    var rounds = 0
    var outcome = CardResetOutcome.NOT_SENT
    var writes = 0
    var confirmations = 0
    var verifications = 0
    var cancelled = false
    var failure: Exception? = null
    var blank = true
    override fun inspect(channel: CardChannel, tagId: ByteArray): CardResetProgress {
        check(!cancelled)
        channel.close()
        step = CardResetStep.AWAITING_CONFIRMATION
        return progress()
    }
    override fun confirm(backupConfirmed: Boolean): CardResetProgress {
        check(backupConfirmed && !cancelled && step == CardResetStep.AWAITING_CONFIRMATION)
        confirmations++
        step = CardResetStep.AWAITING_RESET
        return progress()
    }
    override fun resetTap(channel: CardChannel, tagId: ByteArray): CardResetProgress {
        check(!cancelled && step == CardResetStep.AWAITING_RESET)
        channel.close()
        writes++
        failure?.let { step = CardResetStep.AWAITING_VERIFICATION; outcome = CardResetOutcome.RESULT_UNKNOWN; throw it }
        rounds++
        val single = total == 1 && !keycard
        step = if (rounds < total) CardResetStep.AWAITING_RESET else if (single) CardResetStep.COMPLETED else CardResetStep.AWAITING_VERIFICATION
        outcome = if (rounds < total) CardResetOutcome.COUNTDOWN_STARTED else if (single) CardResetOutcome.VERIFIED_BLANK else CardResetOutcome.RESET_REPORTED
        return progress()
    }
    override fun verify(channel: CardChannel, tagId: ByteArray): CardResetProgress {
        check(!cancelled && step in listOf(CardResetStep.AWAITING_VERIFICATION, CardResetStep.NOT_BLANK))
        channel.close()
        verifications++
        step = if (blank) CardResetStep.COMPLETED else CardResetStep.NOT_BLANK
        if (blank) outcome = CardResetOutcome.VERIFIED_BLANK
        return progress()
    }
    override fun progress() = CardResetProgress(step, rounds.toUByte(), outcome, model, total.toUByte())
    override fun outcome() = outcome
    override fun cancel(): CardResetOutcome { cancelled = true; step = CardResetStep.ENDED; return outcome }
    override fun close() = Unit
}

private fun identified(flow: CardResetFlow, host: ResetHost) {
    flow.start()
    flow.waitForTap()
    val token = flow.view.tapToken
    flow.onChannel(ResetChannel(), byteArrayOf(1), token)
    flow.onRemoved(true, token)
    host.drain()
    check(flow.view.stage == CardResetStage.CONFIRM)
}

private fun tap(flow: CardResetFlow, host: ResetHost, removeBeforeReply: Boolean = false) {
    flow.waitForTap()
    check(flow.view.waitingForTap)
    val token = flow.view.tapToken
    flow.onChannel(ResetChannel(), byteArrayOf(1), token)
    if (removeBeforeReply) flow.onRemoved(true, token)
    host.drain()
    if (!removeBeforeReply) flow.onRemoved(true, token)
}

fun main() {
    for (english in listOf(true, false)) {
        org.oms.signer.i18n.installCardLanguage(english)
        val outcomes = CardResetOutcome.entries.map(::cardResetOutcomeMessage)
        check(outcomes.all { it.isNotBlank() } && outcomes.distinct().size == outcomes.size)
        val unknown = cardResetOutcomeMessage(CardResetOutcome.RESULT_UNKNOWN)
        check((if (english) "Reset result unknown" else "重置结果未知") in unknown)
        check((if (english) "Keep your backup" else "保留备份") in unknown)
        for (id in listOf(
            org.oms.signer.R.string.card_manage_keycard_reset_warning,
            org.oms.signer.R.string.card_manage_satochip_reset_warning,
        )) {
            check((if (english) "cannot be undone" else "无法撤销") in org.oms.signer.i18n.CardText.get(id))
        }
    }
    // The public recovery marker must exist before the first reset command can run.
    val durableHost = ResetHost()
    val durableBase = ResetPort(org.oms.signer.bindings.CardModel.KEYCARD4)
    val durablePort = object : CardResetPort by durableBase {
        override fun resetTap(channel: CardChannel, tagId: ByteArray): CardResetProgress {
            check(durableHost.marker) { "reset started without a durable recovery marker" }
            return durableBase.resetTap(channel, tagId)
        }
    }
    val durableFlow = CardResetFlow({ durablePort }, durableHost, { org.oms.signer.bindings.CardModel.KEYCARD4 })
    identified(durableFlow, durableHost)
    durableFlow.setBackupConfirmed(true); durableFlow.confirm(); durableHost.drain()
    tap(durableFlow, durableHost)
    check(durableBase.writes == 1) { "reset did not run after recording recovery marker" }
    check(durableHost.marker) { "marker must remain until read-only verification" }
    tap(durableFlow, durableHost)
    check(!durableHost.marker)

    // A lost Keycard reset reply keeps the recovery marker until read-only verification succeeds.
    val lostHost = ResetHost()
    val lostPort = ResetPort(org.oms.signer.bindings.CardModel.KEYCARD4).also {
        it.failure = CardResetException.ChannelFailed()
        it.blank = false
    }
    val lostFlow = CardResetFlow({ lostPort }, lostHost, { org.oms.signer.bindings.CardModel.KEYCARD4 })
    identified(lostFlow, lostHost)
    lostFlow.setBackupConfirmed(true); lostFlow.confirm(); lostHost.drain()
    tap(lostFlow, lostHost)
    check(lostFlow.view.stage == CardResetStage.VERIFY && lostFlow.view.outcome == CardResetOutcome.RESULT_UNKNOWN)
    check(lostHost.marker && lostPort.writes == 1 && lostPort.verifications == 0)
    tap(lostFlow, lostHost)
    check(lostFlow.view.stage == CardResetStage.VERIFY && lostHost.marker)
    check(lostPort.writes == 1 && lostPort.verifications == 1)
    lostPort.blank = true
    tap(lostFlow, lostHost)
    check(lostFlow.view.stage == CardResetStage.RESULT && !lostHost.marker)
    check(lostPort.writes == 1 && lostPort.verifications == 2)
    lostFlow.close()?.cancel()

    // A pending card must never be overwritten by a reset of another card.
    val blockedHost = ResetHost().also { it.marker = true }
    val blockedPort = ResetPort(org.oms.signer.bindings.CardModel.KEYCARD4)
    val blockedFlow = CardResetFlow({ blockedPort }, blockedHost, { org.oms.signer.bindings.CardModel.KEYCARD4 })
    identified(blockedFlow, blockedHost)
    blockedFlow.setBackupConfirmed(true); blockedFlow.confirm(); blockedHost.drain()
    tap(blockedFlow, blockedHost)
    check(blockedPort.writes == 0 && blockedHost.marker && blockedFlow.view.stage == CardResetStage.STOPPED)

    val markerFailureHost = ResetHost().also { it.failPrepare = true }
    val markerFailurePort = ResetPort(org.oms.signer.bindings.CardModel.KEYCARD4)
    val markerFailureFlow = CardResetFlow({ markerFailurePort }, markerFailureHost, { org.oms.signer.bindings.CardModel.KEYCARD4 })
    identified(markerFailureFlow, markerFailureHost)
    markerFailureFlow.setBackupConfirmed(true); markerFailureFlow.confirm(); markerFailureHost.drain()
    tap(markerFailureFlow, markerFailureHost)
    check(markerFailurePort.writes == 0 && markerFailureFlow.view.stage == CardResetStage.STOPPED)

    check(cardResetOutcomeMessage(CardResetOutcome.NOT_SENT).contains("没有发送"))
    check(cardResetOutcomeMessage(CardResetOutcome.COUNTDOWN_STARTED).contains("不会撤销"))
    check(cardResetOutcomeMessage(CardResetOutcome.RESET_REPORTED).contains("尚未完成"))
    check(cardResetOutcomeMessage(CardResetOutcome.VERIFIED_BLANK).contains("未设置状态"))
    check(cardResetOutcomeMessage(CardResetOutcome.RESULT_UNKNOWN).contains("保留备份"))
    val port = ResetPort()
    val host = ResetHost()
    val flow = CardResetFlow({ port }, host)
    identified(flow, host)
    flow.confirm(); host.drain()
    check(port.confirmations == 0 && flow.view.stage == CardResetStage.CONFIRM)
    flow.setBackupConfirmed(true)
    flow.confirm(); flow.confirm(); host.drain()
    check(port.confirmations == 1)
    for (round in 1..5) {
        flow.waitForTap()
        val token = flow.view.tapToken
        flow.onChannel(ResetChannel(), byteArrayOf(1), token)
        val duplicate = ResetChannel()
        flow.onChannel(duplicate, byteArrayOf(1), token)
        check(duplicate.closes == 1)
        host.drain()
        check(port.writes == round && !flow.view.removed)
        flow.waitForTap()
        check(!flow.view.waitingForTap) { "the next round requires a removal event" }
        flow.onRemoved(true, token - 1)
        check(!flow.view.removed)
        flow.onRemoved(true, token)
    }
    check(flow.view.stage == CardResetStage.VERIFY && port.verifications == 0)
    tap(flow, host, removeBeforeReply = true)
    check(flow.view.stage == CardResetStage.RESULT && flow.view.removed)
    check(port.writes == 5 && port.verifications == 1)
    flow.close()?.let { it.cancel(); it.close() }

    val v16Port = ResetPort(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    val v16Host = ResetHost()
    val v16Flow = CardResetFlow({ v16Port }, v16Host)
    identified(v16Flow, v16Host)
    check(v16Flow.view.totalSteps == 1 && v16Flow.view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    v16Flow.setBackupConfirmed(true); v16Flow.confirm(); v16Host.drain()
    tap(v16Flow, v16Host)
    check(v16Flow.view.stage == CardResetStage.RESULT && v16Port.writes == 1 && v16Port.verifications == 0)
    v16Flow.close()?.cancel()

    val keycardPort = ResetPort(org.oms.signer.bindings.CardModel.KEYCARD4)
    val keycardHost = ResetHost()
    val keycardFlow = CardResetFlow({ keycardPort }, keycardHost)
    identified(keycardFlow, keycardHost)
    check(keycardFlow.view.totalSteps == 1 && keycardFlow.view.model == org.oms.signer.bindings.CardModel.KEYCARD4)
    keycardFlow.setBackupConfirmed(true); keycardFlow.confirm(); keycardHost.drain()
    tap(keycardFlow, keycardHost)
    check(keycardFlow.view.stage == CardResetStage.VERIFY && keycardPort.writes == 1)
    check(keycardFlow.view.outcome == CardResetOutcome.RESET_REPORTED)
    tap(keycardFlow, keycardHost)
    check(keycardFlow.view.stage == CardResetStage.RESULT && keycardPort.writes == 1 && keycardPort.verifications == 1)
    keycardFlow.close()?.cancel()

    // Auto reset resolves the version on the same read-only inspect tap, without an extra page.
    val autoPort = AutoResetPort()
    val autoHost = ResetHost()
    val autoFlow = CardResetFlow({ autoPort }, autoHost, { autoHost.resolvedModel })
    autoFlow.start()
    check(autoFlow.view.model == null && autoFlow.view.totalSteps == 0) { "no version before the tap" }
    autoFlow.waitForTap()
    tap(autoFlow, autoHost)
    check(autoFlow.view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    check(autoFlow.view.totalSteps == 1 && autoFlow.view.stage == CardResetStage.CONFIRM)
    check(autoHost.resolvedModel == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    autoFlow.setBackupConfirmed(true); autoFlow.confirm(); autoHost.drain()
    check(autoFlow.view.stage == CardResetStage.ROUNDS &&
        autoFlow.view.model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16) { "resolved model stays for later steps" }
    autoFlow.close()?.cancel()

    val v16Failure = ResetPort(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16).also {
        it.failure = CardResetException.ChannelFailed()
        it.blank = false
    }
    val v16FailureHost = ResetHost()
    val v16FailureFlow = CardResetFlow({ v16Failure }, v16FailureHost)
    identified(v16FailureFlow, v16FailureHost)
    v16FailureFlow.setBackupConfirmed(true); v16FailureFlow.confirm(); v16FailureHost.drain()
    tap(v16FailureFlow, v16FailureHost)
    check(v16FailureFlow.view.stage == CardResetStage.VERIFY && v16Failure.writes == 1)
    tap(v16FailureFlow, v16FailureHost)
    check(v16FailureFlow.view.stage == CardResetStage.VERIFY && v16Failure.writes == 1)
    v16Failure.blank = true
    tap(v16FailureFlow, v16FailureHost)
    check(v16FailureFlow.view.stage == CardResetStage.RESULT && v16Failure.writes == 1)
    v16FailureFlow.close()?.cancel()
    check(resetErrorMessage(CardResetException.VersionMismatch()).contains("版本"))
    check(resetErrorMessage(CardResetException.NfcDisabled()).contains("读卡器"))

    val failed = ResetPort().also { it.failure = CardResetException.ChannelFailed(); it.blank = false }
    val failureHost = ResetHost()
    val failureFlow = CardResetFlow({ failed }, failureHost)
    identified(failureFlow, failureHost)
    failureFlow.setBackupConfirmed(true); failureFlow.confirm(); failureHost.drain()
    tap(failureFlow, failureHost)
    check(failureFlow.view.stage == CardResetStage.VERIFY)
    check(failureFlow.view.outcome == CardResetOutcome.RESULT_UNKNOWN)
    tap(failureFlow, failureHost)
    check(failureFlow.view.stage == CardResetStage.VERIFY && failed.writes == 1)
    failed.blank = true
    tap(failureFlow, failureHost)
    check(failureFlow.view.stage == CardResetStage.RESULT && failed.writes == 1)
    failureFlow.close()?.cancel()

    val late = ResetPort()
    val lateHost = ResetHost()
    val lateFlow = CardResetFlow({ late }, lateHost)
    identified(lateFlow, lateHost)
    lateFlow.setBackupConfirmed(true); lateFlow.confirm(); lateHost.drain()
    lateFlow.waitForTap()
    lateFlow.onChannel(ResetChannel(), byteArrayOf(1), lateFlow.view.tapToken)
    lateFlow.close()?.cancel()
    val publishes = lateHost.publishes
    lateHost.drain()
    lateFlow.onRemoved(true, 1)
    check(lateHost.publishes == publishes && late.writes == 0) { "late work must not revive an ended flow" }

    val removalPort = ResetPort()
    val removalHost = ResetHost()
    val removalFlow = CardResetFlow({ removalPort }, removalHost)
    identified(removalFlow, removalHost)
    removalFlow.setBackupConfirmed(true); removalFlow.confirm(); removalHost.drain()
    removalFlow.waitForTap()
    removalFlow.onChannel(ResetChannel(), byteArrayOf(1), removalFlow.view.tapToken)
    removalHost.drain()
    removalFlow.onRemoved(false, removalFlow.view.tapToken)
    check(removalFlow.view.stage == CardResetStage.STOPPED && removalPort.cancelled)
    removalFlow.waitForTap()
    check(!removalFlow.view.waitingForTap)
    removalFlow.close()?.cancel()

    sessionLifecycleChecks()
    returnDuringResetChecks()

    println("PASS: reset confirmation, five rounds, removal gate, duplicate/late taps, unknown result and read-only resolution")
}

private fun returnDuringResetChecks() {
    for (phase in listOf("before", "inflight", "returned")) {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val base = ResetPort()
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val cancels = java.util.concurrent.atomic.AtomicInteger()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        val outcome = java.util.concurrent.atomic.AtomicReference(CardResetOutcome.NOT_SENT)
        val port = object : CardResetPort by base {
            override fun resetTap(channel: CardChannel, tagId: ByteArray): CardResetProgress {
                if (cancelled.get()) throw CardResetException.Ended()
                writes.incrementAndGet()
                outcome.set(CardResetOutcome.RESULT_UNKNOWN)
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                channel.close()
                throw CardResetException.ChannelFailed()
            }
            override fun outcome() = outcome.get()
            override fun cancel(): CardResetOutcome {
                cancels.incrementAndGet()
                cancelled.set(true)
                return outcome.get()
            }
            override fun close() { closes.incrementAndGet() }
        }
        val host = object : CardResetHost {
            var work: (() -> Unit)? = null
            val callback = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            var publishes = 0
            override fun checkOwner() = Unit
            override fun available() = true
            override fun publish(view: CardResetView) { publishes++ }
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                this.work = {
                    val result = runCatching(work)
                    callback.set { done(result) }
                }
            }
            fun runNow() { requireNotNull(work).invoke(); requireNotNull(callback.getAndSet(null)).invoke() }
        }
        val flow = CardResetFlow({ port }, host)
        flow.start(); flow.waitForTap()
        flow.onChannel(ResetChannel(), byteArrayOf(1), flow.view.tapToken)
        flow.onRemoved(true, flow.view.tapToken)
        host.runNow()
        flow.setBackupConfirmed(true); flow.confirm(); host.runNow()
        flow.waitForTap()
        flow.onChannel(ResetChannel(), byteArrayOf(1), flow.view.tapToken)
        val worker = if (phase != "before") Thread { requireNotNull(host.work).invoke() }.also { it.start() } else null
        if (worker != null) check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        if (phase == "returned") { release.countDown(); worker!!.join(5000); check(!worker.isAlive) }
        val cancelledOutcome = flow.close()!!.let { it.cancel().also { _ -> it.close() } }
        val published = host.publishes
        if (phase == "before") requireNotNull(host.work).invoke() else { release.countDown(); worker!!.join(5000); check(!worker.isAlive) }
        requireNotNull(host.callback.getAndSet(null)).invoke()
        check(cancels.get() == 1 && closes.get() == 1 && host.publishes == published)
        check(writes.get() == if (phase == "before") 0 else 1)
        check(cancelledOutcome == if (phase == "before") CardResetOutcome.NOT_SENT else CardResetOutcome.RESULT_UNKNOWN)
    }
}

private fun sessionLifecycleChecks() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for (background in listOf(false, true)) {
        var exits = 0
        val controller = SessionController(dispatcher, { exits++ })
        controller.beginCardReset()
        check(controller.state.value.page == HostPage.CARD_RESET)
        controller.cardReset.waitForTap()
        val beforePrompt = controller.state.value.cardReset
        controller.requestEnd()
        check(controller.state.value.endConfirmation && exits == 0)
        controller.keepSession()
        check(!controller.state.value.endConfirmation && controller.state.value.cardReset == beforePrompt)
        if (background) {
            controller.background()
            check(exits == 0 && controller.state.value.page == HostPage.CARD_RESET)
            check(controller.state.value.cardReset?.waitingForTap == false)
        }
        controller.endSession()
        withTimeout(5000) { while (exits == 0) delay(1) }
        check(exits == 1 && controller.state.value.page == HostPage.ENDED)
        check(controller.state.value.cardReset == null)
        val unused = ResetChannel()
        controller.cardReset.onChannel(unused, byteArrayOf(1), 1)
        check(unused.closes == 1)
    }
    var exits = 0
    val controller = SessionController(dispatcher, { exits++ })
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val channel = object : CardChannel {
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun transmit(apdu: ByteArray): ByteArray {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw org.oms.signer.bindings.CardChannelException.Disconnected()
        }
        override fun isConnected() = !closed.get()
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() { closed.set(true); release.countDown() }
    }
    controller.beginCardReset(); controller.cardReset.waitForTap()
    controller.cardReset.onChannel(channel, byteArrayOf(1), controller.state.value.cardReset!!.tapToken)
    withTimeout(5000) { while (entered.count > 0) delay(1) }
    controller.background()
    withTimeout(5000) { while (controller.state.value.busy) delay(1) }
    check(channel.closed.get() && exits == 0 && controller.state.value.page == HostPage.CARD_RESET)
    check(controller.state.value.cardReset?.stage == CardResetStage.IDENTIFY)
    controller.endSession()
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(channel.closed.get() && controller.state.value.page == HostPage.ENDED)
    val fresh = SessionController(dispatcher, {})
    check(fresh.state.value.cardReset == null && fresh.state.value.page == HostPage.HOME)
    fresh.endSession()

    var returnExits = 0
    val returning = SessionController(dispatcher, { returnExits++ })
    val returnEntered = java.util.concurrent.CountDownLatch(1)
    val returnRelease = java.util.concurrent.CountDownLatch(1)
    val returnChannel = object : CardChannel {
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun transmit(apdu: ByteArray): ByteArray {
            returnEntered.countDown()
            check(returnRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw org.oms.signer.bindings.CardChannelException.Disconnected()
        }
        override fun isConnected() = !closed.get()
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() { closed.set(true) }
    }
    returning.beginCardReset(); returning.cardReset.waitForTap()
    returning.cardReset.onChannel(returnChannel, byteArrayOf(1), returning.state.value.cardReset!!.tapToken)
    withTimeout(5000) { while (returnEntered.count > 0) delay(1) }
    returning.cancelCardReset()
    check(returnChannel.closed.get())
    check(returning.state.value.page == HostPage.CARD_RESET)
    check(returning.state.value.busy)
    returning.beginCardReset()
    check(returning.state.value.page == HostPage.CARD_RESET)
    check(returnExits == 0)
    returnRelease.countDown()
    withTimeout(5000) { while (returning.state.value.busy) delay(1) }
    check(returning.state.value.page == HostPage.CARD_ACTIONS && returning.state.value.cardReset == null)
    returning.endSession()

    var backgroundExits = 0
    val pending = SessionController(dispatcher, { backgroundExits++ })
    val pendingEntered = java.util.concurrent.CountDownLatch(1)
    val pendingRelease = java.util.concurrent.CountDownLatch(1)
    val pendingChannel = object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray {
            pendingEntered.countDown()
            check(pendingRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw org.oms.signer.bindings.CardChannelException.Disconnected()
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    pending.beginCardReset(); pending.cardReset.waitForTap()
    pending.cardReset.onChannel(pendingChannel, byteArrayOf(1), pending.state.value.cardReset!!.tapToken)
    withTimeout(5000) { while (pendingEntered.count > 0) delay(1) }
    pending.cancelCardReset(); pending.background()
    check(pending.state.value.page == HostPage.CARD_RESET && backgroundExits == 0)
    pendingRelease.countDown()
    withTimeout(5000) { while (pending.state.value.busy) delay(1) }
    check(pending.state.value.page == HostPage.CARD_ACTIONS)
    pending.endSession()
    withTimeout(5000) { while (backgroundExits == 0) delay(1) }
    check(backgroundExits == 1 && pending.state.value.page == HostPage.ENDED)

    val reset = SessionController(dispatcher, {})
    // The first reset tap identifies the protocol version, then the blank check rereads it.
    val status = byteArrayOf(0, 12, 0, 5, 5, 1, 1, 1, 0, 1, 1, 1, 0x90.toByte(), 0)
    val inspectReplies = java.util.ArrayDeque(listOf(
        byteArrayOf(0x90.toByte(), 0), status,
        byteArrayOf(0x90.toByte(), 0), status,
    ))
    val inspectChannel = object : CardChannel {
        override fun transmit(apdu: ByteArray) = inspectReplies.removeFirst()
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    reset.beginCardReset(); reset.cardReset.waitForTap()
    var token = reset.state.value.cardReset!!.tapToken
    reset.cardReset.onChannel(inspectChannel, byteArrayOf(1), token)
    reset.cardReset.onRemoved(true, token)
    withTimeout(5000) { while (reset.state.value.busy) delay(1) }
    reset.cardReset.setBackupConfirmed(true); reset.cardReset.confirm()
    withTimeout(5000) { while (reset.state.value.busy) delay(1) }
    reset.cardReset.waitForTap(); token = reset.state.value.cardReset!!.tapToken
    val resetEntered = java.util.concurrent.CountDownLatch(1)
    val resetRelease = java.util.concurrent.CountDownLatch(1)
    val resetChannel = object : CardChannel {
        var calls = 0
        override fun transmit(apdu: ByteArray): ByteArray {
            if (calls++ == 0) return byteArrayOf(0x90.toByte(), 0)
            resetEntered.countDown()
            check(resetRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw org.oms.signer.bindings.CardChannelException.Disconnected()
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    reset.cardReset.onChannel(resetChannel, byteArrayOf(1), token)
    withTimeout(5000) { while (resetEntered.count > 0) delay(1) }
    reset.cancelCardReset()
    check(reset.state.value.busy && reset.state.value.page == HostPage.CARD_RESET)
    resetRelease.countDown()
    withTimeout(5000) { while (reset.state.value.busy) delay(1) }
    check(reset.state.value.cardReset?.stage == CardResetStage.STOPPED)
    check(reset.state.value.cardReset?.outcome == CardResetOutcome.RESULT_UNKNOWN)
    reset.cancelCardReset()
    check(reset.state.value.page == HostPage.CARD_ACTIONS)
    reset.endSession()

    // S10 confirmation during ROUNDS/VERIFY: back asks S10; continue keeps reset; stop ends active tap keeping unknown outcome.
    var s10Exits = 0
    val s10Reset = SessionController(dispatcher, { s10Exits++ })
    s10Reset.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    s10Reset.foreground()
    val s10Channel = object : CardChannel {
        val replies = java.util.ArrayDeque(listOf(
            byteArrayOf(0x90.toByte(), 0), status,
            byteArrayOf(0x90.toByte(), 0), status,
        ))
        override fun transmit(apdu: ByteArray) = replies.removeFirst()
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    s10Reset.beginCardReset()
    s10Reset.cardReset.waitForTap()
    val s10Token = s10Reset.state.value.cardReset!!.tapToken
    s10Reset.cardReset.onChannel(s10Channel, byteArrayOf(1), s10Token)
    s10Reset.cardReset.onRemoved(true, s10Token)
    withTimeout(5000) { while (s10Reset.state.value.busy) delay(1) }
    s10Reset.cardReset.setBackupConfirmed(true)
    s10Reset.cardReset.confirm()
    withTimeout(5000) { while (s10Reset.state.value.busy) delay(1) }
    check(s10Reset.state.value.cardReset?.stage == CardResetStage.ROUNDS)

    org.oms.signer.handleSessionBackPress(s10Reset) {}
    check(s10Reset.state.value.endConfirmation)
    s10Reset.keepSession()
    check(!s10Reset.state.value.endConfirmation && s10Reset.state.value.page == HostPage.CARD_RESET)

    // Losing focus before dispatch revokes the confirmation and requires re-identification.
    s10Reset.background()
    check(s10Exits == 0 && s10Reset.state.value.page == HostPage.CARD_RESET)
    check(s10Reset.state.value.cardReset?.stage == CardResetStage.IDENTIFY)
    check(s10Reset.state.value.cardReset?.backupConfirmed == false)
    s10Reset.endSession()
    withTimeout(5000) { while (s10Exits == 0) delay(1) }
    check(s10Reset.state.value.page == HostPage.ENDED)
    check(!s10Reset.lastResetOutcomeUnknown) { "pre-send interruption must not set resetResultUnknown" }

    // P32 targeted Satochip reset rejects mismatched or failed card identity before inspect/resetTap.
    val targetKey = ByteArray(33) { 0x02 }.apply { this[1] = 0x11 }
    val target = ExpectedCardTarget(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, targetKey, "我的 Satochip 16")
    val innerTargetPort = ResetPort(org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    var targetInspections = 0
    val targetPort = object : CardResetPort by innerTargetPort {
        override fun inspect(channel: CardChannel, tagId: ByteArray): CardResetProgress {
            targetInspections++
            return innerTargetPort.inspect(channel, tagId)
        }
    }
    var nextCheck = SatochipResetTargetCheck.MISMATCH
    val targetHost = object : CardResetHost {
        val queue = ArrayDeque<() -> Unit>()
        var latestView = CardResetView()
        override fun checkOwner() = Unit
        override fun available() = true
        override fun publish(view: CardResetView) { latestView = view }
        override fun verifySatochipTarget(channel: CardChannel, target: ExpectedCardTarget) = nextCheck
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
            queue.add { done(runCatching(work)) }
        }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
    }
    val targetedReset = CardResetFlow({ targetPort }, targetHost) { org.oms.signer.bindings.CardModel.SATOCHIP_V0_16 }
    targetedReset.start(target)
    check(targetedReset.view.targetLabel == "我的 Satochip 16" && targetedReset.view.stage == CardResetStage.IDENTIFY)
    targetedReset.waitForTap()
    val mismatchChannel = ResetChannel()
    targetedReset.onChannel(mismatchChannel, byteArrayOf(0x09), targetedReset.view.tapToken)
    targetHost.drain()
    check(mismatchChannel.closes == 1 && targetInspections == 0 && innerTargetPort.writes == 0)
    check(targetedReset.view.stage == CardResetStage.IDENTIFY && !targetedReset.view.waitingForTap &&
        targetedReset.view.notice?.contains("不是「我的 Satochip 16」") == true)

    nextCheck = SatochipResetTargetCheck.FAILED
    targetedReset.waitForTap()
    val failedChannel = ResetChannel()
    targetedReset.onChannel(failedChannel, byteArrayOf(0x0a), targetedReset.view.tapToken)
    targetHost.drain()
    check(failedChannel.closes == 1 && targetInspections == 0 && innerTargetPort.writes == 0)
    check(targetedReset.view.stage == CardResetStage.IDENTIFY && targetedReset.view.notice?.contains("无法核验目标卡片身份") == true)

    nextCheck = SatochipResetTargetCheck.MATCHED
    targetedReset.waitForTap()
    val matchedChannel = ResetChannel()
    targetedReset.onChannel(matchedChannel, byteArrayOf(0x0b), targetedReset.view.tapToken)
    targetHost.drain()
    check(targetInspections == 1 && targetedReset.view.stage == CardResetStage.CONFIRM && targetedReset.view.totalSteps == 1)
    targetedReset.close()

    // S10 interruption after a reset countdown/command started preserves lastResetOutcomeUnknown.
    var unknownExits = 0
    val unknownReset = SessionController(dispatcher, { unknownExits++ })
    unknownReset.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    unknownReset.foreground()
    unknownReset.beginCardReset()
    unknownReset.cardReset.waitForTap()
    val uToken = unknownReset.state.value.cardReset!!.tapToken
    val uChannel = object : CardChannel {
        val replies = java.util.ArrayDeque(listOf(byteArrayOf(0x90.toByte(), 0), status, byteArrayOf(0x90.toByte(), 0), status))
        override fun transmit(apdu: ByteArray) = replies.removeFirst()
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    unknownReset.cardReset.onChannel(uChannel, byteArrayOf(1), uToken)
    unknownReset.cardReset.onRemoved(true, uToken)
    withTimeout(5000) { while (unknownReset.state.value.busy) delay(1) }
    unknownReset.cardReset.setBackupConfirmed(true)
    unknownReset.cardReset.confirm()
    withTimeout(5000) { while (unknownReset.state.value.busy) delay(1) }
    unknownReset.cardReset.waitForTap()
    val countdownToken = unknownReset.state.value.cardReset!!.tapToken
    // A lost reset response stays on the same read-only recovery page after background.
    val countdownChannel = object : CardChannel {
        var calls = 0
        override fun transmit(apdu: ByteArray): ByteArray {
            if (calls++ == 0) return byteArrayOf(0x90.toByte(), 0)
            throw org.oms.signer.bindings.CardChannelException.Disconnected()
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    unknownReset.cardReset.onChannel(countdownChannel, byteArrayOf(1), countdownToken)
    withTimeout(5000) { while (unknownReset.state.value.busy) delay(1) }
    check(unknownReset.state.value.cardReset?.outcome == CardResetOutcome.RESULT_UNKNOWN)
    unknownReset.background()
    check(unknownExits == 0 && unknownReset.state.value.page == HostPage.CARD_RESET)
    check(unknownReset.state.value.cardReset?.stage == CardResetStage.VERIFY)
    check(unknownReset.state.value.cardReset?.outcome == CardResetOutcome.RESULT_UNKNOWN)
    unknownReset.endSession()
    withTimeout(5000) { while (unknownExits == 0) delay(1) }

    // S10 mid-flight resetTap interruption (while UI cache is still NOT_SENT) reads outcome() after cancel/drain before close().
    suspend fun checkMidFlightTeardownOutcome(finalOutcome: CardResetOutcome, expectUnknown: Boolean) {
        val entered = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        val events = mutableListOf<String>()
        var reportedAtClose: Boolean? = null
        lateinit var midSession: SessionController
        midSession = SessionController(
            dispatcher = dispatcher,
            exitProcess = {},
            onSessionClosed = { _, _, _ -> reportedAtClose = midSession.lastResetOutcomeUnknown },
        )
        val midPort = object : CardResetPort {
            var currentStep = CardResetStep.AWAITING_INSPECTION
            override fun inspect(channel: CardChannel, tagId: ByteArray): CardResetProgress {
                channel.close()
                currentStep = CardResetStep.AWAITING_CONFIRMATION
                return CardResetProgress(currentStep, 0u, CardResetOutcome.NOT_SENT, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, 1u)
            }
            override fun confirm(backupConfirmed: Boolean): CardResetProgress {
                currentStep = CardResetStep.AWAITING_RESET
                return CardResetProgress(currentStep, 0u, CardResetOutcome.NOT_SENT, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, 1u)
            }
            override fun resetTap(channel: CardChannel, tagId: ByteArray): CardResetProgress {
                entered.countDown()
                released.await()
                channel.close()
                throw CardResetException.ChannelFailed()
            }
            override fun verify(channel: CardChannel, tagId: ByteArray) = error("unused")
            override fun progress() = CardResetProgress(currentStep, 0u, finalOutcome, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, 1u)
            override fun outcome(): CardResetOutcome {
                events += "outcome"
                return finalOutcome
            }
            override fun cancel(): CardResetOutcome {
                events += "cancel"
                released.countDown()
                return finalOutcome
            }
            override fun close() {
                events += "close"
            }
        }
        val midHost = object : CardResetHost {
            override fun checkOwner() = midSession.checkOwner()
            override fun available() = midSession.available() && midSession.state.value.page == HostPage.CARD_RESET
            override fun publish(view: CardResetView) {
                if (!midSession.closing) midSession.update { it.copy(cardReset = view) }
            }
            override fun onTeardownResetOutcome(outcome: CardResetOutcome) {
                if (outcome in setOf(CardResetOutcome.COUNTDOWN_STARTED, CardResetOutcome.RESET_REPORTED, CardResetOutcome.RESULT_UNKNOWN)) {
                    midSession.lastResetOutcomeUnknown = true
                }
            }
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) =
                midSession.taskRunner.runSubflow(work = work, done = done)
        }
        val midFlow = CardResetFlow({ midPort }, midHost) { org.oms.signer.bindings.CardModel.SATOCHIP_V0_16 }
        // Replace cardReset on controller cleanly for this focused in-flight harness check.
        val flowField = SessionController::class.java.getDeclaredField("cardReset").apply { isAccessible = true }
        flowField.set(midSession, midFlow)
        midSession.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
        midSession.foreground()
        midSession.beginCardReset()
        midSession.cardReset.waitForTap()
        val t1 = midSession.state.value.cardReset!!.tapToken
        midSession.cardReset.onChannel(ResetChannel(), byteArrayOf(1), t1)
        midSession.cardReset.onRemoved(true, t1)
        withTimeout(5000) { while (midSession.state.value.busy) delay(1) }
        midSession.cardReset.setBackupConfirmed(true)
        midSession.cardReset.confirm()
        withTimeout(5000) { while (midSession.state.value.busy) delay(1) }
        midSession.cardReset.waitForTap()
        val t2 = midSession.state.value.cardReset!!.tapToken
        check(midSession.state.value.cardReset?.outcome == CardResetOutcome.NOT_SENT)
        midSession.cardReset.onChannel(ResetChannel(), byteArrayOf(1), t2)
        withTimeout(5000) {
            while (!entered.await(5, java.util.concurrent.TimeUnit.MILLISECONDS)) delay(1)
        }
        // UI cache must still be NOT_SENT while resetTap is blocked in-flight.
        check(midSession.state.value.busy && midSession.state.value.cardReset?.outcome == CardResetOutcome.NOT_SENT)
        midSession.endSession()
        withTimeout(5000) { while (reportedAtClose == null) delay(1) }
        check(reportedAtClose == expectUnknown) { "expected lastResetOutcomeUnknown=$expectUnknown for $finalOutcome" }
        check(events.indexOf("cancel") >= 0 && events.indexOf("outcome") > events.indexOf("cancel") &&
            events.indexOf("close") > events.indexOf("outcome")) { "unexpected teardown order: $events" }
    }
    checkMidFlightTeardownOutcome(CardResetOutcome.RESULT_UNKNOWN, expectUnknown = true)
    checkMidFlightTeardownOutcome(CardResetOutcome.COUNTDOWN_STARTED, expectUnknown = true)
    checkMidFlightTeardownOutcome(CardResetOutcome.RESET_REPORTED, expectUnknown = true)
    checkMidFlightTeardownOutcome(CardResetOutcome.NOT_SENT, expectUnknown = false)
    checkMidFlightTeardownOutcome(CardResetOutcome.VERIFIED_BLANK, expectUnknown = false)
}
