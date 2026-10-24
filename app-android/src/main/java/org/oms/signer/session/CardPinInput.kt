package org.oms.signer.session

import org.oms.signer.bindings.PendingCardPin

/** Fixed-size numeric input. The UI receives only length and never a PIN String. */
internal class PinInputBuffer : AutoCloseable {
    private val storage = ByteArray(MAX_PIN_LENGTH)
    private var digitCount = 0
    private var closed = false

    val length: Int get() = digitCount

    fun appendDigit(digit: Int): Boolean {
        if (closed || digit !in 0..9 || digitCount == MAX_PIN_LENGTH) return false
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

    /** Returns an owned copy only for the protocol's accepted 4–16 digit range. */
    fun takeValidatedBytes(): ByteArray? {
        if (closed || digitCount !in MIN_PIN_LENGTH..MAX_PIN_LENGTH) return null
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
        const val MIN_PIN_LENGTH = 4
        const val MAX_PIN_LENGTH = 16
        const val ASCII_ZERO = 0x30
    }
}

/** Transfers bytes into Rust-owned Zeroizing storage and clears the Kotlin array on every exit. */
internal fun pendingCardPinClearing(bytes: ByteArray): PendingCardPin = try {
    PendingCardPin(bytes)
} finally {
    bytes.fill(0)
}
