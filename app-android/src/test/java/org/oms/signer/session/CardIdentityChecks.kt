package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SatochipIdentityStatus

private fun publicProfileForTest(account: org.oms.signer.bindings.CardInitAccount, record: CardIdentityRecord): WalletEnrollmentResult =
    WalletEnrollmentResult(org.oms.signer.bindings.PublicWalletAccount(
        account.network, AccountType.P2WPKH, account.path,
        fingerprintHex(account.masterFingerprint).uppercase(java.util.Locale.ROOT), account.accountXpub, null,
    ), WalletSignerBinding(record.keyHex, record.model))

private class StaleCardChannel : CardChannel {
    var calls = 0
    var closes = 0

    override fun transmit(apdu: ByteArray): ByteArray {
        calls++
        return byteArrayOf(0x90.toByte(), 0x00)
    }

    override fun isConnected(): Boolean = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

private const val V012_AUTHENTIKEY = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun v012Handshake(name: String): ByteArray {
    val vectors = java.io.File("../test-vectors/satochip/v012-identity-recovery.json").readText()
    val payload = Regex("\"$name\": \\{\\s*\"response_payload\": \"([0-9a-f]+)\"").find(vectors)!!.groupValues[1]
    return payload.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Seeded protocol 0.12 card that answers INIT_SECURE_CHANNEL from the recovery vectors, in order. */
private class V012HandshakeChannel(vararg names: String) : CardChannel {
    private val handshakes = ArrayDeque(names.map(::v012Handshake))
    val instructions = mutableListOf<Int>()
    val handshakeCount get() = instructions.count { it == 0x81 }

    override fun transmit(apdu: ByteArray): ByteArray {
        val instruction = apdu[1].toInt() and 0xff
        instructions += instruction
        return when (instruction) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0x00)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, 1, 1, 1, 0x90.toByte(), 0x00)
            0x81 -> handshakes.removeFirst() + byteArrayOf(0x90.toByte(), 0x00)
            else -> byteArrayOf(0x6d, 0x00)
        }
    }

    override fun isConnected() = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() = Unit
}

/** Recovers the synthetic 0.12 card without a PIN and accepts it, leaving the account choice open. */
private suspend fun SessionController.acceptUnregistered012() {
    beginSatochipSign()
    check(state.value.page == HostPage.CARD_FIRST_TAP && state.value.cardSession.waitingForTap)
    val channel = V012HandshakeChannel("first", "second_low_s")
    authorizeCardFirstUse(channel, state.value.cardSession.attemptToken)
    withTimeout(5000) { while (state.value.busy) delay(1) }
    check(channel.handshakeCount == 2 && 0x82 !in channel.instructions) { channel.instructions }
    check(state.value.cardSession.satochipIdentityStatus == SatochipIdentityStatus.UNREGISTERED_V0_12)
    check(state.value.cardSession.verifiedKey == V012_AUTHENTIKEY && state.value.cardSession.canAcceptRisk)
    acceptUnknownCardRisk()
    check(state.value.page == HostPage.ACCOUNT)
}

/** Same as [acceptUnregistered012], then selects the first account so a PIN may be entered. */
private suspend fun SessionController.unlockPinFor012() {
    acceptUnregistered012()
    applyAccountSelection(0u, AccountType.P2WPKH)
    check(state.value.page == HostPage.CARD_FIRST_TAP && state.value.cardSession.pinAllowed)
}

fun main() = runBlocking {
    org.oms.signer.i18n.installCardLanguage()
    val generator = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val generatorBytes = ByteArray(33) { index -> generator.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    check(authentikeyHex(generatorBytes) == generator)
    check(fingerprintHex(byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)) == "73c5da0a")

    val attempts = CardAttemptGate()
    val first = attempts.begin()
    check(attempts.accepts(first))
    attempts.invalidate()
    check(!attempts.accepts(first)) { "cancelled first-tap result must be stale" }
    val second = attempts.begin()
    check(second != first && attempts.accepts(second))
    attempts.begin()
    check(!attempts.accepts(second)) { "a newer identity attempt must reject late callbacks" }

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    checkCardToolsFamilyRouting(dispatcher)
    identifyEntryChecks(dispatcher)
    var exits = 0
    fun newHost() = SessionController(dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto()),
        keycardPendingReset = MemoryPendingReset())
    var controller = newHost()
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    controller.selectHomeNetwork(AppNetwork.BITCOIN)
    val cardV012 = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    controller.acceptUnregistered012()
    check(controller.state.value.wallet == null)
    check(controller.state.value.accountSelection?.types == cardV012) { "0.12 card account types and order" }
    check(!controller.submitCardPin("1234".toByteArray())) { "no PIN before the account is chosen" }
    controller.leaveAccountSelection()
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.accountSelection == null)
    controller.acceptUnregistered012()
    controller.applyAccountSelection(3u, AccountType.P2TR)
    check(controller.state.value.page == HostPage.ACCOUNT)
    controller.applyAccountSelection(3u, AccountType.P2WSH)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP)
    check(controller.state.value.cardSession.identityKey == null && controller.state.value.wallet == null)
    val submittedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(submittedPin))
    check(submittedPin.all { it == 0.toByte() })
    val staleToken = controller.state.value.cardSession.attemptToken
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.state.value.cardSession.identityKey == null)
    check(controller.state.value.cardSession.fingerprintPreview == null)
    check(controller.state.value.transaction.review == null && controller.state.value.transaction.signProgress == null)
    check(controller.state.value.transaction.signedPsbt == null && controller.state.value.accountExport == null)
    val staleChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(staleChannel, staleToken)
    check(staleChannel.calls == 0 && staleChannel.closes == 1) {
        "a late first-tap callback must close its channel without sending an APDU"
    }

    controller.unlockPinFor012()
    val rejectedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(rejectedPin))
    val rejectingChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(rejectingChannel, controller.state.value.cardSession.attemptToken)
    idle()
    check(rejectingChannel.calls == 2 && rejectingChannel.closes >= 1) {
        "first use must stop after SELECT and GET_STATUS when the status is malformed"
    }
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.identityKey == null)
    check(!controller.state.value.cardSession.waitingForTap)
    controller.dismissError()
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)

    // Probe-first Satochip entry fails closed on damaged registry and rejects premature PIN before probe confirmation.
    val satochipFile = MemoryRegistryFile()
    val satochipMac = TestCardIdentityCrypto()
    val satochipRegistry = CardIdentityRegistry(satochipFile, satochipMac)
    controller = SessionController(dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = satochipRegistry)
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    satochipFile.bytes = byteArrayOf(0, 1, 2)
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.KEYCARD_REGISTRY && controller.state.value.cardRegistry.error != null) {
        "damaged registry must fail closed before Satochip probe"
    }
    satochipRegistry.reset()
    controller.backFromKeycardRegistry()
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
    val prematureSatochipPin = "1234".toByteArray()
    check(!controller.submitCardPin(prematureSatochipPin) && prematureSatochipPin.all { it == 0.toByte() })
    controller.cancelCardIdentityFlow()

    controller.unlockPinFor012()
    val backgroundPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(backgroundPin))
    check(backgroundPin.all { it == 0.toByte() })
    val backgroundToken = controller.state.value.cardSession.attemptToken
    val pinRevisionBeforeBg = controller.state.value.cardSession.pinRevision
    controller.background()
    check(!controller.state.value.foreground && controller.state.value.page == HostPage.CARD_FIRST_TAP) {
        "Tier B background must keep CARD_FIRST_TAP card context alive without exiting"
    }
    check(exits == 0 && !controller.state.value.cardSession.waitingForTap && controller.state.value.cardSession.pinRevision > pinRevisionBeforeBg)
    controller.foreground()
    val lateBackgroundChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateBackgroundChannel, backgroundToken)
    check(lateBackgroundChannel.calls == 0 && lateBackgroundChannel.closes == 1) {
        "background must erase the staged PIN and reject the old card callback after foreground"
    }
    controller.endSession()

    withTimeout(5000) { while (exits != 1) delay(1) }
    val pendingReset = MemoryPendingReset()
    val signJournal = MemorySetupJournal()
    controller = SessionController(dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto(), signJournal),
        keycardSetupJournal = signJournal, keycardPendingReset = pendingReset)
    controller.enterCardActions(CardModel.KEYCARD4)
    pendingReset.write(ByteArray(33) { 2 })
    controller.beginKeycardSign()
    check(controller.state.value.error == HostError.KEYCARD_RESET_PENDING)
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    controller.dismissError()
    controller.beginKeycardReset()
    check(controller.state.value.page == HostPage.KEYCARD_MANAGE && controller.state.value.keycardResetIntent) {
        "pending reset must remain reachable for read-only verification"
    }
    controller.leaveKeycardManage()
    pendingReset.clear()
    controller.dismissError()
    pendingReset.failRead = true
    controller.beginKeycardSign()
    check(controller.state.value.error == HostError.KEYCARD_RESET_PENDING)
    pendingReset.failRead = false
    controller.dismissError()
    controller.beginKeycardSign()
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
    val prematurePin = "246810".toByteArray()
    check(!controller.submitCardPin(prematurePin) && prematurePin.all { it == 0.toByte() })
    val invalidSelect = StaleCardChannel()
    controller.authorizeCardFirstUse(invalidSelect, controller.state.value.cardSession.attemptToken)
    idle()
    check(invalidSelect.calls == 1 && invalidSelect.closes > 0)
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE && !controller.state.value.cardSession.waitingForTap)
    controller.dismissError()
    controller.confirmCardIdentity()
    check(controller.state.value.cardSession.keycardIdentityStatus == null && !controller.state.value.cardSession.pinAllowed)
    controller.cancelCardIdentityFlow()
    controller.beginKeycardSign()
    val cancelledKeycardTap = controller.state.value.cardSession.attemptToken
    controller.cancelCardIdentityFlow()
    val lateKeycardTap = StaleCardChannel()
    controller.authorizeCardFirstUse(lateKeycardTap, cancelledKeycardTap)
    check(lateKeycardTap.calls == 0 && lateKeycardTap.closes == 1)
    check(KeycardIdentityStatus.entries.map(::keycardIdentityMessage).distinct().size == KeycardIdentityStatus.entries.size)
    check(KeycardIdentityStatus.entries.map { it.name } == listOf("REGISTERED", "TEST_CERTIFICATE", "UNKNOWN_ISSUER", "MISMATCH")) {
        "SEC-08: OFFICIAL_CANDIDATE must not appear in Android identity statuses"
    }
    println("PASS: Keycard first tap rejects premature PIN, protocol failures and stale discovery")

    controller = newHost()
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    controller.unlockPinFor012()
    val endingPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(endingPin))
    check(endingPin.all { it == 0.toByte() })
    val endingToken = controller.state.value.cardSession.attemptToken
    controller.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }
    val lateEndChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateEndChannel, endingToken)
    check(lateEndChannel.calls == 0 && lateEndChannel.closes == 1) {
        "session end must reject a late first-tap callback before APDU transmission"
    }
    v012FirstUseFailClosedChecks(dispatcher)
    satochipFirstReadFailureReselectAccountChecks(dispatcher)
    accountSwitchCancelAndLateCallbackChecks(dispatcher)
    System.getenv("OMS_SATOCHIP_SIM_CLASSPATH")?.let {
        initializeAndEnroll(it, CardModel.SATOCHIP_V0_16, dispatcher)
        oneTapSavedProfileChecks(it, CardModel.SATOCHIP_V0_16, dispatcher)
        identityAccountRace(it, dispatcher)
        signingSessionPin(it, dispatcher)
    }
    System.getenv("OMS_SATOCHIP_SIM_V012_CLASSPATH")?.let {
        initializeAndEnroll(it, CardModel.SATOCHIP_V0_12, dispatcher)
        oneTapSavedProfileChecks(it, CardModel.SATOCHIP_V0_12, dispatcher)
    }
    println("PASS: session first-tap entry, malformed-status rejection before PIN, cancel/background/end PIN wiping, and late callback rejection")
}

private suspend fun initializeAndEnroll(classpath: String, model: CardModel, dispatcher: CoroutineDispatcher) {
    val applet = if (model == CardModel.SATOCHIP_V0_12) "org.satochip.applet.CardEdge" else "org.satochip.applet.Satochip"
    CardInitSimulator(classpath, applet).use { simulator ->
        val words = java.io.File("src/main/assets/bip39-english.txt").readLines()
        val registry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        var exited = false
        val controller = SessionController(dispatcher, { exited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun idle() = withTimeout(10000) { while (controller.state.value.busy) delay(1) }

        controller.selectHomeNetwork(AppNetwork.BITCOIN)
        controller.configureEnrollment(enroll = true, policy = null)
        controller.beginCardSign()
        controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardSession.attemptToken)
        idle()
        check(controller.state.value.cardSession.blankGuide?.model == model)
        controller.startInitFromBlankCard(words)
        val flow = controller.cardInit
        flow.waitForTap()
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle()
        flow.submitPin("123456".toByteArray())
        flow.submitPin("123456".toByteArray())
        idle()
        flow.acceptRisk()
        idle()
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle()
        check(flow.current.stage == CardInitStage.SOURCE) { flow.current.stage }
        flow.chooseBackup()
        idle()
        check(flow.current.stage == CardInitStage.BACKUP_WORDS)
        repeat(11) {
            flow.selectWord(0, flow.current.inputRevision)
            idle()
        }
        flow.selectWord(3, flow.current.inputRevision)
        idle()
        flow.confirmBackupWords()
        idle()
        flow.skipPassphrase()
        idle()
        check(flow.current.stage == CardInitStage.FINGERPRINT)
        val readback = checkNotNull(flow.current.account)
        flow.confirmFingerprint()
        idle()
        if (flow.current.stage == CardInitStage.PIN) {
            flow.submitPin("123456".toByteArray())
            idle()
        }
        if (flow.current.stage == CardInitStage.CONFIRM) {
            flow.acceptRisk()
            idle()
        }
        check(flow.current.stage == CardInitStage.WRITE) { flow.current.stage }
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle()
        check(registry.readAll().single().let { it.model == model && it.source == CardIdentityRecordSource.NFC_SETUP } &&
            controller.takeEnrollmentResult() == null)
        withTimeout(10000) { while (!exited) delay(1) }
        check(controller.takeEnrollmentResult() == null)
        val result = publicProfileForTest(readback, registry.readAll().single())
        check(result.validate(AppNetwork.BITCOIN))
        check(result.account.accountXpub == readback.accountXpub && result.account.accountType == AccountType.P2WPKH)
        check(result.binding.cardModel == model)
        check(registry.readAll().single().model == model)

        val binding = result.binding
        fun decode(hex: String) = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        val selected = result
        var profileExited = false
        val profileHost = SessionController(dispatcher, { profileExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun profileIdle() = withTimeout(10000) { while (profileHost.state.value.busy) delay(1) }
        profileHost.selectHomeNetwork(AppNetwork.BITCOIN)
        profileHost.configureSelectedProfile(selected)
        profileHost.openSavedCardProfile()
        profileIdle()
        check(profileHost.state.value.page == HostPage.PSBT_SCAN && profileHost.state.value.savedProfile &&
            profileHost.state.value.wallet != null && !profileHost.state.value.cardSession.sessionPin) { profileHost.state.value }
        check(profileHost.state.value.wallet?.path == result.account.derivationPath)
        profileHost.endSession()
        withTimeout(10000) { while (!profileExited) delay(1) }

        // A saved profile whose identity key is not in the on-device registry fails closed before opening.
        val otherKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        check(!otherKey.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true))
        var missingExited = false
        val missingHost = SessionController(dispatcher, { missingExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        missingHost.selectHomeNetwork(AppNetwork.BITCOIN)
        missingHost.configureSelectedProfile(selected.copy(binding = binding.copy(cardIdentityPublicKeyHex = otherKey)))
        missingHost.openSavedCardProfile()
        withTimeout(10000) { while (missingHost.state.value.busy) delay(1) }
        check(missingHost.state.value.error == HostError.INVALID_CARD_IDENTITY &&
            missingHost.state.value.page == HostPage.HOME) { missingHost.state.value }
        missingHost.endSession()
        withTimeout(10000) { while (!missingExited) delay(1) }

        registry.addFirstUseConfirmed(model, decode(otherKey))
        var wrongExited = false
        val wrongHost = SessionController(dispatcher, { wrongExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        wrongHost.selectHomeNetwork(AppNetwork.BITCOIN)
        wrongHost.configureSelectedProfile(selected.copy(binding = binding.copy(cardIdentityPublicKeyHex = otherKey)))
        wrongHost.openSavedCardProfile()
        withTimeout(10000) { while (wrongHost.state.value.busy) delay(1) }
        check(wrongHost.state.value.page == HostPage.PSBT_SCAN && wrongHost.state.value.savedProfile &&
            !wrongHost.state.value.cardSession.sessionPin)
        wrongHost.endSession()
        withTimeout(10000) { while (!wrongExited) delay(1) }
        if (model == CardModel.SATOCHIP_V0_12) v012SimulatorFirstUseChecks(simulator, readback.accountXpub, dispatcher)
        println("PASS: $model blank-card initialization, account readback, cleanup then zero-tap profile open")
    }
}

/** Writes the public review fixture seed so the fixture PSBT belongs to the card wallet. */
private fun importReviewFixture(simulator: CardInitSimulator) {
    fun pin(): org.oms.signer.bindings.PendingCardPin {
        val bytes = "123456".toByteArray()
        return try { org.oms.signer.bindings.PendingCardPin.newForModel(bytes, CardModel.SATOCHIP_V0_16) } finally { bytes.fill(0) }
    }
    fun tap() = org.oms.signer.bindings.CardChannelAdapter(simulator.tap())
    val setup = org.oms.signer.bindings.CardSetupSession.newForModel(pin(), pin(),
        org.oms.signer.bindings.CardInitPinKind.NEW, CardModel.SATOCHIP_V0_16)
    setup.confirmRisk(true)
    check(setup.connect(tap()) == org.oms.signer.bindings.CardInitStep.AWAITING_IDENTITY)
    setup.verifyIdentity()
    setup.finishSetupForImport()
    val entry = org.oms.signer.bindings.CardInitBackupEntry()
    val words = java.io.DataInputStream(java.io.File("build/generated/binding-fixtures/review-words.bin").inputStream())
    try { repeat(12) { entry.pushWord(words.readUnsignedShort().toUShort()) } } finally { words.close() }
    entry.finishWords()
    val material = entry.chooseEmptyPassphrase(AppNetwork.SIGNET, 0u)
    val session = material.beginWithSetup(setup)
    var step = session.connect(tap())
    if (step == org.oms.signer.bindings.CardInitStep.AWAITING_IDENTITY) step = session.verifyIdentity()
    if (step == org.oms.signer.bindings.CardInitStep.AWAITING_RISK_CONFIRMATION) session.confirmRisk(true)
    check(session.writeAndVerify() == org.oms.signer.bindings.CardInitStep.COMPLETED)
    session.close(); material.close(); entry.close(); setup.close()
}

/** Opens an unregistered or registered Satochip wallet through the SEC-02 zero-PIN probe flow. */
private suspend fun openSatochipWallet(
    controller: SessionController,
    simulator: CardInitSimulator,
    registered: Boolean,
    account: UInt = 0u,
    type: AccountType = AccountType.P2WPKH,
    model: CardModel = CardModel.SATOCHIP_V0_16,
) {
    suspend fun idle() = withTimeout(10000) { while (controller.state.value.busy) delay(1) }
    val other = if (model == CardModel.SATOCHIP_V0_12) CardModel.SATOCHIP_V0_16 else CardModel.SATOCHIP_V0_12
    controller.enterCardActions(other) // deliberately wrong model before probe
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
    controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardSession.attemptToken); idle()
    check(controller.selectedCardModel == model)
    val expectedStatus = when {
        registered -> SatochipIdentityStatus.REGISTERED
        model == CardModel.SATOCHIP_V0_12 -> SatochipIdentityStatus.UNREGISTERED_V0_12
        else -> SatochipIdentityStatus.UNREGISTERED_V0_16
    }
    check(controller.state.value.cardSession.satochipIdentityStatus == expectedStatus)
    if (registered) {
        check(controller.state.value.cardSession.matchedRecord != null && !controller.state.value.cardSession.canAcceptRisk)
        check(controller.state.value.page == HostPage.ACCOUNT)
    } else {
        check(controller.state.value.cardSession.canAcceptRisk && !controller.state.value.cardSession.verifiedKey.isNullOrBlank())
        controller.acceptUnknownCardRisk()
    }
    check(controller.state.value.page == HostPage.ACCOUNT &&
        controller.state.value.accountSelection?.types == listOfNotNull(
            AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH,
            AccountType.P2TR.takeIf { model == CardModel.SATOCHIP_V0_16 }, AccountType.P2WSH))
    controller.applyAccountSelection(account, type)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.pinAllowed)
    check(controller.submitCardPin("123456".toByteArray()))
    controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardSession.attemptToken); idle()
    check(controller.state.value.page == HostPage.CARD_FINGERPRINT)
}

/** Real 0.12 Applet, not in the registry: identity first, then PIN; a card swapped in later never gets the PIN. */
private suspend fun v012SimulatorFirstUseChecks(simulator: CardInitSimulator, accountXpub: String, dispatcher: CoroutineDispatcher) {
    fun host(onExit: () -> Unit) = SessionController(dispatcher, onExit,
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto()),
        keycardPendingReset = MemoryPendingReset()).apply { selectHomeNetwork(AppNetwork.BITCOIN) }

    var exited = false
    val controller = host { exited = true }
    openSatochipWallet(controller, simulator, registered = false, model = CardModel.SATOCHIP_V0_12)
    check(controller.state.value.cardSession.walletReference?.let {
        it.unknownIdentity && it.xpub == accountXpub && it.firstReceiveAddress?.startsWith("bc1") == true
    } == true) { controller.state.value }
    controller.endSession()
    withTimeout(10000) { while (!exited) delay(1) }

    val swapped = host {}
    swapped.enterCardActions(CardModel.SATOCHIP_V0_12)
    swapped.unlockPinFor012()
    check(swapped.submitCardPin("123456".toByteArray()))
    var pinCommands = 0
    val realCard = simulator.tap()
    swapped.authorizeCardFirstUse(object : CardChannel by realCard {
        override fun transmit(apdu: ByteArray): ByteArray {
            if ((apdu[1].toInt() and 0xff) == 0x82) pinCommands++
            return realCard.transmit(apdu)
        }
    }, swapped.state.value.cardSession.attemptToken)
    withTimeout(10000) { while (swapped.state.value.busy) delay(1) }
    check(pinCommands == 0 && swapped.state.value.error != null && swapped.state.value.wallet == null) { swapped.state.value }
    println("PASS: unregistered 0.12 Applet identity recovery, account readback and swapped-card refusal")
}

private fun readSimulator016Identity(simulator: CardInitSimulator): ByteArray {
    val probe = org.oms.signer.bindings.CardChannelAdapter(simulator.tap()).use {
        SatochipIdentityProbe.probeAgainstRegistry(it, null, emptyList())
    }
    return try {
        checkNotNull(probe.identityPublicKey())
    } finally {
        probe.cancel()
        probe.close()
    }
}

/** The signing entry also takes the session PIN state from Rust after a failed tap. */
private suspend fun signingSessionPin(classpath: String, dispatcher: CoroutineDispatcher) {
    CardInitSimulator(classpath).use { simulator ->
        importReviewFixture(simulator)
        val regFile = MemoryRegistryFile()
        val registry = CardIdentityRegistry(regFile, TestCardIdentityCrypto())
        var exits = 0
        suspend fun idle(c: SessionController) = withTimeout(10000) { while (c.state.value.busy) delay(1) }

        // 1. Unregistered v0.16: zero-PIN probe extracts Authentikey, session PIN is NOT retained, single primary button continues.
        val unreg = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
        unreg.selectHomeNetwork(AppNetwork.SIGNET)
        openSatochipWallet(unreg, simulator, registered = false)
        check(!unreg.state.value.cardSession.canRegisterOnFingerprint &&
            unreg.state.value.cardSession.walletReference?.let {
                it.unknownIdentity && it.path == "m/84h/1h/0h" && it.xpub.isNotBlank() && it.firstReceiveAddress != null
            } == true)
        unreg.confirmCardWalletFingerprint()
        check(unreg.state.value.cardSession.walletReference == null)
        check(!unreg.state.value.cardSession.sessionPin) { "unknown session must not retain PIN" }
        unreg.endSession()

        val enrollment = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
        enrollment.selectHomeNetwork(AppNetwork.BITCOIN)
        enrollment.configureEnrollment(enroll = true, policy = null)
        openSatochipWallet(enrollment, simulator, registered = false)
        val reference = checkNotNull(enrollment.state.value.cardSession.walletReference)
        check(reference.firstReceiveAddress?.startsWith("bc1") == true)
        val beforeEnrollment = exits
        enrollment.confirmCardWalletFingerprint()
        withTimeout(10000) { while (exits == beforeEnrollment) delay(1) }
        val result = checkNotNull(enrollment.takeEnrollmentResult())
        check(result.validate(AppNetwork.BITCOIN) && result.account.accountXpub == reference.xpub)
        check(result.binding.cardModel == CardModel.SATOCHIP_V0_16)

        // 2. Registered v0.16 (SEC-05 Option A): neutral path + xpub shown without firstReceiveAddress; setup does not keep PIN.
        val idKey = readSimulator016Identity(simulator)
        registry.addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, idKey)
        val controller = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
        controller.selectHomeNetwork(AppNetwork.SIGNET)
        openSatochipWallet(controller, simulator, registered = true)
        check(!controller.state.value.cardSession.canRegisterOnFingerprint &&
            controller.state.value.cardSession.walletReference?.let {
                !it.unknownIdentity && it.path == "m/84h/1h/0h" && it.xpub.isNotBlank() && it.firstReceiveAddress == null
            } == true)
        controller.confirmCardWalletFingerprint()
        check(controller.state.value.cardSession.walletReference == null && !controller.state.value.cardSession.sessionPin)
        val wallet = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            .get(controller) as org.oms.signer.bindings.WalletSession
        check(!wallet.hasCardSessionPin())
        val psbt = java.io.File("build/generated/binding-fixtures/review.psbt").readBytes()
        controller.showPsbtScanner(); controller.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(controller)
        val review = checkNotNull(controller.state.value.transaction.review) { "fixture PSBT must belong to the card wallet" }
        controller.confirmAndSign(review.sessionId, review.transactionId); idle(controller)
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && !controller.state.value.cardSession.sessionPin &&
            !controller.state.value.cardSession.waitingForTap)

        // Cancel authorization before any signature returns cleanly to REVIEW.
        controller.cancelCardIdentityFlow(); idle(controller)
        check(controller.state.value.page == HostPage.REVIEW && !controller.state.value.transaction.reviewConfirmed)
        controller.confirmAndSign(review.sessionId, review.transactionId); idle(controller)
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && !controller.state.value.cardSession.sessionPin)

        // Failed channel before PIN verification leaves no session PIN.
        check(controller.submitCardPin("123456".toByteArray()))
        val malformed = StaleCardChannel()
        controller.authorizeCardIdentity(malformed, controller.state.value.cardSession.attemptToken); idle(controller)
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE &&
            controller.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(!wallet.hasCardSessionPin() && !controller.state.value.cardSession.sessionPin) {
            "a rejected card status during signing clears the session PIN in Rust and in the UI"
        }
        println("PASS: signing tap rejected; Rust and UI both clear session PIN")

        // Disconnect after PIN verification keeps tx-scoped resume PIN; resume finishes and burns PIN on Export.
        controller.dismissError()
        check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap()), controller.state.value.cardSession.attemptToken); idle(controller)
        check(controller.state.value.page == HostPage.INTERRUPTED && wallet.hasCardSessionPin() &&
            controller.state.value.cardSession.sessionPin) {
            "an interruption after Step 2 PIN keeps the transaction-scoped resume PIN"
        }
        controller.resumeSigning(review.sessionId, review.transactionId); idle(controller)
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && controller.state.value.cardSession.sessionPin &&
            controller.state.value.cardSession.waitingForTap)

        val dropped = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray = throw org.oms.signer.bindings.CardChannelException.Disconnected()
            override fun isConnected() = false
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        controller.authorizeCardIdentity(dropped, controller.state.value.cardSession.attemptToken); idle(controller)
        check(controller.state.value.error == HostError.CARD_CHANNEL_FAILED &&
            controller.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(wallet.hasCardSessionPin() && controller.state.value.cardSession.sessionPin) {
            "a dropped resume tap keeps the tx-scoped session PIN in Rust and in the UI"
        }
        controller.dismissError(); controller.waitForCardWithSessionPin()
        controller.authorizeCardIdentity(simulator.tap(), controller.state.value.cardSession.attemptToken); idle(controller)
        check(controller.state.value.page == HostPage.SIGNED_QR && !controller.state.value.cardSession.sessionPin &&
            !wallet.hasCardSessionPin() &&
            controller.state.value.transaction.signProgress?.let { it.completed == it.total } == true)
        println("PASS: single-tx resume completes the fixture and burns the session PIN on Export")
        controller.endSession()
        withTimeout(10000) { while (exits == 0) delay(1) }

        // 3. Verify-other-card for Satochip via shared unified registry screens.
        val verifyRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        verifyRegistry.addSatochipConfirmed(CardModel.SATOCHIP_V0_16, idKey, CardIdentityRecordSource.NFC_SETUP, "主签名卡")
        val verifyHost = SessionController(dispatcher, {}, keycardRegistry = verifyRegistry)
        verifyHost.enterCardActions(CardModel.SATOCHIP_V0_12)
        verifyHost.showKeycardRegistry()
        check(verifyHost.state.value.page == HostPage.KEYCARD_REGISTRY &&
            verifyHost.state.value.cardRegistry.records.single().model == CardModel.SATOCHIP_V0_16)
        verifyHost.beginKeycardVerify()
        check(verifyHost.state.value.page == HostPage.CARD_FIRST_TAP && verifyHost.state.value.cardSession.verifyOnly)
        verifyHost.authorizeCardFirstUse(simulator.tap(), verifyHost.state.value.cardSession.attemptToken); idle(verifyHost)
        check(verifyHost.state.value.cardSession.satochipIdentityStatus == SatochipIdentityStatus.REGISTERED &&
            verifyHost.state.value.cardSession.matchedRecord?.label == "主签名卡" && !verifyHost.state.value.cardSession.canAcceptRisk)
        verifyHost.cancelCardIdentityFlow()

        // 4. Real simulator CARD_REAUTHORIZE -> reselectCardAccount -> CARD_FINGERPRINT without reflection.
        val reselectHost = SessionController(dispatcher, {}, keycardRegistry = registry)
        reselectHost.selectHomeNetwork(AppNetwork.SIGNET)
        reselectHost.enterCardActions(CardModel.SATOCHIP_V0_12)
        reselectHost.beginSatochipSign()
        reselectHost.authorizeCardFirstUse(simulator.tap(), reselectHost.state.value.cardSession.attemptToken)
        idle(reselectHost)
        reselectHost.applyAccountSelection(0u, AccountType.P2WPKH)
        check(reselectHost.submitCardPin("123456".toByteArray()))
        reselectHost.authorizeCardFirstUse(disconnectAfterPinChannel(simulator.tap()), reselectHost.state.value.cardSession.attemptToken)
        idle(reselectHost)
        check(reselectHost.state.value.page == HostPage.CARD_REAUTHORIZE &&
            reselectHost.state.value.wallet == null &&
            org.oms.signer.ui.canReselectCardAccount(reselectHost.state.value, CardModel.SATOCHIP_V0_16, firstUse = false)) {
            reselectHost.state.value
        }
        reselectHost.dismissError()
        reselectHost.reselectCardAccount()
        check(reselectHost.state.value.page == HostPage.ACCOUNT &&
            reselectHost.state.value.accountSelection?.returnPage == HostPage.CARD_REAUTHORIZE)
        reselectHost.applyAccountSelection(1u, AccountType.P2WPKH)
        check(reselectHost.state.value.page == HostPage.CARD_REAUTHORIZE && reselectHost.state.value.accountSelection == null)
        check(reselectHost.submitCardPin("123456".toByteArray()))
        reselectHost.authorizeCardIdentity(simulator.tap(), reselectHost.state.value.cardSession.attemptToken)
        idle(reselectHost)
        check(reselectHost.state.value.page == HostPage.CARD_FINGERPRINT &&
            reselectHost.state.value.cardSession.targetAccount == 1u &&
            reselectHost.state.value.cardSession.walletReference?.path == "m/84h/1h/1h") {
            reselectHost.state.value
        }
        reselectHost.endSession()
    }
}

private suspend fun identityAccountRace(classpath: String, dispatcher: CoroutineDispatcher) {
    CardInitSimulator(classpath).use { simulator ->
        importReviewFixture(simulator)

        val raceRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto()).apply {
            addSatochipConfirmed(CardModel.SATOCHIP_V0_16, readSimulator016Identity(simulator), CardIdentityRecordSource.FIRST_USE_CONFIRMED)
        }
        var raceExits = 0
        var restartNotices = 0
        val controller = SessionController(dispatcher, { raceExits++ },
            onAccountRestartRequired = { restartNotices++ }, keycardRegistry = raceRegistry)
        openSatochipWallet(controller, simulator, registered = true)
        controller.confirmCardWalletFingerprint()
        check(controller.state.value.wallet!!.account == 0u)
        val walletField = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
        val wallet = walletField.get(controller) as org.oms.signer.bindings.WalletSession
        controller.showAccountSettings(); controller.changeAccount(1u)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && !controller.state.value.cardSession.sessionPin)
        check(controller.submitCardPin("123456".toByteArray()))
        val earlyEntered = java.util.concurrent.CountDownLatch(1)
        val earlyRelease = java.util.concurrent.CountDownLatch(1)
        val earlyDone = java.util.concurrent.CountDownLatch(1)
        val delegate = simulator.tap()
        val blocked = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                earlyEntered.countDown()
                try {
                    check(earlyRelease.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    return delegate.transmit(apdu)
                } finally { earlyDone.countDown() }
            }
            override fun isConnected() = delegate.isConnected()
            override fun setTimeout(timeoutMs: UInt) = delegate.setTimeout(timeoutMs)
            override fun close() = delegate.close()
        }
        controller.authorizeCardIdentity(blocked, controller.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (earlyEntered.count > 0) delay(1) }
        controller.cancelCardIdentityFlow()
        check(controller.state.value.busy)
        earlyRelease.countDown()
        withTimeout(10000) { while (earlyDone.count > 0) delay(1) }
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.ACCOUNT && restartNotices == 0 && raceExits == 0)
        check(wallet.snapshot().account == 0u && controller.state.value.wallet!!.account == 0u)
        println("OBSERVED: cancelled during first authorization APDU; Rust account=0, UI account=0")
        controller.changeAccount(1u)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(controller.submitCardPin("123456".toByteArray()))
        val malformed = StaleCardChannel()
        controller.authorizeCardIdentity(malformed, controller.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
        check(!controller.state.value.cardSession.sessionPin && !wallet.hasCardSessionPin())
        check(malformed.calls == 2 && malformed.closes >= 1)
        println("PASS: entered PIN and rejected card status; Rust and UI both clear session PIN")
        controller.dismissError()
        check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardIdentity(simulator.tap(), controller.state.value.cardSession.attemptToken)
        kotlinx.coroutines.yield()
        val changed = java.util.concurrent.CountDownLatch(1)
        val monitor = Thread {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                if (wallet.snapshot().account == 1u) { changed.countDown(); return@Thread }
                Thread.yield()
            }
        }
        monitor.start()
        check(changed.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "account change did not commit" }
        check(controller.state.value.wallet!!.account == 0u && controller.state.value.busy)
        controller.cancelCardIdentityFlow()
        check(controller.state.value.busy)
        withTimeout(10000) { while (raceExits == 0) delay(1) }
        check(raceExits == 1 && restartNotices == 1)
        check(controller.state.value.page == HostPage.ENDED && controller.state.value.wallet == null)
        check(runCatching { wallet.snapshot() }.isFailure)
        println("PASS: cancelled after commit; session ended and restart notice requested")

        var backgroundExits = 0
        val background = SessionController(dispatcher, { backgroundExits++ }, keycardRegistry = raceRegistry)
        openSatochipWallet(background, simulator, registered = true)
        background.confirmCardWalletFingerprint(); background.showAccountSettings(); background.changeAccount(1u)
        withTimeout(10000) { while (background.state.value.busy) delay(1) }
        check(background.submitCardPin("123456".toByteArray()))
        val started = java.util.concurrent.CountDownLatch(1)
        val unblock = java.util.concurrent.CountDownLatch(1)
        val blockedDelegate = simulator.tap()
        val backgroundChannel = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                started.countDown()
                check(unblock.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return blockedDelegate.transmit(apdu)
            }
            override fun isConnected() = blockedDelegate.isConnected()
            override fun setTimeout(timeoutMs: UInt) = blockedDelegate.setTimeout(timeoutMs)
            override fun close() = blockedDelegate.close()
        }
        background.authorizeCardIdentity(backgroundChannel, background.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (started.count > 0) delay(1) }
        val backgroundWallet = walletField.get(background) as org.oms.signer.bindings.WalletSession
        // Tier B background while cancelling a blocked tap wipes the PIN context without ending the wallet session.
        background.cancelCardIdentityFlow(); background.background()
        check(background.state.value.page == HostPage.WALLET && backgroundExits == 0 &&
            !background.state.value.cardSession.sessionPin && !background.state.value.cardSession.waitingForTap &&
            !background.state.value.busy)
        unblock.countDown()
        withTimeout(10000) { while (background.state.value.page != HostPage.ACCOUNT) delay(1) }
        delay(50)
        check(backgroundExits == 0 && background.state.value.page == HostPage.ACCOUNT &&
            background.state.value.wallet?.account == 0u && !background.state.value.cardSession.sessionPin &&
            !background.state.value.busy && backgroundWallet.snapshot().account == 0u &&
            !backgroundWallet.hasCardSessionPin())
        background.endSession()
        withTimeout(10000) { while (backgroundExits == 0) delay(1) }
        check(backgroundExits == 1 && background.state.value.page == HostPage.ENDED)

        // The UI session PIN flag follows Rust's answer after a failed tap, not the error type.
        var pinExits = 0
        val pinFlow = SessionController(dispatcher, { pinExits++ }, keycardRegistry = raceRegistry)
        openSatochipWallet(pinFlow, simulator, registered = true)
        pinFlow.confirmCardWalletFingerprint()
        val pinWallet = walletField.get(pinFlow) as org.oms.signer.bindings.WalletSession
        pinFlow.showAccountSettings(); pinFlow.changeAccount(1u)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        check(pinFlow.state.value.page == HostPage.CARD_REAUTHORIZE && !pinFlow.state.value.cardSession.sessionPin)
        check(pinFlow.submitCardPin("123456".toByteArray()))
        pinFlow.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap(), disconnectAt = 6), pinFlow.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        check(pinFlow.state.value.error == HostError.CARD_CHANNEL_FAILED)
        check(pinWallet.hasCardSessionPin() && pinFlow.state.value.cardSession.sessionPin) {
            "a disconnect after account tap PIN verification keeps the PIN for retry"
        }
        pinFlow.dismissError(); pinFlow.waitForCardWithSessionPin()
        val dropped = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray = throw org.oms.signer.bindings.CardChannelException.Disconnected()
            override fun isConnected() = false
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        pinFlow.authorizeCardIdentity(dropped, pinFlow.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        check(pinFlow.state.value.error == HostError.CARD_CHANNEL_FAILED)
        check(pinWallet.hasCardSessionPin() && pinFlow.state.value.cardSession.sessionPin) {
            "a dropped tap keeps the session PIN in Rust and in the UI"
        }
        println("PASS: dropped tap; Rust and UI both keep session PIN")

        pinFlow.dismissError(); pinFlow.waitForCardWithSessionPin()
        check(pinFlow.state.value.cardSession.waitingForTap)
        pinWallet.endSession()
        val endedTap = simulator.tap()
        pinFlow.authorizeCardIdentity(endedTap, pinFlow.state.value.cardSession.attemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        // The removed Kotlin mirror kept the flag on SessionEnded; Rust now answers "no PIN".
        check(pinFlow.state.value.error == HostError.SESSION_ENDED && !pinFlow.state.value.cardSession.sessionPin)
        check(runCatching { pinWallet.hasCardSessionPin() }.exceptionOrNull() is org.oms.signer.bindings.SessionException.SessionEnded)
        pinFlow.endSession()
        withTimeout(10000) { while (pinExits == 0) delay(1) }
        val ended = pinFlow.state.value
        check(ended.page == HostPage.ENDED && ended.error == null && !ended.cardSession.sessionPin &&
            ended.wallet == null && ended.cardSession.identityKey == null) { "session end resets the whole card UI" }
        println("PASS: SessionEnded clears the UI session PIN; ending the session resets the card UI")
    }
}

/** Cross-family auto-detection, blank-card init routing, fallback & 0.12 probe checks (SEC-02). */
private suspend fun identifyEntryChecks(dispatcher: CoroutineDispatcher) {
    suspend fun idle(controller: SessionController) = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    val words = java.io.File("src/main/assets/bip39-english.txt").readLines()
    val controller = SessionController(dispatcher, {}, secretsAllowed = false)
    controller.finishStartupRiskSave(true)
    controller.showCardTools()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    controller.beginCardAction(CardEntryAction.SIGN, emptyList())
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.consumePendingSessionLaunch() == CardEntryAction.SIGN)
    check(controller.consumePendingSessionLaunch() == null)

    // Cross-family signing probe on a blank Satochip 0.12 -> routes to blank-card guide and directly into CARD_INIT.
    val regFile = MemoryRegistryFile()
    val reg = CardIdentityRegistry(regFile, TestCardIdentityCrypto())
    val blankSatoHost = SessionController(dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    blankSatoHost.configureEnrollment(enroll = true, policy = null)
    blankSatoHost.showEnrollmentCardFamilies()
    check(blankSatoHost.state.value.page == HostPage.CARD_FAMILY &&
        !blankSatoHost.state.value.cardSession.waitingForTap)
    blankSatoHost.selectEnrollmentCardFamily(CardFamily.KEYCARD)
    val wrongFamilyTap = blankSatoHost.state.value.cardSession.attemptToken
    blankSatoHost.authorizeCardFirstUse(SatochipSelectChannel(byteArrayOf(0x6a, 0x82.toByte())), wrongFamilyTap)
    idle(blankSatoHost)
    check(blankSatoHost.state.value.cardSession.probeFailed)
    blankSatoHost.showCardVersionFallback()
    check(blankSatoHost.state.value.page == HostPage.CARD_VERSION)
    blankSatoHost.chooseCardVersion(CardModel.SATOCHIP_V0_16)
    check(blankSatoHost.state.value.page == HostPage.CARD_VERSION)
    blankSatoHost.leaveCardVersions()
    check(blankSatoHost.state.value.page == HostPage.CARD_FIRST_TAP)
    blankSatoHost.retryCardProbeTap()
    check(blankSatoHost.state.value.cardSession.selectedFamily == CardFamily.KEYCARD)
    blankSatoHost.cancelCardIdentityFlow()
    check(blankSatoHost.state.value.page == HostPage.CARD_FAMILY &&
        blankSatoHost.state.value.cardSession.selectedFamily == null)
    blankSatoHost.selectEnrollmentCardFamily(CardFamily.SATOCHIP)
    check(blankSatoHost.state.value.page == HostPage.CARD_FIRST_TAP &&
        blankSatoHost.state.value.cardSession.autoDetect && blankSatoHost.state.value.cardSession.waitingForTap)
    fun blankSatochip012Channel() = object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray = when (apdu[1].toInt() and 0xff) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0x00)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, 0, 0, 1, 0x90.toByte(), 0x00)
            else -> byteArrayOf(0x6d, 0x00)
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    blankSatoHost.authorizeCardFirstUse(blankSatochip012Channel(), blankSatoHost.state.value.cardSession.attemptToken)
    idle(blankSatoHost)
    check(blankSatoHost.state.value.cardSession.blankGuide?.model == CardModel.SATOCHIP_V0_12)
    check(blankSatoHost.state.value.cardSession.blankGuide?.satochipState == org.oms.signer.bindings.CardInitCardState.NEEDS_SETUP)
    blankSatoHost.startInitFromBlankCard(words)
    check(blankSatoHost.state.value.page == HostPage.CARD_INIT &&
        blankSatoHost.selectedCardModel == CardModel.SATOCHIP_V0_12) {
        "blank Satochip detected at signing entry must jump directly into CARD_INIT"
    }

    val policyBlockedCard = SessionController(dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    policyBlockedCard.selectHomeNetwork(AppNetwork.SIGNET)
    val sampleMultisig = java.io.File("../test-vectors/psbt/multisig-sparrow.json").readText()
        .let { Regex(""""policy": "(wsh\([^"]+)"""").find(it)!!.groupValues[1] }
    policyBlockedCard.configureEnrollment(enroll = true, policy = sampleMultisig)
    policyBlockedCard.beginCardSign()
    policyBlockedCard.authorizeCardFirstUse(blankSatochip012Channel(), policyBlockedCard.state.value.cardSession.attemptToken)
    idle(policyBlockedCard)
    check(policyBlockedCard.state.value.cardSession.blankGuide != null)
    policyBlockedCard.startInitFromBlankCard(words)
    check(policyBlockedCard.state.value.page == HostPage.CARD_FIRST_TAP && reg.readAll().isEmpty())
    policyBlockedCard.endSession()

    // Cross-family signing probe on a blank Keycard (no identity) -> routes directly into KEYCARD_SETUP.
    val kcSetupJournal = MemorySetupJournal()
    val kcReg = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto(), kcSetupJournal)
    val blankKcHost = SessionController(dispatcher, {}, keycardRegistry = kcReg,
        keycardSetupJournal = kcSetupJournal, keycardPendingReset = MemoryPendingReset())
    blankKcHost.configureEnrollment(enroll = true, policy = null)
    blankKcHost.showEnrollmentCardFamilies()
    blankKcHost.selectEnrollmentCardFamily(CardFamily.KEYCARD)
    fun blankKeycardChannel(): CardChannel {
        var selectCount = 0
        return object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                selectCount++
                return when (selectCount) {
                    1, 2 -> byteArrayOf(0x69, 0x85.toByte()) // Keycard main SELECT -> no identity
                    3 -> byteArrayOf(0x90.toByte(), 0x00) // identify_presence IdentApplet -> empty
                    else -> byteArrayOf(0x6d, 0x00)
                }
            }
            override fun isConnected() = true
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
    }
    blankKcHost.authorizeCardFirstUse(blankKeycardChannel(), blankKcHost.state.value.cardSession.attemptToken)
    idle(blankKcHost)
    check(blankKcHost.state.value.cardSession.blankGuide?.model == CardModel.KEYCARD4)
    check(blankKcHost.state.value.cardSession.blankGuide?.keycardState?.hasIdentity == false)
    blankKcHost.startInitFromBlankCard(words)
    check(blankKcHost.state.value.page == HostPage.KEYCARD_SETUP) {
        "blank Keycard with no identity must jump directly into KEYCARD_SETUP"
    }

    // Cross-family signing probe failure -> reveals manual fallback model selection (Satochip 0.12/0.16 + Keycard 4.0).
    val failHost = SessionController(dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    failHost.beginCardSign()
    failHost.authorizeCardFirstUse(SatochipSelectChannel(byteArrayOf(0x6a, 0x82.toByte())), failHost.state.value.cardSession.attemptToken)
    idle(failHost)
    check(failHost.state.value.page == HostPage.CARD_FIRST_TAP && failHost.state.value.cardSession.probeFailed)
    failHost.showCardVersionFallback()
    check(failHost.state.value.page == HostPage.CARD_VERSION)
    failHost.chooseCardVersion(CardModel.KEYCARD4, words)
    check(failHost.state.value.page == HostPage.CARD_FIRST_TAP &&
        failHost.selectedCardModel == CardModel.KEYCARD4 &&
        !failHost.state.value.cardSession.autoDetect &&
        failHost.state.value.cardSession.waitingForTap)
    val brokenKeycardChannel = object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray = throw org.oms.signer.bindings.CardChannelException.Disconnected()
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    failHost.authorizeCardFirstUse(brokenKeycardChannel, failHost.state.value.cardSession.attemptToken)
    idle(failHost)
    check(failHost.state.value.page == HostPage.CARD_FIRST_TAP &&
        failHost.state.value.cardSession.probeFailed &&
        !failHost.state.value.cardSession.waitingForTap &&
        failHost.state.value.cardSession.keycardIdentityStatus == null)
    failHost.cancelCardIdentityFlow()

    // Cross-family management auto-init: no pre-tap family selection, routes Keycard directly to KEYCARD_MANAGE(STATE).
    val autoInitHost = SessionController(dispatcher, {}, keycardRegistry = kcReg,
        keycardSetupJournal = kcSetupJournal, keycardPendingReset = MemoryPendingReset())
    autoInitHost.showCardTools()
    autoInitHost.beginAutoCardInit(words)
    check(autoInitHost.state.value.page == HostPage.CARD_IDENTIFY && autoInitHost.state.value.cardIdentify?.waitingForTap == true)
    var mgmtCalls = 0
    val mgmtBlankKc = object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray {
            mgmtCalls++
            return when (mgmtCalls) {
                1 -> byteArrayOf(0x6a, 0x82.toByte()) // Satochip absent
                2 -> byteArrayOf(0x69, 0x85.toByte()) // Keycard no identity
                3 -> byteArrayOf(0x90.toByte(), 0x00) // IdentApplet empty
                else -> byteArrayOf(0x6d, 0x00)
            }
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    autoInitHost.identifyCard(mgmtBlankKc, autoInitHost.state.value.cardIdentify!!.tapToken)
    idle(autoInitHost)
    check(autoInitHost.state.value.page == HostPage.KEYCARD_SETUP &&
        autoInitHost.state.value.keycardSetup?.stage == KeycardSetupStage.WARNING) {
        "auto-init must route Keycard without identity directly to KEYCARD_SETUP WARNING without a second tap"
    }

    // Cross-family management auto-reset: routes Satochip 0.12 directly to CARD_RESET.
    val autoResetHost = SessionController(dispatcher, {}, keycardRegistry = reg)
    autoResetHost.showCardTools()
    autoResetHost.beginAutoCardReset()
    check(autoResetHost.state.value.page == HostPage.CARD_IDENTIFY && autoResetHost.state.value.cardIdentify?.waitingForTap == true)
    autoResetHost.identifyCard(blankSatochip012Channel(), autoResetHost.state.value.cardIdentify!!.tapToken)
    idle(autoResetHost)
    check(autoResetHost.state.value.page == HostPage.CARD_RESET &&
        autoResetHost.selectedCardModel == CardModel.SATOCHIP_V0_12)

    // Unregistered 0.12 card: the cross-family tap recovers the identity without a PIN and waits for confirmation.
    val sessionHost = SessionController(dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    sessionHost.beginCardSign()
    check(sessionHost.state.value.page == HostPage.CARD_FIRST_TAP && sessionHost.state.value.cardSession.waitingForTap)
    val firstTap = V012HandshakeChannel("first", "second_low_s")
    sessionHost.authorizeCardFirstUse(firstTap, sessionHost.state.value.cardSession.attemptToken)
    idle(sessionHost)
    check(firstTap.handshakeCount == 2 && 0x82 !in firstTap.instructions) { firstTap.instructions }
    check(sessionHost.state.value.cardSession.satochipIdentityStatus == SatochipIdentityStatus.UNREGISTERED_V0_12)
    check(sessionHost.state.value.cardSession.canAcceptRisk &&
        sessionHost.state.value.cardSession.verifiedKey == V012_AUTHENTIKEY)
    check(!sessionHost.submitCardPin("1234".toByteArray())) { "unregistered 0.12 must refuse PIN before confirmation" }
    sessionHost.acceptUnknownCardRisk()
    check(sessionHost.state.value.page == HostPage.ACCOUNT)
    sessionHost.applyAccountSelection(0u, AccountType.P2WPKH)
    check(sessionHost.state.value.page == HostPage.CARD_FIRST_TAP && sessionHost.state.value.cardSession.pinAllowed)
    check(sessionHost.submitCardPin("1234".toByteArray()))
    sessionHost.cancelCardIdentityFlow()

    val initializing = SessionController(dispatcher, {}, secretsAllowed = false)
    initializing.finishStartupRiskSave(true)
    initializing.showCardTools()
    initializing.beginCardAction(CardEntryAction.INIT, emptyList())
    check(initializing.state.value.page == HostPage.CARD_ACTIONS) { "init identifies inside its own flow" }
    check(initializing.consumePendingSessionLaunch() == CardEntryAction.INIT)

    val cancelledPage = SessionController(dispatcher, {}, secretsAllowed = false)
    cancelledPage.finishStartupRiskSave(true)
    cancelledPage.showCardTools()
    cancelledPage.beginCardAction(CardEntryAction.RESET, emptyList())
    check(cancelledPage.state.value.page == HostPage.CARD_ACTIONS) { "reset identifies inside its own flow" }
    println("PASS: cross-family zero-PIN probe, blank-card init routing, manual fallback, 0.12 zero-PIN identity recovery checks")
}

/** An ambiguous 0.12 recovery stops the flow, and a swapped card on the second tap never sees the PIN. */
private suspend fun v012FirstUseFailClosedChecks(dispatcher: CoroutineDispatcher) {
    fun host() = SessionController(dispatcher, {},
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto()),
        keycardPendingReset = MemoryPendingReset())
    suspend fun idle(host: SessionController) = withTimeout(5000) { while (host.state.value.busy) delay(1) }

    for (crossFamily in listOf(true, false)) for (second in listOf("first", "other_card")) {
        val host = host()
        host.enterCardActions(CardModel.SATOCHIP_V0_12)
        if (crossFamily) host.beginCardSign() else host.beginSatochipSign()
        val channel = V012HandshakeChannel("first", second)
        host.authorizeCardFirstUse(channel, host.state.value.cardSession.attemptToken)
        idle(host)
        val card = host.state.value.cardSession
        check(channel.handshakeCount == 2 && 0x82 !in channel.instructions) { channel.instructions }
        check(!card.canAcceptRisk && !card.pinAllowed && card.verifiedKey == null && !card.waitingForTap) { card }
        host.acceptUnknownCardRisk()
        check(host.state.value.page == HostPage.CARD_FIRST_TAP && host.state.value.accountSelection == null)
        check(!host.submitCardPin("1234".toByteArray())) { "first + $second must not open PIN entry" }
        host.cancelCardIdentityFlow()
    }

    val swapped = host()
    swapped.enterCardActions(CardModel.SATOCHIP_V0_12)
    swapped.unlockPinFor012()
    check(swapped.submitCardPin("1234".toByteArray()))
    val otherCard = V012HandshakeChannel("other_card")
    swapped.authorizeCardFirstUse(otherCard, swapped.state.value.cardSession.attemptToken)
    idle(swapped)
    check(otherCard.handshakeCount == 1 && 0x82 !in otherCard.instructions) { otherCard.instructions }
    check(swapped.state.value.error != null && swapped.state.value.wallet == null &&
        swapped.state.value.cardSession.identityKey == null) { swapped.state.value }
    println("PASS: 0.12 ambiguous recovery fails closed; a swapped card is refused before the PIN command")
}

private class SatochipSelectChannel(private val response: ByteArray) : CardChannel {
    var closes = 0
    override fun transmit(apdu: ByteArray): ByteArray = response
    override fun isConnected(): Boolean = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

/** The session process receives the model from the handoff after the entry identified it. */
private fun SessionController.enterCardActions(model: CardModel) {
    if (!state.value.startupRiskAcknowledged) finishStartupRiskSave(true)
    restoreCardActions(model)
    check(state.value.page == HostPage.CARD_ACTIONS) { "card actions for $model" }
}

/** Forwards Step 1 handshake + Step 2 single VERIFY_PIN (`0x82` #1), then disconnects during Step 3 account check. */
private fun disconnectAfterPinChannel(delegate: CardChannel, disconnectAt: Int = 3): CardChannel {
    return interruptAfterPinChannel(delegate, disconnectAt) {
        throw org.oms.signer.bindings.CardChannelException.Disconnected()
    }
}

private fun interruptAfterPinChannel(delegate: CardChannel, interruptAt: Int, interrupt: () -> ByteArray): CardChannel {
    var secureChannelCommands = 0
    return object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray {
            if ((apdu[1].toInt() and 0xff) == 0x82) {
                secureChannelCommands++
                if (secureChannelCommands >= interruptAt) return interrupt()
            }
            return delegate.transmit(apdu)
        }
        override fun isConnected() = delegate.isConnected()
        override fun setTimeout(timeoutMs: UInt) = delegate.setTimeout(timeoutMs)
        override fun close() = delegate.close()
    }
}

/** End-to-end review-first C1 check on real Satochip 0.12 / 0.16 jCardSim: zero-tap profile open -> offline review -> cancel -> wrong-card zero-PIN -> interrupt/resume -> Export PIN burn. */
private suspend fun oneTapSavedProfileChecks(classpath: String, model: CardModel, dispatcher: CoroutineDispatcher) {
    val applet = if (model == CardModel.SATOCHIP_V0_12) "org.satochip.applet.CardEdge" else "org.satochip.applet.Satochip"
    CardInitSimulator(classpath, applet).use { simulator ->
        val words = java.io.File("src/main/assets/bip39-english.txt").readLines()
        val registry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        var initExited = false
        val initHost = SessionController(dispatcher, { initExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun idle(host: SessionController) = withTimeout(10000) { while (host.state.value.busy) delay(1) }

        initHost.selectHomeNetwork(AppNetwork.SIGNET)
        initHost.configureEnrollment(enroll = true, policy = null)
        initHost.beginCardSign()
        initHost.authorizeCardFirstUse(simulator.tap(), initHost.state.value.cardSession.attemptToken)
        idle(initHost)
        initHost.startInitFromBlankCard(words)
        val flow = initHost.cardInit
        flow.waitForTap()
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle(initHost)
        flow.submitPin("123456".toByteArray())
        flow.submitPin("123456".toByteArray())
        idle(initHost)
        flow.acceptRisk()
        idle(initHost)
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle(initHost)
        flow.chooseBackup()
        idle(initHost)
        check(flow.current.stage == CardInitStage.BACKUP_WORDS)
        repeat(11) {
            flow.selectWord(0, flow.current.inputRevision)
            idle(initHost)
        }
        flow.selectWord(3, flow.current.inputRevision)
        idle(initHost)
        flow.confirmBackupWords()
        idle(initHost)
        flow.skipPassphrase()
        idle(initHost)
        val readback = checkNotNull(flow.current.account)
        flow.confirmFingerprint()
        idle(initHost)
        if (flow.current.stage == CardInitStage.PIN) {
            flow.submitPin("123456".toByteArray())
            idle(initHost)
        }
        if (flow.current.stage == CardInitStage.CONFIRM) {
            flow.acceptRisk()
            idle(initHost)
        }
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle(initHost)
        withTimeout(10000) { while (!initExited) delay(1) }
        check(initHost.takeEnrollmentResult() == null)
        val profile = publicProfileForTest(readback, registry.readAll().single())
        val binding = profile.binding
        fun decode(hex: String) = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        check(registry.readAll().single().let {
            it.model == model && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
        })

        val otherKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        check(!otherKey.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true))
        // Verify-other-card must remain read-only for both known and unknown identities.
        for (registered in listOf(false, true)) {
            val verifyFile = MemoryRegistryFile()
            val verifyRegistry = CardIdentityRegistry(verifyFile, TestCardIdentityCrypto())
            verifyRegistry.addSatochipConfirmed(
                model, decode(if (registered) binding.cardIdentityPublicKeyHex else otherKey), CardIdentityRecordSource.NFC_SETUP, "test card",
            )
            val before = checkNotNull(verifyFile.bytes).copyOf()
            val verifyHost = SessionController(dispatcher, {}, keycardRegistry = verifyRegistry)
            verifyHost.enterCardActions(model)
            verifyHost.showKeycardRegistry()
            verifyHost.beginKeycardVerify()
            val commands = mutableListOf<Int>()
            val base = simulator.tap()
            val tap = object : CardChannel {
                override fun transmit(apdu: ByteArray): ByteArray {
                    commands += apdu[1].toInt() and 0xff
                    return base.transmit(apdu)
                }
                override fun isConnected() = base.isConnected()
                override fun setTimeout(timeoutMs: UInt) = base.setTimeout(timeoutMs)
                override fun close() = base.close()
            }
            verifyHost.authorizeCardFirstUse(tap, verifyHost.state.value.cardSession.attemptToken)
            idle(verifyHost)
            val state = verifyHost.state.value
            val expected = if (registered) SatochipIdentityStatus.REGISTERED
                else if (model == CardModel.SATOCHIP_V0_12) SatochipIdentityStatus.UNREGISTERED_V0_12
                else SatochipIdentityStatus.UNREGISTERED_V0_16
            check(state.cardSession.verifyOnly && state.cardSession.satochipIdentityStatus == expected &&
                !state.cardSession.canAcceptRisk && !state.cardSession.pinAllowed && state.wallet == null)
            check(0x81 in commands && 0x82 !in commands && 0x42 !in commands) { "verify-only sent an encrypted command on $model: $commands" }
            check(before.contentEquals(verifyFile.bytes))
            verifyHost.acceptUnknownCardRisk()
            check(!verifyHost.state.value.cardSession.pinAllowed && verifyHost.state.value.wallet == null)
            check(before.contentEquals(verifyFile.bytes))
            verifyHost.cancelCardIdentityFlow()
        }

        val psbt = java.io.File("build/generated/binding-fixtures/single-sig-p2wpkh-3-ALL.psbt").readBytes()

        // 1. Saved profile wrong-card tap stops at Step 1 handshake with zero encrypted PIN APDU.
        registry.addFirstUseConfirmed(model, decode(otherKey))
        var wrongExited = false
        val wrongHost = SessionController(dispatcher, { wrongExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        wrongHost.selectHomeNetwork(AppNetwork.SIGNET)
        wrongHost.configureSelectedProfile(
            profile.copy(binding = binding.copy(cardIdentityPublicKeyHex = otherKey), walletName = "测试主钱包"),
        )
        wrongHost.openSavedCardProfile()
        idle(wrongHost)
        check(wrongHost.state.value.page == HostPage.PSBT_SCAN && !wrongHost.state.value.cardSession.sessionPin &&
            wrongHost.state.value.walletName == "测试主钱包" &&
            wrongHost.state.value.cardSession.matchedRecord?.keyHex.equals(otherKey, ignoreCase = true))
        wrongHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt))
        idle(wrongHost)
        val wrongReview = checkNotNull(wrongHost.state.value.transaction.review)
        wrongHost.confirmAndSign(wrongReview.sessionId, wrongReview.transactionId); idle(wrongHost)
        check(wrongHost.state.value.page == HostPage.CARD_REAUTHORIZE && !wrongHost.state.value.cardSession.sessionPin)
        var secureCommandsSent = 0
        val baseTap = simulator.tap()
        val probeWrong = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                if ((apdu[1].toInt() and 0xff) == 0x82) secureCommandsSent++
                return baseTap.transmit(apdu)
            }
            override fun isConnected() = baseTap.isConnected()
            override fun setTimeout(timeoutMs: UInt) = baseTap.setTimeout(timeoutMs)
            override fun close() = baseTap.close()
        }
        check(wrongHost.submitCardPin("123456".toByteArray()))
        wrongHost.authorizeCardIdentity(probeWrong, wrongHost.state.value.cardSession.attemptToken)
        idle(wrongHost)
        check(wrongHost.state.value.error == null &&
            wrongHost.state.value.page == HostPage.CARD_REAUTHORIZE &&
            wrongHost.state.value.cardSession.wrongCardRetry &&
            wrongHost.state.value.transaction.review?.transactionId == wrongReview.transactionId) { wrongHost.state.value }
        check(secureCommandsSent == 0) { "wrong card must abort at handshake before sending any PIN APDU on $model" }
        check(!wrongHost.state.value.cardSession.sessionPin)
        wrongHost.retryWrongCardTap()
        check(!wrongHost.state.value.cardSession.wrongCardRetry && wrongHost.state.value.page == HostPage.CARD_REAUTHORIZE &&
            wrongHost.state.value.transaction.review?.transactionId == wrongReview.transactionId)
        wrongHost.cancelCardIdentityFlow()
        idle(wrongHost)
        check(wrongHost.state.value.page == HostPage.REVIEW &&
            wrongHost.state.value.transaction.review?.transactionId == wrongReview.transactionId)
        wrongHost.endSession()
        withTimeout(10000) { while (!wrongExited) delay(1) }

        // 2. Real saved profile: 0-tap open -> offline review -> cancel -> interrupt after PIN -> resume -> Export burns PIN.
        var hostExited = false
        val host = SessionController(dispatcher, { hostExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.configureSelectedProfile(profile)
        host.openSavedCardProfile()
        idle(host)
        check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.savedProfile &&
            host.state.value.wallet != null && !host.state.value.cardSession.sessionPin)
        host.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt))
        idle(host)
        val review = checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(review.sessionId, review.transactionId); idle(host)
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE && !host.state.value.cardSession.sessionPin &&
            !host.state.value.cardSession.waitingForTap)

        host.cancelCardIdentityFlow(); idle(host)
        check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed &&
            !host.state.value.cardSession.sessionPin)

        host.confirmAndSign(review.sessionId, review.transactionId); idle(host)
        val wallet = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            .get(host) as org.oms.signer.bindings.WalletSession
        check(host.submitCardPin("123456".toByteArray()))
        host.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap()), host.state.value.cardSession.attemptToken)
        idle(host)
        check(host.state.value.page == HostPage.INTERRUPTED && host.state.value.cardSession.sessionPin &&
            wallet.hasCardSessionPin())

        val paused = host.state.value.transaction.signProgress
        host.showSigningAbandon()
        check(host.state.value.transaction.confirmSigningAbandon)
        host.keepSigning()
        check(!host.state.value.transaction.confirmSigningAbandon &&
            host.state.value.transaction.signProgress == paused && wallet.hasCardSessionPin())

        host.resumeSigning(review.sessionId, review.transactionId); idle(host)
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.sessionPin &&
            host.state.value.cardSession.waitingForTap)
        host.authorizeCardIdentity(simulator.tap(), host.state.value.cardSession.attemptToken)
        idle(host)
        check(host.state.value.page == HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.completed == 3u &&
            host.state.value.transaction.signProgress?.total == 3u)
        check(!host.state.value.cardSession.sessionPin && !wallet.hasCardSessionPin()) {
            "$model single-tx PIN must burn immediately upon Export"
        }
        host.endSession()
        withTimeout(10000) { while (!hostExited) delay(1) }

        // A different applet version on resume clears the retained PIN in the UI and Rust.
        var resumeWrongExited = false
        val resumeWrongHost = SessionController(dispatcher, { resumeWrongExited = true }, keycardRegistry = registry)
        resumeWrongHost.selectHomeNetwork(AppNetwork.SIGNET)
        resumeWrongHost.configureSelectedProfile(profile)
        resumeWrongHost.openSavedCardProfile(); idle(resumeWrongHost)
        resumeWrongHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(resumeWrongHost)
        val resumeWrongReview = checkNotNull(resumeWrongHost.state.value.transaction.review)
        resumeWrongHost.confirmAndSign(resumeWrongReview.sessionId, resumeWrongReview.transactionId); idle(resumeWrongHost)
        val resumeWrongWallet = checkNotNull(resumeWrongHost.wallet)
        check(resumeWrongHost.submitCardPin("123456".toByteArray()))
        resumeWrongHost.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap()),
            resumeWrongHost.state.value.cardSession.attemptToken)
        idle(resumeWrongHost)
        check(resumeWrongHost.state.value.page == HostPage.INTERRUPTED &&
            resumeWrongHost.state.value.cardSession.sessionPin && resumeWrongWallet.hasCardSessionPin())
        resumeWrongHost.resumeSigning(resumeWrongReview.sessionId, resumeWrongReview.transactionId); idle(resumeWrongHost)
        val otherVersionCommands = mutableListOf<Int>()
        val otherVersion = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                val ins = apdu[1].toInt() and 0xff
                otherVersionCommands += ins
                // Seeded status responses from the 0.12 signer and 0.16 initialization vectors.
                return if (model == CardModel.SATOCHIP_V0_16) {
                    if (ins == 0xa4) decode("9000") else decode("000c000504040400000101019000")
                } else {
                    decode("0010000105010000000101010000000000009000")
                }
            }
            override fun isConnected() = true
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        resumeWrongHost.authorizeCardIdentity(otherVersion, resumeWrongHost.state.value.cardSession.attemptToken)
        idle(resumeWrongHost)
        check(!resumeWrongHost.state.value.cardSession.sessionPin && !resumeWrongWallet.hasCardSessionPin()) {
            "$model wrong-version resume must clear both PIN flags"
        }
        check(otherVersionCommands.isNotEmpty() && otherVersionCommands.all { it == 0xa4 || it == 0x3c })
        resumeWrongHost.endSession()
        withTimeout(10000) { while (!resumeWrongExited) delay(1) }

        // A card authorization refusal after the first signature is terminal, unlike a dropped tap.
        var rejectedExited = false
        val rejectedHost = SessionController(dispatcher, { rejectedExited = true }, keycardRegistry = registry)
        rejectedHost.selectHomeNetwork(AppNetwork.SIGNET)
        rejectedHost.configureSelectedProfile(profile)
        rejectedHost.openSavedCardProfile(); idle(rejectedHost)
        rejectedHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(rejectedHost)
        val rejectedReview = checkNotNull(rejectedHost.state.value.transaction.review)
        rejectedHost.confirmAndSign(rejectedReview.sessionId, rejectedReview.transactionId); idle(rejectedHost)
        val rejectedWallet = checkNotNull(rejectedHost.wallet)
        check(rejectedHost.submitCardPin("123456".toByteArray()))
        rejectedHost.authorizeCardIdentity(interruptAfterPinChannel(simulator.tap(), interruptAt = 8) {
            byteArrayOf(0x9c.toByte(), 0x06)
        }, rejectedHost.state.value.cardSession.attemptToken)
        idle(rejectedHost)
        val rejectedState = rejectedHost.state.value
        check(rejectedState.page == HostPage.REJECTED) { "$model authorization refusal reached ${rejectedState.page}" }
        check(!rejectedState.cardSession.sessionPin && !rejectedWallet.hasCardSessionPin())
        check(rejectedState.transaction.signedPsbt == null)
        rejectedHost.endSession()
        withTimeout(10000) { while (!rejectedExited) delay(1) }

        // 3. Reopening the saved profile requires fresh per-transaction PIN (no cross-tx PIN retention).
        var secondExited = false
        val secondHost = SessionController(dispatcher, { secondExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        secondHost.selectHomeNetwork(AppNetwork.SIGNET)
        secondHost.configureSelectedProfile(profile)
        secondHost.openSavedCardProfile(); idle(secondHost)
        secondHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(secondHost)
        val review2 = checkNotNull(secondHost.state.value.transaction.review)
        secondHost.confirmAndSign(review2.sessionId, review2.transactionId); idle(secondHost)
        check(secondHost.state.value.page == HostPage.CARD_REAUTHORIZE && !secondHost.state.value.cardSession.sessionPin &&
            !secondHost.state.value.cardSession.waitingForTap)
        check(secondHost.submitCardPin("999999".toByteArray()))
        secondHost.authorizeCardIdentity(simulator.tap(), secondHost.state.value.cardSession.attemptToken)
        idle(secondHost)
        check(secondHost.state.value.error == null &&
            secondHost.state.value.page == HostPage.CARD_REAUTHORIZE &&
            !secondHost.state.value.cardSession.wrongCardRetry &&
            (secondHost.state.value.cardSession.remainingPinTries ?: 0) > 0 &&
            secondHost.state.value.transaction.review?.transactionId == review2.transactionId) { secondHost.state.value }
        check(secondHost.submitCardPin("123456".toByteArray()))
        secondHost.authorizeCardIdentity(simulator.tap(), secondHost.state.value.cardSession.attemptToken)
        idle(secondHost)
        check(secondHost.state.value.page == HostPage.SIGNED_QR && !secondHost.state.value.cardSession.sessionPin &&
            secondHost.state.value.cardSession.remainingPinTries == null)
        secondHost.endSession()
        withTimeout(10000) { while (!secondExited) delay(1) }

        // 4. Saved profile PSBT scan, Tier B reauthorize/interrupted PIN wipe, Tier C SIGNED_QR preservation,
        //    golden return paths, and offline-gate breach termination across Tier C.
        var thirdExited = false
        val thirdHost = SessionController(dispatcher, { thirdExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun thirdIdle() = withTimeout(10000) { while (thirdHost.state.value.busy) delay(1) }
        thirdHost.selectHomeNetwork(AppNetwork.SIGNET)
        thirdHost.configureSelectedProfile(profile)
        thirdHost.openSavedCardProfile(); thirdIdle()
        check(thirdHost.state.value.page == HostPage.PSBT_SCAN &&
            thirdHost.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
        thirdHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); thirdIdle()
        val autoReview = checkNotNull(thirdHost.state.value.transaction.review) {
            "scanning PSBT on saved profile must advance straight into HostPage.REVIEW"
        }
        check(thirdHost.state.value.page == HostPage.REVIEW &&
            thirdHost.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
        // Tier C REVIEW survives focus loss without exiting.
        thirdHost.background()
        check(!thirdExited && thirdHost.state.value.page == HostPage.REVIEW &&
            thirdHost.state.value.transaction.review?.transactionId == autoReview.transactionId)
        thirdHost.foreground()
        thirdHost.confirmAndSign(autoReview.sessionId, autoReview.transactionId); thirdIdle()
        check(thirdHost.state.value.page == HostPage.CARD_REAUTHORIZE &&
            thirdHost.currentLifecycleTier() == LifecycleTier.TIER_B_CARD_PIN)
        check(thirdHost.submitCardPin("123456".toByteArray()))
        // Tier B background before tap cancels authorization, wipes PIN, and returns to REVIEW.
        thirdHost.background()
        thirdIdle()
        delay(50)
        check(!thirdExited && thirdHost.state.value.page == HostPage.REVIEW &&
            !thirdHost.state.value.cardSession.sessionPin && thirdHost.state.value.transaction.review?.transactionId == autoReview.transactionId)
        thirdHost.foreground()
        thirdHost.confirmAndSign(autoReview.sessionId, autoReview.transactionId); thirdIdle()
        val thirdWallet = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            .get(thirdHost) as org.oms.signer.bindings.WalletSession
        check(thirdHost.submitCardPin("123456".toByteArray()))
        thirdHost.authorizeCardIdentity(
            disconnectAfterPinChannel(simulator.tap(), disconnectAt = 8),
            thirdHost.state.value.cardSession.attemptToken,
        )
        thirdIdle()
        check(thirdHost.state.value.page == HostPage.INTERRUPTED && thirdHost.state.value.cardSession.sessionPin &&
            thirdWallet.hasCardSessionPin())
        val partial = checkNotNull(thirdHost.state.value.transaction.signProgress)
        check(partial.completed in 1u until partial.total) { "expected partial progress for $model: $partial" }
        thirdHost.showSigningAbandon()
        check(thirdHost.state.value.transaction.confirmSigningAbandon)
        // Tier B closes the sheet, preserves verified partial progress and wipes both PIN flags.
        thirdHost.background()
        delay(100)
        check(!thirdExited && thirdHost.state.value.page == HostPage.INTERRUPTED &&
            !thirdHost.state.value.cardSession.sessionPin && !thirdWallet.hasCardSessionPin() &&
            !thirdHost.state.value.transaction.confirmSigningAbandon && thirdHost.state.value.transaction.signProgress == partial)
        thirdHost.foreground()
        thirdHost.confirmSigningAbandon()
        check(thirdHost.state.value.page == HostPage.INTERRUPTED)
        thirdHost.resumeSigning(autoReview.sessionId, autoReview.transactionId); thirdIdle()
        check(thirdHost.state.value.page == HostPage.CARD_REAUTHORIZE && !thirdHost.state.value.cardSession.sessionPin)
        check(thirdHost.submitCardPin("123456".toByteArray()))
        thirdHost.authorizeCardIdentity(simulator.tap(), thirdHost.state.value.cardSession.attemptToken); thirdIdle()
        check(thirdHost.state.value.page == HostPage.SIGNED_QR &&
            thirdHost.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
        // Tier C SIGNED_QR survives background/screen-off.
        thirdHost.background()
        check(!thirdExited && thirdHost.state.value.page == HostPage.SIGNED_QR && thirdHost.state.value.transaction.signedPsbt != null)
        thirdHost.foreground()
        // Golden return path #4: SIGNED_QR "完成" finishes session cleanly back to saved wallet detail.
        thirdHost.finishTransaction(); thirdIdle()
        withTimeout(10000) { while (!thirdExited) delay(1) }
        check(thirdHost.state.value.page == HostPage.ENDED && !thirdHost.state.value.externalConnection)

        // 4b. Offline-gate breach ends Tier C immediately.
        var fourthExited = false
        val fourthHost = SessionController(dispatcher, { fourthExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        fourthHost.selectHomeNetwork(AppNetwork.SIGNET)
        fourthHost.configureSelectedProfile(profile)
        fourthHost.openSavedCardProfile(); idle(fourthHost)
        fourthHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(fourthHost)
        val fourthReview = checkNotNull(fourthHost.state.value.transaction.review)
        fourthHost.confirmAndSign(fourthReview.sessionId, fourthReview.transactionId); idle(fourthHost)
        check(fourthHost.submitCardPin("123456".toByteArray()))
        fourthHost.authorizeCardIdentity(
            disconnectAfterPinChannel(simulator.tap()), fourthHost.state.value.cardSession.attemptToken,
        )
        idle(fourthHost)
        check(fourthHost.state.value.page == HostPage.INTERRUPTED)
        fourthHost.showSigningAbandon()
        check(fourthHost.state.value.transaction.confirmSigningAbandon)
        fourthHost.updateConnectivity(Connectivity(airplane = false, wifi = false, bluetooth = false))
        withTimeout(10000) { while (!fourthExited) delay(1) }
        check(fourthHost.state.value.page == HostPage.ENDED && fourthHost.state.value.externalConnection &&
            !fourthHost.state.value.transaction.confirmSigningAbandon && fourthHost.state.value.transaction.review == null)

        // 5. Temporary card wallet save-to-my-wallets + abandon interrupted transaction checks.
        if (model == CardModel.SATOCHIP_V0_16) {
            var tempExited = false
            var tempCleaned = false
            val tempHost = SessionController(
                dispatcher,
                { tempExited = true },
                onSessionClosed = { cleaned, _, _ -> tempCleaned = cleaned },
                keycardRegistry = registry,
                keycardPendingReset = MemoryPendingReset(),
            )
            suspend fun tempIdle() = withTimeout(10000) { while (tempHost.state.value.busy) delay(1) }
            tempHost.selectHomeNetwork(AppNetwork.SIGNET)
            tempHost.configureEnrollment(enroll = false, policy = null)
            tempHost.beginCardSign()
            tempHost.authorizeCardFirstUse(simulator.tap(), tempHost.state.value.cardSession.attemptToken); tempIdle()
            tempHost.applyAccountSelection(0u, AccountType.P2WPKH)
            check(tempHost.submitCardPin("123456".toByteArray()))
            tempHost.authorizeCardFirstUse(simulator.tap(), tempHost.state.value.cardSession.attemptToken); tempIdle()
            tempHost.confirmTemporaryCardWallet()
            check(tempHost.state.value.page == HostPage.WALLET && tempHost.state.value.temporaryCard && !tempHost.state.value.savedProfile)
            // Interrupt and abandon returns to temporary HostPage.WALLET without PIN.
            tempHost.showPsbtScanner()
            tempHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); tempIdle()
            val tempReview = checkNotNull(tempHost.state.value.transaction.review)
            tempHost.confirmAndSign(tempReview.sessionId, tempReview.transactionId); tempIdle()
            check(tempHost.submitCardPin("123456".toByteArray()))
            tempHost.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap()), tempHost.state.value.cardSession.attemptToken)
            tempIdle()
            check(tempHost.state.value.page == HostPage.INTERRUPTED && tempHost.state.value.cardSession.sessionPin)
            tempHost.showSigningAbandon()
            check(tempHost.state.value.transaction.confirmSigningAbandon)
            tempHost.confirmSigningAbandon(); tempIdle()
            check(tempHost.state.value.page == HostPage.WALLET && !tempHost.state.value.cardSession.sessionPin &&
                tempHost.state.value.transaction.review == null)
            // Save temporary card to my wallets hands back WalletSignerBinding enrollment on exit.
            tempHost.saveTemporaryCardToMyWallets()
            withTimeout(10000) { while (!tempExited) delay(1) }
            val savedResult = checkNotNull(tempHost.takeEnrollmentResult())
            check(tempCleaned && savedResult.binding == profile.binding && savedResult.account == profile.account)
        }

        println("PASS: $model saved-profile zero-tap open, wrong-card zero-PIN, interrupt resume, golden returns & temp save")
    }
}

/** Pure JVM regression for Satochip first-read InvalidAccount -> reselectCardAccount() on both identity paths. */
private suspend fun satochipFirstReadFailureReselectAccountChecks(dispatcher: CoroutineDispatcher) {
    val controller = SessionController(dispatcher, {})
    controller.selectHomeNetwork(AppNetwork.BITCOIN)
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    SessionController::class.java.getDeclaredField("sessionNetwork").apply { isAccessible = true }
        .set(controller, AppNetwork.BITCOIN)
    controller.applyCardTapResult(
        CardTapResult(
            candidate = null,
            snapshot = null,
            identity = null,
            identityKey = "02" + "11".repeat(32),
            fingerprint = null,
            failure = org.oms.signer.bindings.SessionException.InvalidAccount(),
        ),
    )
    check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && controller.state.value.wallet == null)
    check(org.oms.signer.ui.canReselectCardAccount(controller.state.value, CardModel.SATOCHIP_V0_12, firstUse = false))
    check(!org.oms.signer.ui.canReselectCardAccount(controller.state.value, CardModel.KEYCARD4, firstUse = false))
    check(!org.oms.signer.ui.canReselectCardAccount(controller.state.value, CardModel.SATOCHIP_V0_12, firstUse = true))

    // Path 1: without a verified identity there is nothing to reuse, so the flow is cancelled.
    controller.reselectCardAccount()
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.accountSelection == null)

    // Path 2: cardIdentity != null keeps identity and sets returnPage = CARD_REAUTHORIZE, then re-applies P2WPKH.
    val mockIdentity = org.oms.signer.bindings.CardSessionIdentity(org.oms.signer.bindings.NoHandle)
    val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val flow = stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
    flow.value = flow.value.copy(
        page = HostPage.CARD_REAUTHORIZE,
        accountSelection = null,
        cardSession = flow.value.cardSession.copy(identityKey = "02" + "11".repeat(32)),
    )
    SessionController::class.java.getDeclaredField("cardIdentity").apply { isAccessible = true }
        .set(controller, mockIdentity)
    controller.reselectCardAccount()
    check(controller.state.value.page == HostPage.ACCOUNT &&
        controller.state.value.accountSelection?.returnPage == HostPage.CARD_REAUTHORIZE)
    controller.applyAccountSelection(0u, AccountType.P2WPKH)
    check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && controller.state.value.accountSelection == null)
    controller.clearCardIdentityFlow()
    mockIdentity.close()

    // Active wallet in CARD_REAUTHORIZE must never allow reselectCardAccount().
    val dummyWallet = org.oms.signer.bindings.WalletSnapshot(
        AccountType.P2WPKH, listOf(AccountType.P2WPKH), byteArrayOf(1, 2, 3, 4),
        AppNetwork.BITCOIN, 0u, "m/84h/0h/0h", "wpkh(...)",
    )
    flow.value = flow.value.copy(page = HostPage.CARD_REAUTHORIZE, wallet = dummyWallet)
    check(!org.oms.signer.ui.canReselectCardAccount(controller.state.value, CardModel.SATOCHIP_V0_12, firstUse = false))
    controller.reselectCardAccount()
    check(controller.state.value.page == HostPage.CARD_REAUTHORIZE)
    println("PASS: Satochip first-read InvalidAccount reselectCardAccount regression")
}

/** Pure JVM regression: cancelling an account switch and starting another rejects late tap callbacks from the first. */
private suspend fun accountSwitchCancelAndLateCallbackChecks(dispatcher: CoroutineDispatcher) {
    val cardKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val cardKey = cardKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val registry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        .apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val account = org.oms.signer.bindings.CardInitBackupEntry().use { entry ->
        repeat(11) { entry.pushWord(0u) }
        entry.pushWord(3u)
        entry.finishWords()
        entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u).use { info ->
            val a = info.account()
            org.oms.signer.bindings.PublicWalletAccount(
                AppNetwork.BITCOIN, AccountType.P2WPKH, a.path,
                a.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
                a.accountXpub, null,
            )
        }
    }
    var exits = 0
    val host = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
    suspend fun idle() = withTimeout(5000) { while (host.state.value.busy) delay(1) }
    host.selectHomeNetwork(AppNetwork.BITCOIN)
    val session = org.oms.signer.bindings.WalletSession.openCardProfile(account, CardModel.SATOCHIP_V0_16, cardKey)
    SessionController::class.java.getDeclaredField("sessionNetwork").apply { isAccessible = true }.set(host, AppNetwork.BITCOIN)
    SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }.set(host, session)
    SessionController::class.java.getDeclaredField("nativeSessionStarted").apply { isAccessible = true }.setBoolean(host, true)
    val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val flow = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
    flow.value = flow.value.copy(
        page = HostPage.WALLET,
        wallet = session.snapshot(),
        temporaryCard = true,
        savedProfile = false,
        cardSession = flow.value.cardSession.copy(identityKey = cardKeyHex),
    )

    // Attempt 1: changeAccount(1u) -> submitCardPin -> cancel -> return to ACCOUNT.
    host.showAccountSettings()
    host.changeAccount(1u); idle()
    check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.targetAccount == 1u)
    check(host.submitCardPin("123456".toByteArray()))
    val firstAttemptToken = host.state.value.cardSession.attemptToken
    host.cancelCardIdentityFlow(); idle()
    check(host.state.value.page == HostPage.ACCOUNT)

    // Attempt 2: immediately start changeAccount(2u). Late callback from attempt 1 must be closed with 0 APDUs
    // both before and after attempt 2 stages its PIN.
    host.changeAccount(2u); idle()
    check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.targetAccount == 2u)
    val lateBeforePin = StaleCardChannel()
    host.authorizeCardIdentity(lateBeforePin, firstAttemptToken)
    check(lateBeforePin.calls == 0 && lateBeforePin.closes == 1)
    check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.targetAccount == 2u)

    check(host.submitCardPin("123456".toByteArray()))
    val secondAttemptToken = host.state.value.cardSession.attemptToken
    check(secondAttemptToken != firstAttemptToken && host.state.value.cardSession.waitingForTap)
    val lateAfterPin = StaleCardChannel()
    host.authorizeCardIdentity(lateAfterPin, firstAttemptToken)
    check(lateAfterPin.calls == 0 && lateAfterPin.closes == 1)
    check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.cardSession.waitingForTap)
    check(host.state.value.cardSession.attemptToken == secondAttemptToken)
    check(host.takePendingCardPin() != null) { "late callback from attempt 1 must not consume attempt 2's PIN" }
    host.endSession()
    withTimeout(5000) { while (exits == 0) delay(1) }
    println("PASS: account switch cancel + late callback rejection without advancing second attempt")
}

private suspend fun checkCardToolsFamilyRouting(dispatcher: CoroutineDispatcher) {
    val controller = SessionController(dispatcher = dispatcher, exitProcess = {})
    controller.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    controller.foreground()
    controller.showCardTools()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)

    // P29 -> P11 (INIT) -> back -> P11 (RESET) -> select Satochip/Keycard.
    controller.showCardFamilyFor(CardFamilyContext.INIT)
    check(controller.state.value.page == HostPage.CARD_FAMILY && controller.state.value.cardSession.familyContext == CardFamilyContext.INIT)
    check(controller.backFromCardFamily() && controller.state.value.page == HostPage.CARD_ACTIONS)

    controller.showCardFamilyFor(CardFamilyContext.RESET)
    check(controller.state.value.page == HostPage.CARD_FAMILY && controller.state.value.cardSession.familyContext == CardFamilyContext.RESET)
    controller.selectManagementCardFamily(CardFamily.SATOCHIP)
    check(controller.state.value.page == HostPage.CARD_RESET)
    controller.cancelCardReset()
    withTimeout(5000) { while (controller.state.value.page != HostPage.CARD_ACTIONS || controller.state.value.busy) delay(1) }
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    controller.endSession()

    // P11 cold-start model resolution: KEYCARD_* always fixes KEYCARD4 regardless of default selected model.
    check(org.oms.signer.explicitModelForSessionAction(org.oms.signer.SessionAction.KEYCARD_MANAGE) == CardModel.KEYCARD4)
    check(org.oms.signer.explicitModelForSessionAction(org.oms.signer.SessionAction.KEYCARD_RESET) == CardModel.KEYCARD4)
    check(org.oms.signer.explicitModelForSessionAction(org.oms.signer.SessionAction.SATOCHIP_INIT) == null)
    check(org.oms.signer.explicitModelForSessionAction(org.oms.signer.SessionAction.SATOCHIP_RESET) == null)
}
