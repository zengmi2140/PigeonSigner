package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork

fun main() = runBlocking {
    check(!sessionContentReady(false, HostPage.HOME, false, false))
    check(!sessionContentReady(true, HostPage.HOME, true, true))
    check(sessionContentReady(true, HostPage.IMPORT, true, true))
    check(!sessionContentReady(true, HostPage.IMPORT, false, true))
    check(!sessionContentReady(true, HostPage.IMPORT, true, false))
    check(!sessionContentReady(true, HostPage.ENDED, true, true))
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var now = 100L
    var exits = 0
    val controller = SessionController(true, dispatcher, { exits++ })
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    check(controller.state.value.page == HostPage.HOME)
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.SIGNET)
    controller.resetHomeNetworkAfterRecreation(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.SIGNET)
    controller.resetHomeNetworkAfterRecreation()
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    controller.pauseDisplay(); controller.foreground()
    check(controller.state.value.page == HostPage.HOME && exits == 0)
    // On-demand camera permission: HOME and SEED_SCAN dialog keep session alive when no secret exists yet
    controller.updateCameraPermission(false)
    controller.beginImport(); idle()
    check(controller.state.value.page == HostPage.IMPORT)
    controller.showSeedScanner(); idle()
    check(controller.state.value.page == HostPage.SEED_SCAN)
    check(controller.canHostCameraPermissionDialog())
    check(controller.prepareExternalUi())
    controller.updateCameraPermission(false)
    check(controller.state.value.page == HostPage.SEED_SCAN && exits == 0)
    controller.updateCameraPermission(true)
    check(!controller.canHostCameraPermissionDialog())
    controller.leaveScanner()
    check(controller.state.value.page == HostPage.IMPORT)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    controller.beginImport()
    controller.resetHomeNetworkAfterRecreation()
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    for (index in 0 until 11) { controller.pushWord(0u); idle() }
    controller.pushWord(3u); idle()
    check(controller.state.value.seedDraft.wordCount == 12)
    controller.finishWords(); idle()
    check(controller.state.value.page == HostPage.PASSPHRASE_CHOICE)
    val invalid = byteArrayOf(-1)
    controller.choosePassphrase(invalid); idle()
    check(invalid.all { it == 0.toByte() })
    check(controller.state.value.error == HostError.INVALID_PASSPHRASE)
    controller.dismissError()
    val empty = ByteArray(0)
    controller.choosePassphrase(empty)
    controller.requestEnd()
    idle()
    check(controller.state.value.endConfirmation)
    controller.keepSession()
    check(!controller.state.value.endConfirmation)
    check(controller.state.value.fingerprint == "73c5da0a")
    controller.confirmFingerprint(); idle()
    check(controller.state.value.page == HostPage.ACCOUNT)
    check(controller.state.value.wallet == null)
    check(controller.state.value.accountSelection?.types == listOf(
        AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2TR, AccountType.P2WSH,
    )) { "seed account types and order are unchanged" }
    controller.leaveAccountSelection()
    check(controller.state.value.page == HostPage.FINGERPRINT && controller.state.value.accountSelection == null)
    controller.confirmFingerprint()
    controller.applyAccountSelection(0x80000000u, AccountType.P2WPKH)
    check(controller.state.value.page == HostPage.ACCOUNT && controller.state.value.wallet == null)
    controller.applyAccountSelection(0u, AccountType.P2WPKH); idle()
    check(controller.state.value.wallet?.network == AppNetwork.BITCOIN)
    controller.showAccountSettings()
    check(controller.state.value.editingAccount)
    controller.keepAccount()
    check(controller.state.value.page == HostPage.WALLET)
    check(controller.state.value.wallet?.network == AppNetwork.BITCOIN)
    val pendingCamera=java.util.concurrent.CompletableFuture<Unit>()
    check(controller.trackCameraDrain(pendingCamera))
    controller.pauseDisplay()
    check(controller.state.value.page == HostPage.ENDED && !controller.state.value.foreground)
    controller.foreground(); controller.background(); controller.foreground()
    delay(50)
    check(exits==0) {"shutdown did not drain camera work"}
    pendingCamera.complete(Unit)
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(exits == 1)
    check(controller.state.value.page == HostPage.ENDED)
    check(controller.state.value.wallet == null && controller.state.value.fingerprint == null)
    val afterEnd = byteArrayOf(84, 82, 69, 90, 79, 82)
    controller.choosePassphrase(afterEnd)
    check(afterEnd.all { it == 0.toByte() })
    controller.endSession()
    delay(10)
    check(exits == 1)
    val fresh = SessionController(false, dispatcher, { exits++ })
    check(fresh.state.value.page == HostPage.HOME)
    check(fresh.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(fresh.state.value.wallet == null && fresh.state.value.seedDraft.wordCount == 0)
    fresh.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }
    run {
        val nav = SessionController(true, dispatcher, {})
        check(nav.state.value.page == HostPage.HOME)
        nav.showCardTools()
        check(nav.state.value.page == HostPage.CARD_ACTIONS)
        nav.backFromCardActions()
        check(nav.state.value.page == HostPage.HOME)
    }
    run {
        var completed: Boolean? = null
        var finished = 0
        var stopped = 0
        val host = SessionController(true, dispatcher, { finished++ },
            onSessionClosed = { cleaned, _, _ -> completed = cleaned }, onSessionClosing = { stopped++ })
        val drain = java.util.concurrent.CompletableFuture<Unit>()
        check(host.trackCameraDrain(drain))
        host.endSession()
        host.endSession()
        delay(10)
        check(stopped == 1 && finished == 0 && completed == null) { "session exited before camera drain" }
        drain.completeExceptionally(IllegalStateException("test drain failure"))
        withTimeout(5000) { while (finished == 0) delay(1) }
        check(finished == 1 && completed == false) { "failed cleanup was reported as complete" }
    }
    run {
        var completed: Boolean? = null
        var finished = false
        val host = SessionController(true, dispatcher, { finished = true },
            onSessionClosed = { cleaned, _, _ -> completed = cleaned },
            onSessionClosing = { throw IllegalStateException("test platform failure") })
        host.endSession()
        withTimeout(5000) { while (!finished) delay(1) }
        check(completed == false) { "platform cleanup failure was reported as complete" }
    }
    run {
        var completed: Boolean? = null
        var finished = false
        val host = SessionController(true, dispatcher, { finished = true },
            onSessionClosed = { cleaned, _, _ -> completed = cleaned })
        host.registerSecretCleanup { throw IllegalStateException("test buffer cleanup failure") }
        host.endSession()
        withTimeout(5000) { while (!finished) delay(1) }
        check(completed == false) { "buffer cleanup failure was reported as complete" }
    }
    var pending = ByteArray(0)
    var pendingExited = false
    val interrupted = SessionController(true, dispatcher, {
        check(pending.all { it == 0.toByte() })
        pendingExited = true
    })
    suspend fun waitInterrupted() = withTimeout(5000) {
        while (interrupted.state.value.busy) delay(1)
    }
    interrupted.beginImport(); waitInterrupted()
    for (index in 0 until 11) { interrupted.pushWord(0u); waitInterrupted() }
    interrupted.pushWord(3u); waitInterrupted()
    interrupted.finishWords(); waitInterrupted()
    pending = byteArrayOf(84, 82, 69, 90, 79, 82)
    interrupted.choosePassphrase(pending)
    val rejected = byteArrayOf(65, 66)
    interrupted.choosePassphrase(rejected)
    check(rejected.all { it == 0.toByte() })
    interrupted.endSession()
    withTimeout(5000) { while (!pendingExited) delay(1) }
    check(interrupted.state.value.page == HostPage.ENDED)
    check(interrupted.state.value.fingerprint == null && interrupted.state.value.wallet == null)
    val wrongThreadBytes = byteArrayOf(65)
    val wrongThread = Thread {
        try {
            interrupted.choosePassphrase(wrongThreadBytes)
            error("wrong-thread action accepted")
        } catch (_: IllegalStateException) { }
    }
    wrongThread.start()
    wrongThread.join()
    check(wrongThreadBytes.all { it == 0.toByte() })
    val wrongThreadPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val wrongThreadPinAction = Thread {
        try {
            interrupted.submitCardPin(wrongThreadPin)
            error("wrong-thread PIN action accepted")
        } catch (_: IllegalStateException) { }
    }
    wrongThreadPinAction.start()
    wrongThreadPinAction.join()
    check(wrongThreadPin.all { it == 0.toByte() })
    for (airplane in listOf(false, true)) {
        for (wifi in listOf(false, true)) {
            for (bluetooth in listOf(false, true)) {
                for (deviceSecure in listOf(false, true)) {
                    val c = Connectivity(airplane = airplane, wifi = wifi, bluetooth = bluetooth, deviceSecure = deviceSecure)
                    val expected = airplane && !wifi && !bluetooth
                    check(c.offline == expected) {
                        "three-item offline gate mismatch for $c: expected $expected"
                    }
                }
            }
        }
    }
    val gated = SessionController(true, dispatcher, { exits++ })
    gated.updateConnectivity(Connectivity(airplane = true, wifi = true, bluetooth = false, deviceSecure = true))
    check(gated.state.value.page == HostPage.HOME && exits == 2) { "entry pages show the gate instead of ending" }
    gated.beginImport(); gated.showCardFirstTap(); delay(10)
    check(gated.state.value.page == HostPage.HOME && !gated.state.value.busy) { "online entry must be refused" }
    gated.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false, deviceSecure = false))
    check(gated.state.value.page == HostPage.HOME && gated.state.value.connectivity.offline && exits == 2) {
        "3-item offline gate passes without requiring device screen lock"
    }
    gated.beginImport(); withTimeout(5000) { while (gated.state.value.busy) delay(1) }
    check(gated.state.value.page == HostPage.IMPORT)
    check(!gated.canHostDeviceAuthentication()) { "seed import page must never exempt device-auth focus loss" }
    gated.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = true, deviceSecure = true))
    check(gated.state.value.page == HostPage.ENDED && gated.state.value.externalConnection)
    withTimeout(5000) { while (exits != 3) delay(1) }
    val lockChanged = SessionController(true, dispatcher, { exits++ })
    lockChanged.beginImport(); withTimeout(5000) { while (lockChanged.state.value.busy) delay(1) }
    check(lockChanged.state.value.page == HostPage.IMPORT)
    lockChanged.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false, deviceSecure = false))
    check(lockChanged.state.value.page == HostPage.IMPORT && !lockChanged.state.value.externalConnection) {
        "changing screen lock status alone must not terminate a session under 3-item offline gate"
    }
    lockChanged.updateConnectivity(Connectivity(airplane = false, wifi = false, bluetooth = false, deviceSecure = true))
    check(lockChanged.state.value.page == HostPage.ENDED && lockChanged.state.value.externalConnection) {
        "enabling radio mid-session must end the session immediately"
    }
    withTimeout(5000) { while (exits != 4) delay(1) }
    for (event in listOf("focus", "permission", "settings")) {
        var finished = 0
        val partial = SessionController(true, dispatcher, { finished++ })
        partial.updateCameraPermission(true)
        partial.beginImport()
        withTimeout(5000) { while(partial.state.value.busy) delay(1) }
        partial.pushWord(0u)
        withTimeout(5000) { while(partial.state.value.busy) delay(1) }
        val pinBuffer = byteArrayOf(1, 2)
        val unregister = partial.registerSecretCleanup { pinBuffer.fill(0) }
        when(event) {
            "focus" -> partial.pauseDisplay()
            "permission" -> partial.updateCameraPermission(false)
            "settings" -> check(!partial.prepareExternalUi())
        }
        check(pinBuffer.all { it == 0.toByte() })
        check(partial.state.value.page == HostPage.ENDED && partial.state.value.seedDraft.wordCount == 0)
        partial.foreground();partial.beginImport();partial.endSession()
        withTimeout(5000) { while(finished == 0) delay(1) }
        check(finished == 1)
        unregister()
    }
    run {
        // Focus loss while a correction is in flight: the display copy is wiped first and the late read-back is dropped.
        var finished = false
        val words = java.io.File("src/main/assets/bip39-english.txt").readLines()
        val host = SessionController(true, dispatcher, { finished = true })
        suspend fun waitHost() = withTimeout(5000) { while (host.state.value.busy) delay(1) }
        host.beginImport(); waitHost()
        host.startWords(12, words); waitHost()
        repeat(3) { host.selectWord(7); waitHost() }
        val field = SessionController::class.java.getDeclaredField("shownWords").apply { isAccessible = true }
        val display = field.get(host)!!
        val storage = display.javaClass.getDeclaredField("storage").apply { isAccessible = true }.get(display) as ByteArray
        check(storage.any { it != 0.toByte() } && host.displayedWord(2) == 7)
        host.editWord(1); host.selectWord(9)
        check(host.state.value.busy) { "correction finished before focus loss" }
        host.pauseDisplay()
        check(storage.all { it == 0.toByte() } && field.get(host) == null) { "display copy survived focus loss" }
        withTimeout(5000) { while (!finished) delay(1) }
        check(storage.all { it == 0.toByte() } && host.displayedWord(1) == -1) { "late read-back reached the display" }
    }
    for (missing in listOf(false, true)) {
        var failedExit = false
        val host = SessionController(true, dispatcher, { failedExit = true })
        suspend fun waitHost() = withTimeout(5000) { while (host.state.value.busy) delay(1) }
        host.selectHomeNetwork(AppNetwork.BITCOIN)
        host.beginImport(); waitHost()
        repeat(11) { host.pushWord(0u); waitHost() }
        host.pushWord(3u); waitHost(); host.finishWords(); waitHost()
        host.choosePassphrase(byteArrayOf()); waitHost()
        val network = SessionController::class.java.getDeclaredField("sessionNetwork").apply { isAccessible = true }
        if (missing) {
            network.set(host, null)
            host.confirmFingerprint()
        } else {
            host.confirmFingerprint(); waitHost()
            host.applyAccountSelection(0u, AccountType.P2WPKH); waitHost()
            check(host.state.value.wallet?.network == AppNetwork.BITCOIN)
            network.set(host, AppNetwork.SIGNET)
            host.changeAccount(1u)
        }
        withTimeout(5000) { while (!failedExit) delay(1) }
        check(host.state.value.page == HostPage.ENDED && host.state.value.error == HostError.INTERNAL)
        check(host.state.value.wallet == null)
    }
    // Merged multisig cosigner local detection, address result classification, and auto-prefilled default wallet names.
    val localCosigner = org.oms.signer.bindings.PolicyCosignerView(
        path = "m/48h/0h/0h/2h",
        fingerprint = "73c5da0a",
        xpub = "xpub_local",
    )
    val peerCosigner = org.oms.signer.bindings.PolicyCosignerView(
        path = "m/48h/0h/0h/2h",
        fingerprint = "deadbeef",
        xpub = "xpub_peer",
    )
    check(org.oms.signer.ui.isLocalCosigner(localCosigner, "73C5DA0A", "m/48h/0h/0h/2h", "xpub_local"))
    check(!org.oms.signer.ui.isLocalCosigner(peerCosigner, "73C5DA0A", "m/48h/0h/0h/2h", "xpub_local"))
    check(org.oms.signer.ui.classifyAddressResult(loading = true, invalid = false, failed = false, match = null) == org.oms.signer.ui.AddressResultStatus.LOADING)
    check(org.oms.signer.ui.classifyAddressResult(loading = false, invalid = true, failed = false, match = null) == org.oms.signer.ui.AddressResultStatus.INVALID)
    check(org.oms.signer.ui.classifyAddressResult(loading = false, invalid = false, failed = true, match = null) == org.oms.signer.ui.AddressResultStatus.FAILED)
    check(org.oms.signer.ui.classifyAddressResult(loading = false, invalid = false, failed = false, match = null) == org.oms.signer.ui.AddressResultStatus.NOT_FOUND)
    val sampleMatch = org.oms.signer.bindings.AddressMatch(
        chain = org.oms.signer.bindings.AddressChain.RECEIVE,
        index = 0u,
        path = "m/84h/0h/0h/0/0",
        address = "bc1qexample",
    )
    check(org.oms.signer.ui.classifyAddressResult(loading = false, invalid = false, failed = false, match = sampleMatch) == org.oms.signer.ui.AddressResultStatus.MATCHED)
    val sampleKeyBytes = byteArrayOf(0x02) + ByteArray(32) { 0x11 }
    val sampleKeyHex = "02" + "11".repeat(32)
    val cardRecord = CardIdentityRecord(
        key = sampleKeyBytes,
        source = CardIdentityRecordSource.BACKUP,
        model = org.oms.signer.bindings.CardModel.SATOCHIP_V0_16,
        label = "Satochip #1",
    )
    val singleSigAccount = org.oms.signer.bindings.PublicWalletAccount(
        network = AppNetwork.BITCOIN,
        accountType = AccountType.P2WPKH,
        derivationPath = "m/84h/0h/0h",
        masterFingerprint = "73C5DA0A",
        accountXpub = "xpub_dummy",
        multisigDescriptor = null,
    )
    val cardBinding = WalletSignerBinding.BoundCard(sampleKeyHex, org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    val singleEnroll = WalletEnrollmentResult(singleSigAccount, cardBinding, initializedCard = false)
    check(org.oms.signer.ui.defaultWalletProfileName(singleEnroll, listOf(cardRecord), emptyList()) == "Satochip #1 钱包")
    val existingSingle = WalletProfile(
        profileId = java.util.UUID.randomUUID(),
        name = "Satochip #1 钱包",
        account = singleSigAccount,
        signerBinding = cardBinding,
        createdAt = 1L,
    )
    check(org.oms.signer.ui.defaultWalletProfileName(singleEnroll, listOf(cardRecord), listOf(existingSingle)) == "Satochip #1 钱包 #2")
    val multisigEnroll = WalletEnrollmentResult(
        singleSigAccount.copy(accountType = AccountType.P2WSH, multisigDescriptor = "wsh(sortedmulti(2,a,b))#00000000"),
        cardBinding,
        initializedCard = false,
    )
    check(org.oms.signer.ui.defaultWalletProfileName(multisigEnroll, listOf(cardRecord), emptyList()) == "多签钱包 #1")
    val existingMultisig = existingSingle.copy(profileId = java.util.UUID.randomUUID(), name = "多签钱包 #1")
    check(org.oms.signer.ui.defaultWalletProfileName(multisigEnroll, listOf(cardRecord), listOf(existingMultisig)) == "多签钱包 #2")
    println("PASS: native host session, explicit passphrase, input wiping, immediate focus-loss invalidation, no revival, idempotent shutdown fresh state, busy rejection and shutdown during JNI, offline gate and mid-session connection end")
}
