package org.oms.signer.transaction

import org.oms.signer.i18n.chineseString
import org.oms.signer.i18n.installCardLanguage
import org.oms.signer.ui.transaction.*
import java.io.DataInputStream
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import java.util.Locale
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.*

private val REVIEW_CARD_KEY_HEX = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun hasHan(value: String): Boolean = value.any {
    Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN
}

private fun firstWarningNumber(message: String): String? = Regex("[0-9]+(?:\\.[0-9]+)?").find(message)?.value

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
    installCardLanguage()
    check(reviewSigningThresholdText(1, 2u) == "本机将签署 1 个输入，每个输入需要 2 个有效签名。")
    installCardLanguage(english = true)
    check(reviewSigningThresholdText(1, 2u) == "This device will sign 1 input. Each input requires 2 valid signatures.")
    installCardLanguage()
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
        val original = payload.copyOf()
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
                val lockTime = reviewLockTimeText(view)
                check(lockTime == if (view.lockTime != 0u) "时间锁 (nLockTime)：${view.lockTime}" else null) { name }
                if (view.lockTime != 0u) {
                    installCardLanguage(english = true)
                    check(reviewLockTimeText(view) == "nLockTime: ${view.lockTime}") { name }
                    installCardLanguage()
                }
                for (warning in view.warnings) {
                    val textZh = reviewWarningText(view, warning.code, warning.message)
                    check(hasHan(textZh)) { "$name ${warning.code}: missing Chinese warning" }
                    when (warning.code) {
                        "unverified_input_amounts" -> check(textZh.contains("切勿") && textZh.contains("再次签名")) { name }
                        "foreign_inputs" -> {
                            val count = checkNotNull(firstWarningNumber(warning.message))
                            check(textZh.contains(count) && textZh.contains("不会为")) { name }
                            val multisigZh = reviewWarningText(
                                view, warning.code, warning.message, unverifiedMultisig = true,
                            )
                            check(multisigZh.contains(count) && multisigZh.contains("多签")) { name }
                        }
                        "high_fee" -> check(textZh.contains(checkNotNull(firstWarningNumber(warning.message))) && textZh.contains("手续费")) { name }
                        "high_fee_rate" -> check(textZh.contains(checkNotNull(firstWarningNumber(warning.message))) && textZh.contains("sat/vB")) { name }
                        "change_index_far" -> {
                            val index = checkNotNull(Regex("#([0-9]+)").find(warning.message)?.groupValues?.get(1))
                            check(textZh.contains("#$index") && textZh.contains("扫描范围")) { name }
                        }
                        else -> error("missing translation test for review warning ${warning.code}")
                    }

                    installCardLanguage(english = true)
                    if (warning.code in listOf("high_fee", "high_fee_rate")) {
                        check(warning.message in textZh)
                        view.feePercent?.let { check(it in textZh) }
                    }
                    val textEn = reviewWarningText(view, warning.code, warning.message)
                    check(!hasHan(textEn)) { "$name ${warning.code}: Chinese text leaked into English" }
                    when (warning.code) {
                        "unverified_input_amounts" -> check(textEn.contains("Never sign the same transaction again")) { name }
                        "foreign_inputs" -> {
                            val count = checkNotNull(firstWarningNumber(warning.message))
                            check(textEn.contains("$count input") && textEn.contains("will not sign")) { name }
                            val multisigEn = reviewWarningText(
                                view, warning.code, warning.message, unverifiedMultisig = true,
                            )
                            check(!hasHan(multisigEn) && multisigEn.contains("$count input") && multisigEn.contains("multisig")) { name }
                        }
                        "high_fee" -> {
                            check(textEn.contains("The fee exceeds ${checkNotNull(firstWarningNumber(warning.message))}%")) { name }
                            if (view.feeVerified && view.feePercent != null) check(textEn.contains("of the verified total spend")) { name }
                        }
                        "high_fee_rate" -> {
                            check(textEn.contains("The fee rate is at least ${checkNotNull(firstWarningNumber(warning.message))} sat/vB")) { name }
                            if (view.feeVerified && view.feePercent != null) check(textEn.contains("of the verified total spend")) { name }
                        }
                        "change_index_far" -> {
                            val index = checkNotNull(Regex("#([0-9]+)").find(warning.message)?.groupValues?.get(1))
                            check(textEn.contains("Change address #$index") && textEn.contains("scan range")) { name }
                        }
                    }
                    installCardLanguage()
                }
                for (payment in view.payments) {
                    check(Regex("[0-9]+\\.[0-9]{8}").matches(payment.amountBtc))
                    check(payment.amountSatFormatted.isNotEmpty()) { name }
                }
                val summary = buildReviewSummaryCard(view, unverifiedMultisig = false)
                installCardLanguage(english = true)
                val previousLocale = Locale.getDefault()
                val freshView = try {
                    Locale.setDefault(Locale.GERMANY)
                    tx.review().also { fresh ->
                        check(buildReviewSummaryCard(fresh, false).primaryBtc == summary.primaryBtc) { name }
                    }
                } finally {
                    Locale.setDefault(previousLocale)
                }
                // Compare all fields, including IDs and address indices. OP_RETURN uses byte arrays.
                check(freshView.copy(payments = emptyList()) == view.copy(payments = emptyList())) { name }
                check(freshView.payments.size == view.payments.size)
                for ((a, b) in freshView.payments.zip(view.payments)) {
                    check(a.copy(destination = b.destination) == b) { name }
                    when (val destination = a.destination) {
                        is PaymentDestination.Address -> check(destination == b.destination) { name }
                        is PaymentDestination.Data -> check(destination.bytes.contentEquals((b.destination as PaymentDestination.Data).bytes)) { name }
                    }
                }
                val summaryEn = buildReviewSummaryCard(freshView, unverifiedMultisig = false)
                check(summaryEn.primaryBtc == summary.primaryBtc && summaryEn.primarySatsText == summary.primarySatsText) { name }
                if (payments > 0) check("$payments outgoing payment" in summaryEn.breakdownText) { name }
                if (change > 0) check("$change verified change output" in summaryEn.breakdownText) { name }
                if (view.feeVerified) {
                    check(summaryEn.title == "Total sent (including fee)") { name }
                    check(summaryEn.feeSummaryText == "${view.feeSatFormatted} sats · ${view.feeRate} sat/vB") { name }
                } else {
                    check(summaryEn.title == "Total payments (excluding fee)") { name }
                    check(summaryEn.unverifiedFeeWarning == "Fee reported by the watch-only wallet: ${view.feeSatFormatted} sats · ${view.feeRate} sat/vB") { name }
                }
                installCardLanguage()
                if (view.feeVerified) {
                    check(view.totalSpendSat == view.totalPaymentSat + view.feeSat) { name }
                    check(summary.primaryBtc == view.totalSpendBtc && summary.unverifiedFeeWarning == null) { name }
                    check(summary.feeSummaryText == "${view.feeSatFormatted} sats · ${view.feeRate} sat/vB") { name }
                    check(summary.consumedInputsText?.startsWith("${view.inputCount} 笔") == true) { name }
                } else {
                    check(view.totalSpendSat == null && view.totalSpendBtc == null && view.feePercent == null) { name }
                    check(summary.primaryBtc == view.totalPaymentBtc && summary.feeSummaryText == null) { name }
                    check(summary.unverifiedFeeWarning == "申报矿工费：${view.feeSatFormatted} sats · ${view.feeRate} sat/vB") { name }
                }
            } else {
                try { tx.review(); error("rejected external case accepted: $name") }
                catch (rejected: SessionException.ReviewRejected) {
                    check(rejected.code == reason) { name }
                    for (english in listOf(true, false)) {
                        installCardLanguage(english)
                        val refusal = transactionRejection(rejected.code, rejected.reason)
                        check(refusal.code == reason && hasHan(refusal.reason) != english) { name }
                        Regex("^第 ([0-9]+) 个(输入|输出)").find(rejected.reason)?.let {
                            check(it.groupValues[1] in refusal.reason) { name }
                        }
                    }
                }
            }
            check(original.contentEquals(payload)) { "$name: PSBT changed" }
        } finally { tx.close(); wallet.endSession(); wallet.close() }
    }
    matrix.close()

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val cardKey = REVIEW_CARD_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = CardIdentityRegistry(
        MemoryRegistryFile(),
        TestCardIdentityCrypto(),
    ).apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val cardBinding = WalletSignerBinding(REVIEW_CARD_KEY_HEX, CardModel.SATOCHIP_V0_16)

    var exits = 0
    val host = SessionController(dispatcher, { exits++ }, keycardRegistry = cardRegistry)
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

    // The review unlocks at the bottom and authorizes only on release at the end of the track.
    check(!reviewReachedBottom(bodyLaidOut = false, scrollValue = 0, maxValue = 0))
    check(reviewReachedBottom(bodyLaidOut = true, scrollValue = 0, maxValue = 0))
    check(!reviewReachedBottom(bodyLaidOut = true, scrollValue = 100, maxValue = 500))
    check(!reviewReachedBottom(bodyLaidOut = true, scrollValue = 492, maxValue = 500))
    check(reviewReachedBottom(bodyLaidOut = true, scrollValue = 500, maxValue = 500))
    check(!reviewCanConfirm(busy = false, hasScrolledToBottom = false))
    check(!reviewCanConfirm(busy = true, hasScrolledToBottom = true))
    check(reviewCanConfirm(busy = false, hasScrolledToBottom = true))
    val slider = SlideConfirmTracker()
    slider.onDrag(enabled = false, deltaFraction = 1.0f)
    check(slider.progress == 0f && !slider.onRelease(enabled = false) && !slider.confirmed) { "disabled slider must not move or trigger" }
    slider.onDrag(enabled = true, deltaFraction = 0.50f)
    check(slider.progress == 0.50f && !slider.onRelease(enabled = true) && slider.progress == 0f && !slider.confirmed) { "partial slide must snap back" }
    slider.onDrag(enabled = true, deltaFraction = 0.99f)
    check(!slider.onRelease(enabled = true) && slider.progress == 0f && !slider.confirmed) { "slide short of the end must snap back" }
    slider.onDrag(enabled = true, deltaFraction = 1f)
    check(slider.onRelease(enabled = true) && slider.confirmed && slider.progress == 1f) { "end of track must confirm on release" }
    check(!slider.onRelease(enabled = true)) { "confirmed slider must not trigger twice" }
    check(!reviewHasRiskWarning(review, unverifiedMultisig = false))
    check(reviewHasRiskWarning(review, unverifiedMultisig = true))
    val verifiedSummary = buildReviewSummaryCard(review, unverifiedMultisig = false)
    check(verifiedSummary.title == "本次总转出（含手续费）")
    check(verifiedSummary.primaryBtc == "0.01005000" && verifiedSummary.primarySatsText == "1,005,000 sats")
    check(review.inputSat == 100_000_000uL && review.inputSat != review.totalSpendSat)
    check(verifiedSummary.consumedInputsText == "1 笔 · 共 1.00000000 BTC")
    check(verifiedSummary.feeSummaryText == "5,000 sats · ${review.feeRate} sat/vB")
    check(verifiedSummary.unverifiedFeeWarning == null)
    for (english in listOf(true, false)) {
        installCardLanguage(english)
        val verified = buildReviewSummaryCard(review, false)
        check(verified.breakdownText == if (english) "1 outgoing payment · 1 verified change output" else "1 笔对外付款 · 1 笔已验证找零")
        val limited = buildReviewSummaryCard(review.copy(change = emptyList()), true)
        check((if (english) "change cannot be verified" else "无法核验找零") in limited.breakdownText)
        check((if (english) "verified change output" else "已验证找零") !in limited.breakdownText)
    }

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
    check(host.state.value.page == HostPage.PSBT_SCAN &&
        host.state.value.scanError?.resolve(::chineseString)?.contains("比特币主网数据") == true && host.state.value.transaction.review == null)
    host.restartScanner()
    check(host.state.value.scanError == null)
    host.publicScanResult(PublicScanResult.Psbt(bytes)); idle()
    check(host.state.value.page == HostPage.REVIEW)
    host.endSession()
    withTimeout(5000) { while (exits == 0) delay(1) }

    val shieldWords = List(11) { 0.toUShort() } + 3.toUShort()
    var strictExits = 0
    val strictHost = SessionController(dispatcher, { strictExits++ }, keycardRegistry = cardRegistry)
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
    val compatHost = SessionController(dispatcher, { compatExits++ }, keycardRegistry = cardRegistry)
    compatHost.selectHomeNetwork(AppNetwork.BITCOIN)
    compatHost.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(shieldWords, AppNetwork.BITCOIN), cardBinding))
    compatHost.openSavedCardProfile(); idle(compatHost)
    compatHost.publicScanResult(PublicScanResult.Psbt(unverifiedPsbt)); idle(compatHost)
    val unverifiedReview = checkNotNull(compatHost.state.value.transaction.review)
    check(!unverifiedReview.feeVerified)
    check(unverifiedReview.totalSpendSat == null && unverifiedReview.totalSpendBtc == null && unverifiedReview.feePercent == null)
    val unverifiedSummary = buildReviewSummaryCard(unverifiedReview, unverifiedMultisig = false)
    check(unverifiedSummary.primaryBtc == unverifiedReview.totalPaymentBtc)
    check(unverifiedSummary.primarySatsText == "${unverifiedReview.totalPaymentSatFormatted} sats")
    check(unverifiedSummary.feeSummaryText == null)
    check(unverifiedSummary.title == "对外付款合计（不含手续费）")
    check(unverifiedSummary.unverifiedFeeWarning == "申报矿工费：${unverifiedReview.feeSatFormatted} sats · ${unverifiedReview.feeRate} sat/vB")
    check(unverifiedSummary.consumedInputsText == null)
    check(reviewHasRiskWarning(unverifiedReview, unverifiedMultisig = false))
    compatHost.confirmAndSign(unverifiedReview.sessionId, unverifiedReview.transactionId); idle(compatHost)
    check(compatHost.state.value.page == HostPage.CARD_REAUTHORIZE)
    compatHost.cancelCardIdentityFlow(); idle(compatHost)
    compatHost.endSession(); withTimeout(5000) { while (compatExits == 0) delay(1) }

    var crossExits = 0
    val crossHost = SessionController(dispatcher, { crossExits++ }, keycardRegistry = cardRegistry)
    crossHost.selectHomeNetwork(AppNetwork.BITCOIN)
    crossHost.configureSelectedProfile(WalletEnrollmentResult(publicAccountFromWords(shieldWords, AppNetwork.BITCOIN), cardBinding))
    crossHost.openSavedCardProfile(); idle(crossHost)
    crossHost.publicScanResult(PublicScanResult.Psbt(bytes)); idle(crossHost)
    check(crossHost.state.value.page == HostPage.PSBT_SCAN &&
        crossHost.state.value.scanError?.resolve(::chineseString)?.contains("Signet 测试网数据") == true &&
        crossHost.state.value.transaction.review == null)
    crossHost.endSession(); withTimeout(5000) { while (crossExits == 0) delay(1) }

    println("PASS: $cases external cases; external review amounts, rejection, same-transaction confirmation, stale confirmation, strict mode")
}
