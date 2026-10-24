package org.oms.signer.card

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import java.io.IOException
import java.net.SocketTimeoutException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidNfcReaderPlatform(activity: Activity) : NfcReaderPlatform {
    private val adapter = NfcAdapter.getDefaultAdapter(activity)
    private val activity = WeakReference(activity)

    override fun availability(): NfcAvailability = when {
        adapter == null -> NfcAvailability.NO_HARDWARE
        adapter.isEnabled -> NfcAvailability.ENABLED
        else -> NfcAvailability.DISABLED
    }

    override fun enableReaderMode(onTag: (NfcTagHandle) -> Unit) {
        val current = adapter ?: throw IllegalStateException("NFC hardware is unavailable")
        val owner = activity.get() ?: throw IllegalStateException("Activity is no longer available")
        current.enableReaderMode(
            owner,
            { tag: Tag -> onTag(AndroidNfcTagHandle(tag)) },
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
            null,
        )
    }

    override fun disableReaderMode() {
        val owner = activity.get() ?: return
        adapter?.disableReaderMode(owner)
    }
}

private class AndroidNfcTagHandle(val tag: Tag) : NfcTagHandle

internal class AndroidIsoDepTransportFactory : IsoDepTransportFactory {
    override fun open(tag: NfcTagHandle): IsoDepTransport? {
        val androidTag = (tag as? AndroidNfcTagHandle)?.tag ?: return null
        return IsoDep.get(androidTag)?.let(::AndroidIsoDepTransport)
    }
}

private class AndroidIsoDepTransport(private val isoDep: IsoDep) : IsoDepTransport {
    private val closed = AtomicBoolean(false)

    override val maxTransceiveLength: Int
        get() = isoDep.maxTransceiveLength

    override val isConnected: Boolean
        get() = !closed.get() && runCatching { isoDep.isConnected }.getOrDefault(false)

    override fun connect() {
        ensureOpen()
        try {
            isoDep.connect()
        } catch (failure: TagLostException) {
            throw IsoDepLinkLostException(failure)
        } catch (failure: SocketTimeoutException) {
            throw IsoDepTimeoutException(failure)
        }
    }

    override fun transceive(command: ByteArray): ByteArray {
        ensureOpen()
        return try {
            isoDep.transceive(command)
        } catch (failure: TagLostException) {
            throw IsoDepLinkLostException(failure)
        } catch (failure: SocketTimeoutException) {
            throw IsoDepTimeoutException(failure)
        }
    }

    override fun setTimeout(timeoutMs: Int) {
        ensureOpen()
        isoDep.timeout = timeoutMs
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                isoDep.close()
            } catch (_: IOException) {
                // The adapter is already terminal; cleanup errors cannot restore a closed connection.
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw IsoDepLinkLostException()
    }
}
