package org.oms.signer

import android.app.Instrumentation
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.util.Base64
import org.oms.signer.bindings.*
import org.oms.signer.qr.accountCbor
import java.io.DataInputStream
import java.io.DataOutputStream

// adb reverse connects only this instrumentation channel to a disposable applet.
internal class ExportCardChannel(endpoint: String) : CardChannel {
    private val socket = LocalSocket().apply {
        connect(LocalSocketAddress(endpoint, LocalSocketAddress.Namespace.ABSTRACT))
        soTimeout = 30000
    }
    private val requests = DataOutputStream(socket.outputStream)
    private val replies = DataInputStream(socket.inputStream)

    override fun transmit(apdu: ByteArray): ByteArray {
        requests.writeShort(apdu.size)
        requests.write(apdu)
        requests.flush()
        return ByteArray(replies.readUnsignedShort()).also { replies.readFully(it) }
    }
    override fun setTimeout(timeoutMs: UInt) { socket.soTimeout = timeoutMs.toInt() }
    override fun isConnected() = socket.isConnected
    override fun close() = socket.close()
}

/** Pauses the next card command after core has independently verified one input signature. */
internal class InterruptibleExportCardChannel(
    endpoint: String,
    private val firstSignatureVerified: () -> Boolean,
) : CardChannel {
    private val delegate = ExportCardChannel(endpoint)
    private val resume = java.util.concurrent.CountDownLatch(1)
    @Volatile private var waitingForNextCommand = false
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun transmit(apdu: ByteArray): ByteArray {
        if (!waitingForNextCommand && firstSignatureVerified()) {
            waitingForNextCommand = true
            if (!resume.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw CardChannelException.Timeout()
            }
        }
        if (closed.get()) throw CardChannelException.Disconnected()
        return delegate.transmit(apdu)
    }

    fun isWaitingForNextCommand() = waitingForNextCommand
    fun wasClosed() = closed.get()

    override fun setTimeout(timeoutMs: UInt) = delegate.setTimeout(timeoutMs)
    override fun isConnected() = !closed.get() && delegate.isConnected()
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try { delegate.close() } finally { resume.countDown() }
        }
    }
}

internal fun checkCardExport(test: Instrumentation, args: Bundle): String {
    val name = requireNotNull(args.getString("fixture"))
    val single = name != "review" && name != "multi"
    val model = CardModel.SATOCHIP_V0_16
    val account = if (single) {
        val kind = AccountType.valueOf(requireNotNull(args.getString("kind")))
        PublicWalletAccount(AppNetwork.SIGNET, kind, requireNotNull(args.getString("path")),
            "73C5DA0A", requireNotNull(args.getString("xpub")), null)
    } else deriveFixtureAccount(test, "$name-words.bin", AppNetwork.SIGNET)
    val asset = if (single) requireNotNull(args.getString("asset")) else name
    val payload = disposing(DataInputStream(test.context.assets.open("$asset.psbt"))) { stream ->
        ByteArray(stream.available()).also { stream.readFully(it) }
    }
    val observer = object : TransactionObserver {
        override fun onProgress(progress: SignProgress) = Unit
    }
    val identity = decodeTestHex(requireNotNull(args.getString("identity")))
    val endpoint = requireNotNull(args.getString("endpoint"))
    disposing(WalletSession.openCardProfile(account, model, identity)) { wallet ->
        disposing(wallet.importTransaction(payload)) { tx ->
            val id = tx.review().transactionId
            fun sign(lastDigit: Byte): SignSnapshot {
                val digits = byteArrayOf(49, 50, 51, lastDigit)
                val pin = try { PendingCardPin.newForModel(digits, model) } finally { java.util.Arrays.fill(digits, 0.toByte()) }
                return disposing(pin) {
                    val channel = ExportCardChannel(endpoint)
                    try {
                        disposing(CardChannelAdapter(channel)) { tx.signWithCard(id, it, pin, observer) }
                    } finally { channel.close() }
                }
            }
            tx.confirm(id)
            try {
                sign(53)
                error("simulated card accepted wrong PIN")
            } catch (_: SessionException.CardWrongPin) {
                check(!wallet.hasCardSessionPin())
            }
            check(tx.cancelAuthorization(id).state == SignState.REVIEW)
            check(!wallet.hasCardSessionPin())
            tx.confirm(id)
            check(sign(52).state == SignState.EXPORT)
            check(!wallet.hasCardSessionPin())
            val signed = Base64.encodeToString(tx.signedPsbt(), Base64.NO_WRAP)
            test.sendStatus(1, Bundle().apply {
                if (single) {
                    val exported = wallet.exportAccount()
                    putString("single_sig_case", name)
                    putString("account_text", exported.text)
                    putString("account_cbor", Base64.encodeToString(accountCbor(exported), Base64.NO_WRAP))
                    putString("signed_single_sig", signed)
                } else putString("signed_$name", signed)
            })
        }
        wallet.endSession()
    }
    return "PASS: cardexport $name"
}
