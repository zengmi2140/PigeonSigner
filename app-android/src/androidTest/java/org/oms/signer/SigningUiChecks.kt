package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.QrImage
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostPage

/** Public fixture transport is machine acceptance; screen-to-camera return remains 3.15. */
fun checkSigningUi(test: Instrumentation, multi: Boolean) {
    val ui=UiActions(test)
    val name=if(multi) "multi" else "review"
    val activity=openCardProfileWallet(test)
    val host=activity.session
    val source=test.context.assets.open("$name.psbt")
    val payload=ByteArray(source.available())
    try{java.io.DataInputStream(source).readFully(payload)}finally{source.close()}
    var previousId=0L
    repeat(2) { round ->
        test.runOnMainSync{host.showPsbtScanner()}
        if(UiSnapshots.enabled) {ui.await{host.state.value.page==HostPage.PSBT_SCAN};UiSnapshots.capture(test,"22-transaction-scan")}
        test.runOnMainSync{host.publicScanResult(PublicScanResult.Psbt(payload))}
        ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        val review=checkNotNull(host.state.value.transaction.review)
        check(review.transactionId.toLong()>previousId);previousId=review.transactionId.toLong()
        ui.scrollToBottom()
        ui.click("确认并签名");ui.await{host.state.value.page==HostPage.CARD_REAUTHORIZE && !host.state.value.busy}
        if (UiSnapshots.enabled && round == 0) {
            val dummyProgress = SignProgress(review.sessionId, review.transactionId, 1u, 2u)
            val value = host.state.value.copy(transaction = host.state.value.transaction.copy(signProgress = dummyProgress))
            UiSnapshots.state(test, activity, value.copy(page = HostPage.SIGNING), "26-signing-public-state-fixture")
            UiSnapshots.state(test, activity, value.copy(page = HostPage.INTERRUPTED, transaction = value.transaction.copy(signReason = "卡片连接中断。")), "28-interrupted-public-state-fixture")
            UiSnapshots.state(test, activity, value.copy(page = HostPage.SIGNED_QR, transaction = value.transaction.copy(signedPsbt = payload, signProgress = dummyProgress.copy(completed = 2u))), "27-signed-transaction")
        }
        if(round==0) {
            test.sendStatus(1,Bundle().apply{putString("signed_$name",android.util.Base64.encodeToString(payload,android.util.Base64.NO_WRAP))})
            for(density in intArrayOf(10,30,120)) {
                val encoder=UrEncoder("crypto-psbt",cborBytes(payload),density)
                val decoder=org.oms.signer.camera.PublicQrScanner()
                var recovered:ByteArray?=null
                repeat(encoder.partCount){encoder.nextPart()}
                var frames=0
                while(recovered==null && frames++<encoder.partCount*12) {
                    val frame=encoder.nextPart()
                    check(frame==frame.uppercase(java.util.Locale.ROOT))
                    val received=decoder.receive(frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
                    if(received is PublicScanResult.Psbt)recovered=received.bytes
                    // The independent native decoder reads generated public bitmap frames.
                    val bitmap=QrImage.encode(frame)
                    try {
                        val decoded=zxingcpp.BarcodeReader().read(bitmap)
                        check(decoded.size==1 && java.util.Arrays.equals(decoded[0].bytes,frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
                    } finally{bitmap.recycle()}
                }
                check(java.util.Arrays.equals(recovered,payload))
                decoder.close();encoder.close()
            }
        }
        ui.click("返回");ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
        ui.click("放弃交易");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.review==null)
    }
    val summary = "PASS: $name card-profile review, confirmation to card tap, fountain/ZXing readback, consecutive transactions"
    test.sendStatus(1,Bundle().apply {
        putString("signing_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","signing")
    })
    writeSessionStatus(test, SIGNING_STATUS, summary)
    ui.click("退出本次使用")
    ui.await{host.state.value.endConfirmation}
    ui.click("清空并离开")
    SystemClock.sleep(15000);error("signing process survived shutdown")
}
