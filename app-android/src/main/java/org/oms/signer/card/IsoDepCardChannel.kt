package org.oms.signer.card

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelException
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Platform-neutral surface used by the NFC controller and deterministic JVM tests. */
internal interface IsoDepTransport {
    val maxTransceiveLength: Int
    val isConnected: Boolean
    fun connect()
    fun transceive(command: ByteArray): ByteArray
    fun setTimeout(timeoutMs: Int)
    fun close()
}

internal fun interface IsoDepTransportFactory {
    fun open(tag: NfcTagHandle): IsoDepTransport?
}

internal class IsoDepLinkLostException(cause: Throwable? = null) : IOException(cause)
internal class IsoDepTimeoutException(cause: Throwable? = null) : IOException(cause)

/** UniFFI callback implementation. All blocking platform calls run on the injected serial worker. */
internal class IsoDepCardChannel(
    private val transport: IsoDepTransport,
    private val worker: ExecutorService,
    private val onClosed: (IsoDepCardChannel) -> Unit = {},
) : CardChannel {
    private val closed = AtomicBoolean(false)
    private val lastResponse = AtomicReference<ByteArray?>(null)

    @Volatile
    private var timeoutMs = DEFAULT_TIMEOUT_MS

    override fun transmit(apdu: ByteArray): ByteArray {
        wipeLastResponse()
        val command = apdu.copyOf()
        return try {
            requireOpen()
            if (transport.maxTransceiveLength <= 0 || apdu.size > transport.maxTransceiveLength) {
                throw CardChannelException.Transport()
            }
            try {
                val response = invoke { transport.transceive(command) }
                // UniFFI copies the returned ByteArray synchronously before returning to Rust,
                // so the previous response buffer can be wiped on the next transmit or on close().
                lastResponse.getAndSet(response)?.fill(0)
                if (closed.get()) wipeLastResponse()
                response
            } catch (failure: CardChannelException) {
                if (failure !is CardChannelException.NotConnected) close()
                throw failure
            }
        } finally {
            command.fill(0)
            apdu.fill(0)
        }
    }

    override fun isConnected(): Boolean = !closed.get() && runCatching { transport.isConnected }.getOrDefault(false)

    override fun setTimeout(timeoutMs: UInt) {
        requireOpen()
        if (timeoutMs == 0u || timeoutMs > Int.MAX_VALUE.toUInt()) throw CardChannelException.Transport()
        invoke {
            transport.setTimeout(timeoutMs.toInt())
            this.timeoutMs = timeoutMs.toInt()
        }
    }

    override fun close() {
        wipeLastResponse()
        if (closed.compareAndSet(false, true)) {
            // IsoDep.close is deliberately outside the serialized worker so it can interrupt a blocked transceive.
            runCatching { transport.close() }
            runCatching { onClosed(this) }
        }
    }

    private fun wipeLastResponse() {
        lastResponse.getAndSet(null)?.fill(0)
    }

    private fun requireOpen() {
        if (closed.get() || !runCatching { transport.isConnected }.getOrDefault(false)) {
            throw CardChannelException.NotConnected()
        }
    }

    private fun <T> invoke(operation: () -> T): T {
        requireOpen()
        val future = try {
            worker.submit(Callable {
                requireOpen()
                operation()
            })
        } catch (_: RejectedExecutionException) {
            throw if (closed.get()) CardChannelException.NotConnected() else CardChannelException.Transport()
        }
        return try {
            future.get(timeoutMs.toLong() + TIMEOUT_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            close()
            throw CardChannelException.Timeout()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            close()
            throw CardChannelException.Transport()
        } catch (failed: ExecutionException) {
            throw mapFailure(failed.cause ?: failed)
        }
    }

    private fun mapFailure(failure: Throwable): CardChannelException = when (failure) {
        is CardChannelException -> failure
        is IsoDepLinkLostException -> CardChannelException.Disconnected()
        is IsoDepTimeoutException -> CardChannelException.Timeout()
        else -> CardChannelException.Transport()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000
        private const val TIMEOUT_GRACE_MS = 250L
    }
}
