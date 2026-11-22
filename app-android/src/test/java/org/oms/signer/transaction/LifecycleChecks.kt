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
        host.beginImport();idle()
        if(phase!="import") {
            val input=DataInputStream(File("build/generated/binding-fixtures/review-words.bin").inputStream())
            try{repeat(12){host.pushWord(input.readUnsignedShort().toUShort());idle()}}finally{input.close()}
            host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
            host.applyAccountSelection(0u, AccountType.P2WPKH);idle();host.showPsbtScanner()
            if(phase!="scan") {
                host.publicScanResult(PublicScanResult.Psbt(File("build/generated/binding-fixtures/review.psbt").readBytes()));idle()
                val review=checkNotNull(host.state.value.review)
                if(phase=="export") {
                    host.confirmReview(review.sessionId,review.transactionId);idle()
                    host.startSigning(review.sessionId,review.transactionId);idle()
                    check(host.state.value.page==HostPage.SIGNED_QR)
                }
            }
        }
        val review=host.state.value.review
        host.pauseDisplay()
        check(host.state.value.page==HostPage.ENDED) { "focus loss must immediately invalidate the session" }
        host.foreground();host.background();host.pauseDisplay()
        if(review!=null)host.confirmReview(review.sessionId,review.transactionId)
        host.publicScanResult(PublicScanResult.Progress(99))
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.wallet==null && host.state.value.review==null && host.state.value.signedPsbt==null)
        check(FfiConverterTypeTransactionObserver.handleMap.size==observers){"native signing observer retained after shutdown"}
    }

    // Three-tier A/B/C lifecycle checks for a saved seed profile:
    // Tier C (public PSBT_SCAN / REVIEW / SIGNED_QR) keeps state across background/foreground,
    // while Tier A (active seed entry for signing) and broken offline gate end the session immediately.
    var savedExits = 0
    val savedSeedAccount = run {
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
    val profileController = SessionController(true, dispatcher, { savedExits++ })
    suspend fun waitProfile() = withTimeout(10000) { while (profileController.state.value.busy) delay(1) }
    profileController.selectHomeNetwork(AppNetwork.SIGNET)
    profileController.configureSelectedProfile(
        WalletEnrollmentResult(savedSeedAccount, WalletSignerBinding.SeedOnDemand),
    )
    profileController.openSavedSeedProfile(); waitProfile()
    check(profileController.state.value.page == HostPage.PSBT_SCAN &&
        profileController.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
    profileController.background()
    check(savedExits == 0 && profileController.state.value.page == HostPage.PSBT_SCAN)
    profileController.foreground()
    profileController.publicScanResult(PublicScanResult.Psbt(File("build/generated/binding-fixtures/review.psbt").readBytes())); waitProfile()
    val savedReview = checkNotNull(profileController.state.value.review)
    check(profileController.state.value.page == HostPage.REVIEW &&
        profileController.currentLifecycleTier() == LifecycleTier.TIER_C_PUBLIC)
    profileController.background()
    check(savedExits == 0 && profileController.state.value.page == HostPage.REVIEW &&
        profileController.state.value.review?.transactionId == savedReview.transactionId)
    profileController.foreground()
    profileController.confirmReview(savedReview.sessionId, savedReview.transactionId); waitProfile()
    profileController.confirmAndSign(savedReview.sessionId, savedReview.transactionId); waitProfile()
    check(profileController.state.value.page == HostPage.IMPORT &&
        profileController.state.value.seedOnDemandSigning &&
        profileController.currentLifecycleTier() == LifecycleTier.TIER_A_SEED)
    profileController.background()
    withTimeout(5000) { while (savedExits == 0) delay(1) }
    check(profileController.state.value.page == HostPage.ENDED)

    println("PASS: QR/observer release; import/scan/review/export focus loss irreversibly ends, late approval discarded")
}
