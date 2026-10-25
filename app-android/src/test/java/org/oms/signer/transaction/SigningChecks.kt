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
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.*
import com.sparrowwallet.hummingbird.URDecoder

fun main()=runBlocking {
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for(name in listOf("review","multi")) {
        var exits=0
        val host=SessionController(true,{100L},dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.beginImport();idle()
        val words=DataInputStream(File("build/generated/binding-fixtures/$name-words.bin").inputStream())
        try{repeat(12){host.pushWord(words.readUnsignedShort().toUShort());idle()}}finally{words.close()}
        host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
        host.changeAccount(AppNetwork.SIGNET,0u);idle()
        val bytes=File("build/generated/binding-fixtures/$name.psbt").readBytes()
        suspend fun scan() {
            host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes));idle()
        }
        scan()
        val first=checkNotNull(host.state.value.review)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW) {"unsigned approval bypass"}
        host.confirmReview(first.sessionId,first.transactionId);idle()
        host.startSigning(first.sessionId,first.transactionId+1u)
        check(host.state.value.page==HostPage.REVIEW)
        host.startSigning(first.sessionId,first.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR)
        val progress=checkNotNull(host.state.value.signProgress)
        check(progress.completed==progress.total && progress.total.toInt()==if(name=="review")1 else 2)
        val signed=checkNotNull(host.state.value.signedPsbt)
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
        check(host.state.value.signedPsbt==null && host.state.value.signProgress==null)
        scan();val combined=checkNotNull(host.state.value.review)
        host.confirmAndSign(combined.sessionId,combined.transactionId+1u);idle()
        check(host.state.value.page==HostPage.REVIEW && !host.state.value.reviewConfirmed) {"stale one-step approval accepted"}
        host.confirmAndSign(combined.sessionId,combined.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR && host.state.value.signProgress?.let{it.completed==it.total}==true)
        host.finishTransaction();idle();check(host.state.value.page==HostPage.WALLET)
        scan();val next=checkNotNull(host.state.value.review)
        check(next.transactionId!=first.transactionId)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW)
        host.confirmReview(next.sessionId,next.transactionId);idle()
        host.startSigning(next.sessionId,next.transactionId)
        if(name=="review")host.background() else host.endSession()
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.signedPsbt==null)
    }
    println("PASS: one/multiple verified signatures, explicit current confirmation, one-step confirm-and-sign binding, 3 fountain densities beyond first cycle, consecutive transactions, cancel/background drains without export")
}
