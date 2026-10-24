package org.oms.signer.card

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.FfiConverterTypeCardChannel

private class TestCardChannel : CardChannel {
    var closes = 0

    override fun transmit(apdu: ByteArray): ByteArray = byteArrayOf(0x90.toByte(), 0x00)
    override fun isConnected(): Boolean = true
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closes++ }
}

fun main() {
    val baseline = FfiConverterTypeCardChannel.handleMap.size
    val callback = TestCardChannel()
    val adapter = CardChannelAdapter(callback)
    check(FfiConverterTypeCardChannel.handleMap.size == baseline + 1) {
        "native channel did not retain its platform callback"
    }

    adapter.destroy()
    check(callback.closes == 1) { "native channel drop did not close the platform connection once" }
    check(FfiConverterTypeCardChannel.handleMap.size == baseline) {
        "native channel drop retained the platform callback"
    }
    adapter.destroy()
    check(callback.closes == 1) { "repeated destroy closed the platform connection again" }
    println("PASS: UniFFI channel callback is retained until adapter drop, closed once and released")
}
