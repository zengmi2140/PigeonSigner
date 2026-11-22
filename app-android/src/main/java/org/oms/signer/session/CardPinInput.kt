package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.cardModelInfo

/** Fixed-size numeric input. The UI receives only length and never a PIN String. */
internal class PinInputBuffer(minLength: Int, maxLength: Int) : AutoCloseable {
    init {
        require(minLength in 1..maxLength)
    }

    /** Keypad bounds only; Rust re-checks the PIN format when it takes the bytes. */
    val lengths: IntRange = minLength..maxLength
    private val storage = ByteArray(maxLength)
    private var digitCount = 0
    private var closed = false

    val length: Int get() = digitCount

    fun appendDigit(digit: Int): Boolean {
        if (closed || digit !in 0..9 || digitCount == lengths.last) return false
        storage[digitCount] = (ASCII_ZERO + digit).toByte()
        digitCount++
        return true
    }

    fun backspace(): Boolean {
        if (closed || digitCount == 0) return false
        digitCount--
        storage[digitCount] = 0
        return true
    }

    fun clear(): Boolean {
        if (closed) return false
        storage.fill(0)
        digitCount = 0
        return true
    }

    /** Returns an owned copy only within the card model's accepted length range. */
    fun takeValidatedBytes(): ByteArray? {
        if (closed || digitCount !in lengths) return null
        return try {
            storage.copyOf(digitCount)
        } finally {
            clear()
        }
    }

    override fun close() {
        storage.fill(0)
        digitCount = 0
        closed = true
    }

    override fun toString(): String = "<redacted>"

    private companion object {
        const val ASCII_ZERO = 0x30
    }
}

/** Sizes the keypad from the PIN bounds Rust reports for [model]. */
internal fun pinInputBufferFor(model: CardModel): PinInputBuffer {
    val rules = cardModelInfo(model)
    return PinInputBuffer(rules.pinMinLength.toInt(), rules.pinMaxLength.toInt())
}

/** Sizes the keypad for explicit credential bounds (such as 12-digit Keycard PUK). */
internal fun credentialInputBuffer(minLength: Int, maxLength: Int): PinInputBuffer =
    PinInputBuffer(minLength, maxLength)

/** Sizes the keypad for 12-digit Keycard PUK entry. */
internal fun pukInputBuffer(): PinInputBuffer = PinInputBuffer(12, 12)

/** Transfers bytes into Rust-owned Zeroizing storage and clears the Kotlin array on every exit. */
internal fun pendingCardPinClearing(bytes: ByteArray, model: CardModel): PendingCardPin = try {
    PendingCardPin.newForModel(bytes, model)
} finally {
    bytes.fill(0)
}
