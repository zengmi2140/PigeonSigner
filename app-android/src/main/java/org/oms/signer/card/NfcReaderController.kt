package org.oms.signer.card

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.oms.signer.bindings.CardChannel
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

internal enum class NfcAvailability { NO_HARDWARE, DISABLED, ENABLED }

internal enum class NfcReaderStatus {
    IDLE,
    UNAVAILABLE,
    NFC_DISABLED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    UNSUPPORTED_TAG,
    CONNECTION_FAILED,
}

internal data class NfcReaderState(
    val availability: NfcAvailability,
    val status: NfcReaderStatus,
    val generation: Long,
)

internal interface NfcTagHandle {
    val identifier: ByteArray get() = byteArrayOf()
}

internal interface NfcReaderPlatform {
    fun availability(): NfcAvailability
    fun enableReaderMode(onTag: (NfcTagHandle) -> Unit)
    fun disableReaderMode()
    fun waitForRemoval(tag: NfcTagHandle, onRemoved: () -> Unit): Boolean = false
}

/** Activity-scoped owner. It deliberately never stores an Activity in the session ViewModel. */
internal class NfcReaderController(
    private val platform: NfcReaderPlatform,
    private val transportFactory: IsoDepTransportFactory,
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "oms-iso-dep").apply { isDaemon = true }
    },
    private val mainExecutor: Executor = AndroidMainExecutor,
) {
    private val mutableState = MutableStateFlow(
        NfcReaderState(platform.availability(), NfcReaderStatus.IDLE, 0),
    )
    val state = mutableState.asStateFlow()

    @Volatile private var requested = false
    @Volatile private var foreground = false
    @Volatile private var destroyed = false
    @Volatile private var generation = 0L
    private var readerEnabled = false
    private var connecting = false
    private var activeChannel: IsoDepCardChannel? = null
    private var heldChannel: IsoDepCardChannel? = null
    private var activeTag: NfcTagHandle? = null
    private var heldTag: NfcTagHandle? = null
    private var onConnected: ((CardChannel, NfcTagHandle) -> Unit)? = null
    private var removalOnClose: ((Boolean) -> Unit)? = null
    private var waitingRemoval = false
    private var removalGeneration = 0L
    private var onPinAttemptCancelled: () -> Unit = {}
    private val pendingLock = Any()
    private var pendingTransport: CloseOnceIsoDepTransport? = null

    fun onForeground() {
        if (destroyed) return
        foreground = true
        refreshAndEnable()
    }

    fun setOnPinAttemptCancelled(callback: () -> Unit) {
        onPinAttemptCancelled = callback
    }

    /** Backgrounding is terminal for this tap attempt; returning requires a fresh user action. */
    fun onBackground() {
        foreground = false
        stop()
        releaseHeldChannel()
    }

    /** Called when the system NFC adapter changes state; the platform drops reader mode and tag links when NFC turns off. */
    fun onAvailabilityChanged() {
        if (destroyed) return
        if (currentAvailability() == NfcAvailability.ENABLED) {
            refreshAndEnable()
        } else {
            val resetActive = removalOnClose != null || waitingRemoval
            stop()
            releaseHeldChannel()
            if (resetActive) onPinAttemptCancelled()
        }
    }

    fun start(onChannel: (CardChannel) -> Unit) {
        startWithTag({ channel, _ -> onChannel(channel) }, null)
    }

    /** Reset taps retain discovery until Android reports that the tag has left the field. */
    fun startReset(onChannel: (CardChannel, ByteArray) -> Unit, onRemoved: (Boolean) -> Unit) {
        startWithTag({ channel, tag -> onChannel(channel, tag.identifier.copyOf()) }, onRemoved)
    }

    private fun startWithTag(onChannel: (CardChannel, NfcTagHandle) -> Unit, onRemoved: ((Boolean) -> Unit)?) {
        if (destroyed || requested) return
        requested = true
        // A previous tap may still hold reader mode; restarting discovery lets a card that stayed in place be found again.
        releaseHeldChannel()
        onConnected = onChannel
        removalOnClose = onRemoved
        refreshAndEnable()
    }

    /** Ends the tap wait. A channel already transferred to Rust keeps reader mode alive until Rust closes it. */
    fun stop() {
        val wasRequested = requested
        requested = false
        connecting = false
        generation += 1
        onConnected = null
        if (heldChannel == null && !waitingRemoval) disableReaderMode()
        val channel = activeChannel
        activeChannel = null
        activeTag = null
        channel?.close()
        val pending = synchronized(pendingLock) {
            pendingTransport.also { pendingTransport = null }
        }
        pending?.close()
        if (wasRequested) onPinAttemptCancelled()
        val previous = mutableState.value.status
        // Keep a tap failure visible after the wait is torn down; the next start() replaces it.
        val status = if (previous in failureStatuses) previous else NfcReaderStatus.IDLE
        mutableState.value = NfcReaderState(currentAvailability(), status, generation)
    }

    /** Transfers a connected tap to Rust authorization without closing its transport. */
    fun transferChannel(channel: CardChannel): Boolean {
        if (destroyed || activeChannel !== channel) return false
        heldChannel = activeChannel
        heldTag = activeTag
        activeChannel = null
        activeTag = null
        requested = false
        connecting = false
        generation += 1
        onConnected = null
        // Reader mode stays enabled: disabling it restarts discovery and Android deactivates the tag in use.
        mutableState.value = NfcReaderState(currentAvailability(), NfcReaderStatus.IDLE, generation)
        return true
    }

    fun destroy() {
        if (destroyed) return
        stop()
        releaseHeldChannel()
        destroyed = true
        worker.shutdownNow()
    }

    private fun releaseHeldChannel() {
        removalGeneration++
        waitingRemoval = false
        removalOnClose = null
        heldTag = null
        val held = heldChannel
        heldChannel = null
        held?.close()
        disableReaderMode()
    }

    private fun onChannelClosed(channel: IsoDepCardChannel) {
        if (heldChannel !== channel) return
        heldChannel = null
        val tag = heldTag
        heldTag = null
        val callback = removalOnClose
        removalOnClose = null
        if (callback != null && tag != null && foreground && !destroyed) {
            waitingRemoval = true
            val token = ++removalGeneration
            val accepted = runCatching {
                platform.waitForRemoval(tag) {
                    mainExecutor.execute {
                        if (waitingRemoval && token == removalGeneration && foreground && !destroyed) {
                            waitingRemoval = false
                            removalGeneration++
                            if (!requested && !connecting) disableReaderMode()
                            callback(true)
                        }
                    }
                }
            }.getOrDefault(false)
            if (!accepted && token == removalGeneration) {
                waitingRemoval = false
                removalGeneration++
                if (!requested && !connecting) disableReaderMode()
                callback(false)
            }
            return
        }
        if (!requested && !connecting) disableReaderMode()
    }

    private fun refreshAndEnable() {
        val availability = currentAvailability()
        if (!requested || !foreground) {
            mutableState.value = NfcReaderState(availability, NfcReaderStatus.IDLE, generation)
            return
        }
        when (availability) {
            NfcAvailability.NO_HARDWARE -> {
                disableReaderMode()
                onPinAttemptCancelled()
                mutableState.value = NfcReaderState(availability, NfcReaderStatus.UNAVAILABLE, generation)
            }
            NfcAvailability.DISABLED -> {
                disableReaderMode()
                onPinAttemptCancelled()
                mutableState.value = NfcReaderState(availability, NfcReaderStatus.NFC_DISABLED, generation)
            }
            NfcAvailability.ENABLED -> enableReaderMode()
        }
    }

    private fun enableReaderMode() {
        if (!requested || !foreground || destroyed || readerEnabled || connecting || activeChannel != null) return
        val token = generation
        try {
            platform.enableReaderMode { tag ->
                mainExecutor.execute { acceptTag(tag, token) }
            }
            readerEnabled = true
            mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.SCANNING, generation)
        } catch (_: RuntimeException) {
            readerEnabled = false
            onPinAttemptCancelled()
            mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTION_FAILED, generation)
        }
    }

    private fun acceptTag(tag: NfcTagHandle, token: Long) {
        if (destroyed || !requested || !foreground || generation != token || !readerEnabled || connecting || activeChannel != null) return
        // Reader mode must stay enabled while connecting: disabling it deactivates this tag before IsoDep.connect().
        connecting = true
        mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTING, generation)
        try {
            worker.execute { connectTag(tag, token) }
        } catch (_: RejectedExecutionException) {
            connecting = false
            onPinAttemptCancelled()
            mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTION_FAILED, generation)
        }
    }

    private fun connectTag(tag: NfcTagHandle, token: Long) {
        val rawTransport = try {
            transportFactory.open(tag)
        } catch (_: Exception) {
            postFailure(token)
            return
        }
        if (rawTransport == null) {
            mainExecutor.execute {
                if (isCurrent(token)) {
                    connecting = false
                    onPinAttemptCancelled()
                    mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.UNSUPPORTED_TAG, generation)
                }
            }
            return
        }
        val transport = CloseOnceIsoDepTransport(rawTransport)
        val accepted = synchronized(pendingLock) {
            if (!isCurrent(token)) false
            else {
                pendingTransport = transport
                true
            }
        }
        if (!accepted) {
            transport.close()
            return
        }
        try {
            transport.connect()
            // Apply the same bound to Android's transceive before exposing the tap.
            transport.setTimeout(IsoDepCardChannel.DEFAULT_TIMEOUT_MS)
            val channel = IsoDepCardChannel(transport, worker) { closed ->
                mainExecutor.execute { onChannelClosed(closed) }
            }
            mainExecutor.execute {
                if (isCurrent(token)) {
                    synchronized(pendingLock) {
                        if (pendingTransport === transport) pendingTransport = null
                    }
                    connecting = false
                    activeChannel = channel
                    activeTag = tag
                    mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTED, generation)
                    try {
                        onConnected?.invoke(channel, tag)
                    } catch (_: RuntimeException) {
                        activeChannel = null
                        channel.close()
                        onPinAttemptCancelled()
                        mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTION_FAILED, generation)
                    }
                } else {
                    channel.close()
                }
            }
        } catch (_: Exception) {
            transport.close()
            synchronized(pendingLock) {
                if (pendingTransport === transport) pendingTransport = null
            }
            postFailure(token)
        }
    }

    private fun postFailure(token: Long) {
        mainExecutor.execute {
            if (isCurrent(token)) {
                connecting = false
                onPinAttemptCancelled()
                mutableState.value = NfcReaderState(NfcAvailability.ENABLED, NfcReaderStatus.CONNECTION_FAILED, generation)
            }
        }
    }

    private fun isCurrent(token: Long): Boolean =
        !destroyed && requested && foreground && generation == token

    private fun currentAvailability(): NfcAvailability =
        runCatching { platform.availability() }.getOrDefault(NfcAvailability.NO_HARDWARE)

    private fun disableReaderMode() {
        if (!readerEnabled) return
        readerEnabled = false
        runCatching { platform.disableReaderMode() }
    }
}

private val failureStatuses = setOf(NfcReaderStatus.UNSUPPORTED_TAG, NfcReaderStatus.CONNECTION_FAILED)

private object AndroidMainExecutor : Executor {
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    override fun execute(command: Runnable) {
        if (Looper.myLooper() == handler.looper) command.run() else handler.post(command)
    }
}

/** Guards against duplicate closes when cancellation races a completed connection. */
private class CloseOnceIsoDepTransport(private val delegate: IsoDepTransport) : IsoDepTransport {
    private val closed = AtomicBoolean(false)
    override val maxTransceiveLength: Int get() = delegate.maxTransceiveLength
    override val isConnected: Boolean get() = !closed.get() && delegate.isConnected
    override fun connect() = delegate.connect()
    override fun transceive(command: ByteArray): ByteArray {
        if (closed.get()) throw IsoDepLinkLostException()
        return delegate.transceive(command)
    }
    override fun setTimeout(timeoutMs: Int) {
        if (closed.get()) throw IsoDepLinkLostException()
        delegate.setTimeout(timeoutMs)
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) runCatching { delegate.close() }
    }
}
