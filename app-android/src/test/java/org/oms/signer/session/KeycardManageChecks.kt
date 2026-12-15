package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardResetException
import org.oms.signer.bindings.KeycardCardState
import org.oms.signer.bindings.KeycardResetReadback
import org.oms.signer.bindings.SessionException
import org.oms.signer.ui.identityHint

private class ManageChannel : CardChannel {
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray = error("the fake port sends no APDUs")
    override fun isConnected() = closes == 0
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

private class ManageHost : KeycardManageHost {
    val queue = ArrayDeque<() -> Unit>()
    var publishes = 0
    var cleared: ByteArray? = null
    var clearFails = false
    override fun checkOwner() = Unit
    override fun available() = true
    override fun publish(view: KeycardManageView) { publishes++ }
    override fun clearPendingReset(key: ByteArray) { check(!clearFails); cleared = key }
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        queue.add { done(runCatching(work)) }
    }
    fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
}

private class ManagePort : KeycardManagePort {
    var state = KeycardCardState(
        hasIdentity = true,
        certificate = ByteArray(98) { 1 },
        identityPublicKey = ByteArray(33) { 2 },
        pinSet = true,
        hasWallet = true,
        factoryReset = true,
    )
    var readback = KeycardResetReadback(blank = true, pinSet = false, hasWallet = false)
    var failure: Exception? = null
    var identifies = 0
    var verifies = 0
    var closes = 0

    override fun identify(channel: CardChannel): KeycardCardState {
        channel.close()
        identifies++
        failure?.let { throw it }
        return state
    }

    override fun verifyReset(channel: CardChannel, identity: ByteArray): KeycardResetReadback {
        channel.close()
        verifies++
        check(identity.contentEquals(state.identityPublicKey))
        failure?.let { throw it }
        return readback
    }

    override fun close() { closes++ }
}

private fun identifyOnce(flow: KeycardManageFlow, host: ManageHost) {
    flow.start()
    flow.waitForTap()
    val token = flow.view.tapToken
    flow.onChannel(ManageChannel(), token)
    host.drain()
    check(flow.view.stage == KeycardManageStage.STATE)
}

fun main() {
    org.oms.signer.i18n.installCardLanguage()
    val port = ManagePort()
    val host = ManageHost()
    var pending = false
    val flow = KeycardManageFlow({ port }, { pending }, host)
    flow.start()
    check(flow.view.stage == KeycardManageStage.IDENTIFY)
    flow.waitForTap()
    check(flow.view.waitingForTap)
    val token = flow.view.tapToken
    val wrongToken = ManageChannel()
    flow.onChannel(wrongToken, token + 1)
    check(wrongToken.closes == 1)
    val duplicate = ManageChannel()
    flow.onChannel(duplicate, token)
    host.drain()
    check(duplicate.closes == 1)
    check(flow.view.stage == KeycardManageStage.STATE && port.identifies == 1)
    check(flow.view.card?.hasIdentity == true)
    flow.verifyPendingReset()
    check(!flow.view.waitingForTap) { "no marker means no read-only check" }
    flow.close()?.close()
    check(port.closes == 1)

    // Management has no registration gate: an unregistered identity is just a card state.
    val unregisteredPort = ManagePort()
    val unregisteredHost = ManageHost()
    val unregistered = KeycardManageFlow({ unregisteredPort }, { pending }, unregisteredHost)
    identifyOnce(unregistered, unregisteredHost)
    check(unregistered.view.card?.hasIdentity == true)
    unregistered.close()?.close()

    // The pending marker drives a read-only check and is cleared only by a blank read.
    pending = true
    val pendingPort = ManagePort()
    val pendingHost = ManageHost()
    val pendingFlow = KeycardManageFlow({ pendingPort }, { pending }, pendingHost)
    identifyOnce(pendingFlow, pendingHost)
    check(pendingFlow.view.pendingReset)
    pendingFlow.verifyPendingReset()
    check(pendingFlow.view.waitingForTap && pendingFlow.view.verifying)
    pendingFlow.onChannel(ManageChannel(), pendingFlow.view.tapToken)
    pendingHost.drain()
    check(pendingPort.verifies == 1 && !pendingFlow.view.pendingReset)
    check(pendingHost.cleared?.contentEquals(pendingPort.state.identityPublicKey) == true)
    check(pendingFlow.view.notice?.contains("已解除") == true)

    pending = true
    val stillPort = ManagePort().also {
        it.readback = KeycardResetReadback(blank = false, pinSet = true, hasWallet = true)
    }
    val stillHost = ManageHost()
    val stillFlow = KeycardManageFlow({ stillPort }, { pending }, stillHost)
    identifyOnce(stillFlow, stillHost)
    stillFlow.verifyPendingReset()
    stillFlow.onChannel(ManageChannel(), stillFlow.view.tapToken)
    stillHost.drain()
    check(!stillFlow.view.pendingReset && stillHost.cleared != null)
    check(stillFlow.view.notice?.contains("未核实") == true)

    val failedClearHost = ManageHost().also { it.clearFails = true }
    val failedClear = KeycardManageFlow({ ManagePort() }, { true }, failedClearHost)
    identifyOnce(failedClear, failedClearHost)
    failedClear.verifyPendingReset()
    failedClear.onChannel(ManageChannel(), failedClear.view.tapToken)
    failedClearHost.drain()
    check(failedClear.view.pendingReset && failedClear.view.notice?.contains("无法解除") == true)

    val brokenStoreHost = ManageHost()
    val brokenStore = KeycardManageFlow({ ManagePort() }, { error("unreadable") }, brokenStoreHost)
    brokenStore.start(); brokenStore.waitForTap()
    brokenStore.onChannel(ManageChannel(), brokenStore.view.tapToken)
    brokenStoreHost.drain()
    check(brokenStore.view.stage == KeycardManageStage.STOPPED)

    // A missing identity is a state, not a failure.
    pending = false
    val missingPort = ManagePort().also {
        it.state = KeycardCardState(false, ByteArray(0), ByteArray(0), false, false, false)
    }
    val missingHost = ManageHost()
    val missing = KeycardManageFlow({ missingPort }, { pending }, missingHost)
    identifyOnce(missing, missingHost)
    check(missing.view.card?.hasIdentity == false)
    check(!missing.view.pendingReset)

    // Failures stop the flow and keep the message.
    val failedPort = ManagePort().also { it.failure = SessionException.CardChannelFailed() }
    val failedHost = ManageHost()
    val failed = KeycardManageFlow({ failedPort }, { pending }, failedHost)
    failed.start()
    failed.waitForTap()
    failed.onChannel(ManageChannel(), failed.view.tapToken)
    failedHost.drain()
    check(failed.view.stage == KeycardManageStage.STOPPED)
    check(failed.view.notice?.contains("连接") == true)

    // Late results never revive a closed flow.
    val latePort = ManagePort()
    val lateHost = ManageHost()
    val late = KeycardManageFlow({ latePort }, { pending }, lateHost)
    late.start()
    late.waitForTap()
    late.onChannel(ManageChannel(), late.view.tapToken)
    late.close()?.close()
    val publishes = lateHost.publishes
    lateHost.drain()
    check(lateHost.publishes == publishes)

    // Cross-family discovery can jump straight to STATE via startWithState without a second tap.
    val preReadHost = ManageHost()
    val preRead = KeycardManageFlow({ ManagePort() }, { true }, preReadHost)
    val discovered = KeycardCardState(
        hasIdentity = true,
        certificate = ByteArray(98) { 3 },
        identityPublicKey = ByteArray(33) { 4 },
        pinSet = false,
        hasWallet = false,
        factoryReset = true,
    )
    preRead.startWithState(discovered)
    check(preRead.view.stage == KeycardManageStage.STATE && preRead.view.card == discovered && preRead.view.pendingReset)
    preRead.close()?.close()

    check(identityHint(ByteArray(33) { 2 }).length == 12)
    check(identityHint(ByteArray(32)) == "—")
    check(manageErrorMessage(SessionException.CardAppletUnavailable()).contains("Keycard"))
    check(manageErrorMessage(CardResetException.NoIdentity()).contains("身份"))
    check(manageErrorMessage(CardResetException.UnsupportedCapability()).contains("重置卡片"))
    check(manageErrorMessage(CardResetException.IdentityMismatch()).contains("不符"))
    println("PASS: card management identification, no registration gate, pending marker and late taps")
}
