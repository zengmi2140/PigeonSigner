package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.*

private val REVIEW_CARD_KEY_HEX = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun openProfileWallet(
    words: List<UShort>,
    network: AppNetwork,
    account: UInt = 0u,
): WalletSession {
    val accountObj = publicAccountFromWords(words, network, account)
    val cardKey = REVIEW_CARD_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return WalletSession.openCardProfile(accountObj, CardModel.SATOCHIP_V0_16, cardKey)
}

private fun publicAccountFromWords(
    words: List<UShort>,
    network: AppNetwork,
    account: UInt = 0u,
): PublicWalletAccount = CardInitBackupEntry().use { entry ->
    for (w in words) entry.pushWord(w)
    entry.finishWords()
    entry.chooseEmptyPassphrase(network, account).use { material ->
        val info = material.account()
        PublicWalletAccount(
            network = network,
            accountType = AccountType.P2WPKH,
            derivationPath = info.path,
            masterFingerprint = info.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
            accountXpub = info.accountXpub,
            multisigDescriptor = null,
        )
    }
}

fun main() = runBlocking {
    val matrix = DataInputStream(FileInputStream("build/generated/binding-fixtures/reviews.bin"))
    val cases = matrix.readInt()
    var multiUnverifiedBytes: ByteArray? = null
    repeat(cases) {
        val name = matrix.readUTF()
        val network = if (matrix.readUTF() == "signet") AppNetwork.SIGNET else AppNetwork.BITCOIN
        val wordList = List(matrix.readInt()) { matrix.readUnsignedShort().toUShort() }
        val wallet = openProfileWallet(wordList, network)
        val payload = ByteArray(matrix.readInt()); matrix.readFully(payload)
        if (name == "NORMAL-4_multi_input") multiUnverifiedBytes = payload
        val result = matrix.readUTF(); val reason = matrix.readUTF(); val fee = matrix.readLong()
        val payments = matrix.readInt(); val change = matrix.readInt(); val lock = matrix.readLong()
        val warnings = List(matrix.readInt()) { matrix.readUTF() }
        val tx = wallet.importTransaction(payload)
        try {
            if (result == "review") {
                val view = tx.review()
                if (fee >= 0) check(view.feeSat.toLong() == fee) { name }
                if (payments >= 0) check(view.payments.size == payments) { name }
                if (change >= 0) check(view.change.size == change) { name }
                if (lock >= 0) check(view.lockTime.toLong() == lock) { name }
                check(view.warnings.map { it.code } == warnings) { name }
                if (name == "NORMAL-4_multi_input") check(!view.feeVerified && warnings.contains("unverified_input_amounts"))
                else if (name == "two-inputs" || name == "payment-and-change") check(view.feeVerified)
                val facts = org.oms.signer.ui.transaction.reviewFacts(view)
                val feeLabel = if (view.feeVerified) "网络手续费" else "电脑申报手续费（未核验）"
                val rateLabel = if (view.feeVerified) "估算费率" else "估算费率（未核验）"
                check(facts.contains(feeLabel to "${view.feeSatFormatted} sats")) { name }
                check(facts.contains(rateLabel to "${view.feeRate} sat/vB")) { name }
                check(facts.contains("输入 / 输出笔数" to "${view.inputCount} / ${view.outputCount}")) { name }
                if (view.lockTime != 0u) check(facts.contains("时间锁 (nLockTime)" to view.lockTime.toString())) { name }
                for (payment in view.payments) {
                    check(Regex("[0-9]+\\.[0-9]{8}").matches(payment.amountBtc))
                    check(payment.amountSatFormatted.isNotEmpty()) { name }
                }
                val summary = org.oms.signer.ui.transaction.buildReviewSummaryCard(view, unverifiedMultisig = false)
                check(summary.showSignetBadge == (view.network == AppNetwork.SIGNET)) { name }
                if (view.feeVerified) {
                    check(view.totalSpendSat == view.totalPaymentSat + view.feeSat) { name }
                    check(summary.primaryBtc == view.totalSpendBtc && summary.unverifiedFeeWarning == null) { name }
                    check(summary.feeSummaryText?.contains(view.feeSatFormatted) == true) { name }
                } else {
                    check(view.totalSpendSat == null && view.totalSpendBtc == null && view.feePercent == null) { name }
                    check(summary.primaryBtc == view.totalPaymentBtc && summary.feeSummaryText == null) { name }
                    check(summary.unverifiedFeeWarning?.contains("电脑申报手续费（未核验）") == true) { name }
                }
            } else {
                try { tx.review(); error("rejected external case accepted: $name") }
                catch (rejected: SessionException.ReviewRejected) { check(rejected.code == reason) { name } }
            }
        } finally { tx.close(); wallet.endSession(); wallet.close() }
    }
    matrix.close()

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val cardKey = REVIEW_CARD_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = CardIdentityRegistry(
        MemoryRegistryFile(),
        TestCardIdentityCrypto(),
    ).apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val cardBinding = WalletSignerBinding.BoundCard(REVIEW_CARD_KEY_HEX, CardModel.SATOCHIP_V0_16)

    var exits = 0
    val host = SessionController(true, dispatcher, { exits++ }, keycardRegistry = cardRegistry)
    suspend fun idle(target: SessionController = host) = withTimeout(5000) { while (target.state.value.busy) delay(1) }
    host.selectHomeNetwork(AppNetwork.SIGNET)
    val words = DataInputStream(FileInputStream("build/generated/binding-fixtures/review-words.bin")).use { input ->
        List(12) { input.readUnsignedShort().toUShort() }
    }
    host.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(words, AppNetwork.SIGNET), cardBinding))
    host.openSavedCardProfile(); idle()

    val bytes = java.io.File("build/generated/binding-fixtures/review.psbt").readBytes()
    suspend fun scan(payload: ByteArray) {
        host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(payload)); idle()
    }
    scan(bytes)
    check(host.state.value.page == HostPage.REVIEW)
    val review = checkNotNull(host.state.value.transaction.review)
    check(review.feeSat == 5000uL && review.payments.single().amountBtc == "0.01000000")
    check(review.change.single().amountBtc == "0.98995000")

    // Slide-to-confirm scroll gate, drag threshold (>= 0.85), snap-back, and risk-warning checks.
    check(!org.oms.signer.ui.transaction.reviewReachedBottom(bodyLaidOut = false, scrollValue = 0, maxValue = 0))
    check(org.oms.signer.ui.transaction.reviewReachedBottom(bodyLaidOut = true, scrollValue = 0, maxValue = 0))
    check(!org.oms.signer.ui.transaction.reviewReachedBottom(bodyLaidOut = true, scrollValue = 100, maxValue = 500))
    check(org.oms.signer.ui.transaction.reviewReachedBottom(bodyLaidOut = true, scrollValue = 492, maxValue = 500))
    check(!org.oms.signer.ui.transaction.reviewCanConfirm(busy = false, hasScrolledToBottom = false))
    check(!org.oms.signer.ui.transaction.reviewCanConfirm(busy = true, hasScrolledToBottom = true))
    check(org.oms.signer.ui.transaction.reviewCanConfirm(busy = false, hasScrolledToBottom = true))
    val slider = org.oms.signer.ui.transaction.SlideConfirmTracker()
    slider.onDrag(enabled = false, deltaFraction = 1.0f)
    check(slider.progress == 0f && !slider.onRelease(enabled = false) && !slider.confirmed) { "disabled slider must not move or trigger" }
    slider.onDrag(enabled = true, deltaFraction = 0.50f)
    check(slider.progress == 0.50f && !slider.onRelease(enabled = true) && slider.progress == 0f && !slider.confirmed) { "partial slide must snap back" }
    slider.onDrag(enabled = true, deltaFraction = 0.84f)
    check(!slider.onRelease(enabled = true) && slider.progress == 0f && !slider.confirmed) { "slide below 85% threshold must snap back" }
    slider.onDrag(enabled = true, deltaFraction = 0.85f)
    check(slider.onRelease(enabled = true) && slider.confirmed && slider.progress == 1f) { "slide at 85% threshold must confirm" }
    check(!slider.onRelease(enabled = true)) { "confirmed slider must not trigger twice" }
    check(!org.oms.signer.ui.transaction.reviewHasRiskWarning(review, unverifiedMultisig = false))
    check(org.oms.signer.ui.transaction.reviewHasRiskWarning(review, unverifiedMultisig = true))
    check(org.oms.signer.ui.transaction.reviewSlideLabel(cardMode = true) == "滑动确认，下一步贴卡")
    check(!org.oms.signer.ui.transaction.reviewSlideLabel(cardMode = true).contains("➔"))

    val verifiedSummary = org.oms.signer.ui.transaction.buildReviewSummaryCard(review, unverifiedMultisig = false)
    check(verifiedSummary.title == "本次总转出（含手续费）")
    check(verifiedSummary.primaryBtc == "0.01005000" && verifiedSummary.primarySatsText == "1,005,000 sats")
    check(verifiedSummary.feeSummaryText?.contains("5,000 sats") == true && verifiedSummary.feeSummaryText.contains("约 0.50%"))
    check(verifiedSummary.unverifiedFeeWarning == null && verifiedSummary.showSignetBadge)

    host.confirmAndSign(review.sessionId, review.transactionId + 1u); idle()
    check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed)
    host.confirmAndSign(review.sessionId, review.transactionId); idle()
    withTimeout(5000) { while (host.state.value.page != HostPage.CARD_REAUTHORIZE || host.state.value.busy) delay(5) }
    check(host.state.value.page == HostPage.CARD_REAUTHORIZE)
    host.cancelCardIdentityFlow(); idle()
    check(host.state.value.page == HostPage.REVIEW)
    val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val flow = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
    flow.value = flow.value.copy(savedProfile = false, temporaryCard = true)
    host.discardTransaction(); idle()
    host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(byteArrayOf(0, 1, 2))); idle()
    check(host.state.value.page == HostPage.REJECTED && host.state.value.transaction.review == null)
    check(checkNotNull(host.state.value.transaction.rejection).reason.isNotBlank())
    host.confirmAndSign(review.sessionId, review.transactionId); idle()
    check(!host.state.value.transaction.reviewConfirmed)
    host.discardTransaction(); idle()
    host.showPsbtScanner()
    val unverifiedPsbt = checkNotNull(multiUnverifiedBytes)
    host.showPsbtScanner(); host.publicScanResult(PublicScanResult.Psbt(unverifiedPsbt)); idle()
    check(host.state.value.page == HostPage.REJECTED &&
        host.state.value.transaction.rejection?.reason?.contains("比特币主网数据") == true) {
        "unexpected cross-network signet<-mainnet rejection: ${host.state.value.transaction.rejection}"
    }
    host.endSession()
    withTimeout(5000) { while (exits == 0) delay(1) }

    val shieldWords = List(11) { 0.toUShort() } + 3.toUShort()
    var strictExits = 0
    val strictHost = SessionController(true, dispatcher, { strictExits++ }, keycardRegistry = cardRegistry)
    strictHost.selectHomeNetwork(AppNetwork.BITCOIN)
    strictHost.selectStrictFeeVerification(true)
    strictHost.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(shieldWords, AppNetwork.BITCOIN), cardBinding))
    strictHost.openSavedCardProfile(); idle(strictHost)
    strictHost.publicScanResult(PublicScanResult.Psbt(unverifiedPsbt)); idle(strictHost)
    check(strictHost.state.value.page == HostPage.REJECTED && strictHost.state.value.transaction.rejection?.code == "missing_full_prevtx") {
        "unexpected strict state: ${strictHost.state.value.page} / ${strictHost.state.value.transaction.rejection}"
    }
    strictHost.endSession(); withTimeout(5000) { while (strictExits == 0) delay(1) }

    var compatExits = 0
    val compatHost = SessionController(true, dispatcher, { compatExits++ }, keycardRegistry = cardRegistry)
    compatHost.selectHomeNetwork(AppNetwork.BITCOIN)
    compatHost.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(shieldWords, AppNetwork.BITCOIN), cardBinding))
    compatHost.openSavedCardProfile(); idle(compatHost)
    compatHost.publicScanResult(PublicScanResult.Psbt(unverifiedPsbt)); idle(compatHost)
    val unverifiedReview = checkNotNull(compatHost.state.value.transaction.review)
    check(!unverifiedReview.feeVerified)
    check(unverifiedReview.totalSpendSat == null && unverifiedReview.totalSpendBtc == null && unverifiedReview.feePercent == null)
    val unverifiedSummary = org.oms.signer.ui.transaction.buildReviewSummaryCard(unverifiedReview, unverifiedMultisig = false)
    check(unverifiedSummary.primaryBtc == unverifiedReview.totalPaymentBtc)
    check(unverifiedSummary.primarySatsText == "${unverifiedReview.totalPaymentSatFormatted} sats")
    check(unverifiedSummary.feeSummaryText == null)
    check(unverifiedSummary.unverifiedFeeWarning?.contains("电脑申报手续费（未核验）") == true)
    check(!unverifiedSummary.showSignetBadge)
    check(org.oms.signer.ui.transaction.reviewHasRiskWarning(unverifiedReview, unverifiedMultisig = false))
    check(org.oms.signer.ui.transaction.reviewFacts(unverifiedReview).any { it.first == "电脑申报手续费（未核验）" })
    compatHost.confirmAndSign(unverifiedReview.sessionId, unverifiedReview.transactionId); idle(compatHost)
    check(compatHost.state.value.page == HostPage.CARD_REAUTHORIZE)
    compatHost.cancelCardIdentityFlow(); idle(compatHost)
    compatHost.endSession(); withTimeout(5000) { while (compatExits == 0) delay(1) }

    var crossExits = 0
    val crossHost = SessionController(true, dispatcher, { crossExits++ }, keycardRegistry = cardRegistry)
    crossHost.selectHomeNetwork(AppNetwork.BITCOIN)
    crossHost.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(shieldWords, AppNetwork.BITCOIN), cardBinding))
    crossHost.openSavedCardProfile(); idle(crossHost)
    crossHost.publicScanResult(PublicScanResult.Psbt(bytes)); idle(crossHost)
    check(crossHost.state.value.page == HostPage.REJECTED &&
        crossHost.state.value.transaction.rejection?.reason?.contains("Signet 测试网数据") == true) {
        "unexpected cross-network mainnet<-signet rejection: ${crossHost.state.value.transaction.rejection}"
    }
    crossHost.endSession(); withTimeout(5000) { while (crossExits == 0) delay(1) }

    println("PASS: $cases external cases; external review amounts, rejection, same-transaction confirmation, stale confirmation, strict mode")
}
