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
    val ui=UiActions(test)
    val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await{activity.hasWindowFocus()}
    val host=activity.session
    fun confirmationEnabled(): Boolean {
        var node: AccessibilityNodeInfo? = ui.seek("确认并签名")
        while (node != null && !node.isClickable) node = node.parent
        return node?.isEnabled == true
    }
    if(host.state.value.page==HostPage.GUIDE) {
        ui.click("开始相机检查")
        ui.await{host.state.value.page==HostPage.CAMERA_CHECK}
    }
    if(host.state.value.page==HostPage.CAMERA_CHECK) {
        ui.await{ui.find(test.uiAutomation.rootInActiveWindow,"相机预览已开启")!=null}
        ui.click("画面正常，开始使用")
        ui.await{host.state.value.page==HostPage.HOME}
    }
    check(host.state.value.page==HostPage.HOME)
    ui.click("主网")
    ui.click("临时助记词，仅在当次会话载入手机内存，切出应用即结束会话")
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.IMPORT}
    test.runOnMainSync{host.showSeedScanner()}
    val candidate=SeedEntry();repeat(11){candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
    test.runOnMainSync{host.acceptScannedSeed(candidate)}
    ui.click("不使用");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
    ui.click("一致，继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
    ui.click("继续");ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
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
                ui.await{!host.state.value.busy && host.state.value.page==HostPage.REVIEW}
                val review=checkNotNull(host.state.value.review)
                UiSnapshots.capture(test,"23-review-"+UiSnapshots.safeName(name))
                val enabledAtStart = confirmationEnabled()
                val endVisible = ui.find(test.uiAutomation.rootInActiveWindow,
                    "请核对每个付款输出的完整地址、金额及全部警告后再确认。") != null
                if (!endVisible) check(!enabledAtStart) { "long review enabled confirmation before its end: $name" }
                ui.seek("审核交易");ui.seek("${review.inputCount} / ${review.outputCount}")
                ui.seek("${review.feeSat} sat");ui.seek("${review.feeRate} sat/vB")
                if(review.lockTime!=0u){ui.seek("nLockTime");ui.seek(review.lockTime.toString())}
                for(warning in review.warnings)ui.seek(warning.message)
                for((number,payment) in review.payments.withIndex()) {
                    ui.seek("付款 ${number+1}");ui.seek("交易输出 ${payment.output} · ${payment.kind}");ui.seek("${payment.amountBtc} BTC")
                    when(val destination=payment.destination) {
                        is PaymentDestination.Address -> {
                            ui.seek(destination.address)
                            val addressBounds = ui.onScreen(destination.address)
                            val beforeDetail = confirmationEnabled()
                            ui.click("逐字符核对付款输出 ${payment.output}")
                            ui.await{host.state.value.page==HostPage.ADDRESS_DETAIL}
                            ui.seek(destination.address)
                            UiSnapshots.capture(test,"25-address-detail")
                            ui.click("展开逐字符视图")
                            ui.seek("第 ${destination.address.length} 位")
                            ui.seek(destination.address[destination.address.length-1].toString())
                            ui.click("返回交易审核");ui.await{host.state.value.page==HostPage.REVIEW}
                            test.waitForIdleSync()
                            ui.await { ui.find(test.uiAutomation.rootInActiveWindow, destination.address) != null }
                            check(ui.onScreen(destination.address) == addressBounds) { "address panel reset the review scroll" }
                            check(confirmationEnabled() == beforeDetail) { "address panel changed the confirmation gate" }
                        }
                        is PaymentDestination.Data -> ui.seek("OP_RETURN 数据（十六进制，保留全部字节）")
                    }
                }
                for(change in review.change){ui.seek(change.address);ui.seek("${change.amountBtc} BTC");ui.seek("已由本钱包描述符验证")}
                UiSnapshots.capture(test,"24-review-bottom-"+UiSnapshots.safeName(name))
                check(ui.seek("确认并签名").let{it.isEnabled || it.parent?.isEnabled==true})
                ui.click("放弃交易");ui.await{host.state.value.page==HostPage.WALLET}
                check(host.state.value.review==null && !host.state.value.reviewConfirmed)
                tested++
                test.sendStatus(1,Bundle().apply{putString("review_case",name)})
            }
        }
    } finally{input.close()}
    check(tested==wanted.size)
    test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(byteArrayOf(0,1,2)))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.REJECTED}
    ui.seek(checkNotNull(host.state.value.rejection).reason)
    ui.seek("查看详情 ⌄")
    ui.click("查看详情 ⌄")
    ui.seek("原因代码：${checkNotNull(host.state.value.rejection).code}")
    ui.click("查看详情 ⌃")
    UiSnapshots.capture(test,"29-rejection")
    check(ui.find(test.uiAutomation.rootInActiveWindow,"确认并签名")==null)
    ui.click("返回钱包");ui.await{host.state.value.page==HostPage.WALLET}
    test.sendStatus(1,Bundle().apply {
        putString("review_checks","PASS: real review UI; external multiple outputs, all warnings, OP_RETURN, lock time, long address character detail, one-step confirm control, rejection")
        putInt("pid",android.os.Process.myPid());putString("ready","review")
    })
    ui.click("结束会话")
    ui.await{host.state.value.endConfirmation}
    ui.click("结束并退出")
    SystemClock.sleep(15000);error("review process survived shutdown")
}
