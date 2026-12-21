package org.oms.signer.transaction

import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.session.*

fun main() = runBlocking {
    org.oms.signer.i18n.installCardLanguage()
    val codecs = FfiConverterTypeQrCodec.handleMap.size
    val observers = FfiConverterTypeTransactionObserver.handleMap.size
    repeat(100) {
        val session = QrSession(org.oms.signer.qr.QrCodecBridge())
        session.restart(100uL); session.stop(); session.close()
        check(FfiConverterTypeQrCodec.handleMap.size == codecs) { "native QR callback retained after close" }
        val encoder = org.oms.signer.qr.UrEncoder("crypto-psbt", org.oms.signer.qr.cborBytes(byteArrayOf(1, 2, 3)), 30)
        encoder.nextPart(); encoder.close(); encoder.close()
        check(runCatching { encoder.nextPart() }.isFailure)
    }

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher

    // 1. Focus loss during public reset cancels the tap but keeps the reset page.
    run {
        var exits = 0
        val host = SessionController(dispatcher, { exits++ })
        suspend fun idle() = withTimeout(10000) { while (host.state.value.busy) delay(1) }
        host.selectHomeNetwork(AppNetwork.SIGNET)
        host.beginCardReset(); idle()
        host.pauseDisplay()
        check(host.state.value.page == HostPage.CARD_RESET && exits == 0)
        host.endSession()
        withTimeout(10000) { while (exits == 0) delay(1) }
        check(exits == 1 && host.state.value.wallet == null)
    }

    // 2. Verify saved-profile Tier C public pages stay alive on background and close cleanly on exit/return.
    var savedExits = 0
    val savedCardAccount = CardInitBackupEntry().use { entry ->
        val input = DataInputStream(File("build/generated/binding-fixtures/review-words.bin").inputStream())
        try {
            repeat(12) { entry.pushWord(input.readUnsignedShort().toUShort()) }
        } finally {
            input.close()
        }
        entry.finishWords()
        entry.chooseEmptyPassphrase(AppNetwork.SIGNET, 0u).use { material ->
            val account = material.account()
            PublicWalletAccount(
                network = AppNetwork.SIGNET,
                accountType = AccountType.P2WPKH,
                derivationPath = account.path,
                masterFingerprint = account.masterFingerprint.joinToString("") { "%02X".format(it.toInt() and 0xff) },
                accountXpub = account.accountXpub,
                multisigDescriptor = null,
            )
        }
    }
    val cardKeyHex = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    val cardKey = cardKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = CardIdentityRegistry(
        MemoryRegistryFile(),
        TestCardIdentityCrypto(),
    ).apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val cardBinding = WalletSignerBinding(cardKeyHex, CardModel.SATOCHIP_V0_16)

    // Saved card profile Tier C PSBT_SCAN & REVIEW survive background, then REVIEW discard exits cleanly.
    val profileController = SessionController(dispatcher, { savedExits++ }, keycardRegistry = cardRegistry)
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
    profileController.confirmAndSign(savedReview.sessionId, savedReview.transactionId); waitProfile()
    check(profileController.state.value.page == HostPage.CARD_REAUTHORIZE)
    profileController.pauseDisplay()
    check(savedExits == 0 && profileController.state.value.page == HostPage.REVIEW)
    profileController.endSession()
    withTimeout(5000) { while (savedExits == 0) delay(1) }
    check(profileController.state.value.page == HostPage.ENDED &&
        profileController.state.value.transaction.signedPsbt == null)
    check(FfiConverterTypeTransactionObserver.handleMap.size == observers) { "native signing observer retained after shutdown" }

    // Saved card profile leaveScanner from PSBT_SCAN exits cleanly back to caller.
    var scanLeaveExits = 0
    val scanLeave = SessionController(dispatcher, { scanLeaveExits++ }, keycardRegistry = cardRegistry)
    scanLeave.selectHomeNetwork(AppNetwork.SIGNET)
    scanLeave.configureSelectedProfile(WalletEnrollmentResult(savedCardAccount, cardBinding))
    scanLeave.openSavedCardProfile()
    withTimeout(10000) { while (scanLeave.state.value.busy) delay(1) }
    check(scanLeave.state.value.page == HostPage.PSBT_SCAN)
    scanLeave.leaveScanner()
    withTimeout(5000) { while (scanLeaveExits == 0) delay(1) }
    check(scanLeave.state.value.page == HostPage.ENDED)

    // SessionActivity absorbs only non-public screenLayout compat bit flips outside Tier A and multi-window.
    val baseConfig = org.oms.signer.SessionConfigSnapshot(
        screenLayout = android.content.res.Configuration.SCREENLAYOUT_SIZE_NORMAL or
            android.content.res.Configuration.SCREENLAYOUT_LONG_YES or
            android.content.res.Configuration.SCREENLAYOUT_LAYOUTDIR_LTR or
            android.content.res.Configuration.SCREENLAYOUT_ROUND_NO,
        orientation = android.content.res.Configuration.ORIENTATION_PORTRAIT,
        screenWidthDp = 411,
        screenHeightDp = 914,
        smallestScreenWidthDp = 411,
        densityDpi = 420,
        uiMode = 17,
        fontScale = 1.0f,
    )
    val hiddenCompatBitConfig = baseConfig.copy(screenLayout = baseConfig.screenLayout or 0x10000000)
    check(org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = true, previous = baseConfig, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_C_PUBLIC, inMultiWindowMode = false,
    ))
    check(org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = true, previous = baseConfig, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_B_CARD_PIN, inMultiWindowMode = false,
    ))
    check(!org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = true, previous = baseConfig, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_A_SEED, inMultiWindowMode = false,
    ))
    check(!org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = true, previous = baseConfig, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_C_PUBLIC, inMultiWindowMode = true,
    ))
    check(!org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = false, previous = baseConfig, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_C_PUBLIC, inMultiWindowMode = false,
    ))
    check(!org.oms.signer.shouldAbsorbSessionConfigurationChange(
        sessionActivity = true, previous = null, next = hiddenCompatBitConfig,
        tier = LifecycleTier.TIER_C_PUBLIC, inMultiWindowMode = false,
    ))
    for (realChange in listOf(
        baseConfig.copy(screenLayout = (baseConfig.screenLayout and android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK.inv()) or
            android.content.res.Configuration.SCREENLAYOUT_SIZE_LARGE),
        baseConfig.copy(screenLayout = (baseConfig.screenLayout and android.content.res.Configuration.SCREENLAYOUT_LONG_MASK.inv()) or
            android.content.res.Configuration.SCREENLAYOUT_LONG_NO),
        baseConfig.copy(screenLayout = (baseConfig.screenLayout and android.content.res.Configuration.SCREENLAYOUT_LAYOUTDIR_MASK.inv()) or
            android.content.res.Configuration.SCREENLAYOUT_LAYOUTDIR_RTL),
        baseConfig.copy(screenLayout = (baseConfig.screenLayout and android.content.res.Configuration.SCREENLAYOUT_ROUND_MASK.inv()) or
            android.content.res.Configuration.SCREENLAYOUT_ROUND_YES),
        baseConfig.copy(orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE),
        baseConfig.copy(screenWidthDp = 360),
        baseConfig.copy(screenHeightDp = 640),
        baseConfig.copy(smallestScreenWidthDp = 360),
        baseConfig.copy(densityDpi = 480),
        baseConfig.copy(uiMode = 33),
        baseConfig.copy(fontScale = 1.3f),
    )) {
        check(!org.oms.signer.shouldAbsorbSessionConfigurationChange(
            sessionActivity = true, previous = baseConfig, next = realChange,
            tier = LifecycleTier.TIER_C_PUBLIC, inMultiWindowMode = false,
        ))
    }

    println("PASS: QR/observer release; Tier A focus loss ends, Tier C saved-profile background survival & reauthorize teardown")
}
