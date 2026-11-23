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
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.cborBytes
import org.oms.signer.session.*
import com.sparrowwallet.hummingbird.URDecoder

fun main()=runBlocking {
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    for(name in listOf("review","multi")) {
        var exits=0
        val host=SessionController(true,dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.beginImport();idle()
        val words=DataInputStream(File("build/generated/binding-fixtures/$name-words.bin").inputStream())
        try{repeat(12){host.pushWord(words.readUnsignedShort().toUShort());idle()}}finally{words.close()}
        host.finishWords();idle();host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle()
        host.applyAccountSelection(0u, AccountType.P2WPKH);idle()
        val bytes=File("build/generated/binding-fixtures/$name.psbt").readBytes()
        suspend fun scan() {
            host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes));idle()
        }
        scan()
        val first=checkNotNull(host.state.value.transaction.review)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW) {"unsigned approval bypass"}
        host.confirmAndSign(first.sessionId,first.transactionId+1u);idle()
        check(host.state.value.page==HostPage.REVIEW)
        host.confirmAndSign(first.sessionId,first.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR)
        val progress=checkNotNull(host.state.value.transaction.signProgress)
        check(progress.completed==progress.total && progress.total.toInt()==if(name=="review")1 else 2)
        val signed=checkNotNull(host.state.value.transaction.signedPsbt)
        for(density in listOf(10,30,120)) {
            val encoder=UrEncoder("crypto-psbt",cborBytes(signed),density)
            val decoder=URDecoder()
            val matrix=org.oms.signer.qr.QrImage.matrix(encoder.nextPart())
            for(edge in 0 until 4)for(position in 0 until matrix.width) {
                check(!matrix[position,edge] && !matrix[position,matrix.height-1-edge])
                check(!matrix[edge,position] && !matrix[matrix.width-1-edge,position])
            }
            repeat(encoder.partCount-1){encoder.nextPart()}
            var frames=0
            while(decoder.result==null && frames++<encoder.partCount*12)decoder.receivePart(encoder.nextPart())
            check(decoder.result!=null && decoder.result.ur.cborBytes.contentEquals(cborBytes(signed)))
            encoder.close()
        }
        host.finishTransaction();idle();check(host.state.value.page==HostPage.WALLET)
        check(host.state.value.transaction.signedPsbt==null && host.state.value.transaction.signProgress==null)
        scan();val combined=checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(combined.sessionId,combined.transactionId+1u);idle()
        check(host.state.value.page==HostPage.REVIEW && !host.state.value.transaction.reviewConfirmed) {"stale one-step approval accepted"}
        host.confirmAndSign(combined.sessionId,combined.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.let{it.completed==it.total}==true)
        host.finishTransaction();idle();check(host.state.value.page==HostPage.WALLET)
        scan();val next=checkNotNull(host.state.value.transaction.review)
        check(next.transactionId!=first.transactionId)
        host.startSigning(first.sessionId,first.transactionId)
        check(host.state.value.page==HostPage.REVIEW)
        host.confirmAndSign(next.sessionId,next.transactionId)
        if(name=="review")host.background() else host.endSession()
        withTimeout(10000){while(exits==0)delay(1)}
        check(exits==1 && host.state.value.page==HostPage.ENDED && host.state.value.transaction.signedPsbt==null)
    }
    for((kind,label,sighash) in listOf(
        Triple(AccountType.P2PKH,"p2pkh","ALL"),Triple(AccountType.P2SH_P2WPKH,"p2sh-p2wpkh","ALL"),
        Triple(AccountType.P2WPKH,"p2wpkh","ALL"),Triple(AccountType.P2TR,"p2tr","DEFAULT"),Triple(AccountType.P2TR,"p2tr","ALL"))) {
        var exits=0
        val host=SessionController(true,dispatcher,{exits++})
        suspend fun idle()=withTimeout(10000){while(host.state.value.busy)delay(1)}
        host.beginImport();idle();host.showSeedScanner()
        val entry=SeedEntry();repeat(11){entry.pushWord(0u)};entry.pushWord(3u);entry.finishWords()
        host.acceptScannedSeed(entry);host.choosePassphrase(byteArrayOf());idle();host.confirmFingerprint();idle();host.applyAccountSelection(0u,kind);idle()
        check(host.state.value.wallet?.accountType==kind)
        val bytes=File("build/generated/binding-fixtures/single-sig-$label-3-$sighash.psbt").readBytes()
        host.showPsbtScanner();host.publicScanResult(PublicScanResult.Psbt(bytes));idle()
        val review=checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(review.sessionId,review.transactionId);idle()
        check(host.state.value.page==HostPage.SIGNED_QR && host.state.value.transaction.signProgress?.completed==3u)
        val signed=checkNotNull(host.state.value.transaction.signedPsbt)
        val encoder=UrEncoder("crypto-psbt",cborBytes(signed),30);val decoder=URDecoder()
        repeat(encoder.partCount*3){if(decoder.result==null)decoder.receivePart(encoder.nextPart())};encoder.close()
        check(decoder.result.ur.cborBytes.contentEquals(cborBytes(signed)))
        host.finishTransaction();idle();host.showAccountSettings();host.changeAccount(1u,AccountType.P2WPKH);idle()
        check(host.state.value.transaction.review==null && host.state.value.transaction.signedPsbt==null && host.state.value.wallet?.account==1u)
        host.confirmAndSign(review.sessionId,review.transactionId);idle();check(host.state.value.page==HostPage.WALLET)
        host.endSession();withTimeout(10000){while(exits==0)delay(1)}
    }
    seedOnDemandProfileChecks(dispatcher)
    println("PASS: one/multiple verified signatures, explicit current confirmation, one-step confirm-and-sign binding, 3 fountain densities beyond first cycle, consecutive transactions, cancel/background drains without export")
}

private suspend fun seedOnDemandProfileChecks(dispatcher: CoroutineDispatcher) {
    val wordList = File("src/main/assets/bip39-english.txt").readLines()
    val walletField = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
    val entryField = SessionController::class.java.getDeclaredField("entry").apply { isAccessible = true }

    for ((kind, label, sighash) in listOf(
        Triple(AccountType.P2PKH, "p2pkh", "ALL"),
        Triple(AccountType.P2SH_P2WPKH, "p2sh-p2wpkh", "ALL"),
        Triple(AccountType.P2WPKH, "p2wpkh", "ALL"),
        Triple(AccountType.P2TR, "p2tr", "DEFAULT"),
    )) {
        // Export a public profile account from the test seed.
        val setup = SessionEntrySetup.publicProfile(kind)
        var exits = 0
        val host = SessionController(true, dispatcher, { exits++ })
        suspend fun idle() = withTimeout(10000) { while (host.state.value.busy) delay(1) }

        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.configureSelectedProfile(WalletEnrollmentResult(setup, WalletSignerBinding.SeedOnDemand))
        host.openSavedSeedProfile(); idle()

        val wallet = checkNotNull(walletField.get(host) as? WalletSession)
        check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.savedProfile &&
            !host.state.value.cardSession.cardMode && !host.state.value.seedOnDemandSigning && !wallet.hasActiveSeed()) {
            "openSavedSeedProfile must start zero-secret on PSBT_SCAN for $kind"
        }

        // Leaving scanner reaches WALLET with zero seed in memory; scanning PSBT reaches REVIEW.
        host.leaveScanner()
        check(host.state.value.page == HostPage.WALLET && !wallet.hasActiveSeed())
        val psbt = File("build/generated/binding-fixtures/single-sig-$label-3-$sighash.psbt").readBytes()
        host.showPsbtScanner()
        host.publicScanResult(PublicScanResult.Psbt(psbt)); idle()
        check(host.state.value.page == HostPage.REVIEW && !wallet.hasActiveSeed())
        val review = checkNotNull(host.state.value.transaction.review)

        // Confirm -> enters IMPORT, cancel back to REVIEW without signing.
        host.confirmAndSign(review.sessionId, review.transactionId); idle()
        check(host.state.value.page == HostPage.IMPORT && host.state.value.seedOnDemandSigning && !wallet.hasActiveSeed())
        host.cancelEmptyImport(); idle()
        check(host.state.value.page == HostPage.REVIEW && !host.state.value.seedOnDemandSigning && !wallet.hasActiveSeed())

        // Confirm again -> enter 12 words via keypad -> wrong passphrase -> mismatch keeps words for retry.
        host.confirmAndSign(review.sessionId, review.transactionId); idle()
        check(host.state.value.page == HostPage.IMPORT && host.state.value.seedOnDemandSigning)
        host.startWords(12, wordList); idle()
        repeat(11) { host.selectWord(0); idle() }
        host.selectWord(3); idle()
        host.confirmWords(); idle()
        check(host.state.value.page == HostPage.PASSPHRASE_CHOICE)
        host.choosePassphrase("wrong".toByteArray()); idle()
        check(host.state.value.page == HostPage.PASSPHRASE_CHOICE &&
            host.state.value.error == HostError.WALLET_ACCOUNT_MISMATCH &&
            hostErrorMessage(HostError.WALLET_ACCOUNT_MISMATCH, CardModel.SATOCHIP_V0_16) ==
            "当前助记词或密码短语生成的账户与所选钱包不一致，无法签署此交易。" &&
            !wallet.hasActiveSeed()) {
            "wrong passphrase must reject with neutral mismatch message and no active seed"
        }
        val retainedEntry = checkNotNull(entryField.get(host) as? SeedEntry)
        check(retainedEntry.wordCount() == 12u && retainedEntry.step() == ImportStep.PASSPHRASE) {
            "passphrase mismatch must retain entered words for retry"
        }

        // Retry passphrase only -> signs and immediately burns seed & entry before SIGNED_QR.
        host.retrySeedProfilePassphrase()
        check(host.state.value.page == HostPage.PASSPHRASE_CHOICE && host.state.value.error == null)
        host.choosePassphrase(ByteArray(0)); idle()
        check(host.state.value.page == HostPage.SIGNED_QR && !host.state.value.seedOnDemandSigning &&
            host.state.value.transaction.signProgress?.completed == 3u && host.state.value.transaction.signedPsbt != null)
        check(!wallet.hasActiveSeed() && entryField.get(host) == null) {
            "Rust seed holder and SeedEntry must be destroyed before showing SIGNED_QR"
        }

        // Returning to WALLET and scanning a second PSBT still holds zero seed and demands fresh mnemonic.
        host.finishTransaction(); idle()
        check(host.state.value.page == HostPage.WALLET && !wallet.hasActiveSeed())
        host.showPsbtScanner()
        host.publicScanResult(PublicScanResult.Psbt(psbt)); idle()
        val review2 = checkNotNull(host.state.value.transaction.review)
        host.confirmAndSign(review2.sessionId, review2.transactionId); idle()
        check(host.state.value.page == HostPage.IMPORT && host.state.value.seedOnDemandSigning)

        // Wrong mnemonic -> mismatch -> reenterSeedProfileWords wipes words and returns to IMPORT -> SeedQR succeeds.
        val otherEntry = SeedEntry()
        val otherWords = DataInputStream(File("build/generated/binding-fixtures/multi-words.bin").inputStream())
        try { repeat(12) { otherEntry.pushWord(otherWords.readUnsignedShort().toUShort()) } } finally { otherWords.close() }
        otherEntry.finishWords()
        host.showSeedScanner()
        host.acceptScannedSeed(otherEntry)
        host.choosePassphrase(ByteArray(0)); idle()
        check(host.state.value.error == HostError.WALLET_ACCOUNT_MISMATCH && !wallet.hasActiveSeed())
        host.reenterSeedProfileWords(); idle()
        check(host.state.value.page == HostPage.IMPORT && host.state.value.error == null &&
            (entryField.get(host) as? SeedEntry)?.wordCount() == 0u)

        host.showSeedScanner()
        val rightEntry = SeedEntry()
        repeat(11) { rightEntry.pushWord(0u) }; rightEntry.pushWord(3u); rightEntry.finishWords()
        host.acceptScannedSeed(rightEntry)
        host.choosePassphrase(ByteArray(0)); idle()
        check(host.state.value.page == HostPage.SIGNED_QR && !wallet.hasActiveSeed() && entryField.get(host) == null)

        host.endSession()
        withTimeout(10000) { while (exits == 0) delay(1) }
        check(walletField.get(host) == null && entryField.get(host) == null)
        WalletSession.openSeedProfile(setup).run {
            try {
                endSession()
                check(runCatching { hasActiveSeed() }.exceptionOrNull() is SessionException.SessionEnded)
            } finally {
                close()
            }
        }
    }
}

private object SessionEntrySetup {
    fun publicProfile(kind: AccountType): PublicWalletAccount {
        val entry = SeedEntry()
        repeat(11) { entry.pushWord(0u) }
        entry.pushWord(3u)
        entry.finishWords()
        val fp = entry.choosePassphrase(byteArrayOf())
        val wallet = entry.confirmWithType(fp, AppNetwork.SIGNET, 0u, kind)
        return try { wallet.confirmedProfileAccount() } finally { wallet.endSession(); wallet.close(); entry.close() }
    }
}
