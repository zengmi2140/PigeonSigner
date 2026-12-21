package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelException
import org.oms.signer.bindings.CardResetOutcome
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.CardResetView
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.card.IsoDepTransport
import org.oms.signer.card.IsoDepTransportFactory
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderController
import org.oms.signer.card.NfcReaderPlatform
import org.oms.signer.card.NfcTagHandle

/** Scripted public responses live only in the independent test APK; no physical card is used. */
internal class ResetUiChannel(private val remaining: Int? = null, private val blank: Boolean = false, private val loseReply: Boolean = false) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        return when (ins) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, if (blank) 0 else 1, if (blank) 0 else 1, 1, 0x90.toByte(), 0)
            0xff -> {
                if (loseReply) throw CardChannelException.Timeout()
                byteArrayOf(0xff.toByte(), checkNotNull(remaining).toByte())
            }
            else -> error("unexpected reset UI instruction")
        }
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

internal class ResetTestTag(val channel: CardChannel) : NfcTagHandle {
    override val identifier get() = byteArrayOf(1, 2, 3, 4)
}

/** No RF callbacks or hardware transports can reach the product during automated erase tests. */
internal class ResetTestPlatform : NfcReaderPlatform {
    var discover: ((NfcTagHandle) -> Unit)? = null
    var removed: (() -> Unit)? = null
    override fun availability() = NfcAvailability.ENABLED
    override fun enableReaderMode(onTag: (NfcTagHandle) -> Unit) { discover = onTag }
    override fun disableReaderMode() { discover = null }
    override fun waitForRemoval(tag: NfcTagHandle, onRemoved: () -> Unit): Boolean { removed = onRemoved; return true }
}

internal fun isolateCardUiNfc(test: Instrumentation, activity: MainActivity): ResetTestPlatform {
    val platform = ResetTestPlatform()
    test.runOnMainSync {
        val readerField = MainActivity::class.java.getDeclaredField("nfcReader").apply { isAccessible = true }
        val reader = readerField.get(activity) as NfcReaderController
        reader.onBackground()
        NfcReaderController::class.java.getDeclaredField("platform").apply { isAccessible = true }.set(reader, platform)
        NfcReaderController::class.java.getDeclaredField("transportFactory").apply { isAccessible = true }.set(reader,
            IsoDepTransportFactory { tag ->
                val scripted: CardChannel = (tag as? ResetTestTag)?.channel ?: return@IsoDepTransportFactory null
                object : IsoDepTransport {
                    override val maxTransceiveLength = 261
                    override val isConnected get() = scripted.isConnected()
                    override fun connect() = Unit
                    override fun transceive(command: ByteArray) = scripted.transmit(command)
                    override fun setTimeout(timeoutMs: Int) = Unit
                    override fun close() = scripted.close()
                }
            })
        reader.onForeground()
    }
    return platform
}

internal lateinit var resetPlatform: ResetTestPlatform

/** Waits for the session activity the entry instance started and opens the reset page. */
internal fun openCardResetPage(test: Instrumentation): MainActivity {
    val activity = awaitSessionActivity()
    // The session only starts its action once the activity holds focus; wait for the page instead of
    // touching the window while it is still being laid out.
    resetPlatform = isolateCardUiNfc(test, activity)
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var state = activity.session.state.value
    while (SystemClock.elapsedRealtime() < deadline) {
        state = activity.session.state.value
        if (state.page == HostPage.CARD_RESET) return activity
        SystemClock.sleep(200)
    }
    error("session did not open card reset: page=${state.page} stage=${state.cardReset?.stage}")
}

fun checkCardResetUi(test: Instrumentation, scenario: Int) {
    val activity = openCardResetPage(test)
    val ui = UiActions(test)
    val host = activity.session
    UiSnapshots.capture(test,"15-reset-entry")
    ui.seek(R.string.card_access_ready)
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    ui.seek(R.string.card_access_stop_reset_title)
    ui.click(R.string.common_continue_reset)
    ui.await { !host.state.value.endConfirmation && host.state.value.page == HostPage.CARD_RESET }
    ui.click(R.string.card_manage_tap_identify)
    tapReset(test, ui, host, ResetUiChannel())
    ui.await { host.state.value.cardReset?.stage == CardResetStage.CONFIRM }
    test.runOnMainSync { host.cardReset.confirm() }
    check(host.state.value.cardReset?.stage == CardResetStage.CONFIRM) { "backup must be acknowledged before confirmation" }
    ui.seek(R.string.card_manage_reset_title)
    ui.seek(R.string.card_manage_satochip_reset_warning)
    ui.seek(R.string.card_manage_reset_legacy_steps)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "停止并返回") == null &&
        ui.find(test.uiAutomation.rootInActiveWindow, "结束并返回") == null)
    UiSnapshots.capture(test,"15-reset-confirm")
    ui.click(R.string.card_manage_backup_ack)
    ui.click(R.string.card_manage_start_reset)
    ui.await { !host.state.value.busy && host.state.value.cardReset?.stage == CardResetStage.ROUNDS }
    if (scenario == 2) {
        check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
        ui.await { !host.state.value.foreground }
        check(host.state.value.page == HostPage.CARD_RESET)
        check(test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        ui.await { host.state.value.foreground && host.state.value.cardReset?.stage == CardResetStage.IDENTIFY }
        readyReset(test, "PASS: notification shade revoked reset authorization and kept the flow")
        test.runOnMainSync { host.endSession() }
        SystemClock.sleep(15000)
        error("reset session survived shutdown")
    }
    for (round in 1..5) {
        ui.click(R.string.card_manage_next_round, round)
        val channel = ResetUiChannel(remaining = 5 - round, loseReply = scenario == 1 && round == 5)
        val duplicate = ResetUiChannel(remaining = 5 - round)
        tapReset(test, ui, host, channel, duplicate)
        check(channel.instructions.size == 2 && channel.instructions[0] == 0xa4 && channel.instructions[1] == 0xff) { "countdown must not insert status, PIN or channel setup" }
        check(duplicate.instructions.isEmpty() && duplicate.closed)
    }
    ui.await { host.state.value.cardReset?.stage == CardResetStage.VERIFY }
    ui.seek(R.string.common_reset_card)
    if (scenario == 1) {
        check(host.state.value.cardReset?.outcome == CardResetOutcome.RESULT_UNKNOWN)
        ui.seek(R.string.card_manage_reset_backup)
        ui.click(R.string.card_manage_check_result)
        val unverified = ResetUiChannel()
        tapReset(test, ui, host, unverified)
        check(unverified.instructions.size == 2 && unverified.instructions[0] == 0xa4 && unverified.instructions[1] == 0x3c)
        check(host.state.value.cardReset?.stage == CardResetStage.VERIFY)
    }
    ui.click(R.string.card_manage_check_result)
    val verified = ResetUiChannel(blank = true)
    tapReset(test, ui, host, verified)
    check(verified.instructions.size == 2 && verified.instructions[0] == 0xa4 && verified.instructions[1] == 0x3c)
    ui.await { host.state.value.cardReset?.stage == CardResetStage.RESULT }
    ui.seek(R.string.card_manage_reset_done)
    ui.seek(R.string.card_manage_reset_verified)
    if (test.targetContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
    val stateField = host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val hostState = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
    val originalState = hostState.value
    try {
        test.runOnMainSync { hostState.value = originalState.copy(cardReset = originalState.cardReset!!.copy(alreadyBlank = true)) }
        ui.seek(R.string.card_manage_blank_no_reset)
        ui.seek(R.string.card_manage_already_blank)
    } finally {
        test.runOnMainSync { hostState.value = originalState }
    }
    }
    ui.seek(R.string.card_manage_reset_done)
    UiSnapshots.capture(test,"16-reset-result")
    ui.click(R.string.card_manage_initialize_card)
    ui.await { host.state.value.page == HostPage.CARD_INIT && host.state.value.cardReset == null }
    readyReset(test, "PASS: reset confirmation, five rounds, duplicate tap, read-only verification and initialization routing; scenario=$scenario")
    // Initialization returns through a new process; verify that route separately.
    test.runOnMainSync { host.endSession() }
    SystemClock.sleep(15000)
    error("reset UI process survived shutdown")
}

private fun tapReset(test: Instrumentation, ui: UiActions, host: SessionController, channel: ResetUiChannel, duplicate: ResetUiChannel? = null) {
    ui.await { host.state.value.cardReset?.waitingForTap == true }
    val token = checkNotNull(host.state.value.cardReset).tapToken
    ui.seek(R.string.card_access_listening)
    ui.await { resetPlatform.discover != null }
    test.runOnMainSync {
        checkNotNull(resetPlatform.discover).invoke(ResetTestTag(channel))
    }
    ui.await { !host.state.value.busy && host.state.value.cardReset?.waitingForTap == false }
    if (host.state.value.cardReset?.stage == CardResetStage.ROUNDS) UiSnapshots.capture(test,"16-reset-remove-${host.state.value.cardReset?.rounds}")
    duplicate?.let { test.runOnMainSync { host.cardReset.onChannel(it, byteArrayOf(1, 2, 3, 4), token) } }
    ui.await { resetPlatform.removed != null }
    test.runOnMainSync {
        val callback = checkNotNull(resetPlatform.removed)
        resetPlatform.removed = null
        callback()
    }
    ui.await { host.state.value.cardReset?.removed == true }
}

private fun readyReset(test: Instrumentation, summary: String) {
    test.sendStatus(1, Bundle().apply {
        putString("cardreset_checks", summary)
        putInt("pid", android.os.Process.myPid())
        putString("ready", "cardreset")
    })
    writeSessionStatus(test, CARD_RESET_STATUS, summary)
}
