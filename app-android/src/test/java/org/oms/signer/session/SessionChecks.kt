package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.SessionResult
import org.oms.signer.afterOfflineLoss
import org.oms.signer.handleSessionBackPress

private fun checkTransactionMessages() {
    for (english in listOf(true, false)) {
        org.oms.signer.i18n.installCardLanguage(english)
        val wrongNetwork = checkNotNull(crossNetworkScanMessage(AppNetwork.BITCOIN, AppNetwork.SIGNET))
        check("Signet" in wrongNetwork && (if (english) "mainnet" else "主网") in wrongNetwork)
        check(crossNetworkScanMessage(AppNetwork.SIGNET, AppNetwork.SIGNET) == null)
        val forged = transactionRejection("forged_claim", "第 12 个输出声称属于当前钱包").reason
        check((if (english) "Output 12" else "第 12 个输出") in forged)
        val strict = transactionRejection("missing_full_prevtx", "第 3 个输入缺少完整前序交易").reason
        check((if (english) "Input 3" else "第 3 个输入") in strict)
        check((if (english) "Strict fee verification" else "严格手续费核验") in strict)
        val unsupported = transactionRejection("unknown", "unknown").reason
        check("unknown" !in unsupported)
        val messages = listOf(
            "malformed", "unsupported_version", "v2_field_in_v0", "too_large", "no_inputs", "no_outputs",
            "missing_utxo", "missing_full_prevtx", "utxo_mismatch", "conflicting_utxo_amounts",
            "repeated_unverified_tx", "amount_out_of_range", "negative_fee", "unsupported_sighash",
            "path_outside_wallet", "forged_claim", "duplicate_claim", "unexpected_script", "already_finalized",
            "nonzero_op_return", "undisplayable_output", "policy_required", "no_signable_inputs",
            "invalid_partial_signature", "not_owned",
        ).map { code ->
            val result = transactionRejection(code, "unrecognized native diagnostic")
            check(result.code == code && result.reason != unsupported)
            check(result.reason.isNotBlank() && "diagnostic" !in result.reason)
            check(result.reason.any { it in '一'..'龥' } != english)
            result.reason
        }
        check(messages.distinct().size == messages.size)
        val repeat = transactionRejection("repeated_unverified_tx", "").reason
        check((if (english) "won’t sign it again" else "禁止重复签名") in repeat)
        val tampered = transactionRejection("conflicting_utxo_amounts", "").reason
        check((if (english) "tampered" else "篡改") in tampered)
        check("unknown" !in signingRejection("unknown"))
        check("42" in signingRejection("signature for item 42 does not verify against the expected public key"))
        val refused = signingRejection("backend refused item 17: device rejected the request")
        check("17" in refused && (if (english) "refused to sign" else "拒绝签名") in refused)
        check(signingRejection(null) == signingRejection("unknown"))
        check(signingRejection("backend error: backend timed out") != signingRejection(null))
    }
}

fun main() = runBlocking {
    checkTransactionMessages()
    check(!sessionContentReady(false, HostPage.HOME, false, false))
    check(!sessionContentReady(true, HostPage.HOME, true, true))
    check(sessionContentReady(true, HostPage.CARD_FIRST_TAP, true, true))
    check(!sessionContentReady(true, HostPage.CARD_FIRST_TAP, false, true))
    check(!sessionContentReady(true, HostPage.CARD_FIRST_TAP, true, false))
    check(!sessionContentReady(true, HostPage.ENDED, true, true))
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val registry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
    var exits = 0
    val controller = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
    controller.selectHomeNetwork(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.SIGNET)
    controller.resetHomeNetworkAfterRecreation(AppNetwork.SIGNET)
    check(controller.state.value.homeNetwork == AppNetwork.SIGNET)
    controller.resetHomeNetworkAfterRecreation()
    check(controller.state.value.homeNetwork == AppNetwork.BITCOIN)
    controller.pauseDisplay(); controller.foreground()
    check(controller.state.value.page == HostPage.HOME && exits == 0)
    // On-demand camera permission: HOME keeps session alive when no secret exists yet.
    controller.updateCameraPermission(false)
    controller.beginCardReset()
    check(controller.state.value.page == HostPage.CARD_RESET)
    controller.requestEnd()
    check(controller.state.value.endConfirmation)
    controller.keepSession()
    check(!controller.state.value.endConfirmation)
    controller.cardReset.waitForTap()
    check(controller.state.value.cardReset?.waitingForTap == true)
    val pendingCamera = java.util.concurrent.CompletableFuture<Unit>()
    check(controller.trackCameraDrain(pendingCamera))
    controller.pauseDisplay()
    check(controller.state.value.page == HostPage.CARD_RESET && !controller.state.value.foreground)
    check(controller.state.value.cardReset?.waitingForTap == false)
    controller.endSession()
    check(controller.state.value.page == HostPage.ENDED && !controller.state.value.foreground)
    controller.foreground(); controller.background(); controller.foreground()
    delay(50)
    check(exits == 0) { "shutdown did not drain camera work" }
    pendingCamera.complete(Unit)
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(exits == 1)
    check(controller.state.value.page == HostPage.ENDED)
    check(controller.state.value.wallet == null && controller.state.value.fingerprint == null)
    controller.endSession()
    delay(10)
    check(exits == 1)

    val fresh = SessionController(dispatcher, { exits++ })
    check(fresh.state.value.page == HostPage.HOME)
    check(fresh.state.value.homeNetwork == AppNetwork.BITCOIN)
    check(fresh.state.value.wallet == null)
    fresh.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }

    for (cleanupFails in listOf(false, true)) {
        var finished = false
        var observed: Pair<Boolean, SessionEndReason>? = null
        lateinit var host: SessionController
        host = SessionController(dispatcher, { finished = true },
            onSessionClosed = { cleaned, _, _ -> observed = cleaned to host.sessionEndReason },
            onSessionClosing = { if (cleanupFails) error("injected cleanup failure") })
        host.endSession(internalError = true)
        withTimeout(5000) { while (!finished) delay(1) }
        check(observed == (!cleanupFails to SessionEndReason.INTERNAL_ERROR))
    }

    run {
        val nav = SessionController(dispatcher, {})
        check(nav.state.value.page == HostPage.HOME)
        nav.showCardTools()
        check(nav.state.value.page == HostPage.CARD_ACTIONS)
        nav.backFromCardActions()
        check(nav.state.value.page == HostPage.HOME)
    }

    // 1B: confirmTemporaryCardWallet lands on WALLET as a temporary card session without saving enrollment.
    run {
        val publicAccount = org.oms.signer.bindings.CardInitBackupEntry().use { entry ->
            repeat(11) { entry.pushWord(0u) }
            entry.pushWord(3u)
            entry.finishWords()
            entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u).use { material ->
                val info = material.account()
                PublicWalletAccount(
                    network = AppNetwork.BITCOIN,
                    accountType = AccountType.P2WPKH,
                    derivationPath = info.path,
                    masterFingerprint = info.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
                    accountXpub = info.accountXpub,
                    multisigDescriptor = null,
                )
            }
        }
        val key = byteArrayOf(
            0x02, 0x79, 0xbe.toByte(), 0x66, 0x7e, 0xf9.toByte(), 0xdc.toByte(), 0xbb.toByte(),
            0xac.toByte(), 0x55, 0xa0.toByte(), 0x62, 0x95.toByte(), 0xce.toByte(), 0x87.toByte(), 0x0b,
            0x07, 0x02, 0x9b.toByte(), 0xfc.toByte(), 0xdb.toByte(), 0x2d, 0xce.toByte(), 0x28,
            0xd9.toByte(), 0x59, 0xf2.toByte(), 0x81.toByte(), 0x5b, 0x16, 0xf8.toByte(), 0x17, 0x98.toByte(),
        )
        val exitActions = listOf<(SessionController) -> Unit>(
            { it.endSession() },
            { it.pauseDisplay() },
            { it.updateConnectivity(Connectivity(airplane = false, wifi = false, bluetooth = false)) },
        )
        for (exitAction in exitActions) {
            var finished = false
            val tempHost = SessionController(dispatcher, { finished = true })
            tempHost.selectHomeNetwork(AppNetwork.BITCOIN)
            tempHost.configureEnrollment(enroll = true, policy = null)
            val session = org.oms.signer.bindings.WalletSession.openCardProfile(publicAccount, CardModel.SATOCHIP_V0_16, key)
            tempHost.sessionNetwork = AppNetwork.BITCOIN
            tempHost.cardCandidate = CardTapResult(session, session.snapshot(), null, null, "73c5da0a", null)
            tempHost.update { it.copy(page = HostPage.CARD_FINGERPRINT) }
            tempHost.confirmTemporaryCardWallet()
            check(tempHost.state.value.page == HostPage.WALLET)
            check(!tempHost.state.value.enrollingWallet && tempHost.state.value.temporaryCard)
            val unexpectedFinish = { error("temporary wallet must request confirmation before finishing") }
            handleSessionBackPress(tempHost, unexpectedFinish)
            check(tempHost.state.value.isTemporaryWalletExit)
            handleSessionBackPress(tempHost, unexpectedFinish)
            check(!tempHost.state.value.endConfirmation && tempHost.state.value.wallet != null)
            handleSessionBackPress(tempHost, unexpectedFinish)
            exitAction(tempHost)
            withTimeout(5000) { while (!finished) delay(1) }
            check(tempHost.state.value.page == HostPage.ENDED && tempHost.state.value.wallet == null)
            check(tempHost.completedEnrollment == null && tempHost.confirmedEnrollment == null)
        }
    }

    run {
        var completed: Boolean? = null
        var finished = 0
        var stopped = 0
        val host = SessionController(dispatcher, { finished++ },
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
        val host = SessionController(dispatcher, { finished = true },
            onSessionClosed = { cleaned, _, _ -> completed = cleaned },
            onSessionClosing = { throw IllegalStateException("test platform failure") })
        host.endSession()
        withTimeout(5000) { while (!finished) delay(1) }
        check(completed == false) { "platform cleanup failure was reported as complete" }
    }
    run {
        var completed: Boolean? = null
        var finished = false
        val host = SessionController(dispatcher, { finished = true },
            onSessionClosed = { cleaned, _, _ -> completed = cleaned })
        host.registerSecretCleanup { throw IllegalStateException("test buffer cleanup failure") }
        host.endSession()
        withTimeout(5000) { while (!finished) delay(1) }
        check(completed == false) { "buffer cleanup failure was reported as complete" }
    }

    val wrongThreadPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val wrongThreadPinAction = Thread {
        try {
            controller.submitCardPin(wrongThreadPin)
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

    val interrupted = SessionResult(
        cleaned = true, cardModel = CardModel.SATOCHIP_V0_12, interrupted = false,
        initializationFinished = true, openProfileId = java.util.UUID(1, 2), resetResultUnknown = true,
    ).afterOfflineLoss()
    check(interrupted.interrupted && interrupted.endReason == SessionEndReason.INTERRUPTED)
    check(interrupted.resetResultUnknown && interrupted.cleaned && !interrupted.initializationFinished)
    check(interrupted.cardModel == null && interrupted.openProfileId == null)
    for (page in listOf(HostPage.HOME, HostPage.CARD_IDENTIFY, HostPage.KEYCARD_REGISTRY, HostPage.KEYCARD_DETAIL)) {
        var terminated = 0
        val child = SessionController(dispatcher, { terminated++ }, keycardRegistry = registry)
        child.update { it.copy(page = page) }
        child.updateConnectivity(Connectivity(airplane = true, wifi = true, bluetooth = false))
        check(child.state.value.page == HostPage.ENDED && child.state.value.externalConnection)
        child.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
        check(child.state.value.page == HostPage.ENDED)
        withTimeout(5000) { while (terminated != 1) delay(1) }
    }

    val gated = SessionController(dispatcher, { exits++ }, keycardRegistry = registry, secretsAllowed = false)
    gated.updateConnectivity(Connectivity(airplane = true, wifi = true, bluetooth = false, deviceSecure = true))
    check(gated.state.value.page == HostPage.HOME && exits == 2) { "entry pages show the gate instead of ending" }
    gated.beginCardSign(CardModel.SATOCHIP_V0_12); delay(10)
    check(gated.state.value.page == HostPage.HOME && !gated.state.value.busy) { "online entry must be refused" }
    gated.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false, deviceSecure = false))
    check(gated.state.value.page == HostPage.HOME && gated.state.value.connectivity.offline && exits == 2) {
        "3-item offline gate passes without requiring device screen lock"
    }
    val active = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
    active.beginCardSign(CardModel.SATOCHIP_V0_12)
    check(active.state.value.page == HostPage.CARD_FIRST_TAP)
    check(!active.canHostDeviceAuthentication()) { "card PIN tap page must never exempt device-auth focus loss" }
    active.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = true, deviceSecure = true))
    check(active.state.value.page == HostPage.ENDED && active.state.value.externalConnection)
    withTimeout(5000) { while (exits != 3) delay(1) }

    val lockChanged = SessionController(dispatcher, { exits++ }, keycardRegistry = registry)
    lockChanged.beginCardSign(CardModel.SATOCHIP_V0_12)
    check(lockChanged.state.value.page == HostPage.CARD_FIRST_TAP)
    lockChanged.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false, deviceSecure = false))
    check(lockChanged.state.value.page == HostPage.CARD_FIRST_TAP && !lockChanged.state.value.externalConnection) {
        "changing screen lock status alone must not terminate a session under 3-item offline gate"
    }
    lockChanged.updateConnectivity(Connectivity(airplane = false, wifi = false, bluetooth = false, deviceSecure = true))
    check(lockChanged.state.value.page == HostPage.ENDED && lockChanged.state.value.externalConnection) {
        "enabling radio mid-session must end the session immediately"
    }
    withTimeout(5000) { while (exits != 4) delay(1) }

    for (event in listOf("focus", "permission", "settings")) {
        var finished = 0
        val partial = SessionController(dispatcher, { finished++ }, keycardRegistry = registry)
        partial.updateCameraPermission(true)
        partial.startKeycardWallet(ByteArray(33), List(2048) { "word" })
        partial.cardInit.chooseBackup()
        withTimeout(5000) {
            while (partial.state.value.cardInit?.stage != CardInitStage.BACKUP_WORDS) delay(1)
        }
        val pinBuffer = byteArrayOf(1, 2)
        val unregister = partial.registerSecretCleanup { pinBuffer.fill(0) }
        when (event) {
            "focus" -> partial.pauseDisplay()
            "permission" -> partial.updateCameraPermission(false)
            "settings" -> check(!partial.prepareExternalUi())
        }
        check(pinBuffer.all { it == 0.toByte() })
        check(partial.state.value.page == HostPage.ENDED)
        partial.foreground(); partial.endSession()
        withTimeout(5000) { while (finished == 0) delay(1) }
        check(finished == 1)
        unregister()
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
        model = CardModel.SATOCHIP_V0_16,
        label = "Satochip #1",
    )
    val singleSigAccount = PublicWalletAccount(
        network = AppNetwork.BITCOIN,
        accountType = AccountType.P2WPKH,
        derivationPath = "m/84h/0h/0h",
        masterFingerprint = "73C5DA0A",
        accountXpub = "xpub_dummy",
        multisigDescriptor = null,
    )
    val cardBinding = WalletSignerBinding(sampleKeyHex, CardModel.SATOCHIP_V0_16)
    val singleEnroll = WalletEnrollmentResult(singleSigAccount, cardBinding, initializedCard = false)
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            singleEnroll,
            listOf(cardRecord),
            emptyList(),
            multisigPrefix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "Satochip #1 钱包",
    )
    val existingSingle = WalletProfile(
        profileId = java.util.UUID.randomUUID(),
        name = "Satochip #1 钱包",
        account = singleSigAccount,
        signerBinding = cardBinding,
        createdAt = 1L,
    )
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            singleEnroll,
            listOf(cardRecord),
            listOf(existingSingle),
            multisigPrefix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "Satochip #1 钱包 #2",
    )
    val multisigEnroll = WalletEnrollmentResult(
        singleSigAccount.copy(accountType = AccountType.P2WSH, multisigDescriptor = "wsh(sortedmulti(2,a,b))#00000000"),
        cardBinding,
        initializedCard = false,
    )
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            multisigEnroll,
            listOf(cardRecord),
            emptyList(),
            multisigPrefix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "多签钱包 #1",
    )
    val existingMultisig = existingSingle.copy(profileId = java.util.UUID.randomUUID(), name = "多签钱包 #1")
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            multisigEnroll,
            listOf(cardRecord),
            listOf(existingMultisig),
            multisigPrefix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.chineseString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "多签钱包 #2",
    )
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            singleEnroll,
            listOf(cardRecord),
            emptyList(),
            multisigPrefix = org.oms.signer.i18n.englishString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.englishString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "Satochip #1 wallet",
    )
    check(
        org.oms.signer.ui.defaultWalletProfileName(
            multisigEnroll,
            listOf(cardRecord),
            emptyList(),
            multisigPrefix = org.oms.signer.i18n.englishString(org.oms.signer.R.string.common_multisig_wallet),
            walletSuffix = org.oms.signer.i18n.englishString(org.oms.signer.R.string.wallet_name_suffix),
        ) == "Multisig wallet #1",
    )

    // U6 cross-stage integration regression: WALLET back (both enrolling & temporary), CARD_FINGERPRINT back,
    // cross-network card registry lookup & deletion guard, and barTitle coverage across all HostPages.
    run {
        val validAccount = org.oms.signer.bindings.CardInitBackupEntry().use { entry ->
            repeat(11) { entry.pushWord(0u) }
            entry.pushWord(3u)
            entry.finishWords()
            entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u).use { material ->
                val info = material.account()
                PublicWalletAccount(
                    network = AppNetwork.BITCOIN,
                    accountType = AccountType.P2WPKH,
                    derivationPath = info.path,
                    masterFingerprint = info.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
                    accountXpub = info.accountXpub,
                    multisigDescriptor = null,
                )
            }
        }
        val validCardKey = byteArrayOf(
            0x02, 0x79, 0xbe.toByte(), 0x66, 0x7e, 0xf9.toByte(), 0xdc.toByte(), 0xbb.toByte(),
            0xac.toByte(), 0x55, 0xa0.toByte(), 0x62, 0x95.toByte(), 0xce.toByte(), 0x87.toByte(), 0x0b,
            0x07, 0x02, 0x9b.toByte(), 0xfc.toByte(), 0xdb.toByte(), 0x2d, 0xce.toByte(), 0x28,
            0xd9.toByte(), 0x59, 0xf2.toByte(), 0x81.toByte(), 0x5b, 0x16, 0xf8.toByte(), 0x17, 0x98.toByte(),
        )
        var finished = false
        val enrollHost = SessionController(dispatcher, { finished = true }, keycardRegistry = registry)
        enrollHost.configureEnrollment(enroll = true, policy = null)
        val firstCandidate = org.oms.signer.bindings.WalletSession.openCardProfile(validAccount, CardModel.SATOCHIP_V0_16, validCardKey)
        enrollHost.sessionNetwork = AppNetwork.BITCOIN
        enrollHost.cardCandidate = CardTapResult(firstCandidate, firstCandidate.snapshot(), null, null, "73c5da0a", null)
        enrollHost.update {
            it.copy(
                page = HostPage.CARD_FINGERPRINT,
                cardSession = it.cardSession.copy(selectedFamily = org.oms.signer.bindings.CardFamily.SATOCHIP),
            )
        }
        handleSessionBackPress(enrollHost) { error("CARD_FINGERPRINT back must cancel identity flow, not finish directly") }
        check(enrollHost.state.value.page == HostPage.CARD_FAMILY)
        val secondCandidate = org.oms.signer.bindings.WalletSession.openCardProfile(validAccount, CardModel.SATOCHIP_V0_16, validCardKey)
        val snapshot = secondCandidate.snapshot()
        enrollHost.sessionNetwork = AppNetwork.BITCOIN
        enrollHost.cardCandidate = CardTapResult(secondCandidate, snapshot, null, null, "73c5da0a", null)
        enrollHost.update { it.copy(page = HostPage.WALLET, wallet = snapshot, enrollingWallet = true) }
        handleSessionBackPress(enrollHost) { error("enrolling WALLET back must open exit confirmation sheet") }
        check(enrollHost.state.value.endConfirmation)
        enrollHost.keepSession()
        check(!enrollHost.state.value.endConfirmation && enrollHost.state.value.page == HostPage.WALLET)
        enrollHost.endSession()
        withTimeout(5000) { while (!finished) delay(1) }
        check(enrollHost.state.value.page == HostPage.ENDED)
        secondCandidate.close()
    }

    run {
        val validCardKey = byteArrayOf(
            0x02, 0x79, 0xbe.toByte(), 0x66, 0x7e, 0xf9.toByte(), 0xdc.toByte(), 0xbb.toByte(),
            0xac.toByte(), 0x55, 0xa0.toByte(), 0x62, 0x95.toByte(), 0xce.toByte(), 0x87.toByte(), 0x0b,
            0x07, 0x02, 0x9b.toByte(), 0xfc.toByte(), 0xdb.toByte(), 0x2d, 0xce.toByte(), 0x28,
            0xd9.toByte(), 0x59, 0xf2.toByte(), 0x81.toByte(), 0x5b, 0x16, 0xf8.toByte(), 0x17, 0x98.toByte(),
        )
        val validCardKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        val regStorage = MemoryRegistryFile()
        val regCrypto = TestCardIdentityCrypto()
        val localReg = CardIdentityRegistry(regStorage, regCrypto)
        localReg.addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, validCardKey)
        val record = localReg.readAll().single()
        val signetLinked = WalletProfile(
            profileId = java.util.UUID.randomUUID(),
            name = "Signet 关联钱包",
            account = singleSigAccount.copy(network = AppNetwork.SIGNET, derivationPath = "m/84h/1h/0h"),
            signerBinding = WalletSignerBinding(validCardKeyHex, CardModel.SATOCHIP_V0_16),
            createdAt = 2L,
        )
        val crossHost = SessionController(
            dispatcher,
            {},
            keycardRegistry = localReg,
            queryAssociatedWallets = { model: CardModel, keyHex: String ->
                if (model == CardModel.SATOCHIP_V0_16 && keyHex.equals(validCardKeyHex, ignoreCase = true)) {
                    AssociatedWalletsLookup.Ready(
                        listOf(
                            LinkedWalletSummary(
                                profileId = signetLinked.profileId,
                                name = signetLinked.name,
                                network = AppNetwork.SIGNET,
                                accountType = AccountType.P2WPKH,
                                derivationPath = "m/84h/1h/0h",
                                pendingMultisig = false,
                            ),
                        ),
                    )
                } else AssociatedWalletsLookup.Ready(emptyList())
            },
        )
        crossHost.selectHomeNetwork(AppNetwork.SIGNET)
        check(crossHost.state.value.homeNetwork == AppNetwork.SIGNET)
        crossHost.selectHomeNetwork(AppNetwork.BITCOIN)
        check(crossHost.state.value.homeNetwork == AppNetwork.BITCOIN)
        crossHost.showCardTools()
        check(crossHost.state.value.page == HostPage.CARD_ACTIONS)
        crossHost.showKeycardRegistry()
        check(crossHost.state.value.page == HostPage.KEYCARD_REGISTRY)
        crossHost.showKeycardDetail(record.key, record.model)
        check(crossHost.state.value.page == HostPage.KEYCARD_DETAIL)
        val lookup = crossHost.state.value.cardRegistry.associatedWallets as AssociatedWalletsLookup.Ready
        check(lookup.wallets.single().network == AppNetwork.SIGNET)
        crossHost.openLinkedWallet(lookup.wallets.single())
        check(crossHost.state.value.page == HostPage.KEYCARD_DETAIL)
        check(crossHost.state.value.homeNetwork == AppNetwork.BITCOIN)
        check(crossHost.state.value.cardRegistry.crossNetworkNotice?.contains("设置 → 比特币网络") == true)
        crossHost.dismissCrossNetworkNotice()
        check(crossHost.state.value.cardRegistry.crossNetworkNotice == null)
        crossHost.deleteKeycardRecord()
        check(crossHost.state.value.cardRegistry.deleteBlockedExpandWallets)
        check(localReg.readAll().size == 1)
        handleSessionBackPress(crossHost) {}
        check(crossHost.state.value.page == HostPage.KEYCARD_REGISTRY)
        handleSessionBackPress(crossHost) {}
        check(crossHost.state.value.page == HostPage.CARD_ACTIONS)
        handleSessionBackPress(crossHost) {}
        check(crossHost.state.value.page == HostPage.HOME)
    }

    for (page in HostPage.entries) {
        val sampleState = HostState(page = page)
        org.oms.signer.ui.barTitle(sampleState, { org.oms.signer.i18n.chineseString(it) })
        val exit = sessionExitCopy(sampleState)
        check(exit.sheetTitle.isNotBlank() && exit.confirmLabel.isNotBlank())
    }
    println("PASS: native host session, temporary card wallet (1B), immediate focus-loss invalidation, no revival, idempotent shutdown, offline gate and mid-session connection end")
}
