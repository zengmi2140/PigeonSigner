package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.HostPage

/** Drive the real review UI with public external fixtures, without capturing secret screens. */
fun checkReviewUi(test: Instrumentation) {
    val ui=UiActions(test)
    val activity=openCardProfileWallet(test)
    val host=activity.session
    fun confirmationEnabled(): Boolean = ui.seek("滑动确认交易").isEnabled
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
                val review=checkNotNull(host.state.value.transaction.review)
                UiSnapshots.capture(test,"23-review-"+UiSnapshots.safeName(name))
                check(ui.find(test.uiAutomation.rootInActiveWindow, "交易详情") == null)
                if (ui.find(test.uiAutomation.rootInActiveWindow, "向下滚动查看完整内容后确认") != null) {
                    check(!confirmationEnabled()) { "long review enabled confirmation before reaching its end" }
                }
                ui.seek("审核交易")
                if (review.feeVerified) {
                    ui.seek("${review.feeSatFormatted} sats · ${review.feeRate} sat/vB")
                } else {
                    ui.seek("对外付款合计（不含手续费）")
                    ui.seek("申报矿工费：${review.feeSatFormatted} sats · ${review.feeRate} sat/vB")
                    ui.click("关于未核验手续费")
                    ui.seek("交易缺少完整前序交易，本机只能显示观察钱包申报的矿工费。请核对费用，勿对同一笔交易重复签名。如需每次核验，可在「设置」开启「严格手续费核验」。")
                    ui.click("关于未核验手续费")
                }
                if (review.lockTime != 0u) ui.seek("时间锁 (nLockTime)：${review.lockTime}")
                for (warning in review.warnings) when (warning.code) {
                    "unverified_input_amounts" -> Unit
                    "foreign_inputs" -> ui.seek("${warning.message}。合并多方输入时，请核对整笔交易。")
                    "high_fee", "high_fee_rate" -> {
                        val percent = review.feePercent
                        ui.seek(if (review.feeVerified && percent != null) "${warning.message}。手续费占已核验总支出的 $percent。" else warning.message)
                    }
                    else -> ui.seek(warning.message)
                }
                for((number,payment) in review.payments.withIndex()) {
                    ui.seek("收款方 ${number+1}");ui.seek("外部地址 · ${payment.kind}");ui.seek("${payment.amountBtc} BTC")
                    when(val destination=payment.destination) {
                        is PaymentDestination.Address -> {
                            ui.seek(destination.address)
                            ui.seek("逐字符核对付款输出 ${payment.output}")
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
                            ui.seek(destination.address)
                            // The same address text also exists in the detail sheet, so compare visibility and the
                            // gate instead of one node's bounds; the review page itself is not re-scrolled.
                            check(host.state.value.transaction.review?.transactionId == review.transactionId) {
                                "address panel left the reviewed transaction"
                            }
                            ui.onScreen(destination.address)
                            check(confirmationEnabled() == beforeDetail) { "address panel changed the confirmation gate" }
                        }
                        is PaymentDestination.Data -> ui.seek("附加数据（OP_RETURN）")
                    }
                }
                for (change in review.change) {
                    ui.seek(change.address)
                    ui.seek("${change.amountBtc} BTC")
                    ui.seek("找零 · 退回本钱包")
                    ui.click("逐字符核对找零输出 ${change.output}")
                    ui.await { host.state.value.page == HostPage.ADDRESS_DETAIL }
                    ui.seek(change.address)
                    ui.click("返回交易审核")
                    ui.await { host.state.value.page == HostPage.REVIEW }
                }
                ui.scrollToBottom()
                UiSnapshots.capture(test,"24-review-bottom-"+UiSnapshots.safeName(name))
                check(confirmationEnabled())
                ui.click("放弃交易");ui.await{host.state.value.page==HostPage.WALLET}
                check(host.state.value.transaction.review==null && !host.state.value.transaction.reviewConfirmed)
                tested++
                test.sendStatus(1,Bundle().apply{putString("review_case",name)})
            }
        }
    } finally{input.close()}
    check(tested==wanted.size)
    test.runOnMainSync{host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(byteArrayOf(0,1,2)))}
    ui.await{!host.state.value.busy && host.state.value.page==HostPage.REJECTED}
    ui.seek(checkNotNull(host.state.value.transaction.rejection).reason)
    ui.seek("交易未签名")
    check(ui.find(test.uiAutomation.rootInActiveWindow, "查看详情") == null)
    UiSnapshots.capture(test,"29-rejection")
    check(ui.find(test.uiAutomation.rootInActiveWindow,"滑动确认交易") == null)
    ui.click("返回钱包");ui.await{host.state.value.page==HostPage.WALLET}
    val summary = "PASS: real review UI; external multiple outputs, all warnings, OP_RETURN, lock time, long address character detail, scroll-gated slider, rejection"
    test.sendStatus(1,Bundle().apply {
        putString("review_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","review")
    })
    writeSessionStatus(test, REVIEW_STATUS, summary)
    ui.click("返回")
    ui.await{host.state.value.endConfirmation}
    ui.click("清空并退出")
    SystemClock.sleep(15000);error("review process survived shutdown")
}
