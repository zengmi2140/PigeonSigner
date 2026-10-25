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

fun main()=runBlocking {
    val matrix=DataInputStream(FileInputStream("build/generated/binding-fixtures/reviews.bin"))
    val cases=matrix.readInt()
    repeat(cases) {
        val name=matrix.readUTF();val network=if(matrix.readUTF()=="signet")AppNetwork.SIGNET else AppNetwork.BITCOIN
        val entry=SeedEntry()
        repeat(matrix.readInt()){entry.pushWord(matrix.readUnsignedShort().toUShort())}
        entry.finishWords();val fp=entry.choosePassphrase(byteArrayOf())
        val wallet=entry.confirm(fp,network,0u);entry.close()
        val payload=ByteArray(matrix.readInt());matrix.readFully(payload)
        val result=matrix.readUTF();val reason=matrix.readUTF();val fee=matrix.readLong()
        val payments=matrix.readInt();val change=matrix.readInt();val lock=matrix.readLong()
        val warnings=List(matrix.readInt()){matrix.readUTF()}
        val tx=wallet.importTransaction(payload)
        try {
            if(result=="review") {
                val view=tx.review()
                if(fee>=0)check(view.feeSat.toLong()==fee){name}
                if(payments>=0)check(view.payments.size==payments){name}
                if(change>=0)check(view.change.size==change){name}
                if(lock>=0)check(view.lockTime.toLong()==lock){name}
                check(view.warnings.map{it.code}==warnings){name}
                val facts=org.oms.signer.ui.transaction.reviewFacts(view)
                check(facts.contains("手续费" to "${view.feeSat} sat")){name}
                check(facts.contains("输入 / 输出" to "${view.inputCount} / ${view.outputCount}")){name}
                if(view.lockTime!=0u)check(facts.contains("nLockTime" to view.lockTime.toString())){name}
                for(payment in view.payments)check(Regex("[0-9]+\\.[0-9]{8}").matches(payment.amountBtc))
            } else {
                try{tx.review();error("rejected external case accepted: $name")}
                catch(rejected:SessionException.ReviewRejected){check(rejected.code==reason){name}}
            }
        } finally{tx.close();wallet.endSession();wallet.close()}
    }
    matrix.close()
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits=0
    val host=SessionController(true,{100L},dispatcher,{exits++})
    suspend fun idle()=withTimeout(5000){while(host.state.value.busy)delay(1)}
    val input=DataInputStream(FileInputStream("build/generated/binding-fixtures/review-words.bin"))
    val words=try{List(12){input.readUnsignedShort()}}finally{input.close()}
    host.beginImport();idle()
    for(word in words){host.pushWord(word.toUShort());idle()}
    host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
    host.changeAccount(AppNetwork.SIGNET,0u);idle()
    val bytes=java.io.File("build/generated/binding-fixtures/review.psbt").readBytes()
    suspend fun scan(payload:ByteArray) {
        host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(payload));idle()
    }
    scan(bytes)
    check(host.state.value.page==HostPage.REVIEW)
    val review=checkNotNull(host.state.value.review)
    check(review.feeSat==5000uL && review.payments.single().amountBtc=="0.01000000")
    check(review.change.single().amountBtc=="0.98995000")
    host.confirmReview(review.sessionId,review.transactionId+1u)
    check(!host.state.value.reviewConfirmed)
    host.confirmReview(review.sessionId,review.transactionId);idle()
    check(host.state.value.reviewConfirmed)
    host.discardTransaction();idle()
    check(host.state.value.page==HostPage.WALLET && host.state.value.review==null)
    scan(bytes)
    val next=checkNotNull(host.state.value.review)
    check(next.transactionId!=review.transactionId && !host.state.value.reviewConfirmed)
    host.confirmReview(review.sessionId,review.transactionId)
    check(!host.state.value.reviewConfirmed)
    host.changeAccount(AppNetwork.SIGNET,1u);idle()
    host.confirmReview(next.sessionId,next.transactionId)
    check(host.state.value.review==null && !host.state.value.reviewConfirmed)
    host.showAccountSettings();host.changeAccount(AppNetwork.SIGNET,0u);idle()
    scan(byteArrayOf(0,1,2))
    check(host.state.value.page==HostPage.REJECTED && host.state.value.review==null)
    check(checkNotNull(host.state.value.rejection).reason.isNotBlank())
    host.confirmReview(next.sessionId,next.transactionId)
    check(!host.state.value.reviewConfirmed)
    host.discardTransaction();idle()
    host.showAccountSettings();host.changeAccount(AppNetwork.SIGNET,1u);idle();scan(bytes)
    check(host.state.value.page==HostPage.REJECTED)
    host.endSession();withTimeout(5000){while(exits==0)delay(1)}
    println("PASS: $cases external cases; external review amounts, rejection, same-transaction confirmation, stale confirmation and account invalidation")
}
