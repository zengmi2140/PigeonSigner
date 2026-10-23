package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.*

fun main()=runBlocking {
    val codecs=FfiConverterTypeQrCodec.handleMap.size
    val observers=FfiConverterTypeTransactionObserver.handleMap.size
    repeat(100) {
        val session=QrSession(org.oms.signer.qr.QrCodecBridge())
        session.restart(100uL);session.stop();session.close()
        check(FfiConverterTypeQrCodec.handleMap.size==codecs){"native QR callback retained after close"}
        val encoder=org.oms.signer.qr.UrEncoder("crypto-psbt",org.oms.signer.qr.cborBytes(byteArrayOf(1,2,3)),30)
        encoder.nextPart();encoder.close();encoder.close()
        check(runCatching{encoder.nextPart()}.isFailure)
    }
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for(phase in listOf("import","scan","review","export")) {
        var now=100L;var exits=0
        val host=SessionController(true,{now},dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.beginImport();idle()
        if(phase!="import") {
            val input=DataInputStream(File("build/generated/binding-fixtures/review-words.bin").inputStream())
            try{repeat(12){host.pushWord(input.readUnsignedShort().toUShort());idle()}}finally{input.close()}
            host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
            host.changeAccount(AppNetwork.SIGNET,0u);idle();host.showPsbtScanner()
            if(phase!="scan") {
                host.publicScanResult(PublicScanResult.Psbt(File("build/generated/binding-fixtures/review.psbt").readBytes()));idle()
                val review=checkNotNull(host.state.value.review)
                // Acknowledgment delivered after loss of foreground must not restore approval.
                host.confirmReview(review.sessionId,review.transactionId)
                host.background();idle();host.foreground()
                check(!host.state.value.reviewConfirmed){"late confirmation survived background"}
                if(phase=="export") {
                    host.confirmReview(review.sessionId,review.transactionId);idle()
                    host.startSigning(review.sessionId,review.transactionId);idle()
                    check(host.state.value.page==HostPage.SIGNED_QR)
                }
            }
        }
        val page=host.state.value.page
        val reviewId=host.state.value.review?.transactionId
        host.pauseDisplay();now+=60000;host.foreground()
        check(exits==0 && host.state.value.page==page && host.state.value.review?.transactionId==reviewId)
        host.background();now+=29999;host.foreground()
        check(exits==0 && host.state.value.page==page && !host.state.value.reviewConfirmed)
        host.background();now+=30000;host.foreground()
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.wallet==null && host.state.value.review==null && host.state.value.signedPsbt==null)
        check(FfiConverterTypeTransactionObserver.handleMap.size==observers){"native signing observer retained after shutdown"}
    }
    println("PASS: 100 QR callback/encoder close cycles and signing observer registry return to baseline; import/scan/review/export retain only live state through rotation; no late approval after background; exact 30s expiry drops native owners and exports")
}
