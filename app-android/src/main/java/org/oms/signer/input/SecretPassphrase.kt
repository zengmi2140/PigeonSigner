package org.oms.signer.input

/** Only mutable arrays carry input. Unicode normalization belongs to the Rust backend. */
internal class SecretPassphrase : AutoCloseable {
    private var storage = ByteArray(64)
    private var closed = false
    var byteCount: Int = 0
        private set
    var characterCount: Int = 0
        private set

    fun appendScalar(point: Int): Boolean {
        check(!closed) { "Input is closed" }
        if (!Character.isValidCodePoint(point) || point in 0xd800..0xdfff) return false
        val count = when {
            point <= 0x7f -> 1
            point <= 0x7ff -> 2
            point <= 0xffff -> 3
            else -> 4
        }
        val required = Math.addExact(byteCount, count)
        if (required > storage.size) {
            val capacity = maxOf(required, (storage.size.toLong() * 2).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val next = ByteArray(capacity)
            System.arraycopy(storage, 0, next, 0, byteCount)
            storage.fill(0)
            storage = next
        }
        // Byte-only UTF-8 transport avoids creating secret UTF-16 arrays in the shell.
        when (count) {
            1 -> put(point)
            2 -> { put(0xc0 or (point ushr 6)); put(0x80 or (point and 0x3f)) }
            3 -> {
                put(0xe0 or (point ushr 12)); put(0x80 or ((point ushr 6) and 0x3f))
                put(0x80 or (point and 0x3f))
            }
            4 -> {
                put(0xf0 or (point ushr 18)); put(0x80 or ((point ushr 12) and 0x3f))
                put(0x80 or ((point ushr 6) and 0x3f)); put(0x80 or (point and 0x3f))
            }
        }
        characterCount++
        return true
    }
    private fun put(value: Int) { storage[byteCount++] = value.toByte() }

    fun deleteLast(): Boolean {
        check(!closed) { "Input is closed" }
        if (byteCount == 0) return false
        var start = byteCount - 1
        while (start > 0 && (storage[start].toInt() and 0xc0) == 0x80) start--
        java.util.Arrays.fill(storage, start, byteCount, 0.toByte())
        byteCount = start
        characterCount--
        return true
    }
    /** Explicit ownership transfer; the caller must clear the returned array in finally. */
    fun takeBytes(): ByteArray {
        check(!closed) { "Input is closed" }
        return try { storage.copyOf(byteCount) } finally { clear() }
    }
    fun clear() {
        storage.fill(0)
        byteCount = 0
        characterCount = 0
    }
    override fun close() { clear(); closed = true }
    override fun toString(): String = "<redacted>"
}
