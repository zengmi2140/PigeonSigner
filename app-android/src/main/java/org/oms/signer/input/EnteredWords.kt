package org.oms.signer.input

/**
 * Display copy of imported word indices: 24 little-endian u16 slots. Its owner writes only values
 * Rust read back, keeps it out of UI state and wipes it whenever the entry page is left.
 */
internal class EnteredWords : AutoCloseable {
    private val storage = ByteArray(MAX_WORDS * 2)

    /** Returns -1 for a position outside the buffer. */
    operator fun get(position: Int): Int {
        if (position !in 0 until MAX_WORDS) return -1
        return (storage[position * 2].toInt() and 0xff) or ((storage[position * 2 + 1].toInt() and 0xff) shl 8)
    }

    /** Copies one slot from [scratch] (written by [store]) and wipes the scratch. */
    fun take(position: Int, scratch: ByteArray) {
        try {
            require(position in 0 until MAX_WORDS && scratch.size == 2)
            storage[position * 2] = scratch[0]
            storage[position * 2 + 1] = scratch[1]
        } finally {
            scratch.fill(0)
        }
    }

    fun clear(position: Int) {
        if (position !in 0 until MAX_WORDS) return
        storage[position * 2] = 0
        storage[position * 2 + 1] = 0
    }

    fun wipe() = storage.fill(0)

    override fun close() = wipe()
    override fun toString(): String = "<redacted>"

    companion object {
        const val MAX_WORDS = 24

        /** Two-byte scratch for carrying one read-back index from the worker to the owner thread. */
        fun scratch() = ByteArray(2)

        fun store(scratch: ByteArray, index: Int) {
            require(index in 0..2047 && scratch.size == 2)
            scratch[0] = index.toByte()
            scratch[1] = (index shr 8).toByte()
        }
    }
}
