package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.ui.shuffledPinDigits
import java.util.Random
import org.oms.signer.ui.pinDotRows

private fun pinStorage(input: PinInputBuffer): ByteArray {
    val field = input.javaClass.getDeclaredField("storage")
    field.isAccessible = true
    return field.get(input) as ByteArray
}

fun main() {
    val seededOrder = shuffledPinDigits(Random(0))
    check(seededOrder.size == 10 && seededOrder.toSet() == (0..9).toSet())
    check(seededOrder == shuffledPinDigits(Random(0)))

    check(pinDotRows(4) == listOf(6))
    check(pinDotRows(6) == listOf(6))
    check(pinDotRows(7) == listOf(7))
    check(pinDotRows(10) == listOf(10))
    check(pinDotRows(11) == listOf(6, 5))
    check(pinDotRows(16) == listOf(8, 8))
    check(pinDotRows(0, fixedSlots = 12) == listOf(6, 6))

    check(pinDotRows(3) == listOf(6))
    check(pinDotRows(5) == listOf(6))
    pinInputBufferFor(CardModel.KEYCARD4).use { keycard ->
        repeat(5) { check(keycard.appendDigit(it)) }
        check(keycard.takeValidatedBytes() == null && keycard.length == 5)
        check(keycard.appendDigit(5) && !keycard.appendDigit(6))
        val pin = checkNotNull(keycard.takeValidatedBytes())
        check(pin.size == 6 && keycard.length == 0)
        pin.fill(0)
    }
    pinInputBufferFor(CardModel.SATOCHIP_V0_16).use { satochip ->
        repeat(11) { check(satochip.appendDigit(it % 10)) }
        check(pinDotRows(satochip.length) == listOf(6, 5))
        check(satochip.backspace() && pinDotRows(satochip.length) == listOf(10))
        check(pinStorage(satochip)[10] == 0.toByte())
    }

    // The keypad takes its bounds from Rust for every model; Satochip stays 4–16 digits.
    for (model in CardModel.entries) {
        val rules = cardModelInfo(model)
        pinInputBufferFor(model).use { sized ->
            check(sized.lengths == rules.pinMinLength.toInt()..rules.pinMaxLength.toInt())
            check(pinStorage(sized).size == rules.pinMaxLength.toInt())
        }
    }
    val model = CardModel.SATOCHIP_V0_12
    val input = pinInputBufferFor(model)
    check(input.lengths == 4..16)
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
    val request = pendingCardPinClearing(submitted, model)
    check(submitted.all { it == 0.toByte() })
    request.cancel()

    repeat(16) { check(input.appendDigit(it % 10)) }
    check(!input.appendDigit(0) && input.length == 16)
    val maxPin = input.takeValidatedBytes() ?: error("sixteen digits must be accepted")
    check(maxPin.size == 16 && maxPin.all { it.toInt() in 0x30..0x39 })
    val invalidLength = byteArrayOf(0x31, 0x32, 0x33)
    var rejected = false
    try {
        pendingCardPinClearing(invalidLength, model)
    } catch (_: SessionException.InvalidPin) {
        rejected = true
    }
    check(rejected && invalidLength.all { it == 0.toByte() })
    val invalidDigit = byteArrayOf(0x31, 0x32, 0x33, 0x78)
    rejected = false
    try {
        pendingCardPinClearing(invalidDigit, model)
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
