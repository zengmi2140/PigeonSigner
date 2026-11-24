package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.QrImage
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.HostPage

private class SingleSigGolden(val network:String,val purpose:Int,val account:Int,val text:String,val receive:Array<String>,val change:Array<String>)

/** Public test APK fixtures through the native product UI, never optical/NFC evidence. */
fun checkSingleSigUi(test:Instrumentation,scenario:Int) {
    check(scenario in 0..4)
    val purpose=intArrayOf(44,49,84,86,86)[scenario]
    val label=arrayOf("p2pkh","p2sh-p2wpkh","p2wpkh","p2tr","p2tr")[scenario]
    val typeLabel=arrayOf("传统 P2PKH","嵌套隔离见证","原生隔离见证","Taproot","Taproot")[scenario]
    val kind=when(purpose){44->AccountType.P2PKH;49->AccountType.P2SH_P2WPKH;84->AccountType.P2WPKH;else->AccountType.P2TR}
    val sighash=if(scenario==3)"DEFAULT" else "ALL"
    val name="$label-$sighash"
    val goldens=ArrayList<SingleSigGolden>()
    val input=java.io.DataInputStream(test.context.assets.open("single-sig-accounts.bin"))
    try {
        repeat(input.readInt()) {
            val network=input.readUTF();val p=input.readInt();val a=input.readInt()
            input.readUTF();val text=input.readUTF();repeat(3){input.readUTF()}
            goldens.add(SingleSigGolden(network,p,a,text,Array(3){input.readUTF()},Array(3){input.readUTF()}))
        }
    } finally {input.close()}
    fun golden(account:Int):SingleSigGolden {
        for(value in goldens)if(value.network=="signet" && value.purpose==purpose && value.account==account)return value
        error("missing independent single-sig account")
    }
    val ui=UiActions(test)
    val activity=openImportPage(test)
    val debug=activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE!=0
    check((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE!=0)==!debug)
    val host=activity.session
    ui.await{!host.state.value.busy}
    test.runOnMainSync{host.showSeedScanner()}
    val entry=SeedEntry();repeat(11){entry.pushWord(0u)};entry.pushWord(3u);entry.finishWords()
    test.runOnMainSync{host.acceptScannedSeed(entry)}
    ui.click("不使用密码短语（推荐大多数用户）");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
    ui.click("指纹一致，继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
    if(purpose!=84)ui.click(typeLabel)
    UiSnapshots.capture(test,"issue69-$name-settings")
    ui.seek("继续");ui.onScreen("继续")
    ui.click("继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
    check(host.state.value.wallet?.accountType==kind)
    check(host.state.value.wallet?.path=="m/${purpose}h/1h/0h")
    UiSnapshots.capture(test,"issue69-$name-wallet")
    ui.click("导出账户");ui.await{!host.state.value.busy && host.state.value.accountExport!=null}
    ui.seek("电脑扫不出？调节二维码密度与速度 ⌄");ui.onScreen("账户二维码")
    val account=checkNotNull(host.state.value.accountExport)
    check(account.text==golden(0).text && account.accountType==kind && account.purpose==purpose.toUInt() && account.depth==3.toUByte())
    val cbor=accountCbor(account)
    test.sendStatus(1,Bundle().apply {
        putString("single_sig_account",name)
        putString("account_text",account.text)
        putString("account_cbor",android.util.Base64.encodeToString(cbor,android.util.Base64.NO_WRAP))
    })
    UiSnapshots.capture(test,"issue69-$name-account-ur")
    ui.click("单张文本码");UiSnapshots.capture(test,"issue69-$name-account-text")
    val bitmap=QrImage.encode(account.text)
    try{val decoded=zxingcpp.BarcodeReader().read(bitmap);check(decoded.size==1 && java.util.Arrays.equals(decoded[0].bytes,account.text.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))}finally{bitmap.recycle()}
    ui.click("完成");ui.await{host.state.value.page==HostPage.WALLET}
    ui.click("收款地址");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ADDRESS}
    check(host.state.value.addressBook.rows.subList(0,3)==java.util.Arrays.asList(*golden(0).receive))
    UiSnapshots.capture(test,"issue69-$name-receive")
    ui.click("找零地址");ui.await{!host.state.value.busy && host.state.value.addressBook.chain==AddressChain.CHANGE}
    check(host.state.value.addressBook.rows.subList(0,3)==java.util.Arrays.asList(*golden(0).change))
    ui.click("扫码核验地址");ui.await{host.state.value.page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync{host.publicScanResult(PublicScanResult.Address(golden(0).change[2]))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.ADDRESS_RESULT}
    val found=checkNotNull(host.state.value.addressBook.lookup?.match)
    check(found.index==2u && found.chain==AddressChain.CHANGE)
    UiSnapshots.capture(test,"issue69-$name-address-result")
    ui.click("返回地址列表");ui.click("返回");ui.await{host.state.value.page==HostPage.WALLET}
    val source=test.context.assets.open("single-sig-$label-3-$sighash.psbt")
    val payload=ByteArray(source.available());try{java.io.DataInputStream(source).readFully(payload)}finally{source.close()}
    test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(payload))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
    checkNotNull(host.state.value.transaction.review)
    UiSnapshots.capture(test,"issue69-$name-review")
    ui.scrollToBottom();ui.click("确认并签名")
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.SIGNED_QR}
    val progress=checkNotNull(host.state.value.transaction.signProgress)
    check(progress.completed==3u && progress.total==3u)
    ui.seek("电脑扫不出？调节二维码密度与速度 ⌄");ui.onScreen("签名交易二维码");UiSnapshots.capture(test,"issue69-$name-signed")
    val signed=checkNotNull(host.state.value.transaction.signedPsbt)
    test.sendStatus(1,Bundle().apply{putString("signed_single_sig",android.util.Base64.encodeToString(signed,android.util.Base64.NO_WRAP));putString("single_sig_case",name)})
    val encoder=UrEncoder("crypto-psbt",cborBytes(signed),30)
    val decoder=org.oms.signer.camera.PublicQrScanner()
    var recovered:ByteArray?=null
    try {
        var frames=0
        while(recovered==null && frames++<encoder.partCount*12) {
            val result=decoder.receive(encoder.nextPart().toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
            if(result is PublicScanResult.Psbt)recovered=result.bytes
        }
        check(java.util.Arrays.equals(recovered,signed))
    } finally {decoder.close();encoder.close()}

    ui.seek("请用观察钱包扫描此二维码")
    ui.click("已在观察钱包扫码，返回钱包");ui.await{host.state.value.page==HostPage.WALLET}
    ui.click("账户设置");ui.click("修改 ⌄");ui.click("账户编号加一");ui.click("应用")
    ui.await{!host.state.value.busy && host.state.value.wallet?.account?.toInt()==1 && host.state.value.page==HostPage.WALLET}
    check(host.state.value.wallet?.accountType==kind && host.state.value.transaction.review==null && host.state.value.transaction.signedPsbt==null)
    ui.click("导出账户");ui.await{!host.state.value.busy && host.state.value.accountExport!=null}
    check(host.state.value.accountExport?.text==golden(1).text)
    ui.click("完成")
    check(host.state.value.page==HostPage.WALLET && host.state.value.transaction.signedPsbt==null)
    ui.click("账户设置")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "多签") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "原生隔离见证 P2WSH") == null)
    UiSnapshots.capture(test,"single-wallet-account-settings")
    ui.click(if(kind==AccountType.P2TR)"原生隔离见证" else "Taproot")
    ui.click("返回")
    check(host.state.value.wallet?.accountType==kind)
    val summary = "PASS: $name native type selection, account 0/1 export, receive/change lookup, three verified signatures, QR codec roundtrip and stale request/cancel checks; optical/NFC untested"
    test.sendStatus(1,Bundle().apply {
        putString("single_sig_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","singlesig")
    })
    writeSessionStatus(test, SINGLESIG_STATUS, summary)
    ui.click("结束会话");ui.click("清空并离开")
    SystemClock.sleep(15000);error("single-sig process survived shutdown")
}
