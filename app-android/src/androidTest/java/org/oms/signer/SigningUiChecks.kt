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

/** Waits for the session activity the entry instance started with the import action. */
internal fun openImportPage(test: Instrumentation): MainActivity {
    val activity = awaitSessionActivity()
    // The session only starts its action once the activity holds focus; wait for the page instead of
    // touching the window while it is still being laid out.
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var state = activity.session.state.value
    while (SystemClock.elapsedRealtime() < deadline) {
        state = activity.session.state.value
        if (state.page == HostPage.IMPORT) return activity
        SystemClock.sleep(200)
    }
    error("session did not open the seed import: page=${state.page} error=${state.error}")
}

/** Public fixture transport is machine acceptance; screen-to-camera return remains 3.15. */
fun checkSigningUi(test: Instrumentation, multi: Boolean) {
    val ui=UiActions(test)
    val name=if(multi) "multi" else "review"
    val activity=openImportPage(test)
    val host=activity.session
    ui.await{!host.state.value.busy}
    test.runOnMainSync{host.showSeedScanner()}
    val entry=SeedEntry();val input=java.io.DataInputStream(test.context.assets.open("$name-words.bin"))
    try{repeat(12){entry.pushWord(input.readUnsignedShort().toUShort())}}finally{input.close()}
    entry.finishWords();test.runOnMainSync{host.acceptScannedSeed(entry)}
    ui.click("不使用密码短语（推荐大多数用户）");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
    ui.click("指纹一致，继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
    ui.click("继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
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
        ui.click("确认并签名");ui.await{host.state.value.page==HostPage.SIGNED_QR && !host.state.value.busy}
        ui.await{ui.find(test.uiAutomation.rootInActiveWindow,"电脑扫不出？调节二维码密度与速度 ⌄")!=null}
        ui.onScreen("签名交易二维码")
        ui.click("电脑扫不出？调节二维码密度与速度 ⌄")
        ui.await{ui.find(test.uiAutomation.rootInActiveWindow,"暂停播放")!=null}
        ui.onScreen("暂停播放");ui.onScreen("快 · 200 ms")
        val progress=checkNotNull(host.state.value.transaction.signProgress)
        check(progress.completed==progress.total && progress.total.toInt()==if(multi)2 else 1)
        ui.seek("签名已完成（${progress.completed} / ${progress.total}）")
        UiSnapshots.capture(test,"27-signed-transaction")
        if (UiSnapshots.enabled && round == 0) {
            val value = host.state.value.copy(transaction = host.state.value.transaction.copy(signProgress = progress.copy(completed = 1u, total = 2u)))
            UiSnapshots.state(test, activity, value.copy(page = HostPage.SIGNING), "26-signing-public-state-fixture")
            UiSnapshots.state(test, activity, value.copy(page = HostPage.INTERRUPTED, transaction = value.transaction.copy(signReason = "卡片连接中断。")), "28-interrupted-public-state-fixture")
        }
        val signed=checkNotNull(host.state.value.transaction.signedPsbt)
        if(round==0) {
            test.sendStatus(1,Bundle().apply{putString("signed_$name",android.util.Base64.encodeToString(signed,android.util.Base64.NO_WRAP))})
            for(density in intArrayOf(10,30,120)) {
                val encoder=UrEncoder("crypto-psbt",cborBytes(signed),density)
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
                check(java.util.Arrays.equals(recovered,signed))
                decoder.close();encoder.close()
            }
            ui.click("暂停播放")
            val pattern=java.util.regex.Pattern.compile("qr-frame-[0-9]+")
            fun caption(node:AccessibilityNodeInfo?):String? {
                if(node==null)return null
                val text=node.viewIdResourceName
                if(node.isVisibleToUser && text!=null && pattern.matcher(text).matches())return text
                for(i in 0 until node.childCount){val found=caption(node.getChild(i));if(found!=null)return found}
                return null
            }
            fun currentCaption():String {
                test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
                return checkNotNull(caption(test.uiAutomation.rootInActiveWindow))
            }
            ui.seek("继续播放");SystemClock.sleep(400)
            val frozen=currentCaption()
            SystemClock.sleep(700)
            val still=currentCaption()
            check(still==frozen){"paused frame changed: $frozen -> $still"}
            ui.click("继续播放");SystemClock.sleep(700);ui.click("暂停播放")
            ui.seek("继续播放");SystemClock.sleep(250)
            val resumed=currentCaption()
            fun frameNumber(value:String):Int {
                val match=java.util.regex.Pattern.compile("qr-frame-([0-9]+)").matcher(value)
                check(match.matches());return Integer.parseInt(checkNotNull(match.group(1)))
            }
            check(frameNumber(resumed)>frameNumber(frozen))
            for(label in arrayOf("低","中","高"))ui.click(label)
            ui.click("快 · 200 ms");ui.seek("慢 · 500 ms");ui.click("慢 · 500 ms");ui.seek("快 · 200 ms")
        }
        ui.seek("请用观察钱包扫描此二维码")
        ui.click("已在观察钱包扫码，返回钱包");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.review==null)
    }
    val summary = "PASS: $name native product signing, verified count, trimmed public export, fountain/ZXing readback, pause/speed/density, consecutive transactions"
    test.sendStatus(1,Bundle().apply {
        putString("signing_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","signing")
    })
    writeSessionStatus(test, SIGNING_STATUS, summary)
    ui.click("结束会话")
    ui.await{host.state.value.endConfirmation}
    ui.click("清空并离开")
    SystemClock.sleep(15000);error("signing process survived shutdown")
}
