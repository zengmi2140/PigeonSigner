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
    override fun checkOwner() = Unit
    override fun available() = true
    override fun publish(view: CardResetView) { publishes++ }
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        queue.add { done(runCatching(work)) }
    }
    fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
}

private class ResetPort(private val profile: org.oms.signer.bindings.CardResetProfile = org.oms.signer.bindings.CardResetProfile.V0_12) : CardResetPort {
    private val total = if (profile == org.oms.signer.bindings.CardResetProfile.V0_16) 1 else 5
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
        step = if (rounds == total && total == 1) CardResetStep.COMPLETED else if (rounds == total) CardResetStep.AWAITING_VERIFICATION else CardResetStep.AWAITING_RESET
        outcome = if (rounds == total && total == 1) CardResetOutcome.VERIFIED_BLANK else if (rounds == total) CardResetOutcome.RESET_REPORTED else CardResetOutcome.COUNTDOWN_STARTED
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
    override fun progress() = CardResetProgress(step, rounds.toUByte(), outcome, profile, total.toUByte())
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

    val v16Port = ResetPort(org.oms.signer.bindings.CardResetProfile.V0_16)
    val v16Host = ResetHost()
    val v16Flow = CardResetFlow({ v16Port }, v16Host)
    identified(v16Flow, v16Host)
    check(v16Flow.view.totalSteps == 1 && v16Flow.view.profile == org.oms.signer.bindings.CardResetProfile.V0_16)
    v16Flow.setBackupConfirmed(true); v16Flow.confirm(); v16Host.drain()
    tap(v16Flow, v16Host)
    check(v16Flow.view.stage == CardResetStage.RESULT && v16Port.writes == 1 && v16Port.verifications == 0)
    v16Flow.close()?.cancel()

    val v16Failure = ResetPort(org.oms.signer.bindings.CardResetProfile.V0_16).also {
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
    check(resetErrorMessage(CardResetException.ProfileMismatch()).contains("版本"))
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

    println("PASS: reset confirmation, five rounds, removal gate, duplicate/late taps, unknown result and read-only resolution")
}

private fun sessionLifecycleChecks() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for (background in listOf(false, true)) {
        var exits = 0
        val controller = SessionController(true, dispatcher, { exits++ })
        controller.beginCardReset()
        check(controller.state.value.page == HostPage.CARD_RESET)
        controller.cardReset.waitForTap()
        val beforePrompt = controller.state.value.cardReset
        controller.requestEnd()
        check(controller.state.value.endConfirmation && exits == 0)
        controller.keepSession()
        check(!controller.state.value.endConfirmation && controller.state.value.cardReset == beforePrompt)
        if (background) controller.background() else controller.endSession()
        withTimeout(5000) { while (exits == 0) delay(1) }
        check(exits == 1 && controller.state.value.page == HostPage.ENDED)
        check(controller.state.value.cardReset == null)
        val unused = ResetChannel()
        controller.cardReset.onChannel(unused, byteArrayOf(1), 1)
        check(unused.closes == 1)
    }
    var exits = 0
    val controller = SessionController(true, dispatcher, { exits++ })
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
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(channel.closed.get() && controller.state.value.page == HostPage.ENDED)
    val fresh = SessionController(true, dispatcher, {})
    check(fresh.state.value.cardReset == null && fresh.state.value.page == HostPage.HOME)
    fresh.endSession()
}
