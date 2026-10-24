package org.oms.signer.session

import org.oms.signer.bindings.SessionException

private fun pinStorage(input: PinInputBuffer): ByteArray {
    val field = input.javaClass.getDeclaredField("storage")
    field.isAccessible = true
    return field.get(input) as ByteArray
}

fun main() {
    val input = PinInputBuffer()
    check(input.toString() == "<redacted>")
    check(!input.appendDigit(-1) && !input.appendDigit(10) && input.length == 0)
    repeat(3) { check(input.appendDigit(it)) }
    check(input.takeValidatedBytes() == null && input.length == 3)
    check(input.appendDigit(3) && input.length == 4)

    val storage = pinStorage(input)
    check(input.backspace() && input.length == 3)
    check(storage[3] == 0.toByte())
    check(input.appendDigit(3))
    val submitted = input.takeValidatedBytes() ?: error("four digits must be accepted")
    check(submitted.contentEquals(byteArrayOf(0x30, 0x31, 0x32, 0x33)))
    check(input.length == 0 && storage.all { it == 0.toByte() })
    val request = pendingCardPinClearing(submitted)
    check(submitted.all { it == 0.toByte() })
    request.cancel()

    repeat(16) { check(input.appendDigit(it % 10)) }
    check(!input.appendDigit(0) && input.length == 16)
    val maxPin = input.takeValidatedBytes() ?: error("sixteen digits must be accepted")
    check(maxPin.size == 16 && maxPin.all { it.toInt() in 0x30..0x39 })
    val invalidLength = byteArrayOf(0x31, 0x32, 0x33)
    var rejected = false
    try {
        pendingCardPinClearing(invalidLength)
    } catch (_: SessionException.InvalidPin) {
        rejected = true
    }
    check(rejected && invalidLength.all { it == 0.toByte() })
    val invalidDigit = byteArrayOf(0x31, 0x32, 0x33, 0x78)
    rejected = false
    try {
        pendingCardPinClearing(invalidDigit)
    } catch (_: SessionException.InvalidPin) {
        rejected = true
    }
    check(rejected && invalidDigit.all { it == 0.toByte() })

    check(input.appendDigit(7))
    val afterDelete = pinStorage(input)
    check(input.clear() && input.length == 0)
    check(afterDelete.all { it == 0.toByte() })
    input.close()
    check(pinStorage(input).all { it == 0.toByte() })
    input.close()
    check(!input.appendDigit(1))
    maxPin.fill(0)
    println("PASS: PIN boundaries, keypad editing, erased transfer/delete/clear/cancel and Rust request rejection")
}
