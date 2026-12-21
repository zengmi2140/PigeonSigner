package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AddressChain
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.QrImage
import org.oms.signer.session.HostPage

private data class AccountGolden(val network:String,val account:Int,val fp:String,val text:String,val receive:Array<String>,val change:Array<String>)

/** Public account fixtures only. Actual screen-to-camera acceptance stays in 3.10b. */
fun checkAccountUi(test:Instrumentation,activity:MainActivity,click:(String)->Unit,await:(()->Boolean)->Unit) {
    val input=java.io.DataInputStream(test.context.assets.open("native-accounts.bin"))
    val cases=ArrayList<AccountGolden>()
    try {
        repeat(input.readInt()) {
            val network=input.readUTF();val account=input.readInt();val fp=input.readUTF();val text=input.readUTF()
            repeat(3){input.readUTF()}
            cases.add(AccountGolden(network,account,fp,text,Array(3){input.readUTF()},Array(3){input.readUTF()}))
        }
    } finally {input.close()}
    fun golden(network:String,account:Int):AccountGolden {
        for(value in cases)if(value.network==network && value.account==account)return value
        error("missing public account golden")
    }
    fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && predicate(node))return node
        for(i in 0 until node.childCount){val found=find(node.getChild(i),predicate);if(found!=null)return found}
        return null
    }
    fun caption():String? {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        return find(test.uiAutomation.rootInActiveWindow) {java.util.regex.Pattern.matches("qr-frame-[0-9]+",it.viewIdResourceName ?: "")}?.viewIdResourceName
    }
    val expected=golden("signet",0)
    val layout=UiActions(test)
    layout.clickTag("wallet_export_account", R.string.common_export_account)
    await {!activity.session.state.value.busy && activity.session.state.value.page==HostPage.ACCOUNT_QR}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,R.string.account_export_formats_toggle)!=null
    }
    layout.onScreen(R.string.account_export_qr_description)
    layout.clickTag("account_export_options", R.string.account_export_formats_toggle)
    layout.seek(R.string.account_export_density_speed)
    layout.seek(R.string.account_export_pause)
    layout.onScreen(R.string.account_export_density_low);layout.onScreen(R.string.account_export_density_high)
    layout.onScreen(R.string.account_export_pause);layout.seek(R.string.account_export_speed_fast)
    layout.centeredTitle(R.string.common_export_account)
    UiSnapshots.capture(test,"21-account-export")
    check(activity.session.state.value.accountExport?.text==expected.text)
    test.sendStatus(1,Bundle().apply {putString("account_stage","native fountain")})
    val data=checkNotNull(activity.session.state.value.accountExport)
    val payload=org.oms.signer.qr.accountCbor(data)
    for(density in intArrayOf(10,30,120)) {
        val live=org.oms.signer.qr.UrEncoder("crypto-account",payload,density)
        try {repeat(live.partCount*2+5) {QrImage.matrix(live.nextPart())}} finally {live.close()}
    }
    test.sendStatus(1,Bundle().apply {putString("account_stage","pause/resume")})
    click(activity.getString(R.string.account_export_pause))
    SystemClock.sleep(250)
    val paused=checkNotNull(caption());check(!java.util.regex.Pattern.matches("qr-frame-0",paused))
    SystemClock.sleep(600);check(caption()==paused) {"paused account QR advanced"}
    click(activity.getString(R.string.account_export_resume))
    SystemClock.sleep(800)
    click(activity.getString(R.string.account_export_pause))
    SystemClock.sleep(250)
    val resumed=checkNotNull(caption())
    fun frameNumber(value:String):Int {
        val match=java.util.regex.Pattern.compile("qr-frame-([0-9]+)").matcher(value)
        check(match.matches());return Integer.parseInt(checkNotNull(match.group(1)))
    }
    check(frameNumber(resumed)>frameNumber(paused)) {"resumed account QR did not advance"}
    click(activity.getString(R.string.account_export_resume))
    click(activity.getString(R.string.account_export_density_low));click(activity.getString(R.string.account_export_density_high));click(activity.getString(R.string.account_export_density_medium));click(activity.getString(R.string.account_export_speed_fast));click(activity.getString(R.string.account_export_speed_slow))
    click(activity.getString(R.string.account_export_text_qr))
    val bitmap=QrImage.encode(checkNotNull(activity.session.state.value.accountExport).text)
    try {
        val decoded=zxingcpp.BarcodeReader().read(bitmap)
        check(decoded.size==1 && decoded[0].bytes.contentEquals(expected.text.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
    } finally {bitmap.recycle()}
    UiSnapshots.capture(test,"21-account-text")
    click(activity.getString(R.string.account_export_public_hdkey))
    click(activity.getString(R.string.account_export_crypto_account_default))
    click(activity.getString(R.string.common_done))
    check(activity.session.state.value.accountExport==null)
    val state={activity.session.state.value}
    click(activity.getString(R.string.account_address_receive_chain))
    await {!state().busy && state().page==HostPage.ADDRESS}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,R.string.account_address_receive_chain)!=null &&
            layout.find(test.uiAutomation.rootInActiveWindow,R.string.account_address_change_chain)!=null
    }
    layout.onScreen(R.string.account_address_receive_chain);layout.onScreen(R.string.account_address_change_chain)
    UiSnapshots.capture(test,"20-addresses")
    check(layout.find(test.uiAutomation.rootInActiveWindow,"ADDRESS BOOK")==null)
    // Plain java.util.List calls: the release test APK cannot link to the app's shrunk Kotlin stdlib.
    check(state().addressBook.rows.subList(0,3)==java.util.Arrays.asList(*expected.receive))
    click(activity.getString(R.string.account_address_change_chain))
    await {!state().busy && state().addressBook.chain==AddressChain.CHANGE && state().addressBook.rows.let{!it.isEmpty() && it[0]==expected.change[0]}}
    check(state().addressBook.rows.subList(0,3)==java.util.Arrays.asList(*expected.change))
    click(activity.getString(R.string.account_wallet_next_page))
    await {!state().busy && state().addressBook.page==1 && state().addressBook.rows.size==10}
    click(activity.getString(R.string.account_wallet_previous_page))
    await {!state().busy && state().addressBook.page==0}
    click(activity.getString(R.string.account_wallet_show_address_qr, 1))
    await {state().addressBook.qrIndex==1u}
    UiSnapshots.capture(test,"20B-receive-address")
    click(activity.getString(R.string.common_close))
    await {state().addressBook.qrIndex==null}
    click(activity.getString(R.string.account_wallet_verify_address))
    await {state().page==HostPage.ADDRESS_SCAN}
    UiSnapshots.capture(test,"20A-address-scan")
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address("bitcoin:"+expected.change[2]+"?amount=0.01"))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup!=null}
    val found=checkNotNull(state().addressBook.lookup?.match)
    check(found.chain==AddressChain.CHANGE && found.index==2u && found.address==expected.change[2])
    layout.seek(R.string.account_address_match_change)
    check(layout.find(test.uiAutomation.rootInActiveWindow, R.string.account_address_match_receive) == null)
    click(activity.getString(R.string.account_wallet_return_address_list))
    await {state().page==HostPage.ADDRESS}
    click(activity.getString(R.string.account_wallet_verify_address))
    await {state().page==HostPage.ADDRESS_SCAN}
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address(expected.receive[0]))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup?.match?.chain == AddressChain.RECEIVE}
    layout.seek(R.string.account_address_match_receive)
    click(activity.getString(R.string.account_wallet_return_address_list))
    await {state().page==HostPage.ADDRESS}
    click(activity.getString(R.string.account_wallet_verify_address))
    await {state().page==HostPage.ADDRESS_SCAN}
    // A mainnet address of the same seed is outside the signet wallet and must not be reported as ours.
    test.runOnMainSync {activity.session.publicScanResult(PublicScanResult.Address(golden("bitcoin",0).receive[0]))}
    await {!state().busy && state().page==HostPage.ADDRESS_RESULT && state().addressBook.lookup!=null}
    check(state().addressBook.lookup?.match==null && state().addressBook.lookup?.invalid==false)
    click(activity.getString(R.string.account_wallet_return_address_list))
    await {state().page==HostPage.ADDRESS}
    click(activity.getString(R.string.common_back))
    await {state().page==HostPage.WALLET}
    click(activity.getString(R.string.common_account_settings))
    await {!state().busy && state().page==HostPage.ACCOUNT && state().wallet!=null && state().accountSelection==null}
    await {
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        layout.find(test.uiAutomation.rootInActiveWindow,R.string.account_address_type_label)!=null
    }
    UiSnapshots.capture(test,"wallet-account-settings")
    click(activity.getString(R.string.account_index_add_description));click(activity.getString(R.string.account_apply_card))
    await {!state().busy && state().page==HostPage.CARD_REAUTHORIZE && state().cardSession.targetAccount==1u}
    click(activity.getString(R.string.common_back))
    await {!state().busy && state().page==HostPage.ACCOUNT && state().wallet?.account?.toInt()==0}
    click(activity.getString(R.string.account_apply))
    await {!state().busy && state().page==HostPage.WALLET && state().wallet?.account?.toInt()==0}
    check(state().accountExport==null && state().addressBook.lookup==null)
    layout.clickTag("wallet_export_account", R.string.common_export_account)
    await {!state().busy && state().accountExport!=null}
    check(state().accountExport?.text==golden("signet",0).text)
    val now=java.util.concurrent.atomic.AtomicLong(0)
    val expired=org.oms.signer.camera.PublicQrScanner(true,{now.get()})
    try {
        now.set(60000)
        check(expired.receive(expected.receive[0].toByteArray(java.nio.charset.StandardCharsets.US_ASCII)) is PublicScanResult.Error)
    } finally {expired.close();expired.close()}
    click(activity.getString(R.string.common_back))
    await { state().page == HostPage.WALLET }
    test.sendStatus(1,Bundle().apply {putString("account_checks","PASS: external account goldens; UR/text switch and pause; paged address list, QR sheet, bounded scan lookup found/not-found; account/network invalidation; optical untested")})
}
