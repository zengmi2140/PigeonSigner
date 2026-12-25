package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.bindingVersion
import org.oms.signer.i18n.AppLanguage

class BindingInstrumentation : HostInstrumentation() {
    private var cardLanguageSuite = false
    private var languageExpected: String? = null
    private var lifecycleSuite = false
    private var coldSuite = false
    private var lifecyclePhase = 0
    private var lifecycleOperation = "retain"
    private var lifecycleCardEndpoint: String? = null
    private var lifecycleCardIdentity: String? = null
    private var multisigSuite = false
    private var singleSigCase = -1
    private var keycardManageCase = 0
    private var exportArgs: Bundle? = null
    private var signingSuite = false
    private var signingCameraPermission = false
    private var signingMulti = false
    private var reviewSuite = false
    private var hostSuite = false
    private var qrSuite = false
    private var cardSuite = false
    private var cameraSuite = false
    private var accountSuite = false
    private var cardInitSuite = false
    private var cardInitPinOnly = false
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
    private var walletActionsOnly = false
    private var walletPersistenceArgs: Bundle? = null
    private var profileChecks: Bundle? = null
    private var focusedUiScenario: String? = null
    private var languageState: TestLanguageState? = null
    private var requestedLanguage: String? = null
    private var restoreLanguageSuite = false
    private var languageCheckpoint: String? = null
    private var languageCheckpointChecks = false
    private var expectProcessDeath = false

    override fun onCreate(arguments: Bundle?) {
        if (arguments?.getString("suite") == "language") {
            languageExpected = requireNotNull(arguments.getString("expected"))
        }
        requestedLanguage = arguments?.getString("language")
        UiSnapshots.enabled = arguments?.getString("capture_ui") == "true"
        multisigSuite = arguments?.getString("suite") == "multisig"
        cardInitFinishSuite = arguments?.getString("suite") == "cardinitfinish"
        if (arguments?.getString("suite") == "noticeprefs") startupPreferenceScenario = arguments.getString("scenario") ?: "unconfirmed"
        cardLanguageSuite = arguments?.getString("suite") == "cardlanguage"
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
        walletActionsOnly = arguments?.getString("wallet_actions_only") == "true"
        if (arguments?.getString("suite") == "walletpersistenceu3") walletPersistenceArgs = arguments
        when (arguments?.getString("suite")) {
            "authfixture160", "isolatedAuth", "profileStorage" -> profileChecks = arguments
        }
        if (arguments?.getString("suite") == "focused160") {
            focusedUiScenario = arguments.getString("scenario") ?: ""
        }
        lifecycleSuite = arguments?.getString("suite") == "lifecycle"
        coldSuite = arguments?.getString("suite") == "cold"
        lifecyclePhase = arguments?.getString("phase")?.let {
            try {
                Integer.parseInt(it)
            } catch (_: NumberFormatException) {
                0
            }
        } ?: 0
        lifecycleOperation = arguments?.getString("operation") ?: "retain"
        lifecycleCardEndpoint = arguments?.getString("lifecycle_card_endpoint")
        lifecycleCardIdentity = arguments?.getString("lifecycle_card_identity")
        if (arguments?.getString("suite") == "singlesig") singleSigCase = Integer.parseInt(arguments.getString("start_case") ?: "0")
        if (arguments?.getString("suite") == "keycardmanage") keycardManageCase = Integer.parseInt(arguments.getString("start_case") ?: "0")
        if (arguments?.getString("suite") == "cardexport") exportArgs = arguments
        signingSuite = arguments?.getString("suite") == "signing"
        signingCameraPermission = arguments?.getString("scan_permissions") == "true"
        signingMulti = arguments?.getString("start_case") == "1"
        reviewSuite = arguments?.getString("suite") == "review"
        accountSuite = arguments?.getString("suite") == "account"
        cameraSuite = arguments?.getString("suite") == "camera"
        qrSuite = arguments?.getString("suite") == "qr"
        cardSuite = arguments?.getString("suite") == "card"
        cardInitPinOnly = arguments?.getString("suite") == "cardinitpin"
        cardInitSuite = cardInitPinOnly || arguments?.getString("suite") == "cardinit"
        cardInitBackup = arguments?.getString("start_case") == "1"
        cardInitScenario = Integer.parseInt(arguments?.getString("start_case") ?: "0")
        cardResetSuite = arguments?.getString("suite") == "cardreset"
        cardResetScenario = Integer.parseInt(arguments?.getString("start_case") ?: "0")
        hostSuite = arguments?.getString("suite") == "host"
        restoreLanguageSuite = arguments?.getString("suite") == "restorelanguage"
        languageCheckpointChecks = arguments?.getString("suite") == "languagecheckpoint"
        languageCheckpoint = arguments?.getString("language_checkpoint")
        expectProcessDeath = (lifecycleSuite && lifecycleOperation != "entry") ||
            (hostSuite && arguments?.getString("mode") in listOf("exit", "background"))
        super.onCreate(arguments)
        watchSessionActivities(targetContext.applicationContext as android.app.Application)
    }

    override fun onStart() {
        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.app.Application.getProcessName()
        } else {
            val manager = checkNotNull(targetContext.getSystemService(android.app.ActivityManager::class.java))
            manager.runningAppProcesses.first { it.pid == android.os.Process.myPid() }.processName
        }
        val sessionProcess = processName.length >= 8 && processName.substring(processName.length - 8) == ":session"
        val result = Bundle()
        try {
            profileChecks?.let { args ->
                if (sessionProcess) return
                check(targetContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                result.putString("result", if (args.getString("suite") == "profileStorage")
                    checkIsolatedProfileStorage(this) else prepare160AuthFixture(this, args))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (!sessionProcess) {
                val state = TestLanguageState(targetContext)
                if (restoreLanguageSuite) {
                    val checkpoint = requireNotNull(languageCheckpoint) { "Missing test language checkpoint" }
                    val restored = state.restoreAfterProcessDeath(checkpoint)
                    result.putString("result", if (restored) "PASS: restored application language"
                        else "PASS: no application language checkpoint")
                    finish(Activity.RESULT_OK, result)
                    return
                }
                languageState = state
                languageCheckpoint?.let { state.saveForProcessDeath(it) }
                // The language matrix verifies an existing preference, including system fallback.
                if (languageExpected == null && (!cardLanguageSuite || requestedLanguage != null)) {
                    state.select(when (requestedLanguage) {
                        null, "en" -> AppLanguage.ENGLISH
                        "zh-Hans" -> AppLanguage.SIMPLIFIED_CHINESE
                        else -> error("Expected language en or zh-Hans")
                    })
                }
            }
            if (hostSuite) {
                if (!sessionProcess) super.onStart()
                else if (expectProcessDeath) prepareHostTermination()
                return
            }
            languageExpected?.let { expected ->
                checkLanguageResources(this, expected, sessionProcess)?.let { summary ->
                    result.putString("result", summary)
                    finish(Activity.RESULT_OK, result)
                }
                return
            }
            focusedUiScenario?.let { scenario ->
                require(scenario == "words" || scenario == "review" || scenario == "card")
                val statusFile = "focused-160-$scenario-status.txt"
                if (sessionProcess) {
                    runInSession(this, statusFile) { checkFocused160Ui(this, scenario, statusFile) }
                    return
                }
                clearSessionStatus(this, statusFile)
                val home = startEntryHome(this)
                when (scenario) {
                    "card" -> launchSessionFromHome(home, SessionAction.CARD_PIN_MANAGE, null, AppNetwork.SIGNET)
                    "words" -> launchSessionFromHome(home, SessionAction.CARD_INIT, CardModel.SATOCHIP_V0_12, AppNetwork.SIGNET)
                    else -> {
                        val profile = deriveCardProfileFromWords(this, "review-words.bin", AppNetwork.SIGNET)
                        launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, AppNetwork.SIGNET, profile)
                    }
                }
                result.putString("result", awaitSessionStatus(this, statusFile, 240_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (reviewSuite || cameraSuite || accountSuite) {
                // Review, camera and account pages live in :session; the entry opens a card profile.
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
                val network = if (reviewSuite) AppNetwork.BITCOIN else AppNetwork.SIGNET
                val profile = deriveCardProfileFromWords(this, null, network)
                launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, network, profile)
                result.putString("result", awaitSessionStatus(this, statusFile, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (singleSigCase >= 0 || multisigSuite) {
                // Both run card-profile sessions, so the entry opens PROFILE_CARD and the session drives it.
                val statusFile = if (multisigSuite) MULTISIG_STATUS else SINGLESIG_STATUS
                if (sessionProcess) {
                    runInSession(this, statusFile) {
                        if (multisigSuite) checkMultisigUi(this) else checkSingleSigUi(this, singleSigCase)
                    }
                    return
                }
                clearSessionStatus(this, statusFile)
                val home = startEntryHome(this)
                val profile = if (multisigSuite) {
                    val fixture = java.io.DataInputStream(context.assets.open("multisig-native.bin"))
                    try {
                        val descriptor = fixture.readUTF()
                        val cosigner = fixture.readUTF()
                        val close = findChar(cosigner, ']')
                        val origin = cosigner.substring(1, close)
                        val fp = origin.substring(0, 8).uppercase(java.util.Locale.ROOT)
                        val path = "m/" + origin.substring(9)
                        val xpub = cosigner.substring(close + 1)
                        val account = PublicWalletAccount(AppNetwork.SIGNET, AccountType.P2WSH, path, fp, xpub, descriptor)
                        org.oms.signer.session.WalletEnrollmentResult(
                            account,
                            org.oms.signer.session.WalletSignerBinding(TEST_CARD_PUBKEY_HEX, CardModel.SATOCHIP_V0_16),
                        )
                    } finally {
                        fixture.close()
                    }
                } else {
                    val purpose = intArrayOf(44, 49, 84, 86, 86)[singleSigCase]
                    val kind = when (purpose) { 44 -> AccountType.P2PKH; 49 -> AccountType.P2SH_P2WPKH; 84 -> AccountType.P2WPKH; else -> AccountType.P2TR }
                    val input = java.io.DataInputStream(context.assets.open("single-sig-accounts.bin"))
                    var foundText: String? = null
                    try {
                        repeat(input.readInt()) {
                            val net = input.readUTF(); val p = input.readInt(); val a = input.readInt()
                            input.readUTF(); val text = input.readUTF(); repeat(3) { input.readUTF() }
                            repeat(6) { input.readUTF() }
                            if (net == "signet" && p == purpose && a == 0) foundText = text
                        }
                    } finally {
                        input.close()
                    }
                    val cosigner = checkNotNull(foundText)
                    val close = findChar(cosigner, ']')
                    val xpub = cosigner.substring(close + 1)
                    val account = PublicWalletAccount(AppNetwork.SIGNET, kind, "m/${purpose}h/1h/0h", "73C5DA0A", xpub, null)
                    org.oms.signer.session.WalletEnrollmentResult(
                        account,
                        org.oms.signer.session.WalletSignerBinding(TEST_CARD_PUBKEY_HEX, CardModel.SATOCHIP_V0_16),
                    )
                }
                launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, AppNetwork.SIGNET, profile)
                result.putString("result", awaitSessionStatus(this, statusFile, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (signingSuite) {
                // Card profile review and transaction checks live in :session; the entry opens PROFILE_CARD.
                if (sessionProcess) {
                    runInSession(this, SIGNING_STATUS) { checkSigningUi(this, signingMulti, signingCameraPermission) }
                    return
                }
                clearSessionStatus(this, SIGNING_STATUS)
                val home = startEntryHome(this)
                val wordsAsset = if (signingMulti) "multi-words.bin" else "review-words.bin"
                val profile = deriveCardProfileFromWords(this, wordsAsset, AppNetwork.SIGNET)
                launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, AppNetwork.SIGNET, profile)
                result.putString("result", awaitSessionStatus(this, SIGNING_STATUS, 600_000))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (cardInitSuite) {
                // Card initialization runs in :session: the entry instance starts the session through the
                // same one-use handoff the home uses, and the session instance drives the pages.
                if (sessionProcess) {
                    runInSession(this, CARD_INIT_STATUS) {
                        when {
                            cardInitPinOnly -> checkCardInitPinUi(this, existingPin = cardInitScenario == 1)
                            cardInitScenario >= 2 -> checkCardV016Ui(this, cardInitScenario)
                            else -> checkCardInitUi(this, cardInitBackup)
                        }
                    }
                    return
                }
                clearSessionStatus(this, CARD_INIT_STATUS)
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.CARD_INIT,
                    if (cardInitScenario >= 2) CardModel.SATOCHIP_V0_16 else CardModel.SATOCHIP_V0_12)
                // The generated route types 50 words through the UI, including a full retry.
                val summary = if (!cardInitPinOnly && cardInitScenario == 0)
                    awaitSessionStatus(this, CARD_INIT_STATUS, 600_000)
                else awaitSessionStatus(this, CARD_INIT_STATUS)
                result.putString("result", summary)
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
                    checkProductLifecycle(this, lifecyclePhase, lifecycleOperation,
                        lifecycleCardEndpoint, lifecycleCardIdentity)
                    finish(Activity.RESULT_OK, result)
                    return
                }
                if (sessionProcess) {
                    checkProductLifecycle(this, lifecyclePhase, lifecycleOperation,
                        lifecycleCardEndpoint, lifecycleCardIdentity)
                    return
                }
                val home = startEntryHome(this)
                when {
                    lifecycleOperation != "card-pending" &&
                        (lifecyclePhase == 0 || lifecyclePhase == 5 || lifecyclePhase == 7) ->
                        launchSessionFromHome(home, SessionAction.CARD_INIT, CardModel.SATOCHIP_V0_12)
                    isRealLifecycleSigning(lifecyclePhase, lifecycleOperation) -> {
                        val identityHex = requireNotNull(lifecycleCardIdentity) { "lifecycle card identity is missing" }
                        require(identityHex.length == 66) { "lifecycle card identity must be a compressed public key" }
                        val profile = org.oms.signer.session.WalletEnrollmentResult(
                            deriveFixtureAccount(this, "multi-words.bin", AppNetwork.SIGNET),
                            org.oms.signer.session.WalletSignerBinding(identityHex, CardModel.SATOCHIP_V0_16),
                        )
                        launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16,
                            AppNetwork.SIGNET, profile)
                    }
                    lifecyclePhase == 1 -> {
                        val profile = deriveCardProfileFromWords(this, null, AppNetwork.SIGNET)
                        launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, AppNetwork.SIGNET, profile)
                    }
                    else -> {
                        val profile = deriveCardProfileFromWords(this, "review-words.bin", AppNetwork.SIGNET)
                        launchSessionFromHome(home, SessionAction.PROFILE_CARD, CardModel.SATOCHIP_V0_16, AppNetwork.SIGNET, profile)
                    }
                }
                holdForSessionDeath(this.targetContext) { restoreLanguage() }
            }
            if (wordLayoutSuite) {
                if (sessionProcess) {
                    runInSession(this, "wordlayout-status.txt") { checkWordLayoutUi(this) }
                    return
                }
                clearSessionStatus(this, "wordlayout-status.txt")
                val home = startEntryHome(this)
                launchSessionFromHome(home, SessionAction.CARD_INIT, CardModel.SATOCHIP_V0_12)
                result.putString("result", awaitSessionStatus(this, "wordlayout-status.txt"))
                finish(Activity.RESULT_OK, result)
                return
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
            exportArgs?.let { args ->
                result.putString("result", checkCardExport(this, args))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (languageCheckpointChecks) { result.putString("result", checkTestLanguageCheckpoint(targetContext)); finish(Activity.RESULT_OK, result); return }
            if (handoffSuite) { result.putString("result", checkSessionHandoffBinder(targetContext)); finish(Activity.RESULT_OK, result); return }
            if (cardLanguageSuite) { result.putString("result", checkCardLanguageUi(this)); finish(Activity.RESULT_OK, result); return }
            if (walletDetailSuite) { result.putString("result", checkWalletDetailUi(this, walletActionsOnly)); finish(Activity.RESULT_OK, result); return }
            walletPersistenceArgs?.let { args ->
                result.putString("result", checkWalletPersistenceU3(this, args))
                finish(Activity.RESULT_OK, result)
                return
            }
            startupPreferenceScenario?.let { result.putString("result", checkStartupPreference(this, it)); finish(Activity.RESULT_OK, result); return }
            if (cardAccountSelectionSuite) {result.putString("result",checkCardAccountSelectionUi(this));finish(Activity.RESULT_OK,result);return}
            if (refinementSuite) {result.putString("result",checkUiRefinement(this, settingsSuite));finish(Activity.RESULT_OK,result);return}
            if (entryUiSuite) {result.putString("result",checkEntryUi(this, startupOnly = startupUiSuite));finish(Activity.RESULT_OK,result);return}
            if (coldSuite) {result.putString("result",checkColdProduct(this));finish(Activity.RESULT_OK,result);return}
            if (qrSuite) {
                result.putString("result",checkQrTransport(context))
                finish(Activity.RESULT_OK,result);return
            }
            if (cardSuite) {
                org.oms.signer.i18n.CardText.bind(org.oms.signer.i18n.AppLanguages.wrap(targetContext).resources)
                checkCardDeviceFfi()
                result.putString("result", "PASS: card FFI error mapping, PIN, first-use rejection and channel close")
                finish(Activity.RESULT_OK,result);return
            }
            check(bindingVersion() == "0.1.0") { "native API version mismatch" }
            checkCardInitBackupAndProfile()
            checkReview()
            checkCardProfileTransaction("review")
            checkCardProfileTransaction("multi")
            result.putString("result", "PASS: native binding version 0.1.0; card-init backup, card-profile lifecycle, byte wiping and frozen review")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("result", "FAIL: " + failure.javaClass.simpleName)
            val writer = java.io.StringWriter()
            failure.printStackTrace(java.io.PrintWriter(writer))
            result.putString("failure", writer.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun restoreLanguage() {
        languageState?.restore()
        languageState = null
    }

    // finish can terminate the instrumentation before an onStart finally block runs.
    override fun finish(resultCode: Int, results: Bundle?) {
        try {
            restoreLanguage()
        } catch (failure: Throwable) {
            val report = results ?: Bundle()
            report.putString("result", "FAIL: language restoration: " + failure.javaClass.simpleName)
            super.finish(Activity.RESULT_CANCELED, report)
            return
        }
        super.finish(resultCode, results)
    }

    private fun checkCardInitBackupAndProfile() {
        val testCardKey = decodeTestHex(TEST_CARD_PUBKEY_HEX)
        disposing(CardInitBackupEntry()) { entry ->
            entry.beginWords(12u)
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
            val material = entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u)
            val initAccount = try {
                material.account()
            } finally {
                material.close()
            }
            check(java.util.Arrays.equals(initAccount.masterFingerprint, byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)))
            val account = PublicWalletAccount(
                initAccount.network,
                AccountType.P2WPKH,
                initAccount.path,
                hexUpper(initAccount.masterFingerprint),
                initAccount.accountXpub,
                null,
            )
            disposing(WalletSession.openCardProfile(account, CardModel.SATOCHIP_V0_16, testCardKey)) { wallet ->
                check(wallet.address(AddressChain.RECEIVE, 0u) == "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu")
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
        disposing(CardInitBackupEntry()) { entry ->
            entry.beginWords(12u)
            for (index in 0 until 11) entry.pushWord(0u)
            entry.pushWord(3u)
            entry.finishWords()
            val passphrase = org.oms.signer.bindings.PassphraseInput()
            val confirmation = org.oms.signer.bindings.PassphraseInput()
            val material = try {
                for (code in intArrayOf(84, 82, 69, 90, 79, 82)) {
                    passphrase.appendScalar(code.toUInt())
                    confirmation.appendScalar(code.toUInt())
                }
                val rev = passphrase.beginReview()
                val confirmationRev = confirmation.beginReview()
                entry.choosePassphraseInput(passphrase, rev, confirmation, confirmationRev, AppNetwork.BITCOIN, 0u)
            } finally {
                passphrase.endInput()
                passphrase.destroy()
                confirmation.endInput()
                confirmation.destroy()
            }
            val initAccount = try {
                material.account()
            } finally {
                material.close()
            }
            check(initAccount.masterFingerprint.size == 4)
        }
    }
    private fun findChar(text: String, target: Char): Int {
        var i = 0
        while (i < text.length) {
            if (text[i] == target) return i
            i++
        }
        return -1
    }

    private fun hexUpper(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = StringBuilder(bytes.size * 2)
        for (value in bytes) {
            val unsigned = value.toInt() and 0xff
            out.append(hex[unsigned ushr 4]).append(hex[unsigned and 0x0f])
        }
        return out.toString()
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

    private fun openProfileFromAssetWords(wordsAsset: String, network: AppNetwork): WalletSession {
        val testCardKey = decodeTestHex(TEST_CARD_PUBKEY_HEX)
        disposing(CardInitBackupEntry()) { entry ->
            entry.beginWords(12u)
            val words = fixture(wordsAsset)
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
            check(words.all { it == 0.toByte() })
            entry.finishWords()
            val material = entry.chooseEmptyPassphrase(network, 0u)
            val initAccount = try {
                material.account()
            } finally {
                material.close()
            }
            val account = PublicWalletAccount(
                initAccount.network,
                AccountType.P2WPKH,
                initAccount.path,
                hexUpper(initAccount.masterFingerprint),
                initAccount.accountXpub,
                null,
            )
            return WalletSession.openCardProfile(account, CardModel.SATOCHIP_V0_16, testCardKey)
        }
        error("unreachable")
    }

    private fun checkReview() {
        disposing(openProfileFromAssetWords("review-words.bin", AppNetwork.SIGNET)) { wallet ->
            disposing(wallet.importTransaction(fixture("review.psbt"))) { transaction ->
                val review = transaction.review()
                val expected = org.json.JSONObject(String(fixture("review-expected.json"), java.nio.charset.StandardCharsets.UTF_8))
                check(review.feeSat == expected.getLong("fee_sat").toULong())
                check(review.payments[0].amountSat == expected.getLong("payment_sat").toULong())
                check(review.change[0].amountSat == expected.getLong("change_sat").toULong())
                transaction.discardReview()
                try {
                    transaction.review()
                    error("discarded transaction remained readable")
                } catch (_: SessionException.InvalidState) { }
            }
        }
    }

    private fun checkCardProfileTransaction(name: String) {
        disposing(openProfileFromAssetWords(name + "-words.bin", AppNetwork.SIGNET)) { wallet ->
            disposing(wallet.importTransaction(fixture(name + ".psbt"))) { transaction ->
                val review = transaction.review()
                check(review.signedInputs.isNotEmpty())
                check(transaction.status().state == SignState.REVIEW)
                transaction.cancel()
                check(transaction.status().state == SignState.CLOSED)
                try {
                    transaction.signedPsbt()
                    error("cancelled transaction exported")
                } catch (_: SessionException.SessionEnded) { }
            }
        }
    }

}

internal inline fun <T : AutoCloseable, R> disposing(value: T, action: (T) -> R): R {
    try {
        return action(value)
    } finally {
        value.close()
    }
}
