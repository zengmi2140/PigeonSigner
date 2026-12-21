package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.session.CardInitGenerationPort
import org.oms.signer.session.CardInitProblem
import org.oms.signer.session.CardInitPorts
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.CardSetupPort
import org.oms.signer.session.FfiCardInitPorts
import org.oms.signer.session.HostPage

internal val SATOCHIP_V016_HANDSHAKE = decodeTestHex("0020a2fd5732835912e1b8ad0c2f452809ae263f1392264ff30a940df1db6ad3b470" +
    "00473045022100db27590b65a4816d7fe0a8af000e224e2de83a9d80dac7845aa43f521347610f02206ffd9cdff6da077752baf31f39075165e3f7387058240953f90d7db1eec91e34" +
    "00473045022074c36868b1081d9434121b0008c0b798c9d120eabb01bee38c0d3a63e3e51c53022100ad325ef8c44bcdd0ec87338c75698c1062ed961a583be2dee3a3d6f8ef028a9c" +
    "0020adc7ccd23d614a5c7ffe049bef76a5e8308a1fe10a1b1e0781d8dedc44036d269000")

/** Public status from A-107 plus zero-PIN 0.16 handshake vector; other commands are refused. */
private class V016StatusChannel(private val legacy: Boolean = false) : CardChannel {
    var commands = 0
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val instruction = apdu[1].toInt() and 0xff
        commands++
        instructions += instruction
        return when (instruction) {
            0xa4 -> if (legacy) byteArrayOf(0x90.toByte(), 0) else
                byteArrayOf(0, 16, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x90.toByte(), 0)
            0x81 -> if (legacy) SATOCHIP_V012_HANDSHAKE.copyOf() else SATOCHIP_V016_HANDSHAKE.copyOf()
            else -> error("unexpected v0.16 inspection instruction: 0x${instruction.toString(16)}")
        }
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

/** A 0.12 / Applet 0.5 card that still needs setup: empty SELECT, 12-byte GET STATUS and zero-PIN handshake. */
private class LegacyAppletStatusChannel : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val instruction = apdu[1].toInt() and 0xff
        instructions += instruction
        return when (instruction) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, 0, 0, 1, 0x90.toByte(), 0)
            0x81 -> SATOCHIP_V012_HANDSHAKE.copyOf()
            else -> error("an inspection must not send PIN or seed commands")
        }
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private class V016Setup(private val test: Instrumentation, private val scenario: Int) : CardSetupPort {
    var availability = when (scenario) {
        2, 6 -> CardRandomAvailability.COLLECTED
        3 -> CardRandomAvailability.DISABLED
        else -> CardRandomAvailability.FAILED
    }
    var retries = 0
    var fetches = 0
    override fun hasSessionPin() = true
    override fun discardGeneration() = Unit
    // The device UI substitute uses the public 24-word fixture vector; protocol and
    // entropy provenance are checked by the fixed Applet simulator.
    override fun generateMnemonic(): CardInitGenerationPort = PublicUiGeneration(test, 24)
    override fun fetchCardRandom(channel: CardChannel): CardInitStep {
        channel.close(); fetches++
        return if (availability == CardRandomAvailability.COLLECTED) CardInitStep.COMPLETED else CardInitStep.AWAITING_RISK_CONFIRMATION
    }
    override fun confirmRisk(accepted: Boolean) { check(accepted) }
    override fun progress() = CardInitStep.AWAITING_CARD
    override fun connect(channel: CardChannel): CardInitStep { channel.close(); return CardInitStep.AWAITING_IDENTITY }
    override fun verifyIdentity() = CardInitStep.COMPLETED
    override fun setupSent() = true
    override fun cardRandomAvailability() = availability
    override fun cardRandomFailure(): CardInitException? = if (availability == CardRandomAvailability.FAILED) CardInitException.CardChannelFailed() else null
    override fun confirmPhoneOnly() = CardInitStep.COMPLETED
    override fun finishSetupForImport() = CardInitStep.COMPLETED
    override fun retryCardRandom(channel: CardChannel): CardInitStep { channel.close(); retries++; availability = CardRandomAvailability.COLLECTED; return CardInitStep.COMPLETED }
    override fun cancel() = Unit
    override fun close() = Unit
}

private class V016Ports(val setup: V016Setup) : CardInitPorts by FfiCardInitPorts() {
    override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort {
        check(model == CardModel.SATOCHIP_V0_16)
        return setup
    }
    override fun setupForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardSetupPort = setupForModel(pin, confirmation, kind, model)
}

fun checkCardV016Ui(test: Instrumentation, scenario: Int) {
    val activity = openCardInitPage(test)
    val ui = UiActions(test)
    val host = activity.session
    ui.await { host.state.value.page == HostPage.CARD_INIT }
    val setup = V016Setup(test, scenario)
    val ports = host.cardInit.javaClass.getDeclaredField("ports").apply { isAccessible = true }
    ports.set(host.cardInit, V016Ports(setup))
    ui.click(R.string.card_init_tap_identify)
    fun tap(channel: CardChannel) {
        ui.await { host.state.value.cardInit?.waitingForTap == true }
        val token = checkNotNull(host.state.value.cardInit).tapToken
        test.runOnMainSync { host.cardInit.onChannel(channel, token) }
        ui.await { !host.state.value.busy && host.state.value.cardInit?.waitingForTap == false }
    }
    if (scenario == 5) {
        // Late binding: the first tap takes the version from the card's own response shape, so a
        // legacy 0.12 applet is accepted as 0.12 instead of a mismatch.
        val legacy = LegacyAppletStatusChannel()
        tap(legacy)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.PIN }
        check(host.state.value.cardInit?.model == CardModel.SATOCHIP_V0_12)
        check(legacy.instructions == java.util.Arrays.asList(0xa4, 0x3c, 0x81) && legacy.closed)
        // A later tap must keep the settled version; a 0.16 applet is then a version mismatch.
        test.runOnMainSync { host.cardInit.identifyAgain() }
        ui.click(R.string.card_init_tap_identify)
        val changed = V016StatusChannel()
        tap(changed)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.notice?.problem == CardInitProblem.VERSION_MISMATCH }
        check(host.state.value.cardInit?.stage == CardInitStage.IDENTIFY)
        check(changed.commands == 1 && changed.closed)
        ui.seek(R.string.card_init_version_mismatch)
        test.sendStatus(1, Bundle().apply {
            putString("cardinit_checks", "PASS: 0.16 UI settles the version on the first tap and rejects a later change")
            putInt("pid", android.os.Process.myPid())
            putString("ready", "cardinit")
        })
        writeSessionStatus(test, CARD_INIT_STATUS, "PASS: 0.16 UI settles the version on the first tap and rejects a later change")
        test.runOnMainSync { host.requestEnd() }
        ui.await { host.state.value.endConfirmation }
        ui.click(R.string.help_startup_exit)
        SystemClock.sleep(15000)
        error("card init process survived shutdown")
    }
    val status = V016StatusChannel()
    tap(status)
    check(status.instructions == java.util.Arrays.asList(0xa4, 0x81) && status.closed)
    ui.await { host.state.value.cardInit?.stage == CardInitStage.PIN }
    for (digit in 1..4) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_init_continue_action)
    for (digit in 1..4) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_init_continue_action)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.CONFIRM }
    ui.click(R.string.card_init_tap_setup)
    tap(V016StatusChannel())
    run {
        ui.await { host.state.value.cardInit?.stage == CardInitStage.SOURCE }
        if (scenario == 6) {
            test.sendStatus(1, Bundle().apply {
                putString("cardinit_checks", "PASS: 0.16 setup cancellation exits the process")
                putInt("pid", android.os.Process.myPid())
                putString("ready", "cardinit")
            })
            writeSessionStatus(test, CARD_INIT_STATUS, "PASS: 0.16 setup cancellation exits the process")
            ui.click(R.string.common_back)
            SystemClock.sleep(15000)
            error("card init process survived setup cancellation")
        }
    }
    ui.seek(ui.initProgress(2))
    check(setup.fetches == 0)
    ui.click(R.string.card_init_create_phrase)
    ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
    ui.seek(R.string.card_init_collect_entropy)
    ui.seek(R.string.card_init_combined)
    ui.seek(R.string.card_init_word_count)
    ui.click(R.string.card_init_tap_entropy)
    tap(V016StatusChannel())
    if (scenario == 3) {
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY_NOTICE }
        check(host.state.value.cardInit?.setupComplete == true)
        ui.click(R.string.card_init_phone_only)
    } else if (scenario == 4) {
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY_NOTICE }
        ui.click(R.string.card_init_retry_entropy)
        tap(V016StatusChannel())
        ui.await { host.state.value.cardInit?.stage == CardInitStage.COPY_GUIDE }
        check(setup.retries == 1)
    }
    ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.COPY_GUIDE }
    check(host.state.value.cardInit?.wordCount == 24)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "共 24 个词") == null)
    if (scenario == 3) {
        ui.seek(R.string.card_init_phone_phrase_ready)
    } else {
        ui.seek(R.string.card_init_joint_phrase_ready)
    }
    ui.seek(R.string.card_init_no_storage)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "改选词数") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "换一组助记词") == null)
    if (scenario == 2) {
        ui.click(R.string.card_init_reveal_phrase)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.SHOW_WORD }
        ui.click(R.string.common_back)
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.SOURCE }
        check(host.cardInit.displayedWord(0) == -1)
        ui.click(R.string.card_init_create_phrase)
        ui.await { host.state.value.cardInit?.stage == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
        check(setup.fetches == 1)
        ui.click(R.string.card_init_tap_entropy)
        tap(V016StatusChannel())
        ui.await { !host.state.value.busy && host.state.value.cardInit?.stage == CardInitStage.COPY_GUIDE }
        check(setup.fetches == 2)
    }
    test.sendStatus(1, Bundle().apply { putString("cardinit_checks", "PASS: 0.16 page navigation scenario $scenario with scripted setup"); putInt("pid", android.os.Process.myPid()); putString("ready", "cardinit") })
    writeSessionStatus(test, CARD_INIT_STATUS, "PASS: 0.16 page navigation scenario $scenario with scripted setup")
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    ui.click(R.string.card_access_exit_clear)
    SystemClock.sleep(15000)
    error("card init process survived shutdown")
}

private class V016ResetPort : org.oms.signer.session.CardResetPort {
    var step = org.oms.signer.bindings.CardResetStep.AWAITING_INSPECTION
    var outcome = org.oms.signer.bindings.CardResetOutcome.NOT_SENT
    var writes = 0
    var verifications = 0
    var inspections = 0
    override fun inspect(channel: CardChannel, tagId: ByteArray): org.oms.signer.bindings.CardResetProgress {
        inspections++; channel.close(); step = org.oms.signer.bindings.CardResetStep.AWAITING_CONFIRMATION; return progress()
    }
    override fun confirm(backupConfirmed: Boolean): org.oms.signer.bindings.CardResetProgress {
        check(backupConfirmed); step = org.oms.signer.bindings.CardResetStep.AWAITING_RESET; return progress()
    }
    override fun resetTap(channel: CardChannel, tagId: ByteArray): org.oms.signer.bindings.CardResetProgress {
        channel.close(); writes++; step = org.oms.signer.bindings.CardResetStep.COMPLETED
        outcome = org.oms.signer.bindings.CardResetOutcome.VERIFIED_BLANK; return progress()
    }
    override fun verify(channel: CardChannel, tagId: ByteArray): org.oms.signer.bindings.CardResetProgress {
        channel.close(); verifications++; error("successful 0.16 reset should verify on the same tap")
    }
    override fun progress() = org.oms.signer.bindings.CardResetProgress(step, writes.toUByte(), outcome, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16, 1u)
    override fun outcome() = outcome
    override fun cancel() = outcome
    override fun close() = Unit
}

fun checkCardV016ResetUi(test: Instrumentation) {
    val activity = openCardResetPage(test)
    val ui = UiActions(test)
    val host = activity.session
    val platform = resetPlatform
    val port = V016ResetPort()
    // The flow is created by the session action; replace the port only once it exists, otherwise start()
    // would overwrite the substitute.
    val sessionField = host.cardReset.javaClass.getDeclaredField("session").apply { isAccessible = true }
    val portDeadline = SystemClock.elapsedRealtime() + 5_000
    while (sessionField.get(host.cardReset) == null && SystemClock.elapsedRealtime() < portDeadline) {
        SystemClock.sleep(50)
    }
    sessionField.set(host.cardReset, port)
    check(sessionField.get(host.cardReset) === port)
    fun tap(channel: ResetUiChannel = ResetUiChannel()) {
        ui.await { host.state.value.cardReset?.waitingForTap == true }
        ui.seek(R.string.card_access_listening)
        ui.await { platform.discover != null }
        test.runOnMainSync { checkNotNull(platform.discover).invoke(ResetTestTag(channel)) }
        ui.await { !host.state.value.busy && host.state.value.cardReset?.waitingForTap == false }
        ui.await { platform.removed != null }
        test.runOnMainSync { val callback = checkNotNull(platform.removed); platform.removed = null; callback() }
        ui.await { host.state.value.cardReset?.removed == true }
    }
    val inspectionChannel = ResetUiChannel()
    ui.click(R.string.card_manage_tap_identify); tap(inspectionChannel)
    val confirmDeadline = SystemClock.elapsedRealtime() + 15000
    while (host.state.value.cardReset?.stage != org.oms.signer.session.CardResetStage.CONFIRM &&
        SystemClock.elapsedRealtime() < confirmDeadline) SystemClock.sleep(80)
    check(port.inspections == 1 && inspectionChannel.closed && inspectionChannel.instructions.isEmpty() &&
        host.state.value.cardReset?.stage == org.oms.signer.session.CardResetStage.CONFIRM) {
        "0.16 reset inspection did not reach confirmation: stage=${host.state.value.cardReset?.stage}, " +
            "busy=${host.state.value.busy}, notice=${host.state.value.cardReset?.notice}, fakeInspections=${port.inspections}, " +
            "channelCommands=${inspectionChannel.instructions.size}, channelClosed=${inspectionChannel.closed}"
    }
    ui.seek(R.string.card_manage_satochip_reset_warning)
    ui.click(R.string.card_manage_backup_ack)
    ui.click(R.string.card_manage_start_reset)
    ui.await { !host.state.value.busy && host.state.value.cardReset?.stage == org.oms.signer.session.CardResetStage.ROUNDS }
    ui.click(R.string.card_manage_tap_reset); tap()
    ui.await { host.state.value.cardReset?.stage == org.oms.signer.session.CardResetStage.RESULT }
    ui.seek(R.string.card_manage_reset_done)
    check(port.writes == 1 && port.verifications == 0)
    test.sendStatus(1, Bundle().apply { putString("cardreset_checks", "PASS: 0.16 single-tap reset navigation with scripted port"); putInt("pid", android.os.Process.myPid()); putString("ready", "cardreset") })
    writeSessionStatus(test, CARD_RESET_STATUS, "PASS: 0.16 single-tap reset navigation with scripted port")
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    ui.click(R.string.card_access_stop_reset)
    SystemClock.sleep(15000)
    error("reset process survived shutdown")
}
