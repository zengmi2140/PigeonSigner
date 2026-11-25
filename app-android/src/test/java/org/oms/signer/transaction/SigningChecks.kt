package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.*
import com.sparrowwallet.hummingbird.URDecoder

fun main()=runBlocking {
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for(name in listOf("review","multi")) {
        var exits=0
        val host=SessionController(true,dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.beginImport();idle()
        val words=DataInputStream(File("build/generated/binding-fixtures/$name-words.bin").inputStream())
        try{repeat(12){host.pushWord(words.readUnsignedShort().toUShort());idle()}}finally{words.close()}
        host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
        host.applyAccountSelection(0u, AccountType.P2WPKH);idle()
        val bytes=File("build/generated/binding-fixtures/$name.psbt").readBytes()
        suspend fun scan() {
            host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes));idle()
        }
        scan()
        val first=checkNotNull(host.state.value.transaction.review)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW) {"unsigned approval bypass"}
        host.confirmAndSign(first.sessionId,first.transactionId+1u);idle()
        check(host.state.value.page==HostPage.REVIEW)
        host.confirmAndSign(first.sessionId,first.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR)
        val progress=checkNotNull(host.state.value.transaction.signProgress)
        check(progress.completed==progress.total && progress.total.toInt()==if(name=="review")1 else 2)
        val signed=checkNotNull(host.state.value.transaction.signedPsbt)
        for(density in listOf(10,30,120)) {
            val encoder=UrEncoder("crypto-psbt",cborBytes(signed),density)
            val decoder=URDecoder()
            val matrix=org.oms.signer.qr.QrImage.matrix(encoder.nextPart())
            for(edge in 0 until 4)for(position in 0 until matrix.width) {
                check(!matrix[position,edge] && !matrix[position,matrix.height-1-edge])
                check(!matrix[edge,position] && !matrix[matrix.width-1-edge,position])
            }
            repeat(encoder.partCount-1){encoder.nextPart()}
            var frames=0
            while(decoder.result==null && frames++<encoder.partCount*12)decoder.receivePart(encoder.nextPart())
            check(decoder.result!=null && decoder.result.ur.cborBytes.contentEquals(cborBytes(signed)))
            encoder.close()
        }
        host.finishTransaction();idle();check(host.state.value.page==HostPage.WALLET)
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.signProgress==null)
        scan();val combined=checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(combined.sessionId,combined.transactionId+1u);idle()
        check(host.state.value.page==HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed) {"stale one-step approval accepted"}
        host.confirmAndSign(combined.sessionId,combined.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.let{it.completed==it.total}==true)
        host.finishTransaction();idle();check(host.state.value.page==HostPage.WALLET)
        scan();val next=checkNotNull(host.state.value.transaction.review)
        check(next.transactionId!=first.transactionId)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW)
        host.confirmAndSign(next.sessionId,next.transactionId)
        if(name=="review")host.background() else host.endSession()
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.transaction.signedPsbt==null)
    }
    for((kind,label,sighash) in listOf(
        Triple(AccountType.P2PKH,"p2pkh","ALL"),Triple(AccountType.P2SH_P2WPKH,"p2sh-p2wpkh","ALL"),
        Triple(AccountType.P2WPKH,"p2wpkh","ALL"),Triple(AccountType.P2TR,"p2tr","DEFAULT"),Triple(AccountType.P2TR,"p2tr","ALL"))) {
        var exits=0
        val host=SessionController(true,dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.beginImport();idle();host.showSeedScanner()
        val entry=SeedEntry();repeat(11){entry.pushWord(0u)};entry.pushWord(3u);entry.finishWords()
        host.acceptScannedSeed(entry);host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle();host.applyAccountSelection(0u,kind);idle()
        check(host.state.value.wallet?.accountType==kind)
        val bytes=File("build/generated/binding-fixtures/single-sig-$label-3-$sighash.psbt").readBytes()
        host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes));idle()
        val review=checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(review.sessionId,review.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.completed==3u)
        val signed=checkNotNull(host.state.value.transaction.signedPsbt)
        val encoder=UrEncoder("crypto-psbt",cborBytes(signed),30);val decoder=URDecoder()
        repeat(encoder.partCount*3){if(decoder.result==null)decoder.receivePart(encoder.nextPart())};encoder.close()
        check(decoder.result.ur.cborBytes.contentEquals(cborBytes(signed)))
        host.finishTransaction();idle();host.showAccountSettings();host.changeAccount(1u,AccountType.P2WPKH);idle()
        check(host.state.value.transaction.review==null && host.state.value.transaction.signedPsbt==null && host.state.value.wallet?.account==1u)
        host.confirmAndSign(review.sessionId,review.transactionId);idle();check(host.state.value.page==HostPage.WALLET)
        host.endSession();withTimeout(10000){while(exits==0)delay(1)}
    }
    // Signed QR action labels and plain-Chinese summary behavior.
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = true) == listOf("已扫码，返回钱包"))
    check(org.oms.signer.ui.transaction.signedQrActionLabels(savedProfile = false) == listOf("已扫码，返回钱包", "已扫码，清空并离开"))
    val singleOneProgress = SignProgress(1u, 1u, 1u, 1u)
    val singleOneText = org.oms.signer.ui.transaction.signedQrSummaryText(null, singleOneProgress)
    check(!singleOneText.contains("1 / 1") && !singleOneText.contains("1/1")) { "single-sig must hide redundant (1/1): $singleOneText" }
    val singleThreeProgress = SignProgress(1u, 1u, 3u, 3u)
    check(org.oms.signer.ui.transaction.signedQrSummaryText(null, singleThreeProgress).contains("3 笔输入"))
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
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview, null).contains("仍有 2 笔输入"))
    check(org.oms.signer.ui.transaction.signedQrSummaryText(sampleReview.copy(thresholdMetAfterSigning = 2u), null).contains("已凑齐所需的 2 个签名"))
    println("PASS: one/multiple verified signatures, explicit current confirmation, one-step confirm-and-sign binding, 3 fountain densities beyond first cycle, consecutive transactions, cancel/background drains without export")
}
