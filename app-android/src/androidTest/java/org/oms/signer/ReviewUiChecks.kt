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
    test.runOnMainSync{host.beginImport()};ui.await{!host.state.value.busy}
    test.runOnMainSync{host.showSeedScanner()}
    val candidate=SeedEntry();repeat(11){candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
    test.runOnMainSync{host.acceptScannedSeed(candidate)}
    ui.click("跳过 passphrase");ui.await{!host.state.value.busy && host.state.value.page==HostPage.FINGERPRINT}
    ui.click("确认指纹，开始会话");ui.await{!host.state.value.busy && host.state.value.page==HostPage.ACCOUNT}
    test.runOnMainSync{host.changeAccount(AppNetwork.BITCOIN,0u)};ui.await{!host.state.value.busy && host.state.value.page==HostPage.WALLET}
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
                ui.seek("审核这笔交易");ui.seek("输入 ${review.inputCount} 个 · 输出 ${review.outputCount} 个")
                ui.seek("手续费 ${review.feeSat} sat");ui.seek("估算费率 ${review.feeRate} sat/vB")
                if(review.lockTime!=0u)ui.seek("nLockTime ${review.lockTime}")
                for(warning in review.warnings)ui.seek(warning.message)
                for(payment in review.payments) {
                    ui.seek("付款输出 ${payment.output} · ${payment.kind}");ui.seek("${payment.amountBtc} BTC")
                    when(val destination=payment.destination) {
                        is PaymentDestination.Address -> {
                            ui.seek(destination.address)
                            ui.click("逐字符核对付款输出 ${payment.output}")
                            ui.await{host.state.value.page==HostPage.ADDRESS_DETAIL}
                            ui.seek(destination.address);ui.seek("第 ${destination.address.length} 位")
                            ui.seek(destination.address[destination.address.length-1].toString())
                            ui.click("返回交易审核");ui.await{host.state.value.page==HostPage.REVIEW}
                        }
                        is PaymentDestination.Data -> ui.seek("OP_RETURN 数据（十六进制，保留全部字节）")
                    }
                }
                for(change in review.change){ui.seek(change.address);ui.seek("${change.amountBtc} BTC");ui.seek("已由本钱包描述符验证")}
                ui.click("确认以上交易");ui.await{host.state.value.reviewConfirmed && !host.state.value.busy}
                ui.seek("已确认当前交易")
                ui.click("放弃交易，返回钱包");ui.await{host.state.value.page==HostPage.WALLET}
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
    check(ui.find(test.uiAutomation.rootInActiveWindow,"确认以上交易")==null)
    ui.click("返回钱包");ui.await{host.state.value.page==HostPage.WALLET}
    test.sendStatus(1,Bundle().apply {
        putString("review_checks","PASS: real review UI; external multiple outputs, all warnings, OP_RETURN, lock time, long address character detail, confirmation binding, rejection")
        putInt("pid",android.os.Process.myPid());putString("ready","review")
    })
    test.runOnMainSync{host.endSession()}
    SystemClock.sleep(15000);error("review process survived shutdown")
}
