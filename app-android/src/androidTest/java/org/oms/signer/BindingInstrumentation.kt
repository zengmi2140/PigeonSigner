package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.oms.signer.bindings.bindingVersion
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.TransactionObserver
import org.oms.signer.bindings.SessionException
import org.oms.signer.session.scanFrameClearing

class BindingInstrumentation : HostInstrumentation() {
    private var lifecycleSuite = false
    private var coldSuite = false
    private var lifecyclePhase = 0
    private var lifecycleOperation = "retain"
    private var multisigSuite = false
    private var singleSigCase = -1
    private var keycardManageCase = 0
    private var signingSuite = false
    private var signingMulti = false
    private var reviewSuite = false
    private var hostSuite = false
    private var qrSuite = false
    private var cardSuite = false
    private var cameraSuite = false
    private var accountSuite = false
    private var cardInitSuite = false
    private var cardInitBackup = false
    private var cardInitScenario = 0
    private var cardResetSuite = false
    private var cardResetScenario = 0
    private var cardInitFinishSuite = false
    private var entryUiSuite = false
    private var keycardRegistrySuite = false
    private var keycardSetupSuite = false
    private var keycardCredentialSuite = false
    private var keycardWalletSuite = false
    private var keycardUnknownSuite = false
    private var keycardManageSuite = false
    private var keycardEntropySuite = false
    private var startupUiSuite = false
    private var startupPreferenceScenario: String? = null
    private var wordLayoutSuite = false
    private var cardAccountSelectionSuite = false
    private var settingsSuite = false
    private var refinementSuite = false
    private var handoffSuite = false
    private var walletDetailSuite = false
    private var authFixtureSuite = false
    private var focusedUiScenario: String? = null
    override fun onCreate(arguments: Bundle?) {
        UiSnapshots.enabled = arguments?.getString("capture_ui") == "true"
        multisigSuite = arguments?.getString("suite") == "multisig"
        cardInitFinishSuite = arguments?.getString("suite") == "cardinitfinish"
        if (arguments?.getString("suite") == "noticeprefs") startupPreferenceScenario = arguments.getString("scenario") ?: "unconfirmed"
        startupUiSuite = arguments?.getString("suite") == "startupui"
        entryUiSuite = startupUiSuite || arguments?.getString("suite") == "entryui"
        keycardRegistrySuite = arguments?.getString("suite") == "keycardregistry"
        keycardSetupSuite = arguments?.getString("suite") == "keycardsetup"
        keycardCredentialSuite = arguments?.getString("suite") == "keycardcredentials"
        keycardWalletSuite = arguments?.getString("suite") == "keycardwallet"
        keycardUnknownSuite = arguments?.getString("suite") == "keycardunknown"
        keycardManageSuite = arguments?.getString("suite") == "keycardmanage"
        keycardEntropySuite = arguments?.getString("suite") == "keycardentropy"
        wordLayoutSuite = arguments?.getString("suite") == "wordlayout"
        cardAccountSelectionSuite = arguments?.getString("suite") == "cardaccountselection"
        settingsSuite = arguments?.getString("suite") == "settings"
        refinementSuite = settingsSuite || arguments?.getString("suite") == "uirefinement"
        handoffSuite = arguments?.getString("suite") == "handoffbinder"
        walletDetailSuite = arguments?.getString("suite") == "walletdetailui"
        authFixtureSuite = arguments?.getString("suite") == "authfixture160"
        if (arguments?.getString("suite") == "focused160") {
            focusedUiScenario = arguments.getString("scenario") ?: ""
        }
        lifecycleSuite = arguments?.getString("suite") == "lifecycle"
        coldSuite = arguments?.getString("suite") == "cold"
        lifecyclePhase = arguments?.getString("phase")?.toInt() ?: 0
        lifecycleOperation = arguments?.getString("operation") ?: "retain"
        if (arguments?.getString("suite") == "singlesig") singleSigCase = Integer.parseInt(arguments.getString("start_case") ?: "0")
        if (arguments?.getString("suite") == "keycardmanage") keycardManageCase = Integer.parseInt(arguments.getString("start_case") ?: "0")
        signingSuite = arguments?.getString("suite") == "signing"
        signingMulti = arguments?.getString("start_case") == "1"
        reviewSuite = arguments?.getString("suite") == "review"
        accountSuite = arguments?.getString("suite") == "account"
        cameraSuite = arguments?.getString("suite") == "camera"
        qrSuite = arguments?.getString("suite") == "qr"
        cardSuite = arguments?.getString("suite") == "card"
        cardInitSuite = arguments?.getString("suite") == "cardinit"
        cardInitBackup = arguments?.getString("start_case") == "1"
        cardInitScenario = Integer.parseInt(arguments?.getString("start_case") ?: "0")
        cardResetSuite = arguments?.getString("suite") == "cardreset"
        cardResetScenario = Integer.parseInt(arguments?.getString("start_case") ?: "0")
        hostSuite = arguments?.getString("suite") == "host"
        super.onCreate(arguments)
        watchSessionActivities(targetContext.applicationContext as android.app.Application)
    }

    override fun onStart() {
        if (hostSuite) { super.onStart(); return }
        val processName = android.app.Application.getProcessName()
        val sessionProcess = processName.length >= 8 && processName.substring(processName.length - 8) == ":session"
        val result = Bundle()
        try {
            focusedUiScenario?.let { scenario ->
                require(scenario == "words" || scenario == "review" || scenario == "card")
                val statusFile = "focused-160-$scenario-status.txt"
                if (sessionProcess) {
                    runInSession(this, statusFile) { checkFocused160Ui(this, scenario, statusFile) }
                    return
                }
                clearSessionStatus(this, statusFile)
                val home = startEntryHome(this)
                val action = if (scenario == "card") SessionAction.CARD_PIN_MANAGE else SessionAction.IMPORT
                launchSessionFromHome(home, action, null, AppNetwork.SIGNET)
                result.putString("result", awaitSessionStatus(this, statusFile, 240_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (reviewSuite || cameraSuite || accountSuite) {
                // Review, camera and account pages live in :session; the entry starts the import session.
                val statusFile = if (reviewSuite) REVIEW_STATUS else CAMERA_STATUS
                if (sessionProcess) {
                    runInSession(this, statusFile) {
                        if (reviewSuite) checkReviewUi(this) else checkCameraPipeline(this, accountSuite)
                    }
                    return
                }
                clearSessionStatus(this, statusFile)
                val home = startEntryHome(this)
                // The review fixtures are mainnet; camera and account use signet goldens.
                launchSessionFromHome(home, SessionAction.IMPORT, null,
                    if (reviewSuite) AppNetwork.BITCOIN else AppNetwork.SIGNET)
                result.putString("result", awaitSessionStatus(this, statusFile, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (singleSigCase >= 0 || multisigSuite) {
                // Both run seed sessions, so the entry starts the import session and the session drives it.
                val statusFile = if (multisigSuite) MULTISIG_STATUS else SINGLESIG_STATUS
                if (sessionProcess) {
                    runInSession(this, statusFile) {
                        if (multisigSuite) checkMultisigUi(this) else checkSingleSigUi(this, singleSigCase)
                    }
                    return
                }
                clearSessionStatus(this, statusFile)
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.IMPORT, null)
                result.putString("result", awaitSessionStatus(this, statusFile, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (signingSuite) {
                // Seed import, review and signing live in :session; the entry starts the session.
                if (sessionProcess) {
                    runInSession(this, SIGNING_STATUS) { checkSigningUi(this, signingMulti) }
                    return
                }
                clearSessionStatus(this, SIGNING_STATUS)
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.IMPORT, null)
                result.putString("result", awaitSessionStatus(this, SIGNING_STATUS, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (cardInitSuite) {
                // Card initialization runs in :session: the entry instance starts the session through the
                // same one-use handoff the home uses, and the session instance drives the pages.
                if (sessionProcess) {
                    runInSession(this, CARD_INIT_STATUS) {
                        if (cardInitScenario >= 2) checkCardV016Ui(this, cardInitScenario)
                        else checkCardInitUi(this, cardInitBackup)
                    }
                    return
                }
                clearSessionStatus(this, CARD_INIT_STATUS)
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.CARD_INIT,
                    if (cardInitScenario >= 2) CardModel.SATOCHIP_V0_16 else CardModel.SATOCHIP_V0_12)
                result.putString("result", awaitSessionStatus(this, CARD_INIT_STATUS))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (cardResetSuite) {
                // Card reset pages live in :session, so the suite runs there and the entry starts it.
                if (sessionProcess) {
                    runInSession(this, CARD_RESET_STATUS) {
                        if (cardResetScenario == 3) checkCardV016ResetUi(this)
                        else checkCardResetUi(this, cardResetScenario)
                    }
                    return
                }
                clearSessionStatus(this, CARD_RESET_STATUS)
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.CARD_RESET,
                    if (cardResetScenario == 3) CardModel.SATOCHIP_V0_16 else CardModel.SATOCHIP_V0_12)
                result.putString("result", awaitSessionStatus(this, CARD_RESET_STATUS))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (cardInitFinishSuite) {
                // The cleanup notice is a home page. A real session death would end the instrumentation
                // session, so this check drives the home controller directly; the session half is covered
                // by cardInitChecks.
                if (sessionProcess) return
                result.putString("result", checkCardInitFinishUi(this))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (lifecycleSuite) {
                // Entry checks stay in the home process; every other lifecycle case needs a real secret
                // session, so the entry instance starts it and the session instance runs the case.
                val homeSide = lifecycleOperation == "entry"
                if (homeSide) {
                    if (sessionProcess) return
                    checkProductLifecycle(this, lifecyclePhase, lifecycleOperation)
                    finish(Activity.RESULT_OK, result)
                    return
                }
                if (sessionProcess) {
                    checkProductLifecycle(this, lifecyclePhase, lifecycleOperation)
                    return
                }
                if (lifecycleOperation == "permissions") {
                    checkPermissionEntry(this)
                    holdForSessionDeath(this.targetContext)
                }
                val home = startEntryHome(this)
                when {
                    lifecyclePhase == 7 -> launchSessionFromHome(home, SessionAction.CARD_INIT, CardModel.SATOCHIP_V0_12)
                    lifecyclePhase == 6 || lifecycleOperation == "card-pending" ->
                        launchSessionFromHome(home, SessionAction.CARD_ACCOUNT, CardModel.SATOCHIP_V0_16)
                    else -> launchSessionFromHome(home, SessionAction.IMPORT, null)
                }
                holdForSessionDeath(this.targetContext)
            }
            if (keycardRegistrySuite || keycardSetupSuite || keycardCredentialSuite || keycardWalletSuite ||
                keycardUnknownSuite || keycardManageSuite || keycardEntropySuite) {
                // Keycard pages live in :session; the entry prepares the registry and starts the action.
                val statusFile = when {
                    keycardRegistrySuite -> KEYCARD_REGISTRY_STATUS
                    keycardSetupSuite -> KEYCARD_SETUP_STATUS
                    keycardCredentialSuite -> KEYCARD_CREDENTIALS_STATUS
                    keycardWalletSuite -> KEYCARD_WALLET_STATUS
                    keycardUnknownSuite -> KEYCARD_UNKNOWN_STATUS
                    keycardManageSuite -> KEYCARD_MANAGE_STATUS
                    else -> KEYCARD_ENTROPY_STATUS
                }
                if (sessionProcess) {
                    runInSession(this, statusFile) {
                        when {
                            keycardRegistrySuite -> keycardRegistrySession(this)
                            keycardSetupSuite -> keycardSetupSession(this)
                            keycardCredentialSuite -> keycardCredentialsSession(this)
                            keycardWalletSuite -> keycardWalletSession(this)
                            keycardUnknownSuite -> keycardUnknownSession(this)
                            keycardManageSuite -> keycardManageSession(this, keycardManageCase)
                            else -> keycardEntropySession(this)
                        }
                    }
                    return
                }
                clearSessionStatus(this, statusFile)
                val summary = when {
                    keycardRegistrySuite -> checkKeycardRegistryUi(this)
                    keycardSetupSuite -> checkKeycardSetupUi(this)
                    keycardCredentialSuite -> checkKeycardCredentialsUi(this)
                    keycardWalletSuite -> checkKeycardWalletUi(this)
                    keycardUnknownSuite -> checkKeycardUnknownUi(this)
                    keycardManageSuite -> checkKeycardManageUi(this, keycardManageCase)
                    else -> checkKeycardEntropyUi(this)
                }
                result.putString("result", summary)
                finish(Activity.RESULT_OK, result)
                return
            }
            // Every other suite belongs to the entry process; the session copy must stay idle and
            // must not finish the shared instrumentation session.
            if (sessionProcess) return
            if (authFixtureSuite) { result.putString("result", prepare160AuthFixture(this)); finish(Activity.RESULT_OK, result); return }
            if (handoffSuite) { result.putString("result", checkSessionHandoffBinder()); finish(Activity.RESULT_OK, result); return }
            if (walletDetailSuite) { result.putString("result", checkWalletDetailUi(this)); finish(Activity.RESULT_OK, result); return }
            startupPreferenceScenario?.let { result.putString("result", checkStartupPreference(this, it)); finish(Activity.RESULT_OK, result); return }
            if (cardAccountSelectionSuite) {result.putString("result",checkCardAccountSelectionUi(this));finish(Activity.RESULT_OK,result);return}
            if (refinementSuite) {result.putString("result",checkUiRefinement(this, settingsSuite));finish(Activity.RESULT_OK,result);return}
            if (entryUiSuite) {result.putString("result",checkEntryUi(this, startupOnly = startupUiSuite));finish(Activity.RESULT_OK,result);return}
            if (wordLayoutSuite) {result.putString("result",checkWordLayoutUi(this));finish(Activity.RESULT_OK,result);return}
            if (coldSuite) {result.putString("result",checkColdProduct(this));finish(Activity.RESULT_OK,result);return}
            if (cardInitSuite) { if (cardInitScenario >= 2) checkCardV016Ui(this,cardInitScenario) else checkCardInitUi(this,cardInitBackup); return }
            if (qrSuite) {
                result.putString("result",checkQrTransport(context))
                finish(Activity.RESULT_OK,result);return
            }
            if (cardSuite) {
                checkCardDeviceFfi()
                result.putString("result", "PASS: card FFI error mapping, PIN, first-use rejection and channel close")
                finish(Activity.RESULT_OK,result);return
            }
            check(bindingVersion() == "0.1.0") { "native API version mismatch" }
            checkSeedSession()
            checkReview()
            checkSigning("review", false, result)
            checkSigning("multi", false, result)
            checkSigning("multi", true, result)
            result.putString("result", "PASS: native binding version 0.1.0; wallet lifecycle, byte wiping, frozen review and verified signing callbacks")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("result", "FAIL: " + failure.javaClass.simpleName)
            val writer = java.io.StringWriter()
            failure.printStackTrace(java.io.PrintWriter(writer))
            result.putString("failure", writer.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun checkSeedSession() {
        disposing(SeedEntry()) { entry ->
            for (index in 0 until 11) entry.pushWord(0u)
            entry.pushWord(3u)
            entry.finishWords()
            val badPass = org.oms.signer.bindings.PassphraseInput()
            try {
                try {
                    badPass.appendScalar(0xd800u)
                    error("invalid codepoint accepted")
                } catch (_: SessionException.InvalidPassphrase) { }
            } finally {
                badPass.endInput()
                badPass.destroy()
            }
            val fingerprint = entry.chooseEmptyPassphrase()
            check(java.util.Arrays.equals(fingerprint, byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)))
            disposing(entry.confirm(fingerprint, AppNetwork.BITCOIN, 0u)) { wallet ->
                check(wallet.address(AddressChain.RECEIVE, 0u) == "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu")
                wallet.changeAccount(0u)
                check(wallet.snapshot().network == AppNetwork.BITCOIN)
                val change = wallet.address(AddressChain.CHANGE, 0u)
                check(change.length >= 4 && change[0] == 'b' && change[1] == 'c' && change[2] == '1' && change[3] == 'q')
                wallet.endSession()
                try {
                    wallet.snapshot()
                    error("ended wallet remained readable")
                } catch (_: SessionException.SessionEnded) { }
            }
        }
        disposing(SeedEntry()) { entry ->
            for (index in 0 until 11) entry.pushWord(0u)
            entry.pushWord(3u)
            entry.finishWords()
            val passphrase = org.oms.signer.bindings.PassphraseInput()
            val fingerprint = try {
                for (code in intArrayOf(84, 82, 69, 90, 79, 82)) passphrase.appendScalar(code.toUInt())
                val rev = passphrase.beginReview()
                entry.choosePassphraseInput(passphrase, rev)
            } finally {
                passphrase.endInput()
                passphrase.destroy()
            }
            check(fingerprint.size == 4)
            entry.endImport()
        }
        disposing(SeedEntry()) { entry ->
            val frame = byteArrayOf(9, 8, 7)
            try {
                entry.scanFrameClearing(frame, 2u, 2u)
                error("invalid frame accepted")
            } catch (_: SessionException.InvalidFrame) {
                check(frame.all { it == 0.toByte() })
            }
            val blank = ByteArray(64 * 64) { -1 }
            check(!entry.scanFrameClearing(blank, 64u, 64u))
            check(blank.all { it == 0.toByte() })
        }
    }
    private fun fixture(name: String): ByteArray {
        val input = context.assets.open(name)
        val output = java.io.ByteArrayOutputStream()
        try {
            val buffer = ByteArray(1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        } finally {
            input.close()
            output.close()
        }
    }

    private fun checkReview() {
        disposing(SeedEntry()) { entry ->
            val words = fixture("review-words.bin")
            try {
                var index = 0
                while (index < words.size) {
                    entry.pushWord((((words[index].toInt() and 255) shl 8) or
                        (words[index + 1].toInt() and 255)).toUShort())
                    index += 2
                }
            } finally {
                java.util.Arrays.fill(words, 0.toByte())
            }
            entry.finishWords()
            val fingerprint = entry.chooseEmptyPassphrase()
            disposing(entry.confirm(fingerprint, AppNetwork.SIGNET, 0u)) { wallet ->
                disposing(wallet.importTransaction(fixture("review.psbt"))) { transaction ->
                    val review = transaction.review()
                    val expected = org.json.JSONObject(String(fixture("review-expected.json"), java.nio.charset.StandardCharsets.UTF_8))
                    check(review.feeSat == expected.getLong("fee_sat").toULong())
                    check(review.payments[0].amountSat == expected.getLong("payment_sat").toULong())
                    check(review.change[0].amountSat == expected.getLong("change_sat").toULong())
                    wallet.changeAccount(1u)
                    try {
                        transaction.review()
                        error("stale transaction remained readable")
                    } catch (_: SessionException.InvalidState) { }
                }
            }
        }
    }

    private fun checkSigning(name: String, cancel: Boolean, result: Bundle) {
        disposing(SeedEntry()) { entry ->
            val words = fixture(name + "-words.bin")
            try {
                var offset = 0
                while (offset < words.size) {
                    entry.pushWord((((words[offset].toInt() and 255) shl 8) or
                        (words[offset + 1].toInt() and 255)).toUShort())
                    offset += 2
                }
            } finally {
                java.util.Arrays.fill(words, 0.toByte())
            }
            check(words.all { it == 0.toByte() })
            entry.finishWords()
            val fingerprint = entry.chooseEmptyPassphrase()
            disposing(entry.confirm(fingerprint, AppNetwork.SIGNET, 0u)) { wallet ->
                disposing(wallet.importTransaction(fixture(name + ".psbt"))) { transaction ->
                    val review = transaction.review()
                    val count = java.util.concurrent.atomic.AtomicInteger(0)
                    transaction.sign(review.transactionId, object : TransactionObserver {
                        override fun onProgress(progress: SignProgress) {
                            check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                            check(progress.sessionId == review.sessionId)
                            check(progress.transactionId == review.transactionId)
                            check(progress.completed.toInt() == count.incrementAndGet())
                            check(progress.total.toInt() == review.signedInputs.size)
                            check(transaction.review() == review)
                            check(transaction.status().state == SignState.SIGNING)
                            wallet.snapshot()
                            try {
                                wallet.changeAccount(1u)
                                error("account changed during signing")
                            } catch (_: SessionException.Busy) { }
                            if (cancel) transaction.cancel()
                        }
                    })
                    if (cancel) {
                        check(count.get() == 1)
                        check(transaction.status().state == SignState.CLOSED)
                        try {
                            transaction.signedPsbt()
                            error("cancelled signature exported")
                        } catch (_: SessionException.SessionEnded) { }
                    } else {
                        check(count.get() == review.signedInputs.size)
                        check(transaction.status().state == SignState.EXPORT)
                        val signed = transaction.signedPsbt()
                        check(signed.size > 5)
                        result.putString(name + "_signed_psbt", android.util.Base64.encodeToString(signed, android.util.Base64.NO_WRAP))
                        transaction.discardReview()
                        check(transaction.status().state == SignState.CLOSED)
                        wallet.snapshot()
                    }
                }
            }
        }
    }

    private inline fun <T : AutoCloseable> disposing(value: T, action: (T) -> Unit) {
        try {
            action(value)
        } finally {
            value.close()
        }
    }

}
