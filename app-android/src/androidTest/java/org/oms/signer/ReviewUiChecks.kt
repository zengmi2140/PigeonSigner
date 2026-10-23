package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.HostPage

/** Drive the real review UI with public external fixtures, without capturing secret screens. */
fun checkReviewUi(test: Instrumentation) {
    fun await(condition:()->Boolean) {
        val deadline=SystemClock.elapsedRealtime()+15000
        while(!condition()){check(SystemClock.elapsedRealtime()<deadline){"review UI timeout"};SystemClock.sleep(80)}
    }
    fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
        if(node==null)return null
        if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text))return node
        for(i in 0 until node.childCount){val found=find(node.getChild(i),text);if(found!=null)return found}
        return null
    }
    fun scroll(node:AccessibilityNodeInfo?,action:Int):Boolean {
        if(node==null)return false
        if(node.isScrollable && node.performAction(action))return true
        for(i in 0 until node.childCount)if(scroll(node.getChild(i),action))return true
        return false
    }
    fun seek(text:String):AccessibilityNodeInfo {
        test.waitForIdleSync()
        test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
        find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
        var backwards=0
        while(backwards++<35 && scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            SystemClock.sleep(250)
            find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
        }
        val deadline=SystemClock.elapsedRealtime()+20000
        while(SystemClock.elapsedRealtime()<deadline) {
            test.uiAutomation.serviceInfo=test.uiAutomation.serviceInfo
            find(test.uiAutomation.rootInActiveWindow,text)?.let{return it}
            scroll(test.uiAutomation.rootInActiveWindow,AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(250)
        }
        error("review text not visible: $text")
    }
    fun click(text:String) {
        var node:AccessibilityNodeInfo?=seek(text)
        while(node!=null){if(node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)){test.waitForIdleSync();return};node=node.parent}
        error("review action not clickable: $text")
    }
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    await{activity.hasWindowFocus()}
    val host=activity.session
    test.runOnMainSync{host.beginImport()};await{!host.state.value.busy}
    test.runOnMainSync{host.showSeedScanner()}
    val candidate=SeedEntry();repeat(11){candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
    test.runOnMainSync{host.acceptScannedSeed(candidate)}
    click("跳过 passphrase");await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
    click("确认指纹，开始会话");await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
    test.runOnMainSync{host.changeAccount(AppNetwork.BITCOIN,0u)};await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
    val wanted=java.util.HashSet<String>()
    wanted.add("NORMAL-4_multi_input");wanted.add("TX-17");wanted.add("XTRAS.MIXED_INPUT_TYPES")
    wanted.add("XTRAS.OP_RETURN_DIRECT_PUSH");wanted.add("XTRAS.LOCKTIME_FUTURE");wanted.add("TX-11.v0_bech32m")
    val input=java.io.DataInputStream(test.context.assets.open("reviews.bin"))
    var tested=0
    try {
        repeat(input.readInt()) {
            val name=input.readUTF();val network=input.readUTF()
            repeat(input.readInt()){input.readUnsignedShort()}
            val payload=ByteArray(input.readInt());input.readFully(payload)
            input.readUTF();input.readUTF();input.readLong();input.readInt();input.readInt();input.readLong()
            repeat(input.readInt()){input.readUTF()}
            if(network=="bitcoin" && name in wanted) {
                test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(payload))}
                await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
                val review=checkNotNull(host.state.value.review)
                seek("审核这笔交易");seek("输入 ${review.inputCount} 个 · 输出 ${review.outputCount} 个")
                seek("手续费 ${review.feeSat} sat");seek("估算费率 ${review.feeRate} sat/vB")
                if(review.lockTime!=0u)seek("nLockTime ${review.lockTime}")
                for(warning in review.warnings)seek(warning.message)
                for(payment in review.payments) {
                    seek("付款输出 ${payment.output} · ${payment.kind}");seek("${payment.amountBtc} BTC")
                    when(val destination=payment.destination) {
                        is PaymentDestination.Address -> {
                            seek(destination.address)
                            click("逐字符核对付款输出 ${payment.output}")
                            await{host.state.value.page==HostPage.ADDRESS_DETAIL}
                            seek(destination.address);seek("第 ${destination.address.length} 位")
                            seek(destination.address[destination.address.length-1].toString())
                            click("返回交易审核");await{host.state.value.page==HostPage.REVIEW}
                        }
                        is PaymentDestination.Data -> seek("OP_RETURN 数据（十六进制，保留全部字节）")
                    }
                }
                for(change in review.change){seek(change.address);seek("${change.amountBtc} BTC");seek("已由本钱包描述符验证")}
                click("确认以上交易");await{host.state.value.reviewConfirmed && !host.state.value.busy}
                seek("已确认当前交易")
                click("放弃交易，返回钱包");await{host.state.value.page==HostPage.WALLET}
                check(host.state.value.review==null && !host.state.value.reviewConfirmed)
                tested++
                test.sendStatus(1,Bundle().apply{putString("review_case",name)})
            }
        }
    } finally{input.close()}
    check(tested==wanted.size)
    test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(byteArrayOf(0,1,2)))}
    await{!host.state.value.busy && host.state.value.page==HostPage.REJECTED}
    seek(checkNotNull(host.state.value.rejection).reason)
    check(find(test.uiAutomation.rootInActiveWindow,"确认以上交易")==null)
    click("返回钱包");await{host.state.value.page==HostPage.WALLET}
    test.sendStatus(1,Bundle().apply {
        putString("review_checks","PASS: real review UI; external multiple outputs, all warnings, OP_RETURN, lock time, long address character detail, confirmation binding, rejection")
        putInt("pid",android.os.Process.myPid());putString("ready","review")
    })
    test.runOnMainSync{host.endSession()}
    SystemClock.sleep(15000);error("review process survived shutdown")
}
