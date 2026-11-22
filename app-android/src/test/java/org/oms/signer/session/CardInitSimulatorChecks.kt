package org.oms.signer.session

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelException

/** Opt-in desktop test bridge to the pinned jCardSim applet; no product dependency. */
internal class CardInitSimulator(classpath: String, appletClass: String = "org.satochip.applet.Satochip") : AutoCloseable {
    private val process = ProcessBuilder("java", "-cp", classpath, "SatochipSimBridge", appletClass, "5361746F4368697000")
        .redirectError(java.io.File("/dev/null")).start()
    private val input = OutputStreamWriter(process.outputStream, Charsets.US_ASCII).buffered()
    private val output = BufferedReader(InputStreamReader(process.inputStream, Charsets.US_ASCII))
    init { check(output.readLine() == "READY") }

    @Synchronized private fun request(line: String): String {
        input.write(line); input.newLine(); input.flush()
        return checkNotNull(output.readLine())
    }

    fun tap(randomPolicy: Int? = null, loseRandomReply: Boolean = false, invalidRandomReply: Boolean = false): CardChannel {
        check(request("RESET") == "OK")
        return object : CardChannel {
            private var open = true
            private var wrapped = 0
            override fun transmit(apdu: ByteArray): ByteArray {
                if (!open) throw CardChannelException.Disconnected()
                val hex = apdu.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val answer = request("APDU $hex")
                check(answer.startsWith("OK "))
                val bytes = answer.substring(3)
                val result = ByteArray(bytes.length / 2) { bytes.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                val instruction = apdu[1].toInt() and 0xff
                if (instruction == 0xa4 && randomPolicy != null) result[17] = randomPolicy.toByte()
                if (instruction == 0x82 && ++wrapped == 2) {
                    if (loseRandomReply) throw CardChannelException.Disconnected()
                    if (invalidRandomReply) return byteArrayOf(0x9c.toByte(), 0x4b)
                }
                return result
            }
            override fun isConnected() = open
            override fun setTimeout(timeoutMs: UInt) = Unit
            override fun close() { open = false }
        }
    }

    override fun close() {
        runCatching { request("QUIT") }
        process.destroy()
        process.waitFor()
    }
}
