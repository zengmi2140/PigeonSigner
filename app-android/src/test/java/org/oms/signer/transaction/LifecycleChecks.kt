package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.*

fun main()=runBlocking {
    val codecs=FfiConverterTypeQrCodec.handleMap.size
    val observers=FfiConverterTypeTransactionObserver.handleMap.size
    repeat(100) {
        val session=QrSession(org.oms.signer.qr.QrCodecBridge())
        session.restart(100uL);session.stop();session.close()
        check(FfiConverterTypeQrCodec.handleMap.size==codecs){"native QR callback retained after close"}
        val encoder=org.oms.signer.qr.UrEncoder("crypto-psbt",org.oms.signer.qr.cborBytes(byteArrayOf(1,2,3)),30)
        encoder.nextPart();encoder.close();encoder.close()
        check(runCatching{encoder.nextPart()}.isFailure)
    }
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for(phase in listOf("import","scan","review","export")) {
        var now=100L;var exits=0
        val host=SessionController(true,dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.beginImport();idle()
        if(phase!="import") {
            val input=DataInputStream(File("build/generated/binding-fixtures/review-words.bin").inputStream())
            try{repeat(12){host.pushWord(input.readUnsignedShort().toUShort());idle()}}finally{input.close()}
            host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
            host.applyAccountSelection(0u, AccountType.P2WPKH);idle();host.showPsbtScanner()
            if(phase!="scan") {
                host.publicScanResult(PublicScanResult.Psbt(File("build/generated/binding-fixtures/review.psbt").readBytes()));idle()
                val review=checkNotNull(host.state.value.transaction.review)
                if(phase=="export") {
                    host.confirmAndSign(review.sessionId,review.transactionId);idle()
                    check(host.state.value.page==HostPage.SIGNED_QR)
                }
            }
        }
        val review=host.state.value.transaction.review
        host.pauseDisplay()
        check(host.state.value.page==HostPage.ENDED) { "focus loss must immediately invalidate the session" }
        host.foreground();host.background();host.pauseDisplay()
        if(review!=null)host.confirmAndSign(review.sessionId,review.transactionId)
        host.publicScanResult(PublicScanResult.Progress(99))
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.wallet==null && host.state.value.transaction.review==null && host.state.value.transaction.signedPsbt==null)
        check(FfiConverterTypeTransactionObserver.handleMap.size==observers){"native signing observer retained after shutdown"}
    }

    // Verify BoundCard saved-profile Tier C public pages stay alive on background and close cleanly on exit/return.
    var savedExits = 0
    val savedCardAccount = run {
        val seedEntry = SeedEntry()
        try {
            val input = DataInputStream(File("build/generated/binding-fixtures/review-words.bin").inputStream())
            try { repeat(12) { seedEntry.pushWord(input.readUnsignedShort().toUShort()) } } finally { input.close() }
            seedEntry.finishWords()
            val fp = seedEntry.choosePassphrase(ByteArray(0))
            seedEntry.confirmWithType(fp, AppNetwork.SIGNET, 0u, AccountType.P2WPKH).let { wallet ->
                try { wallet.confirmedProfileAccount() } finally { wallet.endSession(); wallet.close() }
            }
        } finally {
            seedEntry.close()
        }
    }
    val cardKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val cardKey = cardKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = org.oms.signer.session.CardIdentityRegistry(
        org.oms.signer.session.MemoryRegistryFile(),
        org.oms.signer.session.TestRegistryMacProvider(),
    ).apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val cardBinding = WalletSignerBinding.BoundCard(cardKeyHex, CardModel.SATOCHIP_V0_16)

    // 1. Saved card profile Tier C PSBT_SCAN & REVIEW survive background, then REVIEW discard exits cleanly.
    val profileController = SessionController(true, dispatcher, { savedExits++ }, keycardRegistry = cardRegistry)
    suspend fun waitProfile() = withTimeout(10000) { while (profileController.state.value.busy) delay(1) }
    profileController.selectHomeNetwork(AppNetwork.SIGNET)
    profileController.configureSelectedProfile(WalletEnrollmentResult(savedCardAccount, cardBinding))
    profileController.openSavedCardProfile(); waitProfile()
    check(profileController.state.value.page == HostPage.PSBT_SCAN &&
        profileController.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
    profileController.background()
    check(savedExits == 0 && profileController.state.value.page == HostPage.PSBT_SCAN)
    profileController.foreground()
    profileController.publicScanResult(PublicScanResult.Psbt(File("build/generated/binding-fixtures/review.psbt").readBytes())); waitProfile()
    val savedReview = checkNotNull(profileController.state.value.transaction.review)
    check(profileController.state.value.page == HostPage.REVIEW &&
        profileController.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
    profileController.background()
    check(savedExits == 0 && profileController.state.value.page == HostPage.REVIEW &&
        profileController.state.value.transaction.review?.transactionId == savedReview.transactionId)
    profileController.foreground()
    profileController.discardTransaction()
    withTimeout(5000) { while (savedExits == 0) delay(1) }
    check(profileController.state.value.page == HostPage.ENDED)

    // 2. Saved card profile leaveScanner from PSBT_SCAN exits cleanly back to caller.
    var scanLeaveExits = 0
    val scanLeave = SessionController(true, dispatcher, { scanLeaveExits++ }, keycardRegistry = cardRegistry)
    scanLeave.selectHomeNetwork(AppNetwork.SIGNET)
    scanLeave.configureSelectedProfile(WalletEnrollmentResult(savedCardAccount, cardBinding))
    scanLeave.openSavedCardProfile()
    withTimeout(10000) { while (scanLeave.state.value.busy) delay(1) }
    check(scanLeave.state.value.page == HostPage.PSBT_SCAN)
    scanLeave.leaveScanner()
    withTimeout(5000) { while (scanLeaveExits == 0) delay(1) }
    check(scanLeave.state.value.page == HostPage.ENDED)

    println("PASS: QR/observer release; import/scan/review/export focus loss irreversibly ends, late approval discarded")
}
