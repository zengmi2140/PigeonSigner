package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityProbe
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.satochipIdentityBackup
import org.oms.signer.bindings.parseSatochipIdentityBackup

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

fun main() = runBlocking {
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
    identifyEntryChecks(dispatcher)
    var exits = 0
    var controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    fun SessionController.enableV012FallbackForTest() {
        val field = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(this) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
        flow.value = flow.value.copy(cardSession = flow.value.cardSession.copy(satochipFirstUseFallback = true, pinAllowed = true))
    }
    controller.selectHomeNetwork(AppNetwork.BITCOIN)
    val cardV012 = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val cardV016 = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH)
    controller.showCardAccountSelection()
    check(controller.state.value.page == HostPage.ACCOUNT && controller.state.value.wallet == null)
    check(controller.state.value.accountSelection?.types == cardV012) { "0.12 card account types and order" }
    controller.leaveAccountSelection()
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.accountSelection == null)
    // SEC-02: Satochip v0.16 uses identity-first zero-PIN probing, so PIN-first account selection must reject it.
    controller.enterCardActions(CardModel.SATOCHIP_V0_16)
    controller.showCardAccountSelection()
    check(controller.state.value.page == HostPage.CARD_ACTIONS) { "0.16 must not bypass zero-PIN identity probe" }
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    controller.showCardAccountSelection()
    check(controller.state.value.accountSelection?.types == cardV012) { "0.12 list returns after 0.16" }
    controller.applyAccountSelection(3u, AccountType.P2TR)
    check(controller.state.value.page == HostPage.ACCOUNT)
    controller.applyAccountSelection(3u, AccountType.P2WSH)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP)
    check(controller.state.value.cardSession.identityKey == null && !controller.state.value.cardSession.cardMode)
    controller.enableV012FallbackForTest()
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

    controller.showCardFirstTap()
    // Explicit 0.12 fallback must be enabled for PIN-first authorizeCardFirstUse when testing 0.12 malformed-status rejection.
    controller.enableV012FallbackForTest()
    val rejectedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(rejectedPin))
    val rejectingChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(rejectingChannel, controller.state.value.cardSession.attemptToken)
    idle()
    check(rejectingChannel.calls == 2 && rejectingChannel.closes >= 1) {
        "first use fallback must stop after SELECT and GET_STATUS when the status is malformed"
    }
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.identityKey == null)
    check(!controller.state.value.cardSession.waitingForTap)
    controller.dismissError()
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)

    // Probe-first Satochip entry fails closed on damaged registry and rejects premature PIN before probe confirmation.
    val satochipFile = MemoryRegistryFile()
    val satochipMac = TestRegistryMacProvider()
    val satochipRegistry = CardIdentityRegistry(satochipFile, satochipMac)
    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = satochipRegistry)
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    satochipFile.bytes = byteArrayOf(0, 1, 2)
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.KEYCARD_REGISTRY && controller.state.value.cardRegistry.damaged) {
        "damaged registry must fail closed before Satochip probe"
    }
    satochipRegistry.reset()
    controller.backFromKeycardRegistry()
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
    val prematureSatochipPin = "1234".toByteArray()
    check(!controller.submitCardPin(prematureSatochipPin) && prematureSatochipPin.all { it == 0.toByte() })
    controller.cancelCardIdentityFlow()

    controller.showCardFirstTap()
    controller.enableV012FallbackForTest()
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
    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider(), signJournal),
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
    val keycardSampleKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    var keycardExits = 0
    var authCalls = 0
    var nextAuthResult = DeviceAuthResult.CANCELLED
    val testAuth = object : DeviceAuthenticator {
        override fun authenticate(title: String, description: String, onResult: (DeviceAuthResult) -> Unit) {
            authCalls++
            onResult(nextAuthResult)
        }
    }
    val keycardRegHost = SessionController(true, dispatcher = dispatcher, exitProcess = { keycardExits++ },
        keycardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider()),
        deviceAuthenticator = testAuth)
    keycardRegHost.enterCardActions(CardModel.KEYCARD4)
    run {
        val field = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(keycardRegHost) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
        flow.value = flow.value.copy(
            page = HostPage.CARD_FINGERPRINT,
            cardSession = flow.value.cardSession.copy(
                identityKey = keycardSampleKeyHex,
                fingerprintPreview = "73c5da0a",
                walletReference = CardWalletReference(
                    "m/84h/0h/0h",
                    "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPj4ZeZXYVUhLv1VMrjPC7PW6V",
                    "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
                    unknownIdentity = true,
                ),
                canRegisterOnFingerprint = true,
            ),
        )
    }
    val storedKeycard = SessionController::class.java.getDeclaredField("keycardRegistry")
        .apply { isAccessible = true }.get(keycardRegHost) as CardIdentityRegistry
    keycardRegHost.registerCurrentCardIdentity("客厅保险柜卡")
    check(authCalls == 1 && keycardRegHost.state.value.cardSession.canRegisterOnFingerprint && !keycardRegHost.state.value.cardSession.registeredNotice) {
        "cancelled device credential check must refuse card registration"
    }
    check(storedKeycard.read().isEmpty()) { "cancelled auth must not write registry" }
    nextAuthResult = DeviceAuthResult.AUTHENTICATED
    keycardRegHost.registerCurrentCardIdentity("客厅保险柜卡")
    check(authCalls == 2 && !keycardRegHost.state.value.cardSession.canRegisterOnFingerprint && keycardRegHost.state.value.cardSession.registeredNotice) {
        "unregistered Keycard can explicitly register on fingerprint confirmation (FIRST_USE_CONFIRMED)"
    }
    check(storedKeycard.read().single().let {
        it.model == CardModel.KEYCARD4 &&
            it.source == CardIdentityRecordSource.FIRST_USE_CONFIRMED &&
            it.keyHex == keycardSampleKeyHex &&
            it.label == "客厅保险柜卡"
    })
    keycardRegHost.endSession()
    withTimeout(5000) { while (keycardExits != 1) delay(1) }
    println("PASS: Keycard first tap rejects premature PIN, protocol failures and stale discovery")

    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    controller.showCardFirstTap()
    controller.enableV012FallbackForTest()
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
    checkSavedProfilesAdvanceInitialPsbtToReview(dispatcher)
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
        val registry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider())
        var exited = false
        val controller = SessionController(true, dispatcher, { exited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun idle() = withTimeout(10000) { while (controller.state.value.busy) delay(1) }

        controller.selectHomeNetwork(AppNetwork.BITCOIN)
        controller.configureEnrollment(enroll = true, temporary = false, policy = null)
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
        check(flow.current.stage == CardInitStage.SETUP_DONE) { flow.current.stage }
        flow.continueToSeed()
        flow.chooseBackup()
        idle()
        flow.showScanner()
        val entry = org.oms.signer.bindings.CardInitBackupEntry()
        repeat(11) { entry.pushWord(0u) }
        entry.pushWord(3u)
        entry.finishWords()
        controller.acceptScannedInitBackup(entry)
        flow.skipPassphrase()
        idle()
        check(flow.current.stage == CardInitStage.FINGERPRINT)
        flow.confirmFingerprint()
        idle()
        if (flow.current.stage == CardInitStage.PIN) {
            flow.submitPin("123456".toByteArray())
            idle()
            flow.acceptRisk()
            idle()
        }
        check(flow.current.stage == CardInitStage.WRITE) { flow.current.stage }
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle()
        check(flow.current.outcome == org.oms.signer.bindings.CardInitOutcome.READBACK_MATCHED) { flow.current.stage }
        val readback = checkNotNull(flow.current.account)
        check(registry.readAll().isEmpty() && controller.takeEnrollmentResult() == null)
        controller.finishCardInit()
        withTimeout(10000) { while (!exited) delay(1) }
        val result = checkNotNull(controller.takeEnrollmentResult())
        check(result.initializedCard && result.validate(AppNetwork.BITCOIN))
        check(result.account.accountXpub == readback.accountXpub && result.account.accountType == AccountType.P2WPKH)
        check((result.binding as WalletSignerBinding.BoundCard).cardModel == model)
        check(registry.readAll().isEmpty())

        val binding = result.binding
        fun decode(hex: String) = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        registry.addFirstUseConfirmed(model, decode(binding.cardIdentityPublicKeyHex))
        val selected = result.copy(initializedCard = false)
        var profileExited = false
        val profileHost = SessionController(true, dispatcher, { profileExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun profileIdle() = withTimeout(10000) { while (profileHost.state.value.busy) delay(1) }
        profileHost.selectHomeNetwork(AppNetwork.BITCOIN)
        profileHost.configureSelectedProfile(selected)
        profileHost.openSavedCardProfile()
        profileIdle()
        check(profileHost.state.value.page == HostPage.PSBT_SCAN && profileHost.state.value.savedProfile &&
            profileHost.state.value.cardSession.cardMode && !profileHost.state.value.cardSession.sessionPin) { profileHost.state.value }
        check(profileHost.state.value.wallet?.path == result.account.derivationPath)
        profileHost.endSession()
        withTimeout(10000) { while (!profileExited) delay(1) }

        // A saved profile whose identity key is not in the on-device registry fails closed before opening.
        val otherKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        check(!otherKey.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true))
        var missingExited = false
        val missingHost = SessionController(true, dispatcher, { missingExited = true }, keycardRegistry = registry,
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
        val wrongHost = SessionController(true, dispatcher, { wrongExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        wrongHost.selectHomeNetwork(AppNetwork.BITCOIN)
        wrongHost.configureSelectedProfile(selected.copy(binding = binding.copy(cardIdentityPublicKeyHex = otherKey)))
        wrongHost.openSavedCardProfile()
        withTimeout(10000) { while (wrongHost.state.value.busy) delay(1) }
        check(wrongHost.state.value.page == HostPage.PSBT_SCAN && wrongHost.state.value.savedProfile &&
            !wrongHost.state.value.cardSession.sessionPin)
        wrongHost.endSession()
        withTimeout(10000) { while (!wrongExited) delay(1) }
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
    val material = entry.choosePassphrase(byteArrayOf(), AppNetwork.SIGNET, 0u)
    val session = material.beginWithSetup(setup)
    var step = session.connect(tap())
    if (step == org.oms.signer.bindings.CardInitStep.AWAITING_IDENTITY) step = session.verifyIdentity()
    if (step == org.oms.signer.bindings.CardInitStep.AWAITING_RISK_CONFIRMATION) session.confirmRisk(true)
    check(session.writeAndVerify() == org.oms.signer.bindings.CardInitStep.COMPLETED)
    session.close(); material.close(); entry.close(); setup.close()
}

/** Opens an unregistered or registered Satochip v0.16 wallet through the SEC-02 zero-PIN probe flow. */
private suspend fun openSatochip016Wallet(
    controller: SessionController,
    simulator: CardInitSimulator,
    registered: Boolean,
    account: UInt = 0u,
    type: AccountType = AccountType.P2WPKH,
) {
    suspend fun idle() = withTimeout(10000) { while (controller.state.value.busy) delay(1) }
    controller.enterCardActions(CardModel.SATOCHIP_V0_12) // deliberately unresolved model before probe
    controller.beginSatochipSign()
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.waitingForTap)
    controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardSession.attemptToken); idle()
    check(controller.selectedCardModel == CardModel.SATOCHIP_V0_16)
    val expectedStatus = if (registered) SatochipIdentityStatus.REGISTERED else SatochipIdentityStatus.UNREGISTERED_V0_16
    check(controller.state.value.cardSession.satochipIdentityStatus == expectedStatus)
    if (registered) {
        check(controller.state.value.cardSession.matchedRecord != null && !controller.state.value.cardSession.canAcceptRisk)
        check(controller.state.value.page == HostPage.ACCOUNT)
    } else {
        check(controller.state.value.cardSession.canAcceptRisk && !controller.state.value.cardSession.verifiedKey.isNullOrBlank())
        controller.acceptUnknownCardRisk()
    }
    check(controller.state.value.page == HostPage.ACCOUNT &&
        controller.state.value.accountSelection?.types == listOf(
            AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH))
    controller.applyAccountSelection(account, type)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardSession.pinAllowed)
    check(controller.submitCardPin("123456".toByteArray()))
    controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardSession.attemptToken); idle()
    check(controller.state.value.page == HostPage.CARD_FINGERPRINT)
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
        val registry = CardIdentityRegistry(regFile, TestRegistryMacProvider())
        var exits = 0
        suspend fun idle(c: SessionController) = withTimeout(10000) { while (c.state.value.busy) delay(1) }

        // 1. Unregistered v0.16: zero-PIN probe extracts Authentikey, session PIN is NOT retained, explicit first-use registration works.
        val unreg = SessionController(true, dispatcher, { exits++ }, keycardRegistry = registry)
        openSatochip016Wallet(unreg, simulator, registered = false)
        check(unreg.state.value.cardSession.canRegisterOnFingerprint &&
            unreg.state.value.cardSession.walletReference?.let {
                it.unknownIdentity && it.path == "m/84h/1h/0h" && it.xpub.isNotBlank() && it.firstReceiveAddress != null
            } == true)
        unreg.registerCurrentCardIdentity()
        check(!unreg.state.value.cardSession.canRegisterOnFingerprint && unreg.state.value.cardSession.registeredNotice)
        check(registry.readFor(CardModel.SATOCHIP_V0_16).single().source == CardIdentityRecordSource.FIRST_USE_CONFIRMED)
        unreg.confirmCardWalletFingerprint()
        check(unreg.state.value.cardSession.walletReference == null)
        check(!unreg.state.value.cardSession.sessionPin) { "unknown session must not retain PIN" }
        unreg.endSession()

        val enrollment = SessionController(true, dispatcher, { exits++ }, keycardRegistry = registry)
        enrollment.selectHomeNetwork(AppNetwork.BITCOIN)
        enrollment.configureEnrollment(enroll = true, temporary = false, policy = null)
        openSatochip016Wallet(enrollment, simulator, registered = true)
        val reference = checkNotNull(enrollment.state.value.cardSession.walletReference)
        check(reference.firstReceiveAddress?.startsWith("bc1") == true)
        val beforeEnrollment = exits
        enrollment.confirmCardWalletFingerprint()
        withTimeout(10000) { while (exits == beforeEnrollment) delay(1) }
        val result = checkNotNull(enrollment.takeEnrollmentResult())
        check(result.validate(AppNetwork.BITCOIN) && result.account.accountXpub == reference.xpub)
        check((result.binding as WalletSignerBinding.BoundCard).cardModel == CardModel.SATOCHIP_V0_16)

        // 2. Registered v0.16 (SEC-05 Option A): neutral path + xpub shown without firstReceiveAddress; setup does not keep PIN.
        val idKey = readSimulator016Identity(simulator)
        val backupQr = org.oms.signer.bindings.satochipIdentityBackup(CardModel.SATOCHIP_V0_16, idKey)
        check(parseSatochipIdentityBackup(backupQr).identityPublicKey.contentEquals(idKey))
        val controller = SessionController(true, dispatcher, { exits++ }, keycardRegistry = registry)
        openSatochip016Wallet(controller, simulator, registered = true)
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

        // 3. Backup scan-recovery & verify-other-card for Satochip via shared unified registry screens.
        val verifyRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider())
        val verifyHost = SessionController(true, dispatcher, {}, keycardRegistry = verifyRegistry)
        verifyHost.enterCardActions(CardModel.SATOCHIP_V0_12)
        verifyHost.showKeycardRegistry()
        check(verifyHost.state.value.page == HostPage.KEYCARD_REGISTRY)
        verifyHost.showKeycardBackupScanner()
        check(verifyHost.state.value.page == HostPage.KEYCARD_SCAN)
        verifyHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Address(backupQr))
        check(verifyHost.state.value.page == HostPage.KEYCARD_RECOVERY &&
            verifyHost.state.value.cardRegistry.selected?.model == CardModel.SATOCHIP_V0_16)
        verifyHost.confirmKeycardBackupSource()
        verifyHost.authorizeCardFirstUse(simulator.tap(), verifyHost.state.value.cardSession.attemptToken); idle(verifyHost)
        check(verifyHost.state.value.page == HostPage.KEYCARD_REGISTRY &&
            verifyHost.state.value.cardRegistry.records.single().source == CardIdentityRecordSource.BACKUP &&
            verifyHost.state.value.cardRegistry.records.single().model == CardModel.SATOCHIP_V0_16)
        verifyHost.beginKeycardVerify()
        check(verifyHost.state.value.page == HostPage.CARD_FIRST_TAP && verifyHost.state.value.cardSession.verifyOnly)
        verifyHost.authorizeCardFirstUse(simulator.tap(), verifyHost.state.value.cardSession.attemptToken); idle(verifyHost)
        check(verifyHost.state.value.cardSession.satochipIdentityStatus == SatochipIdentityStatus.REGISTERED &&
            verifyHost.state.value.cardSession.matchedRecord != null && !verifyHost.state.value.cardSession.canAcceptRisk)
        verifyHost.cancelCardIdentityFlow()
    }
}

private suspend fun identityAccountRace(classpath: String, dispatcher: CoroutineDispatcher) {
    val words = java.io.File("src/main/assets/bip39-english.txt").readLines()
    CardInitSimulator(classpath).use { simulator ->
        val host = object : CardInitHost {
            val queue = ArrayDeque<() -> Unit>()
            override fun checkOwner() = Unit
            override fun available() = true
            override fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit) { queue.add { done(runCatching(work)) } }
            override fun publish(view: CardInitView) = Unit
            override fun leave() = Unit
            override fun end() = Unit
            fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
        }
        val flow = CardInitFlow(FfiCardInitPorts(), host, AppNetwork.SIGNET, CardModel.SATOCHIP_V0_16)
        flow.start(words); flow.waitForTap(); flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        flow.submitPin("123456".toByteArray()); flow.submitPin("123456".toByteArray()); host.drain()
        flow.acceptRisk(); host.drain(); flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        flow.continueToSeed(); flow.chooseGenerate(); host.drain()
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain(); flow.startDisplay(); host.drain()
        val indices = IntArray(24) { flow.displayedWord(it) }
        flow.nextWord()
        for (index in indices) { words[index].take(4).forEach(flow::typeLetter); flow.selectWord(index, flow.current.inputRevision); host.drain() }
        indices.fill(0); flow.skipPassphrase(); host.drain(); flow.acceptRisk(); host.drain()
        flow.onChannel(simulator.tap(), flow.current.tapToken); host.drain()
        check(flow.current.stage == CardInitStage.RESULT)
        flow.close().forEach(CardInitFlow::dispose)

        val raceRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider()).apply {
            addSatochipConfirmed(CardModel.SATOCHIP_V0_16, readSimulator016Identity(simulator), CardIdentityRecordSource.FIRST_USE_CONFIRMED)
        }
        var raceExits = 0
        var restartNotices = 0
        val controller = SessionController(true, dispatcher, { raceExits++ },
            onAccountRestartRequired = { restartNotices++ }, keycardRegistry = raceRegistry)
        openSatochip016Wallet(controller, simulator, registered = true)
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
        val background = SessionController(true, dispatcher, { backgroundExits++ }, keycardRegistry = raceRegistry)
        openSatochip016Wallet(background, simulator, registered = true)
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
        val pinFlow = SessionController(true, dispatcher, { pinExits++ }, keycardRegistry = raceRegistry)
        openSatochip016Wallet(pinFlow, simulator, registered = true)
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
        check(ended.page == HostPage.ENDED && ended.error == null && !ended.cardSession.sessionPin && !ended.cardSession.cardMode &&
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
    val controller = SessionController(true, dispatcher, {}, secretsAllowed = false)
    controller.finishStartupRiskSave(true)
    controller.showCardTools()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    controller.beginCardAction(CardEntryAction.SIGN, emptyList())
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.consumePendingSessionLaunch() == CardEntryAction.SIGN)
    check(controller.consumePendingSessionLaunch() == null)

    // Cross-family signing probe on a blank Satochip 0.12 -> routes to blank-card guide and directly into CARD_INIT.
    val regFile = MemoryRegistryFile()
    val reg = CardIdentityRegistry(regFile, TestRegistryMacProvider())
    val blankSatoHost = SessionController(true, dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    blankSatoHost.configureEnrollment(enroll = true, temporary = false, policy = null)
    blankSatoHost.beginCardSign()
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

    val temporaryCard = SessionController(true, dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    temporaryCard.configureEnrollment(enroll = false, temporary = true, policy = null)
    temporaryCard.beginCardSign()
    temporaryCard.authorizeCardFirstUse(blankSatochip012Channel(), temporaryCard.state.value.cardSession.attemptToken)
    idle(temporaryCard)
    check(temporaryCard.state.value.cardSession.blankGuide != null)
    temporaryCard.startInitFromBlankCard(words)
    check(temporaryCard.state.value.page == HostPage.CARD_FIRST_TAP && reg.readAll().isEmpty())
    temporaryCard.endSession()

    // Cross-family signing probe on a blank Keycard (no identity) -> routes directly into KEYCARD_SETUP.
    val kcSetupJournal = MemorySetupJournal()
    val kcReg = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider(), kcSetupJournal)
    val blankKcHost = SessionController(true, dispatcher, {}, keycardRegistry = kcReg,
        keycardSetupJournal = kcSetupJournal, keycardPendingReset = MemoryPendingReset())
    blankKcHost.configureEnrollment(enroll = true, temporary = false, policy = null)
    blankKcHost.beginCardSign()
    fun blankKeycardChannel(): CardChannel {
        var selectCount = 0
        return object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                selectCount++
                return when (selectCount) {
                    1 -> byteArrayOf(0x6a, 0x82.toByte()) // Satochip SELECT -> absent
                    2 -> byteArrayOf(0x69, 0x85.toByte()) // Keycard main SELECT -> no identity
                    3 -> byteArrayOf(0x69, 0x85.toByte()) // identify_presence main SELECT
                    4 -> byteArrayOf(0x90.toByte(), 0x00) // identify_presence IdentApplet -> empty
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
    val failHost = SessionController(true, dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    failHost.beginCardSign()
    failHost.authorizeCardFirstUse(SatochipSelectChannel(byteArrayOf(0x6a, 0x82.toByte())), failHost.state.value.cardSession.attemptToken)
    idle(failHost)
    check(failHost.state.value.page == HostPage.CARD_FIRST_TAP && failHost.state.value.cardSession.probeFailed)
    failHost.showCardVersionFallback()
    check(failHost.state.value.page == HostPage.CARD_VERSION)
    failHost.chooseCardVersion(CardModel.KEYCARD4, words)
    check(failHost.state.value.page == HostPage.CARD_FIRST_TAP &&
        failHost.selectedCardModel == CardModel.KEYCARD4 && failHost.state.value.cardSession.waitingForTap)
    failHost.cancelCardIdentityFlow()

    // Cross-family management auto-init: no pre-tap family selection, routes Keycard directly to KEYCARD_MANAGE(STATE).
    val autoInitHost = SessionController(true, dispatcher, {}, keycardRegistry = kcReg,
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
    check(autoInitHost.state.value.page == HostPage.KEYCARD_MANAGE &&
        autoInitHost.state.value.keycardManage?.stage == KeycardManageStage.STATE &&
        autoInitHost.state.value.keycardManage?.card?.hasIdentity == false) {
        "auto-init must route Keycard directly to KEYCARD_MANAGE STATE without a second tap"
    }

    // Cross-family management auto-reset: routes Satochip 0.12 directly to CARD_RESET.
    val autoResetHost = SessionController(true, dispatcher, {}, keycardRegistry = reg)
    autoResetHost.showCardTools()
    autoResetHost.beginAutoCardReset()
    check(autoResetHost.state.value.page == HostPage.CARD_IDENTIFY && autoResetHost.state.value.cardIdentify?.waitingForTap == true)
    autoResetHost.identifyCard(blankSatochip012Channel(), autoResetHost.state.value.cardIdentify!!.tapToken)
    idle(autoResetHost)
    check(autoResetHost.state.value.page == HostPage.CARD_RESET &&
        autoResetHost.selectedCardModel == CardModel.SATOCHIP_V0_12)

    // Unregistered 0.12 card: cross-family zero-PIN probe detects 0.12 and blocks PIN input by default until backup import or explicit risk fallback.
    val sessionHost = SessionController(true, dispatcher, {}, keycardRegistry = reg,
        keycardPendingReset = MemoryPendingReset())
    sessionHost.beginCardSign()
    check(sessionHost.state.value.page == HostPage.CARD_FIRST_TAP && sessionHost.state.value.cardSession.waitingForTap)
    val v012Handshake = ("0020c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5" +
        "0047304502206197a41cd5540784259dd6d5b73655b7a794ea640f4113bcc7bae759ecc6b5bf" +
        "0221008b3950e86065ef35e553540f563ef4751a239e887b51517f0c032501e9b536ba" +
        "00473045022100815db1b771f55d200efaf9675dac3f7457c942ccedccf7c7f88023bd3fd5e1b9" +
        "02201d3fd5adcccd40cd4a9ddc5a70d8dc862285dafbeb7128f0f95db2a5cc8db5529000")
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Simulated 0.12 applet: SELECT returns 9000, GET_STATUS (0x3c) returns protocol 0.12 / applet 0.5 / seeded=1 / setup=1 / sc=1, INIT_SECURE_CHANNEL (0x81) returns signed handshake.
    fun v012ProbeChannel() = object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray = when (apdu[1].toInt() and 0xff) {
            0xa4 -> byteArrayOf(0x90.toByte(), 0x00)
            0x3c -> byteArrayOf(0, 12, 0, 5, 0, 0, 0, 0, 0, 1, 1, 1, 0x90.toByte(), 0x00)
            0x81 -> v012Handshake
            else -> byteArrayOf(0x6d, 0x00)
        }
        override fun isConnected() = true
        override fun setTimeout(timeoutMs: UInt) = Unit
        override fun close() = Unit
    }
    sessionHost.authorizeCardFirstUse(v012ProbeChannel(), sessionHost.state.value.cardSession.attemptToken)
    idle(sessionHost)
    check(sessionHost.state.value.cardSession.satochipIdentityStatus == SatochipIdentityStatus.UNREGISTERED_V0_12)
    check(!sessionHost.state.value.cardSession.canAcceptRisk)
    check(!sessionHost.submitCardPin("1234".toByteArray())) { "unregistered 0.12 must refuse PIN before explicit risk fallback or backup import" }
    // Option (a): jump to scan PIGEON-SC1/KC1 backup; leaving returns to cross-family signing probe.
    sessionHost.scanBackupFromProbe()
    check(sessionHost.state.value.page == HostPage.KEYCARD_SCAN)
    sessionHost.leaveScanner()
    check(sessionHost.state.value.page == HostPage.CARD_FIRST_TAP && sessionHost.state.value.cardSession.waitingForTap)
    // Re-probe and take option (b): explicit high-risk 0.12 first-use fallback.
    sessionHost.authorizeCardFirstUse(v012ProbeChannel(), sessionHost.state.value.cardSession.attemptToken)
    idle(sessionHost)
    sessionHost.acceptUnregisteredSatochip012Fallback()
    check(sessionHost.state.value.page == HostPage.ACCOUNT && sessionHost.state.value.cardSession.satochipFirstUseFallback)
    sessionHost.applyAccountSelection(0u, AccountType.P2WPKH)
    check(sessionHost.state.value.page == HostPage.CARD_FIRST_TAP && sessionHost.state.value.cardSession.pinAllowed)
    check(sessionHost.submitCardPin("1234".toByteArray()))
    sessionHost.cancelCardIdentityFlow()

    val initializing = SessionController(true, dispatcher, {}, secretsAllowed = false)
    initializing.finishStartupRiskSave(true)
    initializing.showCardTools()
    initializing.beginCardAction(CardEntryAction.INIT, emptyList())
    check(initializing.state.value.page == HostPage.CARD_ACTIONS) { "init identifies inside its own flow" }
    check(initializing.consumePendingSessionLaunch() == CardEntryAction.INIT)

    val cancelledPage = SessionController(true, dispatcher, {}, secretsAllowed = false)
    cancelledPage.finishStartupRiskSave(true)
    cancelledPage.showCardTools()
    cancelledPage.beginCardAction(CardEntryAction.RESET, emptyList())
    check(cancelledPage.state.value.page == HostPage.CARD_ACTIONS) { "reset identifies inside its own flow" }
    println("PASS: cross-family zero-PIN probe, blank-card init routing, manual fallback, 0.12 PIN block & backup scan checks")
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
    var secureChannelCommands = 0
    return object : CardChannel {
        override fun transmit(apdu: ByteArray): ByteArray {
            if ((apdu[1].toInt() and 0xff) == 0x82) {
                secureChannelCommands++
                if (secureChannelCommands >= disconnectAt) {
                    throw org.oms.signer.bindings.CardChannelException.Disconnected()
                }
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
        val registry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider())
        var initExited = false
        val initHost = SessionController(true, dispatcher, { initExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun idle(host: SessionController) = withTimeout(10000) { while (host.state.value.busy) delay(1) }

        initHost.selectHomeNetwork(AppNetwork.SIGNET)
        initHost.configureEnrollment(enroll = true, temporary = false, policy = null)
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
        flow.continueToSeed()
        flow.chooseBackup()
        idle(initHost)
        flow.showScanner()
        val entry = org.oms.signer.bindings.CardInitBackupEntry()
        repeat(11) { entry.pushWord(0u) }
        entry.pushWord(3u)
        entry.finishWords()
        initHost.acceptScannedInitBackup(entry)
        flow.skipPassphrase()
        idle(initHost)
        flow.confirmFingerprint()
        idle(initHost)
        if (flow.current.stage == CardInitStage.PIN) {
            flow.submitPin("123456".toByteArray())
            idle(initHost)
            flow.acceptRisk()
            idle(initHost)
        }
        flow.onChannel(simulator.tap(), flow.current.tapToken)
        idle(initHost)
        initHost.finishCardInit()
        withTimeout(10000) { while (!initExited) delay(1) }
        val profile = checkNotNull(initHost.takeEnrollmentResult()).copy(initializedCard = false)
        val binding = profile.binding as WalletSignerBinding.BoundCard
        fun decode(hex: String) = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        registry.addFirstUseConfirmed(model, decode(binding.cardIdentityPublicKeyHex))

        val psbt = java.io.File("build/generated/binding-fixtures/single-sig-p2wpkh-3-ALL.psbt").readBytes()

        // 1. Saved profile wrong-card tap stops at Step 1 handshake with zero encrypted PIN APDU.
        val otherKey = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        check(!otherKey.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true))
        registry.addFirstUseConfirmed(model, decode(otherKey))
        var wrongExited = false
        val wrongHost = SessionController(true, dispatcher, { wrongExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        wrongHost.selectHomeNetwork(AppNetwork.SIGNET)
        wrongHost.configureSelectedProfile(profile.copy(binding = binding.copy(cardIdentityPublicKeyHex = otherKey)))
        wrongHost.openSavedCardProfile()
        idle(wrongHost)
        check(wrongHost.state.value.page == HostPage.PSBT_SCAN && !wrongHost.state.value.cardSession.sessionPin)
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
        check(wrongHost.state.value.error == HostError.INVALID_CARD_IDENTITY) { wrongHost.state.value }
        check(secureCommandsSent == 0) { "wrong card must abort at handshake before sending any PIN APDU on $model" }
        check(!wrongHost.state.value.cardSession.sessionPin)
        wrongHost.endSession()
        withTimeout(10000) { while (!wrongExited) delay(1) }

        // 2. Real saved profile: 0-tap open -> offline review -> cancel -> interrupt after PIN -> resume -> Export burns PIN.
        var hostExited = false
        val host = SessionController(true, dispatcher, { hostExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.configureSelectedProfile(profile)
        host.openSavedCardProfile()
        idle(host)
        check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.savedProfile &&
            host.state.value.cardSession.cardMode && !host.state.value.cardSession.sessionPin)
        host.leaveScanner()
        check(host.state.value.page == HostPage.WALLET && !host.state.value.cardSession.sessionPin)
        host.showPsbtScanner()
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

        // 3. Reopening the saved profile requires fresh per-transaction PIN (no cross-tx PIN retention).
        var secondExited = false
        val secondHost = SessionController(true, dispatcher, { secondExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        secondHost.selectHomeNetwork(AppNetwork.SIGNET)
        secondHost.configureSelectedProfile(profile)
        secondHost.openSavedCardProfile(); idle(secondHost)
        secondHost.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle(secondHost)
        val review2 = checkNotNull(secondHost.state.value.transaction.review)
        secondHost.confirmAndSign(review2.sessionId, review2.transactionId); idle(secondHost)
        check(secondHost.state.value.page == HostPage.CARD_REAUTHORIZE && !secondHost.state.value.cardSession.sessionPin &&
            !secondHost.state.value.cardSession.waitingForTap)
        check(secondHost.submitCardPin("123456".toByteArray()))
        secondHost.authorizeCardIdentity(simulator.tap(), secondHost.state.value.cardSession.attemptToken)
        idle(secondHost)
        check(secondHost.state.value.page == HostPage.SIGNED_QR && !secondHost.state.value.cardSession.sessionPin)
        secondHost.endSession()
        withTimeout(10000) { while (!secondExited) delay(1) }

        // 4. Initial PSBT handoff (via global scan), Tier B reauthorize/interrupted PIN wipe, Tier C SIGNED_QR preservation,
        //    and offline-gate breach termination across Tier C.
        var thirdExited = false
        val thirdHost = SessionController(true, dispatcher, { thirdExited = true }, keycardRegistry = registry,
            keycardPendingReset = MemoryPendingReset())
        suspend fun thirdIdle() = withTimeout(10000) { while (thirdHost.state.value.busy) delay(1) }
        thirdHost.selectHomeNetwork(AppNetwork.SIGNET)
        thirdHost.configureSelectedProfile(profile)
        thirdHost.configureInitialPsbt(psbt)
        thirdHost.openSavedCardProfile(); thirdIdle()
        val autoReview = checkNotNull(thirdHost.state.value.transaction.review) {
            "configureInitialPsbt must advance saved profile straight into HostPage.REVIEW"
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
        thirdHost.authorizeCardIdentity(disconnectAfterPinChannel(simulator.tap()), thirdHost.state.value.cardSession.attemptToken)
        thirdIdle()
        check(thirdHost.state.value.page == HostPage.INTERRUPTED && thirdHost.state.value.cardSession.sessionPin &&
            thirdWallet.hasCardSessionPin())
        // Tier B background while INTERRUPTED retains tx progress but wipes kept session PIN in Rust & Kotlin.
        thirdHost.background()
        delay(100)
        check(!thirdExited && thirdHost.state.value.page == HostPage.INTERRUPTED &&
            !thirdHost.state.value.cardSession.sessionPin && !thirdWallet.hasCardSessionPin())
        thirdHost.foreground()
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
        // Any offline-gate breach ends even Tier C immediately.
        thirdHost.updateConnectivity(Connectivity(airplane = false, wifi = false, bluetooth = false))
        withTimeout(10000) { while (!thirdExited) delay(1) }
        check(thirdHost.state.value.page == HostPage.ENDED && thirdHost.state.value.externalConnection)

        // 5. HomeQrRouter, HomeCardTapRouter, and beginCardBackupRecovery end-to-end checks.
        if (model == CardModel.SATOCHIP_V0_16) {
            val savedProfile = WalletProfile(
                profileId = java.util.UUID.randomUUID(),
                name = "Satochip Signet",
                account = profile.account,
                signerBinding = profile.binding,
                createdAt = 1L,
            )
            val otherXpub = "tpubDEGxxCkqJ7NehtcFf28E7NmuaBB96orBxuCP97Vznxk9wSMmv8SZLKRYWV7HHjbcaxGErSxapum8qE6qS2FeDkcjPNdBxByL6xyFciLnsWj"
            val otherProfile = savedProfile.copy(
                profileId = java.util.UUID.randomUUID(),
                name = "Other Wallet",
                account = profile.account.copy(masterFingerprint = "DEADBEEF", accountXpub = otherXpub),
            )
            check(HomeQrRouter.routePsbt(byteArrayOf(1, 2, 3), listOf(savedProfile)) is HomeQrRoute.Rejected)
            check(HomeQrRouter.routePsbt(psbt, emptyList()) is HomeQrRoute.PsbtNoMatch)
            val single = HomeQrRouter.routePsbt(psbt, listOf(savedProfile, otherProfile))
            check(single is HomeQrRoute.PsbtSingleMatch && single.profile == savedProfile && single.signable)
            val duplicate = savedProfile.copy(profileId = java.util.UUID.randomUUID(), name = "Copy")
            val multi = HomeQrRouter.routePsbt(psbt, listOf(savedProfile, duplicate))
            check(multi is HomeQrRoute.PsbtMultipleMatches && multi.profiles.size == 2)

            val ownAddress = org.oms.signer.bindings.PublicWallet.restore(savedProfile.account).use {
                it.address(org.oms.signer.bindings.AddressChain.RECEIVE, 0u)
            }
            val found = HomeQrRouter.routeAddress(ownAddress, AppNetwork.SIGNET, listOf(otherProfile, savedProfile))
            check(found is HomeQrRoute.AddressFound && found.profile == savedProfile && found.match.index == 0u)
            val missing = HomeQrRouter.routeAddress(ownAddress, AppNetwork.SIGNET, listOf(otherProfile))
            check(missing is HomeQrRoute.AddressNotFound && missing.searchedWalletNames == listOf("Other Wallet"))

            val sparrowJson = java.io.File("../test-vectors/psbt/multisig-sparrow.json").readText()
            val p2wshLine = Regex(""""policy"\s*:\s*"(wsh\(sortedmulti\(2,[^"]+)"""").find(sparrowJson)!!.groupValues[1]
            val cosigner0Xpub = "tpubDEGxxCkqJ7NehtcFf28E7NmuaBB96orBxuCP97Vznxk9wSMmv8SZLKRYWV7HHjbcaxGErSxapum8qE6qS2FeDkcjPNdBxByL6xyFciLnsWj"
            val mfpHintProfile = WalletProfile(
                profileId = java.util.UUID.randomUUID(),
                name = "SingleSig MFP",
                account = org.oms.signer.bindings.PublicWalletAccount(
                    AppNetwork.SIGNET, AccountType.P2WPKH, "m/84h/1h/0h", "7375080B",
                    profile.account.accountXpub, null,
                ),
                signerBinding = WalletSignerBinding.SeedOnDemand,
                createdAt = 1L,
            )
            val exactProfile = mfpHintProfile.copy(
                profileId = java.util.UUID.randomUUID(),
                name = "BIP48 Cosigner",
                account = org.oms.signer.bindings.PublicWalletAccount(
                    AppNetwork.SIGNET, AccountType.P2WSH, "m/48h/1h/0h/2h", "7375080B",
                    cosigner0Xpub, null,
                ),
            )
            val canonicalP2wsh = org.oms.signer.bindings.inspectMultisigAuto(p2wshLine, byteArrayOf()).policy.descriptor
            val alreadyMultisig = exactProfile.copy(
                profileId = java.util.UUID.randomUUID(),
                name = "Saved Multisig",
                account = exactProfile.account.copy(multisigDescriptor = canonicalP2wsh),
            )
            val policyRoute = HomeQrRouter.routePolicy(p2wshLine, byteArrayOf(), listOf(mfpHintProfile, exactProfile, alreadyMultisig))
            check(policyRoute is HomeQrRoute.PolicyInspected &&
                policyRoute.network == AppNetwork.SIGNET &&
                policyRoute.exactMatchedProfiles == listOf(exactProfile) &&
                policyRoute.fingerprintHintProfiles == listOf(mfpHintProfile) &&
                policyRoute.alreadySavedProfiles == listOf(alreadyMultisig)) {
                "unexpected policyRoute: $policyRoute (canonical=${runCatching { org.oms.signer.bindings.inspectMultisigAuto(p2wshLine, byteArrayOf()).policy.descriptor }.getOrNull()})"
            }

            val keyHex = profile.binding.cardIdentityPublicKeyHex
            val blankOutcome = StaleCardChannel().let { ch ->
                HomeCardTapRouter.probe(ch, listOf(savedProfile), registry) { _, _, _ ->
                    CardTapProbeSnapshot(CardModel.SATOCHIP_V0_16, org.oms.signer.bindings.CardReadiness.UNINITIALIZED, null)
                }.also { check(ch.closes == 1) }
            }
            check(blankOutcome is HomeCardTapOutcome.BlankCard && blankOutcome.model == CardModel.SATOCHIP_V0_16)

            val singleTap = HomeCardTapRouter.probe(StaleCardChannel(), listOf(savedProfile), registry) { _, _, _ ->
                CardTapProbeSnapshot(CardModel.SATOCHIP_V0_16, org.oms.signer.bindings.CardReadiness.READY, keyHex)
            }
            check(singleTap is HomeCardTapOutcome.SingleBoundWallet && singleTap.profile == savedProfile)

            val multiTap = HomeCardTapRouter.probe(StaleCardChannel(), listOf(savedProfile, duplicate), registry) { _, _, _ ->
                CardTapProbeSnapshot(CardModel.SATOCHIP_V0_16, org.oms.signer.bindings.CardReadiness.READY, keyHex)
            }
            check(multiTap is HomeCardTapOutcome.MultipleBoundWallets && multiTap.profiles.size == 2)

            val unenrolledTap = HomeCardTapRouter.probe(StaleCardChannel(), emptyList(), registry) { _, _, _ ->
                CardTapProbeSnapshot(CardModel.SATOCHIP_V0_16, org.oms.signer.bindings.CardReadiness.READY, keyHex)
            }
            check(unenrolledTap is HomeCardTapOutcome.UnenrolledReadyCard)

            val brokenFile = MemoryRegistryFile().also { it.failRead = true }
            val brokenRegistry = CardIdentityRegistry(brokenFile, TestRegistryMacProvider())
            var probeCalled = false
            val brokenCh = StaleCardChannel()
            val damagedOutcome = HomeCardTapRouter.probe(brokenCh, listOf(savedProfile), brokenRegistry) { _, _, _ ->
                probeCalled = true
                CardTapProbeSnapshot(CardModel.SATOCHIP_V0_16, org.oms.signer.bindings.CardReadiness.READY, keyHex)
            }
            check(damagedOutcome == HomeCardTapOutcome.RegistryDamaged && !probeCalled && brokenCh.closes == 1)

            val recoveryHost = SessionController(true, dispatcher, {}, keycardRegistry = registry)
            val scBackupText = satochipIdentityBackup(
                CardModel.SATOCHIP_V0_16,
                profile.binding.cardIdentityPublicKeyHex
                    .chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            )
            recoveryHost.beginCardBackupRecovery(scBackupText)
            check(recoveryHost.state.value.page == HostPage.KEYCARD_RECOVERY && recoveryHost.state.value.cardRegistry.selected != null)
            recoveryHost.leaveKeycardRecovery()
            check(recoveryHost.state.value.page == HostPage.HOME)
        }

        println("PASS: $model saved-profile zero-tap open, wrong-card zero-PIN, interrupt resume & Export PIN burn")
    }
}

private suspend fun checkSavedProfilesAdvanceInitialPsbtToReview(dispatcher: CoroutineDispatcher) {
    val account = run {
        val seedEntry = org.oms.signer.bindings.SeedEntry()
        try {
            val input = java.io.DataInputStream(java.io.File("build/generated/binding-fixtures/review-words.bin").inputStream())
            try { repeat(12) { seedEntry.pushWord(input.readUnsignedShort().toUShort()) } } finally { input.close() }
            seedEntry.finishWords()
            val fp = seedEntry.choosePassphrase(ByteArray(0))
            seedEntry.confirmWithType(fp, AppNetwork.SIGNET, 0u, AccountType.P2WPKH).let { wallet ->
                try { wallet.confirmedProfileAccount() } finally { wallet.endSession(); wallet.close() }
            }
        } finally {
            seedEntry.close()
        }
    }
    val psbt = java.io.File("build/generated/binding-fixtures/review.psbt").readBytes()
    suspend fun idle(host: SessionController) = withTimeout(10000) { while (host.state.value.busy) delay(1) }

    var seedExits = 0
    val seedHost = SessionController(true, dispatcher, { seedExits++ })
    seedHost.selectHomeNetwork(AppNetwork.SIGNET)
    seedHost.configureSelectedProfile(WalletEnrollmentResult(account, WalletSignerBinding.SeedOnDemand))
    seedHost.configureInitialPsbt(psbt)
    seedHost.openSavedSeedProfile(); idle(seedHost)
    check(seedHost.state.value.page == HostPage.REVIEW && seedHost.state.value.transaction.review != null) {
        "configureInitialPsbt must advance saved SeedOnDemand profile straight into HostPage.REVIEW"
    }
    seedHost.endSession()
    withTimeout(5000) { while (seedExits == 0) delay(1) }

    val cardKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val cardKey = cardKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val registry = CardIdentityRegistry(MemoryRegistryFile(), TestRegistryMacProvider()).apply {
        addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey)
    }
    var cardExits = 0
    val cardHost = SessionController(true, dispatcher, { cardExits++ }, keycardRegistry = registry,
        keycardPendingReset = MemoryPendingReset())
    cardHost.selectHomeNetwork(AppNetwork.SIGNET)
    cardHost.configureSelectedProfile(WalletEnrollmentResult(account, WalletSignerBinding.BoundCard(cardKeyHex, CardModel.SATOCHIP_V0_16)))
    cardHost.configureInitialPsbt(psbt)
    cardHost.openSavedCardProfile(); idle(cardHost)
    check(cardHost.state.value.page == HostPage.REVIEW && cardHost.state.value.transaction.review != null) {
        "configureInitialPsbt must advance saved BoundCard profile straight into HostPage.REVIEW"
    }
    cardHost.endSession()
    withTimeout(5000) { while (cardExits == 0) delay(1) }
}
