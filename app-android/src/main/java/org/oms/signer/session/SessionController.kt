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
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AddressResult
import org.oms.signer.bindings.AddressChain
import org.oms.signer.input.WordPrefix
import org.oms.signer.input.SecretPassphrase
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardIdentityBootstrap
import org.oms.signer.bindings.CardTapAuthorization
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.TrustedCardIdentity
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.bindings.Transaction
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.SignSnapshot
import org.oms.signer.bindings.SignState
import org.oms.signer.bindings.TransactionObserver
import org.oms.signer.bindings.PendingCardPin

// These are navigation states; Rust remains the authority for seed and wallet validity.
enum class HostPage { GUIDE, CAMERA_CHECK, HOME, CARD_IDENTITY, CARD_BOOTSTRAP, CARD_IDENTITY_MATCH, CARD_REAUTHORIZE, CARD_AUTHORIZED, CARD_FINGERPRINT, IMPORT, SEED_SCAN, PSBT_SCAN, REVIEW, ADDRESS_DETAIL, REJECTED, SIGNING, INTERRUPTED, SIGNED_QR, ACCOUNT_QR, ADDRESS, ADDRESS_SCAN, WORDS, PASSPHRASE_CHOICE, PASSPHRASE, FINGERPRINT, SEED_ERROR, ACCOUNT, WALLET, ENDED }
enum class HostError { INVALID_WORD, INVALID_CHECKSUM, INVALID_PASSPHRASE, INVALID_CODEPOINT, INVALID_ACCOUNT, INVALID_CARD_IDENTITY, CARD_AUTHORIZATION, SESSION_ENDED, INTERNAL }
data class RejectionView(val code: String, val reason: String)
private data class PendingCardSigning(
    val sessionId: ULong,
    val transactionId: ULong,
    val resume: Boolean,
    val returnPage: HostPage,
)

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
    val targetWords: Int = 12,
    val prefixLength: Int = 0,
    val inputRevision: Long = 0,
    val passphraseLength: Int = 0,
    val unicodeDigits: Int = 0,
    val passphraseUsed: Boolean = false,
    val receiveAddress: String? = null,
    val accountExport: AccountExportView? = null,
    val addressChain: AddressChain = AddressChain.RECEIVE,
    val addressIndex: UInt = 0u,
    val selectedAddress: String? = null,
    val addressResult: AddressResult? = null,
    val addressError: String? = null,
    val cardIdentityReference: String? = null,
    val cardIdentityResult: String? = null,
    val cardAuthentikey: String? = null,
    val cardFingerprintPreview: String? = null,
    val cardTargetNetwork: AppNetwork? = null,
    val cardTargetAccount: UInt? = null,
    val cardMode: Boolean = false,
    val cardMessage: String? = null,
    val cardWaitingForTap: Boolean = false,
    val cardPinRevision: Int = 0,
    val cardAttemptToken: Long = 0,
    val scanRevision: Long = 0,
    val scanError: String? = null,
    val scanPercent: Int = 0,
    val scanCameraRunning: Boolean = false,
    val receivedPsbtBytes: Int = 0,
    val review: ReviewSnapshot? = null,
    val rejection: RejectionView? = null,
    val reviewConfirmed: Boolean = false,
    val detailAddress: String? = null,
    val signProgress: SignProgress? = null,
    val signReason: String? = null,
    val signedPsbt: ByteArray? = null,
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
    private val cameraDrains=mutableListOf<java.util.concurrent.CompletableFuture<Unit>>()
    @Volatile private var transaction: Transaction? = null
    private var entry: SeedEntry? = null
    @Volatile private var wallet: WalletSession? = null
    private var fingerprint: ByteArray? = null // Public identifier, never seed material.
    private var nativeSessionStarted = false
    private var backgroundAt: Long? = null
    private var expiryJob: Job? = null
    private var generation = 0L
    private var closing = false
    private var prefix: WordPrefix? = null
    private var typedPassphrase: SecretPassphrase? = null
    private var pendingCardPin: PendingCardPin? = null // Opaque Rust owner; no PIN bytes are retained here.
    private val cardAttemptGate = CardAttemptGate()
    private var cardIdentity: TrustedCardIdentity? = null
    private var cardTapAuthorization: CardTapAuthorization? = null
    private var pendingCardAccount: Pair<AppNetwork, UInt>? = null
    private var pendingCardSigning: PendingCardSigning? = null
    private var cardReturnPage: HostPage? = null
    private var unicodeScalar = 0
    private var unicodeLength = 0

    fun beginImport() {
        checkOwner()
        if (!available() || state.value.wallet != null) return
        clearInputBuffers()
        fingerprint = null
        nativeSessionStarted = true
        submit(work = {
            entry?.endImport()
            entry?.close()
            entry = SeedEntry()
        }) { update { it.copy(page = HostPage.IMPORT, wordCount = 0, fingerprint = null, prefixLength = 0, inputRevision = it.inputRevision + 1, passphraseLength = 0, unicodeDigits = 0, passphraseUsed = false, error = null) } }
    }

    /** Only a completion handle is retained; camera/lifecycle owners stay in the UI. */
    fun trackCameraDrain(drain:java.util.concurrent.CompletableFuture<Unit>):Boolean {
        checkOwner()
        if(closing)return false
        cameraDrains.removeAll {it.isDone}
        cameraDrains.add(drain);return true
    }
    fun showSeedScanner() {
        checkOwner()
        if (available() && state.value.page == HostPage.IMPORT) update { it.copy(page=HostPage.SEED_SCAN,scanError=null,scanRevision=it.scanRevision+1) }
    }
    fun showPsbtScanner() {
        checkOwner()
        if (available() && state.value.page == HostPage.WALLET) {
            update { it.copy(page=HostPage.PSBT_SCAN,scanError=null,scanPercent=0,receivedPsbtBytes=0,scanRevision=it.scanRevision+1) }
        }
    }
    fun restartScanner() {
        checkOwner()
        if (available() && state.value.page in listOf(HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN)) {
            update { it.copy(scanError=null,scanPercent=0,scanRevision=it.scanRevision+1) }
        }
    }
    fun leaveScanner() {
        checkOwner()
        if (!available()) return
        val page=when(state.value.page) {
            HostPage.SEED_SCAN -> HostPage.IMPORT
            HostPage.PSBT_SCAN -> HostPage.WALLET
            HostPage.ADDRESS_SCAN -> HostPage.ADDRESS
            else -> return
        }
        update { it.copy(page=page,scanError=null,scanPercent=0,receivedPsbtBytes=0,scanRevision=it.scanRevision+1) }
    }
    fun scanCameraRunning(running:Boolean) {
        checkOwner()
        if (!closing)update {it.copy(scanCameraRunning=running)}
    }
    fun scanFailed(message:String) {
        checkOwner()
        if (available())update { it.copy(scanError=message) }
    }
    fun acceptScannedSeed(candidate:SeedEntry) {
        checkOwner()
        if (!available() || state.value.page!=HostPage.SEED_SCAN) {
            try { candidate.endImport() } finally {candidate.close()};return
        }
        try {entry?.endImport()} finally {entry?.close()}
        entry=candidate
        update { it.copy(page=HostPage.PASSPHRASE_CHOICE,wordCount=0,scanError=null,passphraseUsed=false) }
    }
    fun publicScanResult(result:org.oms.signer.camera.PublicScanResult) {
        checkOwner()
        if (!available()) return
        if(state.value.page==HostPage.ADDRESS_SCAN) {
            when(result) {
                is org.oms.signer.camera.PublicScanResult.Address -> verifyScannedAddress(result.text)
                is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
                else -> Unit
            }
            return
        }
        if(state.value.page!=HostPage.PSBT_SCAN)return
        when(result) {
            is org.oms.signer.camera.PublicScanResult.Progress -> update { it.copy(scanPercent=result.percent) }
            is org.oms.signer.camera.PublicScanResult.Psbt -> {
                importTransaction(result.bytes)
            }
            is org.oms.signer.camera.PublicScanResult.Error -> scanFailed(result.message)
            else -> Unit
        }
    }

    private fun importTransaction(bytes: ByteArray) {
        // The only transaction parser and policy authority is Rust Flow::import.
        submit(work = {
            transaction?.close()
            val current = requireNotNull(wallet).importTransaction(bytes)
            transaction = current
            try { Pair(current.review(), null) }
            catch (failure: SessionException.ReviewRejected) {
                Pair<ReviewSnapshot?, RejectionView?>(null, RejectionView(failure.code, failure.reason))
            }
        }) { result -> update { it.copy(page=if(result.first!=null) HostPage.REVIEW else HostPage.REJECTED,
            review=result.first,rejection=result.second,reviewConfirmed=false,detailAddress=null,signProgress=null,signReason=null,signedPsbt=null,scanError=null,
            scanRevision=it.scanRevision+1,receivedPsbtBytes=bytes.size) } }
    }
    fun confirmReview(sessionId: ULong, transactionId: ULong) {
        checkOwner()
        val shown=state.value.review ?: return
        if(!available() || state.value.page!=HostPage.REVIEW ||
            shown.sessionId!=sessionId || shown.transactionId!=transactionId)return
        val visibleGeneration=state.value.visibilityGeneration
        submit(work={requireNotNull(transaction).review()}) { current ->
            if(state.value.foreground && state.value.visibilityGeneration==visibleGeneration &&
                current.sessionId==shown.sessionId && current.transactionId==shown.transactionId)update {it.copy(reviewConfirmed=true)}
        }
    }
    fun showTransactionAddress(address: String) {
        checkOwner()
        val review=state.value.review ?: return
        if(!available() || state.value.page!=HostPage.REVIEW)return
        val permitted=review.payments.any { (it.destination as? org.oms.signer.bindings.PaymentDestination.Address)?.address==address } ||
            review.change.any {it.address==address}
        if(permitted)update {it.copy(page=HostPage.ADDRESS_DETAIL,detailAddress=address)}
    }
    fun returnToReview() {
        checkOwner()
        if(available() && state.value.page==HostPage.ADDRESS_DETAIL)update {it.copy(page=HostPage.REVIEW,detailAddress=null)}
    }
    fun discardTransaction() {
        checkOwner()
        if(!available() || state.value.page !in listOf(HostPage.REVIEW,HostPage.ADDRESS_DETAIL,HostPage.REJECTED,HostPage.SIGNED_QR))return
        submit(work={
            val old=transaction;transaction=null
            try { old?.discardReview() } finally {old?.close()}
        }) {update {it.copy(page=HostPage.WALLET,review=null,rejection=null,reviewConfirmed=false,detailAddress=null,receivedPsbtBytes=0,signProgress=null,signReason=null,signedPsbt=null)}}
    }

    fun startSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId,transactionId,false)
    fun resumeSigning(sessionId: ULong, transactionId: ULong) = signTransaction(sessionId,transactionId,true)
    private fun signTransaction(sessionId: ULong, transactionId: ULong, resume: Boolean) {
        checkOwner()
        val shown=state.value.review ?: return
        if(!available() || shown.sessionId!=sessionId || shown.transactionId!=transactionId ||
            state.value.page!=(if(resume)HostPage.INTERRUPTED else HostPage.REVIEW) ||
            (!resume && !state.value.reviewConfirmed))return
        val current=transaction ?: return
        if (state.value.cardMode) {
            beginCardSigning(shown, resume)
            return
        }
        val started=generation
        val observer=transactionObserver(shown, started)
        update {it.copy(page=HostPage.SIGNING,signProgress=null,signReason=null,signedPsbt=null)}
        submit(work={
            runTransactionSigning(current, transactionId, resume, observer)
        }) { result -> applyTransactionSigningResult(result) }
    }

    private fun beginCardSigning(review: ReviewSnapshot, resume: Boolean) {
        val currentWallet = wallet ?: return
        val returnPage = if (resume) HostPage.INTERRUPTED else HostPage.REVIEW
        val request = PendingCardSigning(
            review.sessionId,
            review.transactionId,
            resume,
            returnPage,
        )
        pendingCardSigning = request
        cardReturnPage = returnPage
        val token = cardAttemptGate.begin()
        submit(work = { currentWallet.closeCardAuthorization() }) {
            if (pendingCardSigning != request) return@submit
            update { it.copy(
                page = HostPage.CARD_REAUTHORIZE,
                cardIdentityReference = it.cardAuthentikey,
                cardTargetNetwork = null,
                cardTargetAccount = null,
                cardWaitingForTap = false,
                cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1,
                cardMessage = if (resume) {
                    "交易已中断。请重新贴卡并输入 PIN；确认新授权后只会继续签未完成的输入。"
                } else {
                    "交易审核已确认。请重新贴卡并输入 PIN 以签名。"
                },
                reviewConfirmed = false,
                signReason = null,
                signedPsbt = null,
            ) }
        }
    }

    private fun transactionObserver(review: ReviewSnapshot, started: Long) = object : TransactionObserver {
        override fun onProgress(progress: SignProgress) {
            scope.launch {
                val active = state.value.review
                if (!closing && generation == started && state.value.page == HostPage.SIGNING &&
                    active?.sessionId == review.sessionId && active.transactionId == review.transactionId &&
                    progress.sessionId == review.sessionId && progress.transactionId == review.transactionId) {
                    update { it.copy(signProgress = progress) }
                }
            }
        }
    }

    private fun runTransactionSigning(
        current: Transaction,
        transactionId: ULong,
        resume: Boolean,
        observer: TransactionObserver,
    ): Pair<SignSnapshot, ByteArray?> {
        var failure: Exception? = null
        try {
            if (resume) current.resume(transactionId, observer) else current.sign(transactionId, observer)
        } catch (caught: Exception) {
            failure = caught
        }
        val status = current.status()
        if (failure != null && status.state !in setOf(SignState.EXPORT, SignState.INTERRUPTED, SignState.REJECTED)) {
            throw failure
        }
        val signed = if (status.state == SignState.EXPORT) current.signedPsbt() else null
        return status to signed
    }

    private fun applyTransactionSigningResult(result: Pair<SignSnapshot, ByteArray?>) {
        val (status, signedPsbt) = result
        when (status.state) {
            SignState.EXPORT -> update { it.copy(
                page = HostPage.SIGNED_QR,
                signProgress = status.progress,
                signedPsbt = signedPsbt,
                cardMessage = null,
            ) }
            SignState.INTERRUPTED -> update { it.copy(
                page = HostPage.INTERRUPTED,
                signProgress = status.progress,
                signReason = status.reason,
                reviewConfirmed = false,
                cardMessage = null,
            ) }
            SignState.REJECTED -> update { it.copy(
                page = HostPage.REJECTED,
                review = null,
                reviewConfirmed = false,
                rejection = RejectionView("signing_rejected", status.reason ?: "签名未通过 core 核验"),
            ) }
            else -> endSession()
        }
    }
    fun finishTransaction() {
        checkOwner()
        if(state.value.page==HostPage.SIGNED_QR)discardTransaction()
    }

    fun showWordEntry() = navigate(HostPage.WORDS, HostPage.IMPORT)
    fun showPassphraseEntry() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE_CHOICE) return
        typedPassphrase?.close()
        typedPassphrase = SecretPassphrase()
        resetUnicode()
        update { it.copy(page = HostPage.PASSPHRASE, passphraseLength = 0, unicodeDigits = 0) }
    }
    fun startWords(total: Int, words: List<String>) {
        checkOwner()
        require(total == 12 || total == 24)
        if (!available() || state.value.page != HostPage.IMPORT) return
        prefix?.close()
        prefix = WordPrefix(words)
        update { it.copy(page = HostPage.WORDS, targetWords = total, prefixLength = 0, inputRevision = it.inputRevision + 1) }
    }
    fun canTypeLetter(letter: Char): Boolean = prefix?.canAppend(letter) == true
    fun matchesWord(publicWord: String): Boolean = prefix?.matches(publicWord) == true
    fun typeLetter(letter: Char) {
        checkOwner()
        if (available() && state.value.page == HostPage.WORDS && prefix?.appendLetter(letter) == true) {
            update { it.copy(prefixLength = requireNotNull(prefix).length, inputRevision = it.inputRevision + 1) }
        }
    }
    fun deletePrefix() {
        checkOwner()
        if (available() && state.value.page == HostPage.WORDS) {
            prefix?.deleteLast()
            update { it.copy(prefixLength = prefix?.length ?: 0, inputRevision = it.inputRevision + 1) }
        }
    }
    fun selectWord(index: Int, revision: Long = state.value.inputRevision) {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS) return
        // A delayed view callback cannot select a word for a newer prefix.
        if (revision != state.value.inputRevision) return
        if (index !in 0..2047 || prefix?.matchesIndex(index) != true) {
            update { it.copy(error = HostError.INVALID_WORD) }
            return
        }
        prefix?.clear()
        update { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
        val total = state.value.targetWords
        submit(work = {
            val entry = requireEntry()
            try {
                entry.pushWord(index.toUShort())
                val count = entry.wordCount().toInt()
                if (count == total) entry.finishWords()
                Pair<Int, HostError?>(count, null)
            } catch (failure: SessionException) {
                if (failure !is SessionException.InvalidChecksum && failure !is SessionException.InvalidWordCount) throw failure
                entry.clearWords()
                Pair(0, HostError.INVALID_CHECKSUM)
            }
        }) { result ->
            if (result.second != null || result.first == total) { prefix?.close(); prefix = null }
            update { it.copy(wordCount = result.first, error = result.second,
                page = if (result.second != null) HostPage.SEED_ERROR else if (result.first == total) HostPage.PASSPHRASE_CHOICE else HostPage.WORDS) }
        }
    }
    fun resetWords() {
        checkOwner()
        if (!available() || state.value.page != HostPage.WORDS) return
        prefix?.clear()
        submit(work = { requireEntry().clearWords() }) { update { it.copy(wordCount = 0, prefixLength = 0, inputRevision = it.inputRevision + 1) } }
    }
    fun typeScalar(point: Int) {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE) return
        val input = requireNotNull(typedPassphrase)
        if (input.appendScalar(point)) update { it.copy(passphraseLength = input.characterCount) }
        else update { it.copy(error = HostError.INVALID_CODEPOINT) }
    }
    fun deleteScalar() {
        checkOwner()
        if (available() && state.value.page == HostPage.PASSPHRASE) {
            typedPassphrase?.deleteLast()
            update { it.copy(passphraseLength = typedPassphrase?.characterCount ?: 0) }
        }
    }
    fun typeUnicodeDigit(digit: Int) {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || digit !in 0..15 || unicodeLength == 6) return
        unicodeScalar = (unicodeScalar shl 4) or digit
        unicodeLength++
        update { it.copy(unicodeDigits = unicodeLength) }
    }
    fun deleteUnicodeDigit() {
        checkOwner()
        if (available() && unicodeLength > 0) {
            unicodeScalar = unicodeScalar ushr 4
            unicodeLength--
            update { it.copy(unicodeDigits = unicodeLength) }
        }
    }
    fun commitUnicode() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || unicodeLength == 0) return
        typeScalar(unicodeScalar)
        resetUnicode()
        update { it.copy(unicodeDigits = 0) }
    }
    fun clearPassphrase() {
        checkOwner()
        if (!available()) return
        typedPassphrase?.clear()
        resetUnicode()
        update { it.copy(passphraseLength = 0, unicodeDigits = 0) }
    }
    fun backToPassphraseChoice() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE) return
        typedPassphrase?.close(); typedPassphrase = null
        resetUnicode()
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE, passphraseLength = 0, unicodeDigits = 0) }
    }
    fun submitTypedPassphrase() {
        checkOwner()
        if (!available() || state.value.page != HostPage.PASSPHRASE || state.value.passphraseLength == 0 || unicodeLength != 0) return
        val bytes = requireNotNull(typedPassphrase).takeBytes()
        update { it.copy(passphraseLength = 0) }
        choosePassphrase(bytes)
    }
    private fun resetUnicode() { unicodeScalar = 0; unicodeLength = 0 }
    private fun clearInputBuffers() {
        prefix?.close(); prefix = null
        typedPassphrase?.close(); typedPassphrase = null
        clearCardIdentityFlow()
        resetUnicode()
    }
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

    fun popWord() {
        checkOwner()
        if (!available()) return
        prefix?.clear()
        update { it.copy(prefixLength = 0, inputRevision = it.inputRevision + 1) }
        submit(work = {
            requireEntry().popWord()
            requireEntry().wordCount().toInt()
        }) { count -> update { it.copy(wordCount = count) } }
    }

    fun finishWords() = submit(work = { requireEntry().finishWords() }) {
        update { it.copy(page = HostPage.PASSPHRASE_CHOICE) }
    }

    /** Ownership transfers on entry, including rejection/busy/closing paths. */
    fun choosePassphrase(bytes: ByteArray) = submit(cleanup = { bytes.fill(0) }, work = {
        requireEntry().choosePassphraseClearing(bytes)
    }) { publicFingerprint ->
        clearInputBuffers()
        fingerprint = publicFingerprint
        val text = publicFingerprint.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        update { it.copy(page = HostPage.FINGERPRINT, fingerprint = text, passphraseUsed = bytes.isNotEmpty(), passphraseLength = 0, unicodeDigits = 0) }
    }

    fun confirmFingerprint() = submit(work = {
        wallet = requireEntry().confirm(requireNotNull(fingerprint), AppNetwork.SIGNET, 0u)
        entry?.close()
        entry = null
        Pair(requireNotNull(wallet).snapshot(), requireNotNull(wallet).address(AddressChain.RECEIVE, 0u))
    }) { result -> update { it.copy(page = HostPage.ACCOUNT, wallet = result.first, receiveAddress = result.second, wordCount = 0, cardMode = false, cardAuthentikey = null) } }

    fun changeAccount(network: AppNetwork, account: UInt) {
        checkOwner()
        if (account >= 0x80000000u) {
            update { it.copy(error = HostError.INVALID_ACCOUNT) }
            return
        }
        val current = state.value.wallet
        if (state.value.cardMode && current != null) {
            if (current.network == network && current.account == account) {
                update { it.copy(page = HostPage.WALLET, editingAccount = false, error = null) }
                return
            }
            if (!available() || state.value.page != HostPage.ACCOUNT) return
            pendingCardAccount = network to account
            cardReturnPage = HostPage.ACCOUNT
            val currentWallet = wallet ?: return
            submit(work = {
                transaction?.close()
                transaction = null
                currentWallet.closeCardAuthorization()
            }) {
                val token = cardAttemptGate.begin()
                cardIdentity = null
                update { it.copy(
                    page = HostPage.CARD_REAUTHORIZE,
                    cardIdentityReference = state.value.cardAuthentikey,
                    cardIdentityResult = null,
                    cardTargetNetwork = network,
                    cardTargetAccount = account,
                    cardMessage = null,
                    cardWaitingForTap = false,
                    cardAttemptToken = token,
                    cardPinRevision = it.cardPinRevision + 1,
                    editingAccount = false,
                    review = null,
                    rejection = null,
                    reviewConfirmed = false,
                    detailAddress = null,
                    signProgress = null,
                    signReason = null,
                    signedPsbt = null,
                    accountExport = null,
                    selectedAddress = null,
                    addressResult = null,
                    addressError = null,
                    scanError = null,
                    scanRevision = it.scanRevision + 1,
                ) }
            }
            return
        }
        submit(work = {
            transaction?.close(); transaction=null
            requireNotNull(wallet).changeAccount(network, account)
            Pair(requireNotNull(wallet).snapshot(), requireNotNull(wallet).address(AddressChain.RECEIVE, 0u))
        }) { result -> update { it.copy(page = HostPage.WALLET, wallet = result.first, receiveAddress = result.second, editingAccount = false,review=null,rejection=null,reviewConfirmed=false,detailAddress=null,signProgress=null,signReason=null,signedPsbt=null,accountExport=null,selectedAddress=null,addressResult=null,addressError=null,scanError=null,scanRevision=it.scanRevision+1) } }
    }

    /** Reads a candidate wallet fingerprint from the already identity-verified tap. */
    fun previewCardWallet() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_AUTHORIZED || state.value.cardMode) return
        val authorization = cardTapAuthorization ?: return
        val token = cardAttemptGate.begin()
        submitCardFlow(token, work = {
            authorization.readMasterFingerprint(AppNetwork.SIGNET, 0u)
        }) { bytes ->
            val preview = try {
                check(bytes.size == 4) { "card fingerprint must contain four bytes" }
                fingerprintHex(bytes)
            } finally {
                bytes.fill(0)
            }
            update { it.copy(page = HostPage.CARD_FINGERPRINT,
                cardFingerprintPreview = preview,
                cardTargetNetwork = AppNetwork.SIGNET,
                cardTargetAccount = 0u,
                cardMessage = null) }
        }
    }

    /** Core establishes the wallet only after the user confirms the previewed fingerprint. */
    fun confirmCardWalletFingerprint() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_FINGERPRINT || state.value.cardMode) return
        val authorization = cardTapAuthorization ?: return
        val preview = state.value.cardFingerprintPreview?.let(::parseFingerprintHex) ?: return
        val network = state.value.cardTargetNetwork ?: AppNetwork.SIGNET
        val account = state.value.cardTargetAccount ?: 0u
        val identityText = state.value.cardAuthentikey
        val token = cardAttemptGate.begin()
        cardTapAuthorization = null
        submitCardFlow(token, cleanup = { preview.fill(0); authorization.close() },
            discard = { rejected -> rejected.first.endSession(); rejected.first.close() }, work = {
                val created = WalletSession.newCardFromAuthorization(authorization, preview, network, account)
                try {
                    Triple(created, created.snapshot(), created.address(AddressChain.RECEIVE, 0u))
                } catch (failure: Exception) {
                    created.endSession()
                    created.close()
                    throw failure
                }
            }) { result ->
            wallet = result.first
            cardIdentity = null
            fingerprint = preview.copyOf()
            val displayedFingerprint = state.value.cardFingerprintPreview
            update { it.copy(page = HostPage.ACCOUNT,
                wallet = result.second,
                receiveAddress = result.third,
                fingerprint = displayedFingerprint,
                cardMode = true,
                cardAuthentikey = identityText,
                cardIdentityReference = null,
                cardIdentityResult = null,
                cardFingerprintPreview = null,
                cardTargetNetwork = null,
                cardTargetAccount = null,
                cardMessage = null,
                cardWaitingForTap = false,
                wordCount = 0) }
        }
    }

    fun retryCardWalletAuthorization() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_FINGERPRINT || state.value.cardMode) return
        cardTapAuthorization?.close()
        cardTapAuthorization = null
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_REAUTHORIZE,
            cardTargetNetwork = AppNetwork.SIGNET,
            cardTargetAccount = 0u,
            cardWaitingForTap = false,
            cardAttemptToken = token,
            cardPinRevision = it.cardPinRevision + 1,
            cardMessage = "账户读取未完成；请重新贴卡并输入 PIN。") }
    }

    fun showAccountQr() {
        checkOwner()
        if(state.value.page!=HostPage.WALLET)return
        submit(work={requireNotNull(wallet).exportAccount()}) {data ->
            update {it.copy(page=HostPage.ACCOUNT_QR,accountExport=data)}
        }
    }
    fun returnToWallet() {
        checkOwner()
        if(available() && state.value.page in listOf(HostPage.ACCOUNT_QR,HostPage.ADDRESS,HostPage.ADDRESS_SCAN)) {
            update {it.copy(page=HostPage.WALLET,accountExport=null,selectedAddress=null,addressResult=null,addressError=null,scanError=null,scanRevision=it.scanRevision+1)}
        }
    }
    fun showAddress() {
        checkOwner()
        if(state.value.page!=HostPage.WALLET)return
        submit(work={requireNotNull(wallet).address(AddressChain.RECEIVE,0u)}) {address ->
            update {it.copy(page=HostPage.ADDRESS,addressChain=AddressChain.RECEIVE,addressIndex=0u,selectedAddress=address,addressResult=null,addressError=null)}
        }
    }
    fun selectAddress(chain:AddressChain,index:UInt) {
        checkOwner()
        if(state.value.page!=HostPage.ADDRESS || !available())return
        update {it.copy(selectedAddress=null,addressResult=null,addressError=null)}
        submit(work={
            try {Pair(requireNotNull(wallet).address(chain,index),false)}
            catch(failure:SessionException) {
                if(failure !is SessionException.InvalidAccount)throw failure
                Pair<String?,Boolean>(null,true)
            }
        }) {result ->
            if(result.second)update {it.copy(addressError="地址索引超出范围，请使用小于 2147483648 的索引")}
            else update {it.copy(addressChain=chain,addressIndex=index,selectedAddress=result.first)}
        }
    }
    fun showAddressScanner() {
        checkOwner()
        if(available() && state.value.page==HostPage.ADDRESS && state.value.selectedAddress!=null) {
            update {it.copy(page=HostPage.ADDRESS_SCAN,addressResult=null,addressError=null,scanError=null,scanRevision=it.scanRevision+1)}
        }
    }
    private fun verifyScannedAddress(text:String) {
        val chain=state.value.addressChain;val index=state.value.addressIndex
        update {it.copy(page=HostPage.ADDRESS,addressResult=null,addressError=null)}
        submit(work={
            try { Pair(requireNotNull(wallet).verifyAddress(chain,index,text),false) }
            catch(failure:SessionException) {
                if(failure !is SessionException.InvalidAddress)throw failure
                Pair<AddressResult?,Boolean>(null,true)
            }
        }) {result ->update {it.copy(addressResult=result.first,addressError=if(result.second) "不是有效的比特币地址或 bitcoin: URI" else null)}}
    }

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

    fun showCardIdentity() {
        checkOwner()
        if (!available() || state.value.page != HostPage.HOME || state.value.wallet != null) return
        clearCardIdentityFlow()
        nativeSessionStarted = true
        val token = cardAttemptGate.begin()
        update { it.copy(page = HostPage.CARD_IDENTITY, cardIdentityReference = null,
            cardIdentityResult = null, cardMessage = null, cardWaitingForTap = false,
            cardAttemptToken = token, cardPinRevision = it.cardPinRevision + 1) }
    }

    /** Stores only an opaque, Rust-validated public identity reference for this session. */
    fun startCardIdentity(referenceHex: String, bootstrapFirst: Boolean) {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_IDENTITY) return
        val reference = parseAuthentikeyHex(referenceHex)
        if (reference == null) {
            update { it.copy(cardMessage = "请输入完整的 66 位十六进制压缩 Authentikey。") }
            return
        }
        val token = cardAttemptGate.begin()
        nativeSessionStarted = true
        submitCardFlow(token, cleanup = { reference.fill(0) }, work = {
            val trusted = TrustedCardIdentity.fromReference(reference)
            val key = trusted.authentikey()
            try { trusted to authentikeyHex(key) } finally { key.fill(0) }
        }) { prepared ->
            cardIdentity = prepared.first
            cardTapAuthorization?.close()
            cardTapAuthorization = null
            update { it.copy(
                page = if (bootstrapFirst) HostPage.CARD_BOOTSTRAP else HostPage.CARD_REAUTHORIZE,
                cardIdentityReference = prepared.second,
                cardAuthentikey = prepared.second,
                cardIdentityResult = null,
                cardFingerprintPreview = null,
                cardTargetNetwork = null,
                cardTargetAccount = null,
                cardMode = false,
                cardMessage = null,
                cardWaitingForTap = false,
                cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1,
            ) }
        }
    }

    /** The first-use and known-identity paths share the PIN buffer, then use separate FFI calls. */
    fun submitCardPin(bytes: ByteArray): Boolean {
        try {
            checkOwner()
            val identityReady = if (state.value.cardMode) {
                (pendingCardAccount != null || pendingCardSigning != null) &&
                    state.value.cardAuthentikey != null
            } else cardIdentity != null
            if (!available() || state.value.page !in cardTapPages || !identityReady) return false
            clearPendingCardPin()
            pendingCardPin = pendingCardPinClearing(bytes)
            val token = cardAttemptGate.begin()
            update { it.copy(cardWaitingForTap = true, cardMessage = null,
                cardAttemptToken = token) }
            return true
        } finally {
            bytes.fill(0)
        }
    }

    fun bootstrapCardIdentity(channel: CardChannel, attemptToken: Long) {
        checkOwner()
        if (state.value.page != HostPage.CARD_BOOTSTRAP || !state.value.cardWaitingForTap ||
            !cardAttemptGate.accepts(attemptToken)) {
            channel.close()
            return
        }
        val pin = takePendingCardPin()
        val reference = cardIdentity
        if (pin == null || reference == null) {
            pin?.cancel()
            channel.close()
            cancelCardTapAttempt()
            return
        }
        submitCardFlow(attemptToken, cleanup = { pin.cancel() }, work = {
            val bootstrap = CardIdentityBootstrap(CardChannelAdapter(channel), pin)
            val cardKey = bootstrap.authentikey()
            try {
                val confirmed = bootstrap.confirmReference(reference)
                confirmed to authentikeyHex(cardKey)
            } finally {
                cardKey.fill(0)
            }
        }) { match ->
            cardIdentity = match.first
            update { it.copy(page = HostPage.CARD_IDENTITY_MATCH,
                cardIdentityResult = match.second, cardWaitingForTap = false,
                cardMessage = null, cardPinRevision = it.cardPinRevision + 1) }
        }
    }

    fun confirmCardIdentityMatch() {
        checkOwner()
        if (!available() || state.value.page != HostPage.CARD_IDENTITY_MATCH || cardIdentity == null) return
        update { it.copy(page = HostPage.CARD_REAUTHORIZE, cardWaitingForTap = false,
            cardPinRevision = it.cardPinRevision + 1, cardMessage = null) }
    }

    fun authorizeCardIdentity(channel: CardChannel, attemptToken: Long) {
        checkOwner()
        if (state.value.page != HostPage.CARD_REAUTHORIZE || !state.value.cardWaitingForTap ||
            !cardAttemptGate.accepts(attemptToken)) {
            channel.close()
            return
        }
        val pin = takePendingCardPin()
        val target = pendingCardAccount
        val currentWallet = wallet
        if (state.value.cardMode && target != null && currentWallet != null) {
            if (pin == null) {
                channel.close()
                cancelCardTapAttempt()
                return
            }
            submitCardFlow(attemptToken, cleanup = { pin.cancel() }, work = {
                currentWallet.installCardAuthorization(CardChannelAdapter(channel), pin)
                currentWallet.changeAccount(target.first, target.second)
                Triple(currentWallet.snapshot(), currentWallet.address(AddressChain.RECEIVE, 0u), target)
            }) { result ->
                transaction?.close()
                transaction = null
                pendingCardAccount = null
                cardReturnPage = null
                update { it.copy(page = HostPage.WALLET,
                    wallet = result.first,
                    receiveAddress = result.second,
                    fingerprint = result.first.fingerprint.joinToString("") { byte -> "%02x".format(java.util.Locale.ROOT, byte.toInt() and 255) },
                    cardIdentityReference = null,
                    cardIdentityResult = null,
                    cardTargetNetwork = null,
                    cardTargetAccount = null,
                    cardMessage = null,
                    cardWaitingForTap = false,
                    editingAccount = false,
                    review = null,
                    rejection = null,
                    reviewConfirmed = false,
                    detailAddress = null,
                    signProgress = null,
                    signReason = null,
                    signedPsbt = null,
                    accountExport = null,
                    selectedAddress = null,
                    addressResult = null,
                    addressError = null,
                    scanError = null,
                    scanRevision = it.scanRevision + 1) }
            }
            return
        }
        val signing = pendingCardSigning
        val review = state.value.review
        val currentTransaction = transaction
        if (state.value.cardMode && signing != null && currentWallet != null) {
            if (pin == null || currentTransaction == null || review == null ||
                review.sessionId != signing.sessionId || review.transactionId != signing.transactionId) {
                pin?.cancel()
                channel.close()
                cancelCardTapAttempt()
                return
            }
            val started = generation
            val observer = transactionObserver(review, started)
            update { it.copy(page = HostPage.SIGNING, cardWaitingForTap = false,
                signProgress = null, signReason = null, signedPsbt = null, error = null) }
            submitCardFlow(
                attemptToken,
                cleanup = { pin.cancel() },
                discard = { currentWallet.closeCardAuthorization() },
                onFailure = { _ ->
                    val status = runCatching { currentTransaction.status() }.getOrNull()
                    if (status?.state == SignState.REJECTED) {
                        pendingCardSigning = null
                        cardReturnPage = null
                        update { it.copy(page = HostPage.REJECTED, review = null,
                            reviewConfirmed = false,
                            rejection = RejectionView("signing_rejected",
                                status.reason ?: "签名未通过 core 核验")) }
                    } else {
                        update { it.copy(page = HostPage.CARD_REAUTHORIZE,
                            cardWaitingForTap = false,
                            cardMessage = "本次授权或签名未完成。请核对卡片后重新输入 PIN。") }
                    }
                },
                work = {
                    try {
                        currentWallet.installCardAuthorization(CardChannelAdapter(channel), pin)
                        runTransactionSigning(currentTransaction, signing.transactionId,
                            signing.resume, observer)
                    } finally {
                        currentWallet.closeCardAuthorization()
                    }
                },
            ) { result ->
                pendingCardSigning = null
                cardReturnPage = null
                applyTransactionSigningResult(result)
            }
            return
        }
        val identity = cardIdentity
        if (pin == null || identity == null) {
            pin?.cancel()
            channel.close()
            cancelCardTapAttempt()
            return
        }
        submitCardFlow(attemptToken, cleanup = { pin.cancel() }, discard = { it.close() }, work = {
            identity.authorize(CardChannelAdapter(channel), pin)
        }) { authorization ->
            cardTapAuthorization?.close()
            cardTapAuthorization = authorization
            update { it.copy(page = HostPage.CARD_AUTHORIZED, cardWaitingForTap = false,
                cardMessage = null, cardPinRevision = it.cardPinRevision + 1) }
        }
    }

    fun cancelCardIdentityFlow() {
        checkOwner()
        if (state.value.page !in cardPages) return
        clearCardIdentityFlow()
        val cardWalletActive = state.value.cardMode && wallet != null
        val cardSignCancelled = pendingCardSigning != null
        if (cardWalletActive) wallet?.closeCardAuthorization()
        val returnPage = if (cardWalletActive) cardReturnPage ?: HostPage.WALLET else HostPage.HOME
        pendingCardAccount = null
        pendingCardSigning = null
        cardReturnPage = null
        if (!cardWalletActive) nativeSessionStarted = false
        update { it.copy(page = returnPage, cardIdentityReference = null,
            cardIdentityResult = null, cardMessage = null, cardWaitingForTap = false,
            cardFingerprintPreview = null,
            cardTargetNetwork = null,
            cardTargetAccount = null,
            cardAuthentikey = if (cardWalletActive) it.cardAuthentikey else null,
            reviewConfirmed = if (cardSignCancelled) false else it.reviewConfirmed,
            cardAttemptToken = cardAttemptGate.invalidate(), cardPinRevision = it.cardPinRevision + 1,
            error = null, busy = false) }
    }

    /** NFC stop/error callbacks invalidate the current tap and force fresh PIN entry. */
    fun onCardAttemptCancelled() {
        checkOwner()
        clearPendingCardPin()
        if (state.value.page in cardPages && state.value.cardWaitingForTap) {
            val token = cardAttemptGate.invalidate()
            update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
                cardPinRevision = it.cardPinRevision + 1) }
        }
    }

    private fun cancelCardTapAttempt() {
        val token = cardAttemptGate.invalidate()
        clearPendingCardPin()
        update { it.copy(cardWaitingForTap = false, cardAttemptToken = token,
            cardPinRevision = it.cardPinRevision + 1) }
    }

    private fun clearCardIdentityFlow() {
        cardAttemptGate.invalidate()
        cardTapAuthorization?.close()
        cardTapAuthorization = null
        cardIdentity = null
        clearPendingCardPin()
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

    /** Transfers PIN bytes to a one-use Rust handle before starting the NFC wait. */
    fun stagePendingCardPin(bytes: ByteArray): Boolean {
        try {
            checkOwner()
            if (!available()) return false
            clearPendingCardPin()
            pendingCardPin = pendingCardPinClearing(bytes)
            return true
        } finally {
            bytes.fill(0)
        }
    }

    /** Detaches the handle for exactly one WalletSession authorization call. */
    fun takePendingCardPin(): PendingCardPin? {
        checkOwner()
        if (!available()) {
            clearPendingCardPin()
            return null
        }
        return pendingCardPin.also { pendingCardPin = null }
    }

    fun cancelPendingCardPin() {
        checkOwner()
        clearPendingCardPin()
    }

    private fun clearPendingCardPin() {
        pendingCardPin?.cancel()
        pendingCardPin = null
    }

    fun pauseDisplay() {
        checkOwner()
        clearPendingCardPin()
        if (state.value.page in cardPages) {
            clearCardIdentityFlow()
            val cardWalletActive = state.value.cardMode && wallet != null
            val cardSignCancelled = pendingCardSigning != null
            if (cardWalletActive) wallet?.closeCardAuthorization()
            val returnPage = if (cardWalletActive) cardReturnPage ?: HostPage.WALLET else HostPage.HOME
            pendingCardAccount = null
            pendingCardSigning = null
            cardReturnPage = null
            if (!cardWalletActive) nativeSessionStarted = false
            update { it.copy(page = returnPage, cardIdentityReference = null,
                cardIdentityResult = null, cardMessage = null, cardWaitingForTap = false,
                cardFingerprintPreview = null,
                cardTargetNetwork = null,
                cardTargetAccount = null,
                cardAuthentikey = if (cardWalletActive) it.cardAuthentikey else null,
                reviewConfirmed = if (cardSignCancelled) false else it.reviewConfirmed,
                cardAttemptToken = cardAttemptGate.invalidate(),
                cardPinRevision = it.cardPinRevision + 1, busy = false) }
        }
        if (!closing && state.value.foreground) {
            update { it.copy(foreground = false, visibilityGeneration = it.visibilityGeneration + 1,scanCameraRunning=false,scanPercent=0,scanRevision=it.scanRevision+1) }
        }
    }

    fun background() {
        checkOwner()
        if (closing) return
        clearPendingCardPin()
        pauseDisplay()
        update {it.copy(reviewConfirmed=false)}
        if(state.value.page==HostPage.SIGNING || state.value.page==HostPage.INTERRUPTED) {
            endSession();return
        }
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
        pendingCardAccount = null
        pendingCardSigning = null
        cardReturnPage = null
        clearInputBuffers()
        generation++
        backgroundAt = null
        expiryJob?.cancel()
        expiryJob = null
        fingerprint = null
        update { HostState(HostPage.ENDED, busy = true, foreground = it.foreground, timedOut = timedOut) }
        // Revoke independently of the serialized worker, then drain it before destroying handles.
        val drains=cameraDrains.toList()
        cameraDrains.clear()
        val revoke = scope.launch(Dispatchers.Default) { wallet?.endSession() }
        scope.launch {
            try {
                revoke.join()
                operations.withLock {
                    withContext(Dispatchers.Default) {
                        for(drain in drains)drain.get()
                        try {
                            wallet?.endSession()
                        } finally {
                            try {
                                transaction?.close()
                                transaction = null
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
    private fun <T> submitCardFlow(
        token: Long,
        cleanup: () -> Unit = {},
        discard: (T) -> Unit = {},
        onFailure: (Exception) -> Unit = {},
        work: () -> T,
        success: (T) -> Unit,
    ) {
        try { checkOwner() } catch (failure: Exception) { cleanup(); throw failure }
        if (!available() || !cardAttemptGate.accepts(token)) { cleanup(); return }
        val started = generation
        update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                val result = operations.withLock { withContext(Dispatchers.Default) { work() } }
                if (!closing && generation == started && cardAttemptGate.accepts(token)) success(result)
                else discard(result)
            } catch (failure: Exception) {
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    onFailure(failure)
                    update { it.copy(error = errorFor(failure), cardWaitingForTap = false,
                        cardPinRevision = it.cardPinRevision + 1) }
                }
            } finally {
                cleanup()
                if (!closing && generation == started && cardAttemptGate.accepts(token)) {
                    update { it.copy(busy = false) }
                }
            }
        }
    }
    private fun errorFor(failure: Exception): HostError = when (failure) {
        is SessionException.WordOutOfRange, is SessionException.TooManyWords -> HostError.INVALID_WORD
        is SessionException.InvalidWordCount, is SessionException.InvalidChecksum -> HostError.INVALID_CHECKSUM
        is SessionException.InvalidPassphrase -> HostError.INVALID_PASSPHRASE
        is SessionException.InvalidAccount -> HostError.INVALID_ACCOUNT
        is SessionException.InvalidCardIdentity -> HostError.INVALID_CARD_IDENTITY
        is SessionException.CardAuthorizationFailed -> HostError.CARD_AUTHORIZATION
        is SessionException.SessionEnded -> HostError.SESSION_ENDED
        else -> HostError.INTERNAL
    }
    companion object {
        const val BACKGROUND_LIMIT_MS = 30_000L
        private val cardPages = setOf(
            HostPage.CARD_IDENTITY, HostPage.CARD_BOOTSTRAP, HostPage.CARD_IDENTITY_MATCH,
            HostPage.CARD_REAUTHORIZE, HostPage.CARD_AUTHORIZED, HostPage.CARD_FINGERPRINT,
        )
        private val cardTapPages = setOf(HostPage.CARD_BOOTSTRAP, HostPage.CARD_REAUTHORIZE)
    }
}
