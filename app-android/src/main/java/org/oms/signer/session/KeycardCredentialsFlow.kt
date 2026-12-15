package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.KeycardCredentialSetup
import org.oms.signer.bindings.KeycardCredentialStatus
import org.oms.signer.bindings.SessionException

internal interface KeycardCredentialPort : AutoCloseable {
    fun confirm(confirmation: ByteArray)
    fun pukLen(): Int
    fun pukDigitAt(index: Int): Int
    fun attempted(): Boolean
    fun write(channel: CardChannel)
    fun verifyStatus(channel: CardChannel): KeycardCredentialStatus
    fun reenterPin(pin: ByteArray) { error("PIN reentry unavailable") }
    fun verifyPin(channel: CardChannel)
    fun cancel()
}

internal class FfiKeycardCredentialPort(pin: ByteArray, trusted: ByteArray) : KeycardCredentialPort {
    private val setup = KeycardCredentialSetup(pin, listOf(trusted))
    override fun confirm(confirmation: ByteArray) = setup.confirm(confirmation)
    override fun pukLen(): Int = setup.pukLen().toInt()
    override fun pukDigitAt(index: Int): Int = setup.pukDigitAt(index.toUInt()).toInt()
    override fun attempted() = setup.attempted()
    override fun write(channel: CardChannel) = CardChannelAdapter(channel).use { setup.write(it) }
    override fun verifyStatus(channel: CardChannel) = CardChannelAdapter(channel).use { setup.verifyStatus(it) }
    override fun reenterPin(pin: ByteArray) = setup.reenterPin(pin)
    override fun verifyPin(channel: CardChannel) = CardChannelAdapter(channel).use { setup.verifyPin(it) }
    override fun cancel() = setup.cancel()
    override fun close() = setup.close()
}

internal interface KeycardCredentialHost {
    fun checkOwner()
    fun available(): Boolean
    fun beginSecretSession()
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
    fun publish(view: KeycardCredentialView)
}

private sealed interface TapOutcome {
    data object Done : TapOutcome
    data class Status(val status: KeycardCredentialStatus) : TapOutcome
}

enum class KeycardCredentialStage { WARNING, PIN, PIN_CONFIRM, PUK, WAIT_WRITE, WAIT_CHECK, REVIEW, VERIFY_PIN, WAIT_VERIFY, VERIFIED, STOPPED }

data class KeycardCredentialView(
    val stage: KeycardCredentialStage = KeycardCredentialStage.WARNING,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val pinRevision: Int = 0,
    val notice: String? = null,
    val pukLength: Int = 0,
    val pukRevision: Int = 0,
    val pukAvailable: Boolean = false,
    val verifyAvailable: Boolean = false,
    val status: KeycardCredentialStatus? = null,
    val pinVerified: Boolean = false,
    val verifyRemaining: Int? = null,
    val verifyBlocked: Boolean = false,
)

/**
 * Sets PIN and PUK once on one card identity read by the manage flow. The PUK lives
 * exclusively in Rust `Zeroizing` memory and is read digit-by-digit for Canvas drawing;
 * the status check uses a new connection and never proves the PIN, and verifying the PIN
 * is a separate user-started, single-send step.
 */
class KeycardCredentialsFlow internal constructor(
    private val trusted: ByteArray,
    private val host: KeycardCredentialHost,
    private val create: (ByteArray, ByteArray) -> KeycardCredentialPort = { pin, key ->
        FfiKeycardCredentialPort(pin, key)
    },
) : SessionSubflow {
    var view = KeycardCredentialView()
        private set
    private var port: KeycardCredentialPort? = null
    private var activeChannel: CardChannel? = null
    private var epoch = 0L
    private var taps = 0L
    private var closed = true
    private var inFlight = false
    private var interrupted = false
    private var recovery = false
    private var verificationMayHaveRun = false

    fun start() {
        host.checkOwner()
        if (!closed) return
        closed = false
        epoch++
        publish(KeycardCredentialView(stage = KeycardCredentialStage.WARNING))
    }

    fun confirmRisk() {
        if (!ready() || view.stage != KeycardCredentialStage.WARNING) return
        host.beginSecretSession()
        publish(view.copy(stage = KeycardCredentialStage.PIN, pinRevision = view.pinRevision + 1, notice = null))
    }

    /** Ownership of [bytes] transfers on entry; Kotlin keeps no PIN bytes after this returns. */
    fun submitPin(bytes: ByteArray): Boolean {
        try {
            host.checkOwner()
            if (!ready()) return false
            when (view.stage) {
                KeycardCredentialStage.PIN -> {
                    if (port != null) return false
                    val created = try {
                        create(bytes, trusted)
                    } catch (failure: Exception) {
                        publish(view.copy(pinRevision = view.pinRevision + 1, notice = credentialError(failure)))
                        return false
                    }
                    port = created
                    publish(view.copy(stage = KeycardCredentialStage.PIN_CONFIRM,
                        pinRevision = view.pinRevision + 1, notice = null))
                }
                KeycardCredentialStage.PIN_CONFIRM -> {
                    val current = port ?: return false
                    try {
                        current.confirm(bytes)
                    } catch (failure: Exception) {
                        current.cancel()
                        current.close()
                        port = null
                        publish(view.copy(stage = KeycardCredentialStage.PIN,
                            pinRevision = view.pinRevision + 1, notice = credentialError(failure)))
                        return false
                    }
                    val pukLength = try {
                        current.pukLen()
                    } catch (failure: Exception) {
                        current.cancel()
                        current.close()
                        port = null
                        stopWith(failure)
                        return false
                    }
                    publish(view.copy(stage = KeycardCredentialStage.PUK,
                        pinRevision = view.pinRevision + 1, pukRevision = view.pukRevision + 1,
                        pukLength = pukLength, pukAvailable = pukLength > 0, notice = null))
                }
                KeycardCredentialStage.VERIFY_PIN -> {
                    val current = port ?: return false
                    try {
                        current.reenterPin(bytes)
                        wait(KeycardCredentialStage.WAIT_VERIFY)
                    } catch (failure: Exception) {
                        publish(view.copy(pinRevision = view.pinRevision + 1, notice = credentialError(failure)))
                    }
                }
                else -> return false
            }
        } finally {
            bytes.fill(0)
        }
        return false
    }

    /** Reads one PUK digit (`0..9`) directly from Rust for drawing; the full PUK never enters JVM heap. */
    fun pukDigit(index: Int): Int {
        if (closed || index < 0) return -1
        val digit = port?.let { runCatching { it.pukDigitAt(index) }.getOrNull() } ?: return -1
        return if (digit in 0..9) digit else -1
    }

    private fun isPukAvailable(): Boolean =
        !closed && (port?.let { runCatching { it.pukLen() > 0 }.getOrDefault(false) } == true)

    fun acknowledgePuk() {
        if (!ready() || view.stage != KeycardCredentialStage.PUK) return
        wait(KeycardCredentialStage.WAIT_WRITE)
    }

    /** Re-arms a read-only or verification tap the user cancelled before presenting the card. */
    fun retryTap() {
        if (!ready() || view.waitingForTap) return
        if (view.stage == KeycardCredentialStage.WAIT_CHECK || view.stage == KeycardCredentialStage.WAIT_VERIFY) {
            wait(view.stage)
        }
    }

    fun startVerification() {
        if (!ready() || view.stage != KeycardCredentialStage.REVIEW || view.pinVerified) return
        val status = view.status ?: return
        if (!status.initialized || !view.verifyAvailable) return
        if (recovery) publish(view.copy(stage = KeycardCredentialStage.VERIFY_PIN,
            pinRevision = view.pinRevision + 1, notice = null))
        else wait(KeycardCredentialStage.WAIT_VERIFY)
    }

    fun returnToReview() {
        if (!ready() || view.stage != KeycardCredentialStage.VERIFIED || view.pinVerified) return
        publish(view.copy(stage = KeycardCredentialStage.REVIEW, notice = null))
    }

    fun onChannel(channel: CardChannel, token: Long) {
        host.checkOwner()
        if (!ready() || !view.waitingForTap || token != view.tapToken) { channel.close(); return }
        val current = port ?: run { channel.close(); return }
        val stage = view.stage
        if (stage != KeycardCredentialStage.WAIT_WRITE &&
            stage != KeycardCredentialStage.WAIT_CHECK &&
            stage != KeycardCredentialStage.WAIT_VERIFY) { channel.close(); return }
        val started = epoch
        activeChannel = channel
        inFlight = true
        publish(view.copy(waitingForTap = false))
        host.run(work = {
            try {
                when (stage) {
                    KeycardCredentialStage.WAIT_CHECK -> TapOutcome.Status(current.verifyStatus(channel))
                    KeycardCredentialStage.WAIT_WRITE -> { current.write(channel); TapOutcome.Done }
                    else -> { current.verifyPin(channel); TapOutcome.Done }
                }
            } finally {
                channel.close()
            }
        }) { result ->
            if (activeChannel === channel) activeChannel = null
            inFlight = false
            if (closed) return@run
            if (interrupted) {
                interrupted = false
                restoreAfterBackground(current)
                return@run
            }
            if (epoch != started) {
                val terminalVerifyCancellation = stage == KeycardCredentialStage.WAIT_VERIFY &&
                    view.stage == KeycardCredentialStage.STOPPED && !view.verifyAvailable
                val terminalWriteCancellation = stage == KeycardCredentialStage.WAIT_WRITE &&
                    view.stage == KeycardCredentialStage.STOPPED && !current.attempted()
                if (terminalVerifyCancellation || terminalWriteCancellation) {
                    discardCredentials(current)
                }
                return@run
            }
            when (stage) {
                KeycardCredentialStage.WAIT_WRITE -> result.onSuccess {
                    publish(view.copy(stage = KeycardCredentialStage.WAIT_CHECK,
                        notice = CardText.get(R.string.card_manage_credentials_sent)))
                    wait(KeycardCredentialStage.WAIT_CHECK)
                }.onFailure { failure ->
                    if (current.attempted()) {
                        publish(view.copy(stage = KeycardCredentialStage.WAIT_CHECK,
                            notice = CardText.get(R.string.card_manage_write_unknown)))
                        wait(KeycardCredentialStage.WAIT_CHECK)
                    } else {
                        stopWith(failure)
                    }
                }
                KeycardCredentialStage.WAIT_CHECK -> result.onSuccess { outcome ->
                    val status = (outcome as? TapOutcome.Status)?.status
                        ?: run { stopWith(IllegalStateException("missing status")); return@onSuccess }
                    if (status.initialized) {
                        val credentialsAvailable = isPukAvailable()
                        publish(view.copy(stage = KeycardCredentialStage.REVIEW, status = status,
                            pukAvailable = credentialsAvailable,
                            verifyAvailable = credentialsAvailable || (recovery && !verificationMayHaveRun && status.pinTries > 0u),
                            notice = if (verificationMayHaveRun) CardText.get(R.string.card_manage_verification_unknown) else null))
                    } else {
                        stopWithNotice(CardText.get(R.string.card_manage_no_pin), status)
                    }
                }.onFailure {
                    publish(view.copy(stage = KeycardCredentialStage.WAIT_CHECK,
                        notice = CardText.get(R.string.card_manage_verification_incomplete)))
                }
                KeycardCredentialStage.WAIT_VERIFY -> result.onSuccess {
                    discardCredentials(current)
                    publish(view.copy(stage = KeycardCredentialStage.VERIFIED, pinVerified = true,
                        pukAvailable = false, verifyAvailable = false,
                        verifyRemaining = null, verifyBlocked = false, notice = null))
                }.onFailure { failure ->
                    when (failure) {
                        is SessionException.CardWrongPin -> {
                            discardCredentials(current)
                            publish(view.copy(stage = KeycardCredentialStage.VERIFIED,
                                pinVerified = false, pukAvailable = false, verifyAvailable = false,
                                verifyRemaining = failure.remaining.toInt(), notice = null))
                        }
                        is SessionException.CardPinBlocked -> {
                            discardCredentials(current)
                            publish(view.copy(stage = KeycardCredentialStage.VERIFIED,
                                pinVerified = false, pukAvailable = false, verifyAvailable = false,
                                verifyBlocked = true, notice = null))
                        }
                        is SessionException.InvalidCardIdentity, is SessionException.CardUninitialized -> {
                            if (recovery) {
                                stopWithNotice(CardText.get(R.string.card_manage_unavailable))
                                return@onFailure
                            }
                            val credentialsAvailable = isPukAvailable()
                            publish(view.copy(stage = KeycardCredentialStage.WAIT_VERIFY,
                                pukAvailable = credentialsAvailable, verifyAvailable = credentialsAvailable,
                                notice = CardText.get(R.string.card_manage_no_pin_sent)))
                        }
                        else -> stopWithNotice(CardText.get(R.string.card_manage_new_pin_not_verified))
                    }
                }
            }
        }
    }

    fun onTapCancelled() {
        host.checkOwner()
        if (closed || !(view.waitingForTap || inFlight)) return
        val wasInFlight = inFlight
        epoch++
        activeChannel?.close()
        val current = port
        val writing = view.stage == KeycardCredentialStage.WAIT_WRITE
        if (writing) {
            current?.cancel()
            if (current?.attempted() == true) {
                publish(view.copy(stage = KeycardCredentialStage.WAIT_CHECK, waitingForTap = false,
                    pukAvailable = isPukAvailable(), notice = CardText.get(R.string.card_manage_write_check_credentials)))
                wait(KeycardCredentialStage.WAIT_CHECK)
            } else {
                if (!wasInFlight) discardCredentials(current)
                publish(view.copy(stage = KeycardCredentialStage.STOPPED, waitingForTap = false,
                    pukAvailable = false, verifyAvailable = false,
                    notice = CardText.get(R.string.card_manage_credentials_not_sent)))
            }
        } else if (view.stage == KeycardCredentialStage.WAIT_VERIFY && wasInFlight) {
            verificationMayHaveRun = true
            current?.cancel()
            publish(view.copy(stage = KeycardCredentialStage.STOPPED, waitingForTap = false,
                pukAvailable = false, verifyAvailable = false,
                notice = CardText.get(R.string.card_manage_verification_cancelled)))
        } else {
            publish(view.copy(waitingForTap = false, notice = CardText.get(R.string.card_manage_tap_cancelled)))
        }
    }

    internal fun hasSecretMaterial(): Boolean = port != null && !recovery

    internal fun clearPendingPinUi() {
        host.checkOwner()
        if (closed || interrupted) return
        val current = port
        if (current != null && recovery && !view.waitingForTap && !inFlight &&
            view.stage == KeycardCredentialStage.WAIT_CHECK) return
        if (inFlight && view.stage == KeycardCredentialStage.WAIT_VERIFY) verificationMayHaveRun = true
        epoch++
        activeChannel?.close()
        activeChannel = null
        taps++
        current?.cancel()
        if (current != null && inFlight) {
            interrupted = true
            publish(view.copy(waitingForTap = false, tapToken = taps, pinRevision = view.pinRevision + 1,
                pukLength = 0, pukAvailable = false, verifyAvailable = false))
        } else {
            restoreAfterBackground(current)
        }
    }

    private fun restoreAfterBackground(current: KeycardCredentialPort?) {
        val attempted = current?.attempted() == true
        recovery = attempted
        if (current != null && !attempted) discardCredentials(current)
        val next = if (attempted) KeycardCredentialStage.WAIT_CHECK
            else if (current != null) KeycardCredentialStage.PIN else view.stage
        publish(view.copy(stage = next, waitingForTap = false, tapToken = taps,
            pinRevision = view.pinRevision + 1, pukLength = 0, pukAvailable = false,
            verifyAvailable = false, notice = if (attempted) CardText.get(R.string.card_manage_retap_original) else view.notice))
    }

    /** Caller revokes immediately and disposes after the worker drains. */
    internal fun close(): KeycardCredentialPort? {
        host.checkOwner()
        closed = true
        epoch++
        activeChannel?.close()
        activeChannel = null
        port?.cancel()
        return port.also { port = null }
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier = when {
        currentPage == HostPage.KEYCARD_CREDENTIALS -> LifecycleTier.TIER_B_CARD_PIN
        else -> LifecycleTier.TIER_C_PUBLIC
    }

    override fun onTierBBackground(currentPage: HostPage) {
        if (currentPage == HostPage.KEYCARD_CREDENTIALS) clearPendingPinUi()
    }

    override fun detachForTeardown(): SubflowTeardown? =
        close()?.let { handle -> simpleSubflowTeardown({ handle.cancel() }, { handle.close() }) }

    private fun wait(stage: KeycardCredentialStage) {
        taps++
        publish(view.copy(stage = stage, waitingForTap = true, tapToken = taps,
            pukAvailable = isPukAvailable(), notice = view.notice))
    }

    private fun stopWith(failure: Throwable) {
        stopWithNotice(credentialError(failure))
    }

    private fun stopWithNotice(notice: String, status: KeycardCredentialStatus? = view.status) {
        discardCredentials()
        publish(view.copy(stage = KeycardCredentialStage.STOPPED, waitingForTap = false,
            pukAvailable = false, verifyAvailable = false, status = status, notice = notice))
    }

    private fun discardCredentials(current: KeycardCredentialPort? = port) {
        if (current == null) return
        current.cancel()
        current.close()
        if (port === current) port = null
    }

    private fun ready(): Boolean { host.checkOwner(); return !closed && !inFlight && host.available() }
    private fun publish(next: KeycardCredentialView) { view = next; host.publish(next) }
}

internal fun credentialError(failure: Throwable): String = when (failure) {
    is SessionException.InvalidCardIdentity -> CardText.get(R.string.card_manage_different_card)
    is SessionException.CardAlreadyInitialized -> CardText.get(R.string.card_manage_configured)
    is SessionException.CardUninitialized -> CardText.get(R.string.card_manage_missing_credentials)
    is SessionException.CardWrongPin -> CardText.quantity(R.plurals.card_manage_wrong_pin, failure.remaining.toInt(), failure.remaining)
    is SessionException.CardPinBlocked -> CardText.get(R.string.card_manage_locked_with_puk)
    is SessionException.InvalidPin -> CardText.get(R.string.card_manage_pin_format)
    is SessionException.PinMismatch -> CardText.get(R.string.card_manage_pin_mismatch)
    is SessionException.CardChannelFailed -> CardText.get(R.string.card_manage_tap_interrupted)
    is SessionException.CardAppletUnavailable -> CardText.get(R.string.card_manage_keycard_not_found)
    is SessionException.CardUnsupportedVersion -> CardText.get(R.string.card_manage_applet)
    is SessionException.CardSecurityFailure -> CardText.get(R.string.card_manage_insecure_channel)
    else -> CardText.get(R.string.card_manage_incomplete)
}
