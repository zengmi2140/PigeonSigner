package org.oms.signer

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel

/**
 * Shared plumbing for device suites whose pages live in the app's `:session` process.
 *
 * The instrumentation declares `android:targetProcesses="*"`, so it starts one instance in the entry
 * process and another in `:session`. The entry instance starts the session the way the home does; the
 * session instance drives the real pages, writes its summary for the entry instance, and ends the
 * session through the product path (which kills the process). No card command or secret crosses over.
 */
internal const val CARD_INIT_STATUS = "cardinit-status.txt"
internal const val CARD_RESET_STATUS = "cardreset-status.txt"
internal const val SIGNING_STATUS = "signing-status.txt"
internal const val REVIEW_STATUS = "review-status.txt"
internal const val CAMERA_STATUS = "camera-status.txt"
internal const val SINGLESIG_STATUS = "singlesig-status.txt"
internal const val MULTISIG_STATUS = "multisig-status.txt"
internal const val KEYCARD_REGISTRY_STATUS = "keycardregistry-status.txt"
internal const val KEYCARD_SETUP_STATUS = "keycardsetup-status.txt"
internal const val KEYCARD_CREDENTIALS_STATUS = "keycardcredentials-status.txt"
internal const val KEYCARD_WALLET_STATUS = "keycardwallet-status.txt"
internal const val KEYCARD_UNKNOWN_STATUS = "keycardunknown-status.txt"
internal const val KEYCARD_MANAGE_STATUS = "keycardmanage-status.txt"
internal const val KEYCARD_ENTROPY_STATUS = "keycardentropy-status.txt"

private var sessionActivity: SessionActivity? = null
private val sessionStarted = java.util.concurrent.CountDownLatch(1)
private var entryHandoff: android.os.Binder? = null

/** Registered before any activity can be created, so the session copy never misses its own activity. */
internal fun watchSessionActivities(application: Application) {
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        // Resumed, not created: the controller and its window are ready by then.
        override fun onActivityResumed(activity: Activity) {
            if (activity is SessionActivity) {
                sessionActivity = activity
                sessionStarted.countDown()
            }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}

internal fun awaitSessionActivity(): SessionActivity {
    check(sessionStarted.await(90, java.util.concurrent.TimeUnit.SECONDS)) { "the session activity did not start" }
    return checkNotNull(sessionActivity)
}

// Profile UI fixtures register their synthetic identity only for this handoff.
private class ProfileFixtureStorage : org.oms.signer.session.CardIdentityStorage {
    private var data: ByteArray? = null
    override fun read() = data?.clone()
    override fun write(payload: ByteArray) { data = payload.clone() }
    override fun reset(payload: ByteArray) = write(payload)
}

/** Entry side: opens the home page the suites drive, with the startup notice already acknowledged. */
internal fun startEntryHome(test: Instrumentation): MainActivity {
    // Both the entry activity and the session controller read the acknowledged-notice preference at
    // startup, so write it first. The entry instance writes it directly: a second UiAutomation
    // connection would block the session instance's checks.
    test.targetContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE)
        .edit().putInt(org.oms.signer.session.STARTUP_NOTICE_PREFERENCE, org.oms.signer.session.STARTUP_NOTICE_REVISION)
        .commit()
    val home = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    val deadline = SystemClock.elapsedRealtime() + 10_000
    while (!home.hasWindowFocus() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
    return home
}

/** Entry side: hands the session its one-use credential, as the home does for a card action. */
internal fun launchSessionFromHome(home: MainActivity, action: SessionAction, model: CardModel?,
    network: AppNetwork = AppNetwork.SIGNET, profile: org.oms.signer.session.WalletEnrollmentResult? = null) {
    val file = org.oms.signer.session.AndroidRegistryFile(home.noBackupFilesDir)
    val storage = if (profile != null) ProfileFixtureStorage()
        else org.oms.signer.session.EncryptedCardIdentityStorage(file, org.oms.signer.session.AndroidCardIdentityCrypto())
    val registry = org.oms.signer.session.CardIdentityRegistry(
        storage, org.oms.signer.session.AndroidKeycardSetupJournal(home.noBackupFilesDir),
    )
    if (profile != null) {
        val binding = profile.binding
        val keyBytes = decodeTestHex(binding.cardIdentityPublicKeyHex)
        if (registry.readAll().none { it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true) }) {
            registry.addFirstUseConfirmed(binding.cardModel, keyBytes)
        }
    }
    val handoff = SessionHandoff(
        Handler(Looper.getMainLooper()),
        enrollmentAction = action,
        profile = profile,
        cardStorage = storage,
        canUseCardStorage = { home.safeInitializationReturn() },
        resetCardStorage = { registry.reset() },
        onDeath = {},
    )
    entryHandoff = handoff
    val extras = Bundle().apply {
        putBinder(HANDOFF_BINDER, handoff)
        putInt(HANDOFF_ACTION, action.ordinal)
        putInt(HANDOFF_MODEL, when (model) {
            CardModel.SATOCHIP_V0_12 -> 0
            CardModel.SATOCHIP_V0_16 -> 1
            CardModel.KEYCARD4 -> 2
            null -> -1
        })
        putInt(HANDOFF_NETWORK, network.ordinal)
    }
    home.startActivity(Intent(home, SessionActivity::class.java).putExtras(extras))
}

/** Entry side: waits for the session instance's summary file. */
internal fun awaitSessionStatus(test: Instrumentation, statusFile: String, timeoutMs: Long = 240_000): String {
    val status = java.io.File(test.targetContext.filesDir, statusFile)
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    while (SystemClock.elapsedRealtime() < deadline) {
        if (status.isFile) {
            val summary = String(java.nio.file.Files.readAllBytes(status.toPath()), java.nio.charset.StandardCharsets.UTF_8)
            if (summary.length > 0) return summary
        }
        SystemClock.sleep(200)
    }
    return "FAIL: the session process did not report a result"
}

/** Clears the previous summary so a stale file cannot be read as this run's result. */
internal fun clearSessionStatus(test: Instrumentation, statusFile: String) {
    java.io.File(test.targetContext.filesDir, statusFile).delete()
}

internal fun testSessionProcessRunning(context: android.content.Context): Boolean {
    val manager = context.getSystemService(android.app.ActivityManager::class.java)
    return manager.runningAppProcesses?.any {
        it.uid == android.os.Process.myUid() && it.processName == "${context.packageName}:session"
    } ?: true
}

/**
 * Entry side: keeps the one-use handoff alive while the session runs, then exits so the package has no
 * surviving process once the session ends.
 */
internal fun holdForSessionDeath(context: android.content.Context, beforeExit: () -> Unit): Nothing {
    val started = SystemClock.elapsedRealtime()
    while (!testSessionProcessRunning(context)) {
        check(SystemClock.elapsedRealtime() - started < 10_000) { "the session process did not start" }
        SystemClock.sleep(100)
    }
    while (testSessionProcessRunning(context)) SystemClock.sleep(200)
    SystemClock.sleep(500)
    beforeExit()
    android.os.Process.killProcess(android.os.Process.myPid())
    error("entry process survived session death")
}

/** Written before the session ends; the entry instance reads it after the process dies. */
internal fun writeSessionStatus(test: Instrumentation, statusFile: String, summary: String) {
    try {
        java.io.FileOutputStream(java.io.File(test.targetContext.filesDir, statusFile)).use { out ->
            out.write(summary.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        }
    } catch (_: Throwable) {
    }
}

/** Session side: runs [work]; a failure is reported, then the process exits so the entry instance returns. */
internal fun runInSession(test: Instrumentation, statusFile: String, work: () -> Unit) {
    try {
        work()
    } catch (failure: Throwable) {
        writeSessionStatus(test, statusFile, "FAIL: " + failure.javaClass.simpleName + ": " + failure.message)
        val writer = java.io.StringWriter()
        failure.printStackTrace(java.io.PrintWriter(writer))
        test.sendStatus(1, Bundle().apply {
            putString("session_checks", "FAIL: " + failure.javaClass.simpleName)
            putString("failure", writer.toString())
            putInt("pid", android.os.Process.myPid())
        })
        SystemClock.sleep(1000)
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

internal fun concatBytes(vararg parts: ByteArray): ByteArray {
    var total = 0
    for (part in parts) total += part.size
    val merged = ByteArray(total)
    var offset = 0
    for (part in parts) {
        System.arraycopy(part, 0, merged, offset, part.size)
        offset += part.size
    }
    return merged
}

internal fun decodeTestHex(text: String): ByteArray =
    ByteArray(text.length / 2) { index ->
        val offset = index * 2
        val hi = Character.digit(text[offset], 16)
        val lo = Character.digit(text[offset + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex at $offset" }
        ((hi shl 4) or lo).toByte()
    }

internal class KeycardPageSession(private val rawActivity: Any, val platform: ResetTestPlatform) {
    operator fun component1() = rawActivity as MainActivity
    operator fun component2() = platform
}

/**
 * Session side: waits for the session activity, replaces its NFC platform with the scripted stub and
 * waits for the page the entry instance's handoff opens.
 */
internal fun openKeycardPage(test: Instrumentation, expected: org.oms.signer.session.HostPage): KeycardPageSession {
    val activity = awaitSessionActivity()
    val platform = isolateCardUiNfc(test, activity)
    // A cold session process may take longer than the generic UI timeout to reach its first page.
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var page = activity.session.state.value.page
    while (SystemClock.elapsedRealtime() < deadline) {
        page = activity.session.state.value.page
        if (page == expected) return KeycardPageSession(activity, platform)
        SystemClock.sleep(200)
    }
    error("session did not open $expected: page=$page")
}


/** Session side: publishes the summary without ending; the suite's own last click must end the session. */
internal fun publishKeycardSuite(test: Instrumentation, statusFile: String, ready: String, summary: String) {
    writeSessionStatus(test, statusFile, summary)
    test.sendStatus(1, Bundle().apply {
        putString("session_checks", summary)
        putInt("pid", android.os.Process.myPid())
        putString("ready", ready)
    })
}

/**
 * Session side: publishes the summary, then leaves through the product's own end-session button so the
 * process exits the way a user ends it. A surviving process is a failure, not a pass.
 */
internal fun finishKeycardSuite(test: Instrumentation, activity: MainActivity, statusFile: String,
    ready: String, summary: String) {
    publishKeycardSuite(test, statusFile, ready, summary)
    val ui = UiActions(test)
    test.runOnMainSync { activity.session.requestEnd() }
    ui.await { activity.session.state.value.endConfirmation }
    ui.click(org.oms.signer.session.sessionExitCopy(activity.session.state.value).confirmLabel)
    SystemClock.sleep(15000)
    error("$ready session process survived shutdown")
}

internal const val TEST_CARD_PUBKEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

internal fun deriveCardProfileFromWords(
    test: android.app.Instrumentation,
    wordsAsset: String?,
    network: AppNetwork,
    accountIndex: UInt = 0u,
): org.oms.signer.session.WalletEnrollmentResult {
    return org.oms.signer.session.WalletEnrollmentResult(
        deriveFixtureAccount(test, wordsAsset, network, accountIndex),
        org.oms.signer.session.WalletSignerBinding(TEST_CARD_PUBKEY_HEX, CardModel.SATOCHIP_V0_16),
    )
}

internal fun deriveFixtureAccount(
    test: android.app.Instrumentation,
    wordsAsset: String?,
    network: AppNetwork,
    accountIndex: UInt = 0u,
): org.oms.signer.bindings.PublicWalletAccount {
    val entry = org.oms.signer.bindings.CardInitBackupEntry()
    return try {
        entry.beginWords(12u)
        if (wordsAsset == null) {
            for (index in 0 until 11) entry.pushWord(0u)
            entry.pushWord(3u)
        } else {
            val words = java.io.DataInputStream(test.context.assets.open(wordsAsset))
            try {
                repeat(12) { entry.pushWord(words.readUnsignedShort().toUShort()) }
            } finally {
                words.close()
            }
        }
        entry.finishWords()
        val material = entry.chooseEmptyPassphrase(network, accountIndex)
        val initAccount = try {
            material.account()
        } finally {
            material.close()
        }
        val fingerprint = StringBuilder()
        for (byte in initAccount.masterFingerprint) fingerprint.append(java.lang.String.format("%02X", byte))
        org.oms.signer.bindings.PublicWalletAccount(
            initAccount.network,
            org.oms.signer.bindings.AccountType.P2WPKH,
            initAccount.path,
            fingerprint.toString(),
            initAccount.accountXpub,
            null,
        )
    } finally {
        entry.close()
    }
}

/** Session side: waits for PROFILE_CARD to open on PSBT_SCAN and enters the wallet page. */
internal fun openCardProfileWallet(test: android.app.Instrumentation): MainActivity {
    val activity = awaitSessionActivity()
    isolateCardUiNfc(test, activity)
    val host = activity.session
    val deadline = SystemClock.elapsedRealtime() + 60_000
    var state = host.state.value
    while (SystemClock.elapsedRealtime() < deadline) {
        state = host.state.value
        if (!state.busy && state.page == org.oms.signer.session.HostPage.PSBT_SCAN && state.wallet != null) break
        SystemClock.sleep(200)
    }
    check(!state.busy && state.page == org.oms.signer.session.HostPage.PSBT_SCAN && state.wallet != null) {
        "session did not open card profile: page=${state.page} error=${state.error}"
    }
    test.runOnMainSync {
        val field = host.javaClass.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val mutable = field.get(host) as kotlinx.coroutines.flow.MutableStateFlow<org.oms.signer.session.HostState>
        mutable.value = mutable.value.copy(savedProfile = false)
        host.selectedProfile = null
        host.leaveScanner()
    }
    val walletDeadline = SystemClock.elapsedRealtime() + 15_000
    while (SystemClock.elapsedRealtime() < walletDeadline) {
        if (host.state.value.page == org.oms.signer.session.HostPage.WALLET && !host.state.value.busy) return activity
        SystemClock.sleep(100)
    }
    error("card profile did not return to WALLET: page=${host.state.value.page}")
}
