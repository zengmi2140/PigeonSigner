package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import com.sparrowwallet.hummingbird.URDecoder
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.HostPage
import org.oms.signer.session.MemoryRegistryFile
import org.oms.signer.session.SessionController
import org.oms.signer.session.TestCardIdentityCrypto
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.bindings.SignSnapshot
import org.oms.signer.bindings.SignState
import org.oms.signer.session.applyTransactionSigningResult
import org.oms.signer.session.transactionObserver
import org.oms.signer.ui.transaction.multisigThresholdText
import org.oms.signer.ui.transaction.signingProgressText
import org.oms.signer.ui.transaction.signingInterruptedText

private const val SIGNING_CARD_KEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun signingTestRegistry(): Pair<CardIdentityRegistry, WalletSignerBinding> {
    val cardKey = SIGNING_CARD_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val registry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        .apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val binding = WalletSignerBinding(SIGNING_CARD_KEY_HEX, CardModel.SATOCHIP_V0_16)
    return registry to binding
}

private fun p2wpkhAccountFromWordsFile(file: File): PublicWalletAccount = CardInitBackupEntry().use { entry ->
    DataInputStream(file.inputStream()).use { words ->
        repeat(12) { entry.pushWord(words.readUnsignedShort().toUShort()) }
    }
    entry.finishWords()
    entry.chooseEmptyPassphrase(AppNetwork.SIGNET, 0u).use { material ->
        val info = material.account()
        PublicWalletAccount(
            network = AppNetwork.SIGNET,
            accountType = AccountType.P2WPKH,
            derivationPath = info.path,
            masterFingerprint = info.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
            accountXpub = info.accountXpub,
            multisigDescriptor = null,
        )
    }
}

fun main() = runBlocking {
    org.oms.signer.i18n.installCardLanguage()
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val (cardRegistry, cardBinding) = signingTestRegistry()

    for (english in listOf(true, false)) for (name in listOf("review", "multi")) {
        org.oms.signer.i18n.installCardLanguage(english)
        var exits = 0
        val host = SessionController(dispatcher, { exits++ }, keycardRegistry = cardRegistry)
        suspend fun idle() = withTimeout(10000) { while (host.state.value.busy) delay(1) }
        host.selectHomeNetwork(AppNetwork.SIGNET)
        val account = p2wpkhAccountFromWordsFile(File("build/generated/binding-fixtures/$name-words.bin"))
        host.configureSelectedProfile(WalletEnrollmentResult(account, cardBinding))
        host.openSavedCardProfile(); idle()
        val bytes = File("build/generated/binding-fixtures/$name.psbt").readBytes()
        suspend fun scan() {
            host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(bytes)); idle()
        }
        scan()
        val first = checkNotNull(host.state.value.transaction.review)
        host.startSigning(first.sessionId, first.transactionId)
        check(host.state.value.page == HostPage.REVIEW) { "unsigned approval bypass" }
        host.confirmAndSign(first.sessionId, first.transactionId + 1u); idle()
        check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed) {
            "stale approval accepted"
        }
        host.confirmAndSign(first.sessionId, first.transactionId); idle()
        withTimeout(5000) { while (host.state.value.page != HostPage.CARD_REAUTHORIZE || host.state.value.busy) delay(5) }
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE) {
            "card signing must enter CARD_REAUTHORIZE"
        }
        host.cancelCardIdentityFlow(); idle()
        check(host.state.value.page == HostPage.REVIEW)

        // UR fountain encoding/decoding round-trip across 3 densities and 4-module quiet zone.
        for (density in listOf(10, 30, 120)) {
            val encoder = UrEncoder("crypto-psbt", cborBytes(bytes), density)
            val decoder = URDecoder()
            val matrix = org.oms.signer.qr.QrImage.matrix(encoder.nextPart())
            for (edge in 0 until 4) for (position in 0 until matrix.width) {
                check(!matrix[position, edge] && !matrix[position, matrix.height - 1 - edge])
                check(!matrix[edge, position] && !matrix[matrix.width - 1 - edge, position])
            }
            repeat(encoder.partCount - 1) { encoder.nextPart() }
            var frames = 0
            while (decoder.result == null && frames++ < encoder.partCount * 12) decoder.receivePart(encoder.nextPart())
            check(decoder.result != null && decoder.result.ur.cborBytes.contentEquals(cborBytes(bytes)))
            encoder.close()
        }

        val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
        flow.value = flow.value.copy(savedProfile = false, temporaryCard = true)
        host.discardTransaction(); idle()

        scan()
        val next = checkNotNull(host.state.value.transaction.review)
        check(next.transactionId != first.transactionId)
        check(!host.state.value.transaction.reviewConfirmed && host.state.value.transaction.signProgress == null)
        host.startSigning(first.sessionId, first.transactionId)
        check(host.state.value.page == HostPage.REVIEW)
        host.confirmAndSign(next.sessionId, next.transactionId); idle()
        withTimeout(5000) { while (host.state.value.page != HostPage.CARD_REAUTHORIZE || host.state.value.busy) delay(5) }
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE)
        if (name == "multi") {
            // Simulate an observer result to exercise session routing without a card.
            val progress = SignProgress(next.sessionId, next.transactionId, 1u, next.inputCount)
            host.applyTransactionSigningResult(SignSnapshot(SignState.INTERRUPTED, progress, "Disconnected") to null)
            check(host.state.value.page == HostPage.INTERRUPTED && !host.state.value.transaction.reviewConfirmed)
            host.showSigningAbandon()
            check(host.state.value.transaction.confirmSigningAbandon)
            host.keepSigning()
            check(!host.state.value.transaction.confirmSigningAbandon && host.state.value.transaction.signProgress == progress)
            host.resumeSigning(first.sessionId, first.transactionId); idle()
            check(host.state.value.page == HostPage.INTERRUPTED)
            host.resumeSigning(next.sessionId, next.transactionId); idle()
            check(host.state.value.page == HostPage.CARD_REAUTHORIZE && host.state.value.transaction.signedPsbt == null)
        }
        host.endSession()
        withTimeout(10000) { while (exits == 0) delay(1) }
        check(exits == 1 && host.state.value.page == HostPage.ENDED && host.state.value.transaction.signedPsbt == null)
    }

    val signetTestAccounts = listOf(
        Triple(AccountType.P2PKH, "p2pkh", "ALL") to (
            "m/44h/1h/0h" to "tpubDC5FSnBiZDMmhiuCmWAYsLwgLYrrT9rAqvTySfuCCrgsWz8wxMXUS9Tb9iVMvcRbvFcAHGkMD5Kx8koh4GquNGNTfohfk7pgjhaPCdXpoba"
        ),
        Triple(AccountType.P2SH_P2WPKH, "p2sh-p2wpkh", "ALL") to (
            "m/49h/1h/0h" to "tpubDD7tXK8KeQ3YY83yWq755fHY2JW8Ha8Q765tknUM5rSvjPcGWfUppDFMpQ1ScziKfW3ZNtZvAD7M3u7bSs7HofjTD3KP3YxPK7X6hwV8Rk2"
        ),
        Triple(AccountType.P2WPKH, "p2wpkh", "ALL") to (
            "m/84h/1h/0h" to "tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M"
        ),
        Triple(AccountType.P2TR, "p2tr", "DEFAULT") to (
            "m/86h/1h/0h" to "tpubDDfvzhdVV4unsoKt5aE6dcsNsfeWbTgmLZPi8LQDYU2xixrYemMfWJ3BaVneH3u7DBQePdTwhpybaKRU95pi6PMUtLPBJLVQRpzEnjfjZzX"
        ),
        Triple(AccountType.P2TR, "p2tr", "ALL") to (
            "m/86h/1h/0h" to "tpubDDfvzhdVV4unsoKt5aE6dcsNsfeWbTgmLZPi8LQDYU2xixrYemMfWJ3BaVneH3u7DBQePdTwhpybaKRU95pi6PMUtLPBJLVQRpzEnjfjZzX"
        ),
    )
    for ((spec, pathAndXpub) in signetTestAccounts) {
        val (kind, label, sighash) = spec
        val (path, xpub) = pathAndXpub
        var exits = 0
        val host = SessionController(dispatcher, { exits++ }, keycardRegistry = cardRegistry)
        suspend fun idle() = withTimeout(10000) { while (host.state.value.busy) delay(1) }
        host.selectHomeNetwork(AppNetwork.SIGNET)
        val account = PublicWalletAccount(
            network = AppNetwork.SIGNET,
            accountType = kind,
            derivationPath = path,
            masterFingerprint = "73C5DA0A",
            accountXpub = xpub,
            multisigDescriptor = null,
        )
        host.configureSelectedProfile(WalletEnrollmentResult(account, cardBinding))
        host.openSavedCardProfile(); idle()
        check(host.state.value.wallet?.accountType == kind)
        val bytes = File("build/generated/binding-fixtures/single-sig-$label-3-$sighash.psbt").readBytes()
        host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(bytes)); idle()
        val review = checkNotNull(host.state.value.transaction.review)
        check(review.signedInputs.size == 3) { "expected 3 owned inputs for $label/$sighash" }
        host.confirmAndSign(review.sessionId, review.transactionId); idle()
        check(host.state.value.page == HostPage.CARD_REAUTHORIZE)
        host.endSession(); withTimeout(10000) { while (exits == 0) delay(1) }
        check(host.state.value.transaction.signedPsbt == null)
    }

    // Signed QR action labels and plain-Chinese summary behavior.
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = true) == listOf("返回钱包"))
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = false) == listOf("返回钱包", "清空并退出"))
    val singleOneProgress = SignProgress(1u, 1u, 1u, 1u)
    val singleOneText = org.oms.signer.ui.transaction.signedQrSummaryText(null, singleOneProgress)
    check(!singleOneText.contains("1 / 1") && !singleOneText.contains("1/1")) { "single-sig must hide redundant (1/1): $singleOneText" }
    val singleThreeProgress = SignProgress(1u, 1u, 3u, 3u)
    check(org.oms.signer.ui.transaction.signedQrSummaryText(null, singleThreeProgress) == "用观察钱包扫描后即可广播交易。")
    val sampleReview = ReviewSnapshot(
        sessionId = 1u, transactionId = 1u, network = AppNetwork.BITCOIN,
        inputCount = 2u, outputCount = 1u, lockTime = 0u,
        inputSat = 100_000u, feeSat = 1_000u, feeSatFormatted = "1,000",
        totalPaymentSat = 99_000u, totalPaymentBtc = "0.00099000", totalPaymentSatFormatted = "99,000",
        totalSpendSat = 100_000u, totalSpendBtc = "0.00100000", totalSpendSatFormatted = "100,000",
        feePercent = "1.00%", vsize = 200u, feeRateTenths = 50u, feeRate = "5.0",
        feeVerified = true, signedInputs = listOf(0u, 1u),
        multisigThreshold = 2u, thresholdMetAfterSigning = 0u,
        payments = emptyList(), change = emptyList(), warnings = emptyList(),
    )
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview, null) == "本卡已签名。请用观察钱包扫码，再交由其他共同签名者继续签名。")
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview.copy(thresholdMetAfterSigning = 2u), null) == "用观察钱包扫描后即可广播交易。")

    check(signingProgressText(3u, 12u) == "已完成 3 / 12 条签名")
    check(multisigThresholdText(sampleReview.copy(thresholdMetAfterSigning = 1u), false) ==
        "本机签完后，预计 1 / 2 笔输入达到多签门限")
    check(multisigThresholdText(sampleReview.copy(thresholdMetAfterSigning = 1u), true) ==
        "1 / 2 笔输入已达到多签门限")
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview.copy(multisigThreshold = null), singleOneProgress)
        .contains("核对其余输入的签名状态"))

    // Compare English and Simplified Chinese signing copy, including singular counts and session-only progress.
    org.oms.signer.i18n.installCardLanguage(english = true)
    check(signingProgressText(1u, 1u) == "Signatures: 1 / 1")
    check(signingInterruptedText("Disconnected", 1u) ==
        "The card was removed. 1 signature remains. Your progress is saved only for this session. Tap the same card to continue.")
    check(signingInterruptedText("Timeout", 2u) ==
        "Timed out while communicating with the card. 2 signatures remain. Your progress is saved only for this session. Tap the same card to continue.")
    check(signingInterruptedText("AuthorizationRequired", 0u) ==
        "Card authorization required. Your progress is saved only for this session. Tap the same card to continue.")
    check(signingInterruptedText("unexpected", 1u).startsWith("Signing was interrupted. 1 signature remains."))
    val englishThreshold = sampleReview.copy(thresholdMetAfterSigning = 1u)
    check(multisigThresholdText(englishThreshold, false) ==
        "After this device signs, 1 of 2 inputs should meet the multisig threshold")
    check(multisigThresholdText(englishThreshold, true) ==
        "The multisig threshold has been met for 1 of 2 inputs")
    check(multisigThresholdText(sampleReview.copy(inputCount = 1u, thresholdMetAfterSigning = 1u), true) ==
        "The multisig threshold has been met for 1 of 1 input")
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = true) == listOf("Return to wallet"))
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = false) == listOf("Return to wallet", "Clear and exit"))
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview, null) ==
        "Partially signed. Scan with your watch-only wallet, then send the PSBT to the other cosigners.")
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview.copy(thresholdMetAfterSigning = 2u), null) ==
        "Scan with a watch-only wallet to broadcast the transaction.")
    val singleSignatureReview = sampleReview.copy(multisigThreshold = null, inputCount = 3u)
    check(org.oms.signer.ui.transaction.signedQrSummaryText(singleSignatureReview, singleOneProgress) ==
        "This device signed 1 input. Check the remaining inputs in your watch-only wallet.")
    check(org.oms.signer.ui.transaction.signedQrSummaryText(singleSignatureReview, SignProgress(1u, 1u, 2u, 2u)) ==
        "This device signed 2 inputs. Check the remaining inputs in your watch-only wallet.")
    org.oms.signer.i18n.installCardLanguage()
    check(signingInterruptedText("Disconnected", 1u) ==
        "卡片已移开。还差 1 条签名。本次会话内的签名进度会保留，贴回同一张卡即可继续。")
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = true) == listOf("返回钱包"))
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = false) == listOf("返回钱包", "清空并退出"))

    // Cancel signing tap -> immediately re-confirm same tx -> late callback from first attempt must not advance second.
    run {
        var cancelExits = 0
        val cancelHost = SessionController(dispatcher, { cancelExits++ }, keycardRegistry = cardRegistry)
        suspend fun cancelIdle() = withTimeout(10000) { while (cancelHost.state.value.busy) delay(1) }
        cancelHost.selectHomeNetwork(AppNetwork.SIGNET)
        val account = p2wpkhAccountFromWordsFile(File("build/generated/binding-fixtures/review-words.bin"))
        cancelHost.configureSelectedProfile(WalletEnrollmentResult(account, cardBinding))
        cancelHost.openSavedCardProfile(); cancelIdle()
        val psbt = File("build/generated/binding-fixtures/review.psbt").readBytes()
        cancelHost.showPsbtScanner(); cancelHost.publicScanResult(PublicScanResult.Psbt(psbt)); cancelIdle()
        val review = checkNotNull(cancelHost.state.value.transaction.review)

        cancelHost.confirmAndSign(review.sessionId, review.transactionId); cancelIdle()
        check(cancelHost.state.value.page == HostPage.CARD_REAUTHORIZE)
        check(cancelHost.submitCardPin("123456".toByteArray()))
        val firstToken = cancelHost.state.value.cardSession.attemptToken
        cancelHost.cancelCardIdentityFlow(); cancelIdle()
        check(cancelHost.state.value.page == HostPage.REVIEW)

        cancelHost.confirmAndSign(review.sessionId, review.transactionId); cancelIdle()
        check(cancelHost.state.value.page == HostPage.CARD_REAUTHORIZE)
        var lateCalls = 0
        var lateCloses = 0
        fun lateChannel() = object : org.oms.signer.bindings.CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray { lateCalls++; return byteArrayOf(0x90.toByte(), 0x00) }
            override fun isConnected() = true
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() { lateCloses++ }
        }
        cancelHost.authorizeCardIdentity(lateChannel(), firstToken)
        check(lateCalls == 0 && lateCloses == 1 && cancelHost.state.value.page == HostPage.CARD_REAUTHORIZE)

        check(cancelHost.submitCardPin("123456".toByteArray()))
        val secondToken = cancelHost.state.value.cardSession.attemptToken
        check(secondToken != firstToken && cancelHost.state.value.cardSession.waitingForTap)
        cancelHost.authorizeCardIdentity(lateChannel(), firstToken)
        check(lateCalls == 0 && lateCloses == 2)
        check(cancelHost.state.value.page == HostPage.CARD_REAUTHORIZE && cancelHost.state.value.cardSession.waitingForTap)
        check(cancelHost.state.value.cardSession.attemptToken == secondToken)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayed = object : org.oms.signer.bindings.CardChannel {
            override fun transmit(apdu: ByteArray): ByteArray {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return byteArrayOf(0x90.toByte(), 0x00)
            }
            override fun isConnected() = true
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() = Unit
        }
        val observer = cancelHost.transactionObserver(review, cancelHost.generation)
        cancelHost.authorizeCardIdentity(delayed, secondToken)
        try {
            withTimeout(5000) { while (entered.count > 0) delay(1) }
            check(cancelHost.state.value.page == HostPage.SIGNING && cancelHost.state.value.busy)
            cancelHost.showSigningAbandon()
            check(cancelHost.state.value.transaction.confirmSigningAbandon)
            cancelHost.confirmSigningAbandon()
            check(cancelHost.state.value.page == HostPage.ENDED)
            observer.onProgress(SignProgress(review.sessionId, review.transactionId, 1u, 1u))
        } finally {
            release.countDown()
        }
        withTimeout(10000) { while (cancelExits == 0) delay(1) }
        check(cancelHost.state.value.transaction.signedPsbt == null &&
            cancelHost.state.value.transaction.signProgress == null &&
            !cancelHost.state.value.transaction.confirmSigningAbandon)

    }
    println("PASS: card-profile review & reauthorization gating across single-sig/multi-input/4-script-types, 3 fountain densities beyond first cycle, cancel/background drains without export")
}
