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
    fun confirmationEnabled(): Boolean = ui.seek(activity.getString(R.string.review_slide_to_sign)).isEnabled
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
                for (obsolete in listOf("交易详情", "Transaction details")) {
                    check(ui.find(test.uiAutomation.rootInActiveWindow, obsolete) == null)
                }
                if (ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.review_scroll_full_transaction)) != null) {
                    check(!confirmationEnabled()) { "long review enabled confirmation before reaching its end" }
                }
                ui.seek(activity.getString(R.string.common_review_tx))
                if (review.feeVerified) {
                    ui.seek(R.string.review_fee_summary, review.feeSatFormatted, review.feeRate)
                } else {
                    ui.seek(activity.getString(R.string.review_total_payments_excluding_fee))
                    ui.seek(activity.getString(R.string.review_fee_unverified_title))
                    ui.seek(activity.getString(R.string.review_fee_reported, review.feeSatFormatted, review.feeRate))
                    ui.click(activity.getString(R.string.review_unverified_fee_details_title))
                    ui.seek(activity.getString(R.string.review_unverified_fee_details))
                    ui.click(activity.getString(R.string.review_unverified_fee_details_title))
                }
                if (review.lockTime != 0u) ui.seek(activity.getString(R.string.review_time_lock, review.lockTime.toLong()))
                for (warning in review.warnings) {
                    if (warning.code == "unverified_input_amounts") continue
                    ui.seek(org.oms.signer.ui.transaction.reviewWarningText(review, warning.code, warning.message))
                }
                for (payment in review.payments) {
                    when (payment.destination) {
                        is PaymentDestination.Address -> {
                            ui.seek(R.string.review_payment_heading, payment.output.toLong())
                            ui.seek(R.string.review_external_address_kind, payment.kind)
                        }
                        is PaymentDestination.Data -> {
                            ui.seek(R.string.review_data_output, payment.output.toLong())
                            ui.seek("OP_RETURN")
                        }
                    }
                    ui.seek("${payment.amountBtc} BTC")
                    if (payment.suspectedChange) ui.seek(activity.getString(R.string.review_suspected_change_unverified))
                    payment.ownReceiveIndex?.let { ui.seek(activity.getString(R.string.review_own_receive_not_change, it.toLong())) }
                    when(val destination=payment.destination) {
                        is PaymentDestination.Address -> {
                            ui.seek(destination.address)
                            ui.seek(activity.getString(R.string.review_verify_payment_output, payment.output.toLong()))
                            val beforeDetail = confirmationEnabled()
                            ui.click(activity.getString(R.string.review_verify_payment_output, payment.output.toLong()))
                            ui.await{host.state.value.page==HostPage.ADDRESS_DETAIL}
                            ui.seek(destination.address)
                            UiSnapshots.capture(test,"25-address-detail")
                            ui.click(activity.getString(R.string.review_expand_character_view))
                            ui.seek(activity.getString(R.string.review_address_character_index, destination.address.length))
                            ui.seek(destination.address[destination.address.length-1].toString())
                            ui.click(activity.getString(R.string.review_back_to_transaction_review));ui.await{host.state.value.page==HostPage.REVIEW}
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
                        is PaymentDestination.Data -> ui.seek(R.string.review_op_return_notice)
                    }
                }
                for (change in review.change) {
                    ui.seek(R.string.review_change_heading, change.output.toLong())
                    ui.seek(R.string.review_change_verified)
                    ui.seek(R.string.review_change_index, change.index.toLong())
                    ui.seek("${change.amountBtc} BTC")
                    ui.seek(change.address)
                    ui.click(activity.getString(R.string.review_verify_change_output, change.output.toLong()))
                    ui.await { host.state.value.page == HostPage.ADDRESS_DETAIL }
                    ui.seek(change.address)
                    ui.click(activity.getString(R.string.review_back_to_transaction_review))
                    ui.await { host.state.value.page == HostPage.REVIEW }
                }
                ui.scrollToBottom()
                UiSnapshots.capture(test,"24-review-bottom-"+UiSnapshots.safeName(name))
                check(confirmationEnabled())
                ui.awaitTagEnabled("review_slide_to_sign", activity.getString(R.string.review_slide_to_sign), true)
                val restingSlider = ui.onScreen(R.string.review_slide_to_sign)
                ui.dragReviewSlider(0.45f) {
                    UiSnapshots.capture(test, "24-review-dragging-" + UiSnapshots.safeName(name))
                    test.waitForIdleSync()
                    // Accessibility bounds are published on a delay after a layout change.
                    SystemClock.sleep(400)
                    val heldSlider = ui.onScreen(R.string.review_slide_to_sign)
                    check(heldSlider == restingSlider) { "slider resized while dragging: $restingSlider -> $heldSlider" }
                }
                test.waitForIdleSync()
                check(host.state.value.page == HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed)
                check(ui.find(test.uiAutomation.rootInActiveWindow, activity.getString(R.string.signing_discard)) == null) { "review shows a discard button" }
                if (tested % 2 == 0) ui.clickTag("chrome_BACK", activity.getString(R.string.common_back))
                else test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.await{host.state.value.page==HostPage.WALLET}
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
    ui.seek(activity.getString(R.string.review_transaction_not_signed))
    for (obsolete in listOf("查看详情", "View details")) {
        check(ui.find(test.uiAutomation.rootInActiveWindow, obsolete) == null)
    }
    UiSnapshots.capture(test,"29-rejection")
    check(ui.find(test.uiAutomation.rootInActiveWindow,activity.getString(R.string.review_slide_to_sign)) == null)
    ui.click(activity.getString(R.string.review_back_to_wallet));ui.await{host.state.value.page==HostPage.WALLET}
    val summary = "PASS: real review UI; external multiple outputs, all warnings, OP_RETURN, lock time, long address character detail, scroll-gated slider, rejection"
    test.sendStatus(1,Bundle().apply {
        putString("review_checks",summary)
        putInt("pid",android.os.Process.myPid());putString("ready","review")
    })
    writeSessionStatus(test, REVIEW_STATUS, summary)
    ui.click(activity.getString(R.string.common_back))
    ui.await{host.state.value.endConfirmation}
    ui.click(activity.getString(R.string.card_access_exit_clear))
    SystemClock.sleep(15000);error("review process survived shutdown")
}
