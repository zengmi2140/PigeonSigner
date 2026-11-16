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
    val fingerprint = parseFingerprintHex("73c5da0a") ?: error("valid fingerprint rejected")
    check(fingerprint.contentEquals(byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)))
    check(fingerprintHex(fingerprint) == "73c5da0a")
    fingerprint.fill(0)
    check(parseFingerprintHex("73c5da0") == null)
    check(parseFingerprintHex("７３c5da0a") == null) { "non-ASCII fingerprint must be rejected" }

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
    controller.selectHomeNetwork(AppNetwork.BITCOIN)
    val cardV012 = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val cardV016 = listOf(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH)
    controller.showCardAccountSelection()
    check(controller.state.value.page == HostPage.ACCOUNT && controller.state.value.wallet == null)
    check(controller.state.value.accountSelection?.types == cardV012) { "0.12 card account types and order" }
    controller.leaveAccountSelection()
    check(controller.state.value.page == HostPage.CARD_ACTIONS && controller.state.value.accountSelection == null)
    // The identified version decides the list: 0.16 adds Taproot before P2WSH.
    controller.enterCardActions(CardModel.SATOCHIP_V0_16)
    controller.showCardAccountSelection()
    check(controller.state.value.accountSelection?.types == cardV016) { "0.16 card account types and order" }
    controller.leaveAccountSelection()
    controller.enterCardActions(CardModel.SATOCHIP_V0_12)
    controller.showCardAccountSelection()
    check(controller.state.value.accountSelection?.types == cardV012) { "0.12 list returns after 0.16" }
    controller.applyAccountSelection(3u, AccountType.P2TR)
    check(controller.state.value.page == HostPage.ACCOUNT)
    controller.applyAccountSelection(3u, AccountType.P2WSH)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP)
    check(controller.state.value.cardIdentityKey == null && !controller.state.value.cardMode)
    val submittedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(submittedPin))
    check(submittedPin.all { it == 0.toByte() })
    val staleToken = controller.state.value.cardAttemptToken
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.state.value.cardIdentityKey == null)
    check(controller.state.value.cardFingerprintPreview == null)
    check(controller.state.value.review == null && controller.state.value.signProgress == null)
    check(controller.state.value.signedPsbt == null && controller.state.value.accountExport == null)
    val staleChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(staleChannel, staleToken)
    check(staleChannel.calls == 0 && staleChannel.closes == 1) {
        "a late first-tap callback must close its channel without sending an APDU"
    }

    controller.showCardFirstTap()
    val rejectedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(rejectedPin))
    val rejectingChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(rejectingChannel, controller.state.value.cardAttemptToken)
    idle()
    check(rejectingChannel.calls == 2 && rejectingChannel.closes >= 1) {
        "first use must stop after SELECT and GET_STATUS when the status is malformed"
    }
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardIdentityKey == null)
    check(!controller.state.value.cardWaitingForTap)
    controller.dismissError()
    controller.cancelCardIdentityFlow()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)

    controller.showCardFirstTap()
    val backgroundPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(backgroundPin))
    check(backgroundPin.all { it == 0.toByte() })
    val backgroundToken = controller.state.value.cardAttemptToken
    controller.background()
    check(!controller.state.value.foreground && controller.state.value.page == HostPage.ENDED)
    check(!controller.state.value.cardWaitingForTap)
    controller.foreground()
    val lateBackgroundChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateBackgroundChannel, backgroundToken)
    check(lateBackgroundChannel.calls == 0 && lateBackgroundChannel.closes == 1) {
        "background must erase the staged PIN and reject the old card callback after foreground"
    }

    withTimeout(5000) { while (exits != 1) delay(1) }
    val pendingReset = MemoryPendingReset()
    val signJournal = MemorySetupJournal()
    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ },
        keycardRegistry = KeycardRegistry(MemoryRegistryFile(), signJournal),
        keycardSetupJournal = signJournal, keycardPendingReset = pendingReset)
    controller.showCardTypes()
    controller.showCardActions(CardModel.KEYCARD4)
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
    check(controller.state.value.page == HostPage.CARD_FIRST_TAP && controller.state.value.cardWaitingForTap)
    val prematurePin = "246810".toByteArray()
    check(!controller.submitCardPin(prematurePin) && prematurePin.all { it == 0.toByte() })
    val invalidSelect = StaleCardChannel()
    controller.authorizeCardFirstUse(invalidSelect, controller.state.value.cardAttemptToken)
    idle()
    check(invalidSelect.calls == 1 && invalidSelect.closes > 0)
    check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE && !controller.state.value.cardWaitingForTap)
    controller.dismissError()
    controller.confirmKeycardIdentity()
    check(controller.state.value.keycardIdentityStatus == null && !controller.state.value.keycardPinAllowed)
    controller.cancelCardIdentityFlow()
    controller.beginKeycardSign()
    val cancelledKeycardTap = controller.state.value.cardAttemptToken
    controller.cancelCardIdentityFlow()
    val lateKeycardTap = StaleCardChannel()
    controller.authorizeCardFirstUse(lateKeycardTap, cancelledKeycardTap)
    check(lateKeycardTap.calls == 0 && lateKeycardTap.closes == 1)
    check(KeycardIdentityStatus.entries.map(::keycardIdentityMessage).distinct().size == KeycardIdentityStatus.entries.size)
    println("PASS: Keycard first tap rejects premature PIN, protocol failures and stale discovery")

    controller = SessionController(true, dispatcher = dispatcher, exitProcess = { exits++ })
    controller.showCardFirstTap()
    val endingPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.submitCardPin(endingPin))
    check(endingPin.all { it == 0.toByte() })
    val endingToken = controller.state.value.cardAttemptToken
    controller.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }
    val lateEndChannel = StaleCardChannel()
    controller.authorizeCardFirstUse(lateEndChannel, endingToken)
    check(lateEndChannel.calls == 0 && lateEndChannel.closes == 1) {
        "session end must reject a late first-tap callback before APDU transmission"
    }
    System.getenv("OMS_SATOCHIP_SIM_CLASSPATH")?.let {
        identityAccountRace(it, dispatcher)
        signingSessionPin(it, dispatcher)
    }
    println("PASS: session first-tap entry, malformed-status rejection before PIN, cancel/background/end PIN wiping, and late callback rejection")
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

/** The signing entry also takes the session PIN state from Rust after a failed tap. */
private suspend fun signingSessionPin(classpath: String, dispatcher: CoroutineDispatcher) {
    CardInitSimulator(classpath).use { simulator ->
        importReviewFixture(simulator)
        var exits = 0
        val controller = SessionController(true, dispatcher, { exits++ })
        suspend fun idle() = withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        controller.enterCardActions(CardModel.SATOCHIP_V0_16)
        controller.showCardAccountSelection(); controller.applyAccountSelection(0u, AccountType.P2WPKH)
        check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardAttemptToken); idle()
        check(controller.state.value.page == HostPage.CARD_FINGERPRINT)
        controller.confirmCardWalletFingerprint()
        val wallet = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            .get(controller) as org.oms.signer.bindings.WalletSession
        val psbt = java.io.File("build/generated/binding-fixtures/review.psbt").readBytes()
        controller.showPsbtScanner(); controller.publicScanResult(org.oms.signer.camera.PublicScanResult.Psbt(psbt)); idle()
        val review = checkNotNull(controller.state.value.review) { "fixture PSBT must belong to the card wallet" }
        controller.confirmReview(review.sessionId, review.transactionId); idle()
        controller.startSigning(review.sessionId, review.transactionId); idle()
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE && controller.state.value.cardSessionPin &&
            controller.state.value.cardWaitingForTap)

        val dropped = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray = throw org.oms.signer.bindings.CardChannelException.Disconnected()
            override fun isConnected() = false
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        controller.authorizeCardIdentity(dropped, controller.state.value.cardAttemptToken); idle()
        check(controller.state.value.error == HostError.CARD_CHANNEL_FAILED &&
            controller.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(wallet.hasCardSessionPin() && controller.state.value.cardSessionPin) {
            "a dropped signing tap keeps the session PIN in Rust and in the UI"
        }
        println("PASS: signing tap dropped; Rust and UI both keep session PIN")

        controller.dismissError(); controller.waitForCardWithSessionPin()
        val malformed = StaleCardChannel()
        controller.authorizeCardIdentity(malformed, controller.state.value.cardAttemptToken); idle()
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE &&
            controller.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(!wallet.hasCardSessionPin() && !controller.state.value.cardSessionPin) {
            "a rejected card status during signing clears the session PIN in Rust and in the UI"
        }
        println("PASS: signing tap rejected; Rust and UI both clear session PIN")

        controller.dismissError()
        check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardIdentity(simulator.tap(), controller.state.value.cardAttemptToken); idle()
        check(controller.state.value.page == HostPage.SIGNED_QR && controller.state.value.cardSessionPin &&
            controller.state.value.signProgress?.let { it.completed == it.total } == true)
        println("PASS: typed PIN after the rejection signs the fixture and restores the session PIN")
        controller.endSession()
        withTimeout(10000) { while (exits == 0) delay(1) }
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

        var raceExits = 0
        var restartNotices = 0
        val controller = SessionController(true, dispatcher, { raceExits++ }, onAccountRestartRequired = { restartNotices++ })
        controller.enterCardActions(CardModel.SATOCHIP_V0_16)
        controller.showCardFirstTap(); check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardFirstUse(simulator.tap(), controller.state.value.cardAttemptToken)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.CARD_FINGERPRINT)
        controller.confirmCardWalletFingerprint()
        check(controller.state.value.wallet!!.account == 0u)
        val walletField = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
        val wallet = walletField.get(controller) as org.oms.signer.bindings.WalletSession
        controller.showAccountSettings(); controller.changeAccount(1u)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.page == HostPage.CARD_REAUTHORIZE)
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
        controller.authorizeCardIdentity(blocked, controller.state.value.cardAttemptToken)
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
        controller.authorizeCardIdentity(malformed, controller.state.value.cardAttemptToken)
        withTimeout(10000) { while (controller.state.value.busy) delay(1) }
        check(controller.state.value.error == HostError.CARD_SECURITY_FAILURE)
        check(!controller.state.value.cardSessionPin && !wallet.hasCardSessionPin())
        check(malformed.calls == 2 && malformed.closes >= 1)
        println("PASS: entered PIN and rejected card status; Rust and UI both clear session PIN")
        controller.dismissError()
        check(controller.submitCardPin("123456".toByteArray()))
        controller.authorizeCardIdentity(simulator.tap(), controller.state.value.cardAttemptToken)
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
        val background = SessionController(true, dispatcher, { backgroundExits++ })
        background.enterCardActions(CardModel.SATOCHIP_V0_16)
        background.showCardFirstTap(); check(background.submitCardPin("123456".toByteArray()))
        background.authorizeCardFirstUse(simulator.tap(), background.state.value.cardAttemptToken)
        withTimeout(10000) { while (background.state.value.busy) delay(1) }
        background.confirmCardWalletFingerprint(); background.showAccountSettings(); background.changeAccount(1u)
        withTimeout(10000) { while (background.state.value.busy) delay(1) }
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
        background.authorizeCardIdentity(backgroundChannel, background.state.value.cardAttemptToken)
        withTimeout(10000) { while (started.count > 0) delay(1) }
        background.cancelCardIdentityFlow(); background.background()
        check(background.state.value.page == HostPage.ENDED && backgroundExits == 0)
        unblock.countDown()
        withTimeout(10000) { while (backgroundExits == 0) delay(1) }
        check(backgroundExits == 1 && background.state.value.page == HostPage.ENDED)

        // The UI session PIN flag follows Rust's answer after a failed tap, not the error type.
        var pinExits = 0
        val pinFlow = SessionController(true, dispatcher, { pinExits++ })
        pinFlow.enterCardActions(CardModel.SATOCHIP_V0_16)
        pinFlow.showCardFirstTap(); check(pinFlow.submitCardPin("123456".toByteArray()))
        pinFlow.authorizeCardFirstUse(simulator.tap(), pinFlow.state.value.cardAttemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        pinFlow.confirmCardWalletFingerprint()
        val pinWallet = walletField.get(pinFlow) as org.oms.signer.bindings.WalletSession
        pinFlow.showAccountSettings(); pinFlow.changeAccount(1u)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        check(pinFlow.state.value.page == HostPage.CARD_REAUTHORIZE && pinFlow.state.value.cardSessionPin &&
            pinFlow.state.value.cardWaitingForTap)
        val dropped = object : CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray = throw org.oms.signer.bindings.CardChannelException.Disconnected()
            override fun isConnected() = false
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        pinFlow.authorizeCardIdentity(dropped, pinFlow.state.value.cardAttemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        check(pinFlow.state.value.error == HostError.CARD_CHANNEL_FAILED)
        check(pinWallet.hasCardSessionPin() && pinFlow.state.value.cardSessionPin) {
            "a dropped tap keeps the session PIN in Rust and in the UI"
        }
        println("PASS: dropped tap; Rust and UI both keep session PIN")

        pinFlow.dismissError(); pinFlow.waitForCardWithSessionPin()
        check(pinFlow.state.value.cardWaitingForTap)
        pinWallet.endSession()
        val endedTap = simulator.tap()
        pinFlow.authorizeCardIdentity(endedTap, pinFlow.state.value.cardAttemptToken)
        withTimeout(10000) { while (pinFlow.state.value.busy) delay(1) }
        // The removed Kotlin mirror kept the flag on SessionEnded; Rust now answers "no PIN".
        check(pinFlow.state.value.error == HostError.SESSION_ENDED && !pinFlow.state.value.cardSessionPin)
        check(runCatching { pinWallet.hasCardSessionPin() }.exceptionOrNull() is org.oms.signer.bindings.SessionException.SessionEnded)
        pinFlow.endSession()
        withTimeout(10000) { while (pinExits == 0) delay(1) }
        val ended = pinFlow.state.value
        check(ended.page == HostPage.ENDED && ended.error == null && !ended.cardSessionPin && !ended.cardMode &&
            ended.wallet == null && ended.cardIdentityKey == null) { "session end resets the whole card UI" }
        println("PASS: SessionEnded clears the UI session PIN; ending the session resets the card UI")
    }
}

/** The entry identifies the Satochip version with one read-only tap; only failure offers the manual page. */
private suspend fun identifyEntryChecks(dispatcher: CoroutineDispatcher) {
    suspend fun idle(controller: SessionController) = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    val v016 = byteArrayOf(0, 16, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x90.toByte(), 0)
    val controller = SessionController(true, dispatcher, {}, secretsAllowed = false)
    controller.finishStartupRiskSave(true)
    controller.showCardTypes()
    controller.showSatochipActions()
    check(controller.state.value.page == HostPage.CARD_ACTIONS)
    check(controller.selectedCardModel == CardModel.SATOCHIP_V0_12) { "unidentified placeholder is not the result" }
    controller.beginCardAction(CardEntryAction.SIGN, emptyList())
    check(controller.state.value.page == HostPage.CARD_IDENTIFY)
    check(controller.state.value.cardIdentify?.action == CardEntryAction.SIGN)
    check(controller.continueCardIdentify() == null) { "nothing continues before identification" }
    controller.waitForCardIdentify()
    val token = checkNotNull(controller.state.value.cardIdentify?.tapToken)
    check(controller.consumePendingSessionLaunch() == null) { "identification must not launch a session" }
    val channel = SatochipSelectChannel(v016)
    controller.identifyCard(channel, token)
    idle(controller)
    check(controller.state.value.cardIdentify?.identified == CardModel.SATOCHIP_V0_16)
    check(controller.selectedCardModel == CardModel.SATOCHIP_V0_16)
    check(channel.closes == 1) { "the identification channel is always closed" }
    controller.showCardVersionFallback()
    check(controller.state.value.page == HostPage.CARD_IDENTIFY) { "a result cannot fall back to the manual page" }
    check(controller.continueCardIdentify() == null) { "the entry hands the action to the session process" }
    check(controller.consumePendingSessionLaunch() == CardEntryAction.SIGN)
    check(controller.consumePendingSessionLaunch() == null)

    // Cancelled taps stay stale and cannot set a version.
    controller.waitForCardIdentify()
    val cancelled = checkNotNull(controller.state.value.cardIdentify?.tapToken)
    controller.onCardAttemptCancelled()
    check(controller.state.value.cardIdentify?.waitingForTap == false && controller.state.value.cardIdentify?.notice != null)
    val late = SatochipSelectChannel(v016)
    controller.identifyCard(late, cancelled)
    idle(controller)
    check(late.closes == 1 && controller.state.value.cardIdentify?.identified == CardModel.SATOCHIP_V0_16)

    // A failed identification is the only route to the manual version page.
    val failed = SessionController(true, dispatcher, {}, secretsAllowed = false)
    failed.finishStartupRiskSave(true)
    failed.showCardTypes()
    failed.showSatochipActions()
    failed.beginCardAction(CardEntryAction.SIGN, emptyList())
    failed.waitForCardIdentify()
    failed.identifyCard(SatochipSelectChannel(byteArrayOf(0x6a, 0x82.toByte())),
        checkNotNull(failed.state.value.cardIdentify?.tapToken))
    idle(failed)
    check(failed.state.value.page == HostPage.CARD_IDENTIFY && failed.state.value.cardIdentify?.identified == null)
    check(!failed.state.value.cardIdentify?.notice.isNullOrBlank()) { "a failed identification explains itself" }
    check(failed.continueCardIdentify() == null)
    failed.showCardVersionFallback()
    check(failed.state.value.page == HostPage.CARD_VERSION)
    failed.chooseCardVersion(CardModel.SATOCHIP_V0_12)
    check(failed.state.value.page == HostPage.CARD_ACTIONS && failed.selectedCardModel == CardModel.SATOCHIP_V0_12)
    failed.beginCardAction(CardEntryAction.SIGN, emptyList())
    check(failed.state.value.page == HostPage.CARD_ACTIONS)
    check(failed.consumePendingSessionLaunch() == CardEntryAction.SIGN)

    // Initiating a card identifies inside its own first read-only tap; the entry hands it over directly.
    val initializing = SessionController(true, dispatcher, {}, secretsAllowed = false)
    initializing.finishStartupRiskSave(true)
    initializing.showCardTypes()
    initializing.showSatochipActions()
    initializing.beginCardAction(CardEntryAction.INIT, emptyList())
    check(initializing.state.value.page == HostPage.CARD_ACTIONS) { "init identifies inside its own flow" }
    check(initializing.consumePendingSessionLaunch() == CardEntryAction.INIT)

    // Cancelling the identification page returns to the actions without a model.
    val cancelledPage = SessionController(true, dispatcher, {}, secretsAllowed = false)
    cancelledPage.finishStartupRiskSave(true)
    cancelledPage.showCardTypes()
    cancelledPage.showSatochipActions()
    cancelledPage.beginCardAction(CardEntryAction.RESET, emptyList())
    check(cancelledPage.state.value.page == HostPage.CARD_ACTIONS) { "reset identifies inside its own flow" }
    println("PASS: read-only identification locks the protocol version, stale taps are dropped and only failure offers the manual page")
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
