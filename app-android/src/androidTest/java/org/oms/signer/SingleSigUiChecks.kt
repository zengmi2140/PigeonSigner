package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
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
    val activity=openCardProfileWallet(test)
    val windowCapture = WindowProtectionAssertions(test, activity)
    windowCapture.expectSensitive(false, "WALLET")
    val host=activity.session
    check(host.state.value.wallet?.accountType==kind)
    check(host.state.value.wallet?.path=="m/${purpose}h/1h/0h")
    UiSnapshots.capture(test,"issue69-$name-wallet")
    ui.click(activity.getString(R.string.common_export_account));ui.await{!host.state.value.busy && host.state.value.accountExport!=null}
    ui.seek(activity.getString(R.string.account_export_formats_toggle));ui.onScreen(activity.getString(R.string.account_export_qr_description))
    val account=checkNotNull(host.state.value.accountExport)
    check(account.text==golden(0).text && account.accountType==kind && account.purpose==purpose.toUInt() && account.depth==3.toUByte())
    val cbor=accountCbor(account)
    test.sendStatus(1,Bundle().apply {
        putString("single_sig_account",name)
        putString("account_text",account.text)
        putString("account_cbor",android.util.Base64.encodeToString(cbor,android.util.Base64.NO_WRAP))
    })
    UiSnapshots.capture(test,"issue69-$name-account-ur")
    ui.click(activity.getString(R.string.account_export_formats_toggle))
    ui.click(activity.getString(R.string.account_export_text_qr));UiSnapshots.capture(test,"issue69-$name-account-text")
    val bitmap=QrImage.encode(account.text)
    try{val decoded=zxingcpp.BarcodeReader().read(bitmap);check(decoded.size==1 && java.util.Arrays.equals(decoded[0].bytes,account.text.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))}finally{bitmap.recycle()}
    ui.click(activity.getString(R.string.common_done));ui.await{host.state.value.page==HostPage.WALLET}
    ui.click(activity.getString(R.string.account_address_receive_chain));ui.await{!host.state.value.busy && host.state.value.page==HostPage.ADDRESS}
    check(host.state.value.addressBook.rows.subList(0,3)==java.util.Arrays.asList(*golden(0).receive))
    UiSnapshots.capture(test,"issue69-$name-receive")
    ui.click(activity.getString(R.string.account_address_change_chain));ui.await{!host.state.value.busy && host.state.value.addressBook.chain==AddressChain.CHANGE}
    check(host.state.value.addressBook.rows.subList(0,3)==java.util.Arrays.asList(*golden(0).change))
    ui.click(activity.getString(R.string.account_wallet_verify_address));ui.await{host.state.value.page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync{host.publicScanResult(PublicScanResult.Address(golden(0).change[2]))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.ADDRESS_RESULT}
    val found=checkNotNull(host.state.value.addressBook.lookup?.match)
    check(found.index==2u && found.chain==AddressChain.CHANGE)
    UiSnapshots.capture(test,"issue69-$name-address-result")
    ui.click(activity.getString(R.string.account_wallet_return_address_list));ui.click(activity.getString(R.string.common_back));ui.await{host.state.value.page==HostPage.WALLET}
    val source=test.context.assets.open("single-sig-$label-3-$sighash.psbt")
    val payload=ByteArray(source.available());try{java.io.DataInputStream(source).readFully(payload)}finally{source.close()}
    test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(payload))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
    windowCapture.expectSensitive(false, "REVIEW")
    checkNotNull(host.state.value.transaction.review)
    UiSnapshots.capture(test,"issue69-$name-review")
    ui.scrollToBottom();ui.dragReviewSlider()
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.CARD_REAUTHORIZE}
    windowCapture.expectSensitive(false, "CARD_REAUTHORIZE")
    val encoder=UrEncoder("crypto-psbt",cborBytes(payload),30)
    val decoder=org.oms.signer.camera.PublicQrScanner()
    var recovered:ByteArray?=null
    try {
        var frames=0
        while(recovered==null && frames++<encoder.partCount*12) {
            val result=decoder.receive(encoder.nextPart().toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
            if(result is PublicScanResult.Psbt)recovered=result.bytes
        }
        check(java.util.Arrays.equals(recovered,payload))
    } finally {decoder.close();encoder.close()}

    ui.click(activity.getString(R.string.common_back));ui.await{host.state.value.page==HostPage.REVIEW}
    ui.clickTag("chrome_BACK", activity.getString(R.string.common_back));ui.await{host.state.value.page==HostPage.WALLET}
    val summary = "PASS: $name card-profile export, receive/change lookup, review, confirm to card tap and QR codec roundtrip; optical/NFC untested"
    test.sendStatus(1,Bundle().apply {
        putString("single_sig_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","singlesig")
    })
    writeSessionStatus(test, SINGLESIG_STATUS, summary)
    ui.click(activity.getString(R.string.common_back));ui.seek(activity.getString(R.string.card_access_exit_wallet_body));ui.click(activity.getString(R.string.card_access_exit_clear))
    SystemClock.sleep(15000);error("single-sig process survived shutdown")
}
