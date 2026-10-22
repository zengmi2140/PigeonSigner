package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.oms.signer.bindings.bindingVersion
import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.SessionException
import org.oms.signer.session.choosePassphraseClearing
import org.oms.signer.session.scanFrameClearing

class BindingInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(bindingVersion() == "0.1.0") { "native API version mismatch" }
            checkSeedSession()
            checkReview()
            result.putString("result", "PASS: native binding version 0.1.0; wallet lifecycle, byte wiping and frozen review")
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
            val invalid = byteArrayOf(-1)
            try {
                entry.choosePassphraseClearing(invalid)
                error("invalid UTF-8 accepted")
            } catch (_: SessionException.InvalidPassphrase) {
                check(invalid.all { it == 0.toByte() })
            }
            val empty = ByteArray(0)
            val fingerprint = entry.choosePassphraseClearing(empty)
            check(java.util.Arrays.equals(fingerprint, byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a)))
            disposing(entry.confirm(fingerprint, AppNetwork.BITCOIN, 0u)) { wallet ->
                check(wallet.address(AddressChain.RECEIVE, 0u) == "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu")
                wallet.changeAccount(AppNetwork.SIGNET, 0u)
                check(wallet.snapshot().network == AppNetwork.SIGNET)
                val change = wallet.address(AddressChain.CHANGE, 0u)
                check(change[0] == 't' && change[1] == 'b' && change[2] == '1' && change[3] == 'q')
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
            val passphrase = byteArrayOf(84, 82, 69, 90, 79, 82)
            val fingerprint = entry.choosePassphraseClearing(passphrase)
            check(passphrase.all { it == 0.toByte() })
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
            val fingerprint = entry.choosePassphraseClearing(ByteArray(0))
            disposing(entry.confirm(fingerprint, AppNetwork.SIGNET, 0u)) { wallet ->
                disposing(wallet.importTransaction(fixture("review.psbt"))) { transaction ->
                    val review = transaction.review()
                    val expected = org.json.JSONObject(java.lang.String(fixture("review-expected.json"), java.nio.charset.StandardCharsets.UTF_8).toString())
                    check(review.feeSat == expected.getLong("fee_sat").toULong())
                    check(review.payments[0].amountSat == expected.getLong("payment_sat").toULong())
                    check(review.change[0].amountSat == expected.getLong("change_sat").toULong())
                    wallet.changeAccount(AppNetwork.SIGNET, 1u)
                    try {
                        transaction.review()
                        error("stale transaction remained readable")
                    } catch (_: SessionException.InvalidState) { }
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
