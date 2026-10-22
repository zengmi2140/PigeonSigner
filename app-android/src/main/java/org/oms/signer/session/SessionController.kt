package org.oms.signer.session

import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot

// These are navigation states; Rust remains the authority for seed and wallet validity.
enum class HostPage { GUIDE, CAMERA_CHECK, HOME, IMPORT, WORDS, PASSPHRASE_CHOICE, PASSPHRASE, FINGERPRINT, ACCOUNT, WALLET, ENDED }
enum class HostError { INVALID_WORD, INVALID_CHECKSUM, INVALID_PASSPHRASE, INVALID_ACCOUNT, SESSION_ENDED, INTERNAL }
data class HostState(
    val page: HostPage,
    val busy: Boolean = false,
    val foreground: Boolean = true,
    val visibilityGeneration: Long = 0,
    val wordCount: Int = 0,
    val fingerprint: String? = null,
    val wallet: WalletSnapshot? = null,
    val error: HostError? = null,
    val timedOut: Boolean = false,
    val endConfirmation: Boolean = false,
    val editingAccount: Boolean = false,
)

/** Main-thread owner. No SavedStateHandle, Activity reference or persistent wallet state. */
class SessionController(
    guideComplete: Boolean,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val exitProcess: () -> Unit = { Process.killProcess(Process.myPid()) },
) : ViewModel() {
    private val ownerThread = Thread.currentThread()
    // Kept alive through native cleanup; ViewModel clearing must not cancel an in-flight JNI return.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(HostState(if (guideComplete) HostPage.HOME else HostPage.GUIDE))
    val state = mutableState.asStateFlow()
    private var entry: SeedEntry? = null
    @Volatile private var wallet: WalletSession? = null
    private var fingerprint: ByteArray? = null // Public identifier, never seed material.
    private var nativeSessionStarted = false
    private var backgroundAt: Long? = null
    private var expiryJob: Job? = null
    private var generation = 0L
    private var closing = false

    fun beginImport() {
        checkOwner()
        if (!available() || state.value.wallet != null) return
        fingerprint = null
        nativeSessionStarted = true
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) { update { it.copy(page = HostPage.IMPORT, wordCount = 0, fingerprint = null) } }
    }

    fun showWordEntry() = navigate(HostPage.WORDS, HostPage.IMPORT)
    fun showPassphraseEntry() = navigate(HostPage.PASSPHRASE, HostPage.PASSPHRASE_CHOICE)
    fun showCameraCheck() = navigate(HostPage.CAMERA_CHECK, HostPage.GUIDE)
    fun completeGuide() = navigate(HostPage.HOME, HostPage.CAMERA_CHECK)
    fun showGuide() = navigate(HostPage.GUIDE, HostPage.CAMERA_CHECK)
    fun cancelEmptyImport() {
        checkOwner()
        if (state.value.page != HostPage.IMPORT || state.value.wordCount != 0) return
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = null
        }) {
            nativeSessionStarted = false
            update { it.copy(page = HostPage.HOME) }
        }
    }

    fun pushWord(index: UShort) = submit(work = {
        requireEntry().pushWord(index)
        requireEntry().wordCount().toInt()
    }) { count -> update { it.copy(wordCount = count) } }

    fun popWord() = submit(work = {
        requireEntry().popWord()
        requireEntry().wordCount().toInt()
    }) { count -> update { it.copy(wordCount = count) } }

    fun finishWords() = submit(work = { requireEntry().finishWords() }) {
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE) }
    }

    /** Ownership transfers on entry, including rejection/busy/closing paths. */
    fun choosePassphrase(bytes: ByteArray) = submit(cleanup = { bytes.fill(0) }, work = {
        requireEntry().choosePassphraseClearing(bytes)
    }) { publicFingerprint ->
        fingerprint = publicFingerprint
        val text = publicFingerprint.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        update { it.copy(page = HostPage.FINGERPRINT, fingerprint = text) }
    }

    fun confirmFingerprint() = submit(work = {
        wallet = requireEntry().confirm(requireNotNull(fingerprint), AppNetwork.SIGNET, 0u)
        entry?.close()
        entry = null
        requireNotNull(wallet).snapshot()
    }) { snapshot -> update { it.copy(page = HostPage.ACCOUNT, wallet = snapshot, wordCount = 0) } }

    fun changeAccount(network: AppNetwork, account: UInt) = submit(work = {
        requireNotNull(wallet).changeAccount(network, account)
        requireNotNull(wallet).snapshot()
    }) { snapshot -> update { it.copy(page = HostPage.WALLET, wallet = snapshot, editingAccount = false) } }

    fun showAccountSettings() {
        checkOwner()
        if (available() && state.value.page == HostPage.WALLET) update { it.copy(page = HostPage.ACCOUNT, editingAccount = true) }
    }
    fun keepAccount() {
        checkOwner()
        if (available() && state.value.page == HostPage.ACCOUNT && state.value.editingAccount) {
            update { it.copy(page = HostPage.WALLET, editingAccount = false) }
        }
    }
    fun dismissError() { checkOwner(); update { it.copy(error = null) } }
    fun requestEnd() {
        checkOwner()
        if (closing || !nativeSessionStarted) return
        update { it.copy(endConfirmation = true) }
    }
    fun keepSession() {
        checkOwner()
        if (!closing) update { it.copy(endConfirmation = false) }
    }

    fun pauseDisplay() {
        checkOwner()
        if (!closing && state.value.foreground) {
            update { it.copy(foreground = false, visibilityGeneration = it.visibilityGeneration + 1) }
        }
    }

    fun background() {
        checkOwner()
        if (closing) return
        pauseDisplay()
        if (nativeSessionStarted && backgroundAt == null) {
            val started = clock()
            backgroundAt = started
            expiryJob = scope.launch {
                delay(BACKGROUND_LIMIT_MS)
                if (!closing && backgroundAt == started && expired()) endSession(timedOut = true)
            }
        }
    }

    fun foreground() {
        checkOwner()
        if (closing) return
        if (expired()) {
            endSession(timedOut = true)
            return
        }
        backgroundAt = null
        expiryJob?.cancel()
        expiryJob = null
        update { it.copy(foreground = true) }
    }

    fun endSession(timedOut: Boolean = false) {
        checkOwner()
        if (closing) return
        closing = true
        generation++
        backgroundAt = null
        expiryJob?.cancel()
        expiryJob = null
        fingerprint = null
        update { HostState(HostPage.ENDED, busy = true, foreground = it.foreground, timedOut = timedOut) }
        // Revoke independently of the serialized worker, then drain it before destroying handles.
        val revoke = scope.launch(Dispatchers.Default) { wallet?.endSession() }
        scope.launch {
            try {
                revoke.join()
                operations.withLock {
                    withContext(Dispatchers.Default) {
                        try {
                            wallet?.endSession()
                        } finally {
                            try {
                                wallet?.close()
                                wallet = null
                            } finally {
                                try { entry?.endImport() } finally {
                                    entry?.close()
                                    entry = null
                                }
                            }
                        }
                    }
                }
            } finally {
                update { it.copy(busy = false) }
                try { exitProcess() } finally { scope.cancel() }
            }
        }
    }

    override fun onCleared() { endSession() }

    private fun expired(): Boolean = backgroundAt?.let {
        val elapsed = clock() - it
        elapsed < 0 || elapsed >= BACKGROUND_LIMIT_MS
    } ?: false
    private fun checkOwner() = check(Thread.currentThread() === ownerThread) { "Session actions require the owner thread" }
    private fun requireEntry() = requireNotNull(entry) { "No active seed entry" }
    private fun available() = !closing && state.value.foreground && !state.value.busy
    private fun update(change: (HostState) -> HostState) { mutableState.value = change(mutableState.value) }
    private fun navigate(page: HostPage, from: HostPage) {
        checkOwner()
        if (available() && state.value.page == from) update { it.copy(page = page) }
    }
    private fun <T> submit(cleanup: () -> Unit = {}, work: () -> T, success: (T) -> Unit) {
        try { checkOwner() } catch (failure: Exception) { cleanup(); throw failure }
        if (!available()) { cleanup(); return }
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                val result = operations.withLock { withContext(Dispatchers.Default) { work() } }
                if (!closing && generation == started) success(result)
            } catch (failure: Exception) {
                if (!closing && generation == started) update { it.copy(error = errorFor(failure)) }
            } finally {
                cleanup()
                if (!closing && generation == started) update { it.copy(busy = false) }
            }
        }
    }
    private fun errorFor(failure: Exception): HostError = when (failure) {
        is SessionException.WordOutOfRange, is SessionException.TooManyWords -> HostError.INVALID_WORD
        is SessionException.InvalidWordCount, is SessionException.InvalidChecksum -> HostError.INVALID_CHECKSUM
        is SessionException.InvalidPassphrase -> HostError.INVALID_PASSPHRASE
        is SessionException.InvalidAccount -> HostError.INVALID_ACCOUNT
        is SessionException.SessionEnded -> HostError.SESSION_ENDED
        else -> HostError.INTERNAL
    }
    companion object { const val BACKGROUND_LIMIT_MS = 30_000L }
}
