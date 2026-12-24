package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.session.CardInitPorts
import org.oms.signer.session.CardSetupPort
import org.oms.signer.session.FfiCardInitPorts
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.ui.CARD_INIT_RISK

private fun wrapTestMaterial(
    material: org.oms.signer.session.CardInitMaterialPort,
): org.oms.signer.session.CardInitMaterialPort = object : org.oms.signer.session.CardInitMaterialPort by material {
    override fun beginWithSetup(setup: CardSetupPort): org.oms.signer.session.CardInitSessionPort {
        if (setup !is SetupTestPort) return material.beginWithSetup(setup)
        val pin = PendingCardPin.newForModel(
            byteArrayOf(0x31, 0x32, 0x33, 0x34),
            org.oms.signer.bindings.CardModel.SATOCHIP_V0_12,
        )
        return try {
            material.beginForModel(
                pin,
                null,
                CardInitPinKind.EXISTING,
                org.oms.signer.bindings.CardModel.SATOCHIP_V0_12,
            )
        } finally {
            pin.close()
        }
    }
}

/** Only the setup/entropy card taps are substituted in the test APK; production generation and seed entry use Rust. */
private class SetupTestPort(private val test: Instrumentation) : CardSetupPort {
    private var confirmed = false
    private var sent = false
    private var availability: CardRandomAvailability? = null
    override fun confirmRisk(accepted: Boolean) { check(accepted); confirmed = true }
    override fun progress() = CardInitStep.AWAITING_CARD
    override fun connect(channel: CardChannel): CardInitStep {
        check(confirmed)
        sent = true
        channel.close()
        return CardInitStep.AWAITING_IDENTITY
    }
    override fun verifyIdentity() = CardInitStep.COMPLETED
    override fun hasSessionPin() = true
    override fun fetchCardRandom(channel: CardChannel): CardInitStep {
        channel.close()
        availability = CardRandomAvailability.COLLECTED
        return CardInitStep.COMPLETED
    }
    override fun cardRandomAvailability() = checkNotNull(availability)
    override fun cardRandomFailure(): org.oms.signer.bindings.CardInitException? = null
    override fun generateMnemonic(): org.oms.signer.session.CardInitGenerationPort {
        val inner: org.oms.signer.session.CardInitGenerationPort = PublicUiGeneration(test, 24)
        return object : org.oms.signer.session.CardInitGenerationPort by inner {
            override fun finishWithoutPassphrase(
                network: org.oms.signer.bindings.AppNetwork,
                account: UInt,
            ) = wrapTestMaterial(inner.finishWithoutPassphrase(network, account))
            override fun finishWithPassphrase(
                passphrase: org.oms.signer.bindings.PassphraseInput,
                passphraseRevision: ULong,
                confirmation: org.oms.signer.bindings.PassphraseInput,
                confirmationRevision: ULong,
                network: org.oms.signer.bindings.AppNetwork,
                account: UInt,
            ) = wrapTestMaterial(
                inner.finishWithPassphrase(
                    passphrase, passphraseRevision, confirmation, confirmationRevision, network, account,
                ),
            )
        }
    }
    override fun discardGeneration() = Unit
    override fun finishSetupForImport() = CardInitStep.COMPLETED
    override fun setupSent() = sent
    override fun cancel() = Unit
    override fun close() = Unit
}

private class TestPorts(private val test: Instrumentation) : CardInitPorts by FfiCardInitPorts() {
    override fun backupEntry(): org.oms.signer.session.CardInitBackupPort {
        val inner = FfiCardInitPorts().backupEntry()
        return object : org.oms.signer.session.CardInitBackupPort by inner {
            override fun chooseEmptyPassphrase(
                network: org.oms.signer.bindings.AppNetwork,
                account: UInt,
            ) = wrapTestMaterial(inner.chooseEmptyPassphrase(network, account))
            override fun choosePassphraseInput(
                input: org.oms.signer.bindings.PassphraseInput,
                revision: ULong,
                confirmation: org.oms.signer.bindings.PassphraseInput,
                confirmationRevision: ULong,
                network: org.oms.signer.bindings.AppNetwork,
                account: UInt,
            ) = wrapTestMaterial(inner.choosePassphraseInput(input, revision, confirmation, confirmationRevision, network, account))
        }
    }
    override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: org.oms.signer.bindings.CardModel): CardSetupPort = SetupTestPort(test)
    override fun setupForModelWithExpected(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: org.oms.signer.bindings.CardModel, expectedIdentity: ByteArray?): CardSetupPort = setupForModel(pin, confirmation, kind, model)
}

/** Existing A-024 public vectors, so visual screenshots never contain a newly generated backup. */
internal class PublicUiGeneration(test: Instrumentation, private var count: Int) : org.oms.signer.session.CardInitGenerationPort {
    private val fixtures = java.util.HashMap<Int, IntArray>()
    private var verified = 0
    private val entered = IntArray(24) { -1 }
    companion object {
        /** The UI check types one deliberately wrong word to reach the mismatch page. */
        var allowWrong = false
    }
    init {
        // try/finally, not kotlin .use{}: the shrunken release app does not keep kotlin.io.CloseableKt.
        val input = java.io.DataInputStream(test.context.assets.open("seed-ui.bin"))
        try {
            repeat(input.readInt()) {
                val indices = IntArray(input.readInt()) { input.readUnsignedShort() }
                repeat(input.readInt()) { input.readInt() }
                repeat(3) { input.readUTF() }
                fixtures[indices.size] = indices
            }
        } finally { input.close() }
    }
    override fun wordAt(position: Int) = checkNotNull(fixtures[count]).getOrElse(position) { -1 }
    override fun setVerificationWord(position: Int, index: Int) {
        if (!allowWrong) check(index == wordAt(position))
        entered[position] = index
        verified = position + 1
    }
    override fun resetVerification() {
        verified = 0
        java.util.Arrays.fill(entered, -1)
    }
    override fun verifyBackup() {
        check(verified == count)
        var matches = true
        var i = 0
        while (i < count) {
            if (entered[i] != wordAt(i)) {
                matches = false
                break
            }
            i++
        }
        resetVerification()
        if (!matches) throw org.oms.signer.bindings.CardInitException.BackupMismatch()
    }
    override fun finishWithoutPassphrase(
        network: org.oms.signer.bindings.AppNetwork,
        account: UInt,
    ): org.oms.signer.session.CardInitMaterialPort {
        val entry = FfiCardInitPorts().backupEntry()
        try {
            entry.beginWords(count)
            for (index in checkNotNull(fixtures[count])) entry.pushWord(index)
            entry.finishWords()
            return entry.chooseEmptyPassphrase(network, account)
        } finally { entry.close() }
    }
    override fun finishWithPassphrase(
        passphrase: org.oms.signer.bindings.PassphraseInput,
        passphraseRevision: ULong,
        confirmation: org.oms.signer.bindings.PassphraseInput,
        confirmationRevision: ULong,
        network: org.oms.signer.bindings.AppNetwork,
        account: UInt,
    ): org.oms.signer.session.CardInitMaterialPort {
        val entry = FfiCardInitPorts().backupEntry()
        try {
            entry.beginWords(count)
            for (index in checkNotNull(fixtures[count])) entry.pushWord(index)
            entry.finishWords()
            return entry.choosePassphraseInput(passphrase, passphraseRevision, confirmation, confirmationRevision, network, account)
        } finally { entry.close() }
    }
    override fun cancel() = Unit
    override fun close() = Unit
}

internal val SATOCHIP_V012_HANDSHAKE = decodeTestHex("0020c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5" +
    "0047304502206197a41cd5540784259dd6d5b73655b7a794ea640f4113bcc7bae759ecc6b5bf" +
    "0221008b3950e86065ef35e553540f563ef4751a239e887b51517f0c032501e9b536ba" +
    "00473045022100815db1b771f55d200efaf9675dac3f7457c942ccedccf7c7f88023bd3fd5e1b9" +
    "02201d3fd5adcccd40cd4a9ddc5a70d8dc862285dafbeb7128f0f95db2a5cc8db5529000")

// test-vectors/satochip/v012-identity-recovery.json, second_low_s, with success status.
private val SATOCHIP_V012_SECOND_HANDSHAKE = decodeTestHex(
    "0020959e3fda296aeb3285141af46ac9e9c170920b76560ffe85f4a37da234bd0c760046304402200a635d496e2d466e" +
    "0830174998e730e4ea45069af82cbe2f151f2e41235ee46e022070885cb12a95693bef08f0ffd1d5d1878ee4fbddb7fb" +
    "5102d8483034694d6d5800473045022100b7e2b4d2ada89568ead7e9ed52f8db8390c95b2697d30e1616e8242edb1073" +
    "b202203282fd1ef2dd473afc1dbf3a79ad415b98c21f880acb324300a7534951c1dc5e9000",
)

/** Answers SELECT, GET_STATUS and zero-PIN INIT_SECURE_CHANNEL only; every other instruction is refused and recorded. */
internal class StatusOnlyChannel(private val seeded: Int, private val setup: Int) : CardChannel {
    val instructions = java.util.ArrayList<Int>()
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions.add(ins)
        if (ins == 0xa4) return byteArrayOf(0x90.toByte(), 0x00)
        if (ins == 0x3c) return byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, seeded.toByte(), setup.toByte(), 1, 0x90.toByte(), 0x00)
        if (ins == 0x81) return when (instructions.count { it == 0x81 }) {
            1 -> SATOCHIP_V012_HANDSHAKE.copyOf()
            2 -> SATOCHIP_V012_SECOND_HANDSHAKE.copyOf()
            else -> error("unexpected extra handshake")
        }
        return byteArrayOf(0x6d, 0x00)
    }
    override fun isConnected() = closes == 0
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

internal fun dictionary(test: Instrumentation): java.util.ArrayList<String> {
    val reader = java.io.BufferedReader(java.io.InputStreamReader(test.targetContext.assets.open("bip39-english.txt"), java.nio.charset.StandardCharsets.UTF_8))
    val words = java.util.ArrayList<String>()
    try { while (true) { val line = reader.readLine() ?: break; words.add(line) } } finally { reader.close() }
    check(words.size == 2048)
    return words
}

internal fun hasPrefix(word: String, prefix: String): Boolean {
    if (word.length < prefix.length) return false
    for (i in 0 until prefix.length) if (word[i] != prefix[i]) return false
    return true
}

/** Only complete, fixed headings may contain BIP39 tokens; individual words remain forbidden. */
private fun assertNoSecretTokens(value: CharSequence, secret: Collection<String>, heading: Boolean = false) {
    if (heading && (value.toString() == "CARD SETUP · 备份" || value.toString() == "CARD SETUP · 02 / 03")) return
    val token = StringBuilder()
    for (i in 0..value.length) {
        val c = if (i < value.length) Character.toLowerCase(value[i]) else ' '
        if (c in 'a'..'z') { token.append(c); continue }
        if (token.length > 0) {
            check(!secret.contains(token.toString())) { "mnemonic word reached the semantics tree" }
            token.setLength(0)
        }
    }
}

private fun checkSecretTokenPolicy() {
    val secret = java.util.HashSet<String>()
    secret.add("card"); secret.add("setup")
    assertNoSecretTokens("CARD SETUP · 备份", secret, heading = true)
    assertNoSecretTokens("CARD SETUP · 02 / 03", secret, heading = true)
    for (value in arrayOf("card", "setup", "backup: card", "CARD SETUP · 备份 card")) {
        var rejected = false
        try { assertNoSecretTokens(value, secret, heading = true) } catch (_: IllegalStateException) { rejected = true }
        check(rejected) { "a fixed heading exemption must not exempt secret tokens elsewhere" }
    }
    var descriptionRejected = false
    try { assertNoSecretTokens("CARD SETUP · 备份", secret) } catch (_: IllegalStateException) { descriptionRejected = true }
    check(descriptionRejected) { "content descriptions must not receive the visible-heading exemption" }
}

/** Fails if any visible accessibility text or description contains one of [secret] as a whole latin token. */
private fun assertNoWords(test: Instrumentation, secret: Collection<String>) {
    test.waitForIdleSync()
    test.uiAutomation.serviceInfo = test.uiAutomation.serviceInfo
    val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
    test.uiAutomation.rootInActiveWindow?.let { pending.add(it) }
    var nodes = 0
    while (!pending.isEmpty()) {
        val node = pending.removeFirst()
        nodes++
        node.text?.let { assertNoSecretTokens(it, secret, heading = true) }
        node.contentDescription?.let { assertNoSecretTokens(it, secret) }
        for (i in 0 until node.childCount) node.getChild(i)?.let { pending.add(it) }
    }
    check(nodes > 5) { "semantics tree not captured" }
}

internal fun typeWord(ui: UiActions, words: List<String>, index: Int, position: Int) {
    val word = words[index]
    val count = if (word.length < 4) word.length else 4
    val prefix = word.substring(0, count)
    for (i in 0 until count) ui.click(R.string.card_init_letter, prefix[i].toString())
    var ordinal = 0
    for (candidate in words) {
        if (hasPrefix(candidate, prefix)) ordinal++
        if (candidate == word) break
    }
    check(ordinal in 1..6)
    ui.click(ui.candidate(ordinal, position + 1, count))
}

/**
 * Waits for the session activity the entry instance started and opens the card-init page.
 * The public entry pages are covered by the entry UI suite.
 */
internal fun openCardInitPage(test: Instrumentation): MainActivity {
    val activity = awaitSessionActivity()
    // The session activity may still be laying out its translucent window; the page wait below is the
    // real gate, and the session only starts its action once the activity holds focus.
    isolateCardUiNfc(test, activity)
    // A cold session process may take longer than the generic UI timeout to reach its first page.
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var state = activity.session.state.value
    while (SystemClock.elapsedRealtime() < deadline) {
        state = activity.session.state.value
        if (state.page == HostPage.CARD_INIT && state.cardInit?.stage == CardInitStage.IDENTIFY) return activity
        SystemClock.sleep(200)
    }
    error("session did not open card init: page=${state.page} stage=${state.cardInit?.stage} " +
        "notice=${state.cardInit?.notice} offline=${state.connectivity.offline}")
}

private fun openCardInitPin(test: Instrumentation, existingPin: Boolean = false): MainActivity {
    val activity = openCardInitPage(test)
    val windowCapture = WindowProtectionAssertions(test, activity)
    windowCapture.expectSensitive(false, "CARD_INIT/IDENTIFY")
    val ui = UiActions(test)
    val host = activity.session
    ui.seek(ui.initProgress(1))
    check(ui.find(test.uiAutomation.rootInActiveWindow, "仅用于无真实资金") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "结束并返回") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_exit_clear) == null &&
        ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_error_action_exit) == null)
    UiSnapshots.capture(test,"12-initialization")
    val ports = host.cardInit.javaClass.getDeclaredField("ports")
    ports.isAccessible = true
    ports.set(host.cardInit, TestPorts(test))
    ui.click(R.string.card_init_tap_identify)
    ui.seek(R.string.card_init_hold_card)
    UiSnapshots.capture(test,"12a-initialization-tap")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "读取卡片状态；设置前不发送 PIN、不写入内容。") == null)
    tap(test, ui, host, StatusOnlyChannel(seeded = 0, setup = if (existingPin) 1 else 0))
    ui.await { stage(host) == CardInitStage.PIN }
    windowCapture.expectSensitive(false, "CARD_INIT/PIN")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_digit, 1) != null }
    if (existingPin) {
        ui.seek(R.string.card_init_enter_pin)
        for (digit in 1..4) ui.click(R.string.card_access_digit, digit)
        ui.click(R.string.card_init_continue_action)
        ui.await { !host.state.value.busy && stage(host) == CardInitStage.CONFIRM }
        return activity
    }
    ui.seek(R.string.card_init_set_pin)
    ui.seek(R.string.card_init_pin_length)
    val pinProgress = ui.onScreen(ui.initProgress(1))
    val pinKey = ui.onScreen(R.string.card_access_digit, 1)
    check(pinProgress.bottom < pinKey.top) { "initialization progress must stay above the pinned PIN keypad" }
    val prompt = ui.onScreen(R.string.card_init_set_pin)
    val pinDots = ui.onScreen(R.string.card_access_length, "PIN", 0)
    check(prompt.bottom < pinDots.top && pinProgress.bottom <= prompt.top)
    check(kotlin.math.abs(prompt.centerX() - pinDots.centerX()) <= 2) { "PIN prompt and dots must share a centerline" }
    UiSnapshots.capture(test, "12b-new-pin")
    val tapResult = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand("input tap ${pinKey.centerX()} ${pinKey.centerY()}"),
    )
    try { while (tapResult.read() != -1) Unit } finally { tapResult.close() }
    ui.seek(R.string.card_access_length, "PIN", 1)
    for (digit in 2..4) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_init_continue_action)
    ui.await { host.state.value.cardInit?.pinConfirming == true }
    windowCapture.expectSensitive(false, "CARD_INIT/PIN_CONFIRM")
    ui.seek(R.string.card_init_repeat_pin)
    ui.onScreen(R.string.card_access_digit, 1)
    UiSnapshots.capture(test, "12c-repeat-pin")
    for (digit in 1..4) ui.click(R.string.card_access_digit, digit)
    ui.click(R.string.card_init_continue_action)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.CONFIRM }
    return activity
}

internal fun checkCardInitPinUi(test: Instrumentation, existingPin: Boolean) {
    val activity = openCardInitPin(test, existingPin)
    val ui = UiActions(test)
    if (existingPin) {
        ui.seek(R.string.card_init_confirm_verification)
        ui.seek(R.string.card_init_existing_pin_hint)
        ui.seek(R.string.card_init_verify_only)
        ui.seek(R.string.card_init_wrong_pin_warning)
        check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_tap_setup) == null)
        UiSnapshots.capture(test, "12d-confirm-existing-pin")
        ui.click(R.string.card_init_why_verify)
        ui.seek(R.string.card_init_verify_reason)
        ui.seek(CARD_INIT_RISK)
        ui.click(R.string.card_init_why_verify)
        ui.click(R.string.card_init_tap_verify)
        ui.await { stage(activity.session) == CardInitStage.WRITE }
        ui.seek(R.string.card_init_tap_verify)
        ui.seek(R.string.card_init_tap_same)
        finish(test, ui, activity.session, ui.string(R.string.help_startup_exit),
            "PASS: one existing PIN entry, verification confirmation and tap guidance")
    }
    ui.seek(R.string.card_init_tap_setup)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_tap_verify) == null)
    UiSnapshots.capture(test, "12d-confirm-new-pin")
    test.runOnMainSync { activity.session.requestEnd() }
    ui.seek(R.string.card_access_exit_title)
    UiSnapshots.capture(test, "u1-legacy-exit-sheet")
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    ui.await { !activity.session.state.value.endConfirmation }
    ui.seek(R.string.card_init_confirm_setup)
    finish(test, ui, activity.session, ui.string(R.string.help_startup_exit),
        "PASS: scripted tap, PIN entry and confirmation, legacy exit and system-back dismissal")
}

internal fun openCardInit(test: Instrumentation): MainActivity {
    val activity = openCardInitPin(test)
    val ui = UiActions(test)
    val host = activity.session
    ui.seek(R.string.card_init_confirm_setup)
    ui.seek(R.string.card_init_setup_only)
    ui.seek(R.string.card_init_pin_loss)
    ui.seek(R.string.card_init_unregistered_warning)
    ui.click(R.string.card_init_why_setup)
    ui.seek(CARD_INIT_RISK)
    ui.click(R.string.card_init_why_setup)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "PUK") == null)
    ui.click(R.string.card_init_tap_setup)
    tap(test, ui, host, StatusOnlyChannel(seeded = 0, setup = 0))
    ui.await { stage(host) == CardInitStage.SOURCE }
    ui.seek(ui.initProgress(2))
    UiSnapshots.capture(test,"13-backup-source")
    return activity
}

private fun stage(host: SessionController): CardInitStage? = host.state.value.cardInit?.stage

private fun tap(test: Instrumentation, ui: UiActions, host: SessionController, vararg channels: CardChannel) {
    ui.await { host.state.value.cardInit?.waitingForTap == true }
    val token = checkNotNull(host.state.value.cardInit).tapToken
    ui.seek(R.string.card_access_listening)
    UiSnapshots.capture(test,"11-card-tap-guidance")
    test.runOnMainSync { for (channel in channels) host.cardInit.onChannel(channel, token) }
    ui.await { !host.state.value.busy && host.state.value.cardInit?.waitingForTap == false }
}

private fun finish(test: Instrumentation, ui: UiActions, host: SessionController, confirmLabel: String, summary: String): Nothing {
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    test.sendStatus(1, Bundle().apply {
        putString("cardinit_checks", summary)
        putInt("pid", android.os.Process.myPid()); putString("ready", "cardinit")
    })
    writeSessionStatus(test, CARD_INIT_STATUS, summary)
    ui.click(confirmLabel)
    SystemClock.sleep(15000)
    error("card init process survived shutdown")
}

/** Real Compose pages with real Rust; card taps are scripted status-only channels, so no seed reaches a card. */
fun checkCardInitUi(test: Instrumentation, backup: Boolean) {
    checkSecretTokenPolicy()
    val words = dictionary(test)
    val activity = openCardInit(test)
    val host = activity.session
    val windowCapture = WindowProtectionAssertions(test, activity)
    windowCapture.expectSensitive(false, "CARD_INIT/SOURCE")
    val ui = UiActions(test)
    if (backup) checkBackupRoute(test, ui, host, words, windowCapture)
    else checkGeneratedRoute(test, ui, host, words, windowCapture)
}

private fun checkGeneratedRoute(
    test: Instrumentation,
    ui: UiActions,
    host: SessionController,
    words: List<String>,
    windowCapture: WindowProtectionAssertions,
) {
    ui.click(R.string.card_init_create_phrase)
    ui.await { stage(host) == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
    ui.click(R.string.card_init_tap_entropy)
    ui.await { stage(host) == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == true }
    tap(test, ui, host, StatusOnlyChannel(seeded = 0, setup = 1))
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.COPY_GUIDE }
    ui.seek(ui.initProgress(2))
    ui.seek(R.string.card_init_copy_order)
    ui.seek(R.string.card_init_verify_after_copy)
    ui.seek(R.string.card_init_no_storage)
    ui.click(R.string.card_init_reveal_phrase)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.SHOW_WORD }
    windowCapture.expectSensitive(true, "CARD_INIT/SHOW_WORD")
    UiSnapshots.capture(test,"14-backup-24-public")
    ui.seek(R.string.card_init_copy_phrase)
    val shown = IntArray(24)
    val secret = java.util.HashSet<String>()
    for (position in 0 until 24) {
        ui.await { !host.state.value.busy && stage(host) == CardInitStage.SHOW_WORD }
        shown[position] = host.cardInit.displayedWord(position)
        check(shown[position] in 0..2047)
        secret.add(words[shown[position]])
        assertNoWords(test, secret)
    }
    check(host.cardInit.displayedWord(24) == -1)
    ui.click(R.string.card_init_start_verification)
    var verificationKeys: android.graphics.Rect? = null
    fun enterWord(position: Int, index: Int) {
        ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.position == position }
        val keyNode = ui.seek(R.string.card_init_letter, "q")
        val keys = android.graphics.Rect().also { keyNode.getBoundsInScreen(it) }
        check(!keys.isEmpty) { "keyboard key bounds empty" }
        if (verificationKeys == null) {
            windowCapture.expectSensitive(true, "CARD_INIT/REENTER")
            ui.seek(R.string.card_init_verify_phrase)
            ui.seek(R.string.card_init_enter_in_order, 24)
            verificationKeys = keys
            UiSnapshots.capture(test, "card-verify-keyboard-public")
        }
        else check(verificationKeys == keys) { "verification keyboard moved between words" }
        assertNoWords(test, secret)
        typeWord(ui, words, index, position)
    }
    enterWord(0, shown[0])
    enterWord(1, shown[1])
    // Reviewing mid-verification via back confirmation shows the same words and returns to the first word.
    test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    ui.seek(R.string.card_init_review_original)
    windowCapture.expectSensitive(true, "CARD_INIT/REENTER_BACK_SHEET")
    ui.click(R.string.card_init_clear_and_review)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.SHOW_WORD }
    ui.seek(R.string.card_init_copy_phrase)
    for (index in 0 until 24) {
        check(host.cardInit.displayedWord(index) == shown[index]) { "a review must show the generated words" }
    }
    UiSnapshots.capture(test, "14b-backup-review-public")
    ui.click(R.string.card_init_retry_verification)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.position == 0 }
    check(host.cardInit.displayedWord(0) == -1)
    for (position in 0 until 23) enterWord(position, shown[position])
    // U5: wrong last word waits for explicit confirmation to reach the mismatch page, which offers review and restart.
    PublicUiGeneration.allowWrong = true
    try {
        enterWord(23, (shown[23] + 1) % 2048)
        ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.enteredWords == 24 }
        ui.click(R.string.card_init_continue_action)
        ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.notice != null }
    } finally { PublicUiGeneration.allowWrong = false }
    ui.seek(R.string.card_init_verification_failed)
    ui.seek(R.string.card_init_backup_mismatch)
    ui.seek(R.string.card_init_show_all)
    ui.seek(R.string.card_init_reenter)
    UiSnapshots.capture(test, "14c-backup-mismatch-public")
    ui.click(R.string.card_init_reenter)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.position == 0 }
    for (position in 0 until 24) enterWord(position, shown[position])
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.REENTER && host.state.value.cardInit?.enteredWords == 24 }
    ui.click(R.string.card_init_continue_action)
    java.util.Arrays.fill(shown, 0)
    secret.clear()
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.PASSPHRASE_CHOICE }
    windowCapture.expectSensitive(false, "CARD_INIT/PASSPHRASE_CHOICE")
    check(host.cardInit.displayedWord(0) == -1)
    ui.seek(R.string.common_back)
    ui.seek(R.string.card_init_passphrase_risk)
    ui.click(R.string.card_init_enable_passphrase)
    ui.await { stage(host) == CardInitStage.PASSPHRASE }
    windowCapture.expectSensitive(false, "CARD_INIT/PASSPHRASE_EDIT")
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, ui.quantity(R.plurals.card_init_characters, 0, 0)) != null }
    val passphrasePrompt = ui.onScreen(R.string.card_init_enter_passphrase)
    val passphraseCount = ui.onScreen(ui.quantity(R.plurals.card_init_characters, 0, 0))
    check(passphrasePrompt.bottom < passphraseCount.top) { "passphrase prompt must sit above the input" }
    UiSnapshots.capture(test, "14a-passphrase-entry")
    for (letter in "test") ui.click(R.string.card_init_key, letter.toString())
    ui.click(R.string.card_init_review_passphrase)
    ui.await { host.state.value.cardInit?.passphraseReviewing == true }
    windowCapture.expectSensitive(true, "CARD_INIT/PASSPHRASE_REVIEW_MASKED")
    ui.click(R.string.card_init_review_plaintext)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_hide_plaintext) != null }
    windowCapture.expectSensitive(true, "CARD_INIT/PASSPHRASE_REVIEW_REVEALED")
    ui.click(R.string.card_init_hide_plaintext)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_review_plaintext) != null }
    windowCapture.expectSensitive(true, "CARD_INIT/PASSPHRASE_REVIEW_MASKED_AGAIN")
    ui.click(R.string.card_init_edit_passphrase)
    ui.await { host.state.value.cardInit?.passphraseReviewing == false }
    windowCapture.expectSensitive(false, "CARD_INIT/PASSPHRASE_EDIT_AGAIN")
    ui.click(R.string.card_init_clear)
    ui.click(R.string.common_back)
    ui.await { stage(host) == CardInitStage.PASSPHRASE_CHOICE }
    windowCapture.expectSensitive(false, "CARD_INIT/PASSPHRASE_CHOICE_AFTER_EXIT")
    ui.click(R.string.card_init_no_passphrase)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.FINGERPRINT }
    ui.seek(R.string.card_init_record_fingerprint)
    ui.seek(R.string.common_back)
    ui.click(R.string.card_init_recorded)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.CONFIRM }
    if (UiSnapshots.enabled) {
        val field = host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = field.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
        val original = state.value
        try {
            test.runOnMainSync { state.value = original.copy(cardInit = original.cardInit!!.copy(
                stage = CardInitStage.STOPPED, outcome = org.oms.signer.bindings.CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP)) }
            ui.seek(R.string.card_init_pending_write)
            ui.seek(R.string.card_init_details)
            ui.click(R.string.card_init_details)
            ui.seek(R.string.card_init_details)
            ui.click(R.string.card_init_details)
            UiSnapshots.capture(test,"30-unknown-public-state-fixture")
        } finally { test.runOnMainSync { state.value = original } }
    }

    ui.seek(R.string.card_init_verify_before_write)
    ui.click(R.string.card_init_no_readback)
    ui.seek(CARD_INIT_RISK)
    ui.click(R.string.card_init_no_readback)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_init_details) == null)

    // Two clicks on the same node before recomposition: the second must not start anything.
    var accept: AccessibilityNodeInfo? = ui.seek(R.string.card_init_tap_write)
    while (accept != null && !accept.isClickable) accept = accept.parent
    val button = checkNotNull(accept)
    SystemClock.sleep(350)
    test.runOnMainSync {
        button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
    ui.await { stage(host) == CardInitStage.WRITE && host.state.value.cardInit?.waitingForTap == true }
    val tokenBefore = checkNotNull(host.state.value.cardInit).tapToken

    // The card now reports a different state; the duplicate callback must be closed unused.
    val changed = StatusOnlyChannel(seeded = 0, setup = 0)
    val duplicate = StatusOnlyChannel(seeded = 0, setup = 0)
    tap(test, ui, host, changed, duplicate)
    check(duplicate.instructions.isEmpty() && duplicate.closes == 1) { "duplicate tap reached the card" }
    for (ins in changed.instructions) check(ins == 0xa4 || ins == 0x3c) { "a PIN or write command was sent to a changed card" }
    check(changed.closes == 1)
    ui.await { stage(host) == CardInitStage.STOPPED }
    val late = StatusOnlyChannel(seeded = 0, setup = 0)
    test.runOnMainSync { host.cardInit.onChannel(late, tokenBefore) }
    check(late.instructions.isEmpty() && late.closes == 1) { "stale tap reached the card" }
    finish(test, ui, host, ui.string(R.string.help_startup_exit), "PASS: generated route pages; no mnemonic in display/reentry semantics; double click and duplicate tap single attempt; state change stops safely")
}

private fun checkBackupRoute(
    test: Instrumentation,
    ui: UiActions,
    host: SessionController,
    words: List<String>,
    windowCapture: WindowProtectionAssertions,
) {
    ui.click(R.string.card_init_import_backup)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.BACKUP_WORDS && host.state.value.cardInit?.wordCount == 12 }
    windowCapture.expectSensitive(true, "CARD_INIT/BACKUP_WORDS")
    ui.seek(R.string.card_init_phrase_length)
    val keys=ui.onScreen(R.string.card_init_letter, "q")
    ui.onScreen(R.string.card_init_words_12);ui.onScreen(R.string.card_init_words_24)
    UiSnapshots.capture(test,"backup-words-12")
    ui.click(R.string.card_init_words_24)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.wordCount == 24 }
    ui.seek(R.string.card_init_word_status, 24, ui.string(R.string.card_init_empty))
    check(ui.onScreen(R.string.card_init_letter, "q")==keys) { "backup 24-word grid moved the keyboard" }
    UiSnapshots.capture(test,"backup-words-24")
    ui.click(R.string.card_init_words_12)
    ui.await { !host.state.value.busy && host.state.value.cardInit?.wordCount == 12 }
    val vector = intArrayOf(75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788)
    for (position in 0 until 12) {
        ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == position }
        typeWord(ui, words, vector[position], position)
    }
    ui.await { !host.state.value.busy && host.state.value.cardInit?.enteredWords == 12 }
    ui.click(R.string.card_init_continue_action)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.PASSPHRASE_CHOICE }
    windowCapture.expectSensitive(false, "CARD_INIT/BACKUP_WORDS_EXIT")
    ui.seek(R.string.common_back)
    // Two different entries must return to the editor with the phrase kept, before any fingerprint appears.
    ui.seek(R.string.card_init_restore_without_passphrase)
    ui.seek(R.string.card_init_restore_with_passphrase)
    ui.seek(R.string.card_init_restored_passphrase)
    UiSnapshots.capture(test, "13b-restore-passphrase-choice")
    ui.click(R.string.card_init_enable_passphrase)
    ui.await { stage(host) == CardInitStage.PASSPHRASE }
    for (letter in "test") ui.click(R.string.card_init_key, letter.toString())
    ui.click(R.string.card_init_review_passphrase)
    ui.await { host.state.value.cardInit?.passphraseReviewing == true }
    windowCapture.expectSensitive(true, "CARD_INIT/RESTORE_PASSPHRASE_REVIEW")
    ui.seek(R.string.card_init_verify_characters)
    UiSnapshots.capture(test, "13c-restore-passphrase-review")
    ui.click(R.string.card_init_confirm_and_reenter)
    ui.await { stage(host) == CardInitStage.PASSPHRASE_REPEAT }
    ui.seek(R.string.card_init_repeat_passphrase)
    UiSnapshots.capture(test, "13d-restore-passphrase-repeat")
    for (letter in "tess") ui.click(R.string.card_init_key, letter.toString())
    ui.click(R.string.card_init_confirm_continue)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.PASSPHRASE }
    ui.seek(R.string.card_init_passphrase_mismatch)
    UiSnapshots.capture(test, "13e-restore-passphrase-mismatch")
    ui.click(R.string.common_back)
    ui.await { stage(host) == CardInitStage.PASSPHRASE_CHOICE }
    ui.click(R.string.card_init_no_passphrase)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.FINGERPRINT }
    ui.seek(R.string.card_init_fingerprint)
    ui.seek(R.string.card_init_verify_fingerprint)
    ui.seek("64D6B690")
    ui.seek(R.string.common_back)
    UiSnapshots.capture(test, "13a-verify-fingerprint")
    ui.click(R.string.card_init_matches)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.CONFIRM }
    ui.seek(R.string.card_init_confirm_write)
    ui.seek(R.string.card_init_no_readback)
    ui.click(R.string.card_init_tap_write)
    ui.await { stage(host) == CardInitStage.WRITE && host.state.value.cardInit?.waitingForTap == true }
    ui.click(R.string.card_init_cancel_tap)
    ui.await { host.state.value.cardInit?.waitingForTap == false }
    ui.seek(R.string.common_back)
    val summary = "PASS: backup route pages; A-014 fingerprint 64d6b690; tap cancel and visible back exit"
    test.sendStatus(1, Bundle().apply {
        putString("cardinit_checks", summary)
        putInt("pid", android.os.Process.myPid()); putString("ready", "cardinit")
    })
    writeSessionStatus(test, CARD_INIT_STATUS, summary)
    ui.click(R.string.common_back)
    SystemClock.sleep(15000)
    error("card init process survived visible back cancellation")
}

/** Secret display page under real platform interruption; the host checks process death and a cold restart. */
fun checkCardInitLifecycle(test: Instrumentation, operation: String) {
    val activity = openCardInit(test)
    val host = activity.session
    val ui = UiActions(test)
    ui.click(R.string.card_init_create_phrase)
    ui.await { stage(host) == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == false }
    ui.click(R.string.card_init_tap_entropy)
    ui.await { stage(host) == CardInitStage.CARD_ENTROPY && host.state.value.cardInit?.waitingForTap == true }
    tap(test, ui, host, StatusOnlyChannel(seeded = 0, setup = 1))
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.COPY_GUIDE }
    ui.click(R.string.card_init_reveal_phrase)
    ui.await { !host.state.value.busy && stage(host) == CardInitStage.SHOW_WORD }
    check(host.cardInit.displayedWord(0) >= 0)
    test.sendStatus(1, Bundle().apply {
        putInt("pid", android.os.Process.myPid()); putString("ready", "lifecycle")
        putString("lifecycle_case", "card init word display; operation=$operation")
    })
    when (operation) {
        "kill" -> Unit
        "recreate" -> test.runOnMainSync { activity.recreate() }
        "home" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        "shade" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        "recents" -> test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
        "screen-off" -> {
            val input=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand("input keyevent 223"))
            try { while(input.read()!=-1) Unit } finally { input.close() }
        }
        else -> error("unsupported card init lifecycle operation")
    }
    SystemClock.sleep(15000)
    error("card init lifecycle process survived expected shutdown")
}


/**
 * Home side of the initialization return: only a finished initialization shows the completion page,
 * and returning home leaves the add-wallet entry available.
 *
 * The session reports the finished flag over the handoff; that half and the controller state are covered
 * by `cardInitChecks`. A real session death ends the instrumentation session, so this check drives the
 * home controller directly instead of spanning two processes.
 */
internal fun checkCardInitFinishUi(test: Instrumentation): String {
    val home = startEntryHome(test)
    // The emulator has no NFC; the entry pages only need the card mode to look available.
    isolateCardUiNfc(test, home)
    val ui = UiActions(test)
    val host = home.session
    ui.seek(R.string.common_my_wallets)
    val message = ui.string(R.string.card_init_cleanup_complete)
    test.runOnMainSync { host.returnFromSession(org.oms.signer.bindings.CardModel.SATOCHIP_V0_12,
        initializationFinished = true) }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, message) != null }
    check(host.state.value.page == HostPage.HOME && host.state.value.cardInitFinished)
    check(host.state.value.wallet == null)
    ui.seek(R.string.card_init_home)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_wallet_saved_to_profiles) == null)
    UiSnapshots.capture(test, "card-init-complete-satochip")
    ui.click(R.string.card_init_home)
    ui.await { !host.state.value.cardInitFinished }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, message) == null }
    test.runOnMainSync { host.returnFromSession(org.oms.signer.bindings.CardModel.KEYCARD4, initializationFinished = true) }
    ui.seek(message)
    UiSnapshots.capture(test, "card-init-complete-keycard")
    ui.click(R.string.card_init_home)
    // A session that did not finish an initialization must not show the notice.
    test.runOnMainSync { host.returnFromSession(org.oms.signer.bindings.CardModel.SATOCHIP_V0_12,
        initializationFinished = false) }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, message) == null }
    test.runOnMainSync { host.backFromCardActions() }
    ui.click(R.string.common_add_wallet)
    ui.seek(R.string.common_choose_card)
    val separator = ui.string(R.string.common_separator)
    ui.seek("Satochip" + separator + "0.12 / 0.16" + separator + ui.string(R.string.common_satochip))
    ui.seek("Keycard" + separator + "4.0" + separator + ui.string(R.string.common_keycard))
    // Returning from CARD_FAMILY ends the :session process, which is verified cross-process by
    // check-initialization-return.py and check-session-handoff.py.
    return "PASS: completed initialization page, home return, and fresh card enrollment entry"
}
