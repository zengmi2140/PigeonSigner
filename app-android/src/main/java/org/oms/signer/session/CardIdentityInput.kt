package org.oms.signer.session

/** Converts only the public, independently stored compressed Authentikey reference. */
internal fun parseAuthentikeyHex(value: String): ByteArray? {
    if (!isAuthentikeyHex(value)) return null
    val bytes = ByteArray(AUTHENTIKEY_LENGTH)
    for (index in bytes.indices) {
        val high = hexNibble(value[index * 2])
        val low = hexNibble(value[index * 2 + 1])
        bytes[index] = ((high shl 4) or low).toByte()
    }
    return bytes
}

internal fun isAuthentikeyHex(value: String): Boolean =
    value.length == AUTHENTIKEY_HEX_LENGTH && value.all { hexNibble(it) >= 0 }

private fun hexNibble(value: Char): Int = when (value) {
    in '0'..'9' -> value - '0'
    in 'a'..'f' -> value - 'a' + 10
    in 'A'..'F' -> value - 'A' + 10
    else -> -1
}

internal fun authentikeyHex(bytes: ByteArray): String {
    require(bytes.size == AUTHENTIKEY_LENGTH)
    return buildString(AUTHENTIKEY_HEX_LENGTH) {
        for (byte in bytes) append("%02x".format(java.util.Locale.ROOT, byte.toInt() and 255))
    }
}

/** Parses the public 4-byte BIP32 master fingerprint shown for wallet confirmation. */
internal fun parseFingerprintHex(value: String): ByteArray? {
    if (value.length != FINGERPRINT_HEX_LENGTH) return null
    val bytes = ByteArray(FINGERPRINT_LENGTH)
    for (index in bytes.indices) {
        val high = hexNibble(value[index * 2])
        val low = hexNibble(value[index * 2 + 1])
        if (high < 0 || low < 0) {
            bytes.fill(0)
            return null
        }
        bytes[index] = ((high shl 4) or low).toByte()
    }
    return bytes
}

internal fun fingerprintHex(bytes: ByteArray): String {
    require(bytes.size == FINGERPRINT_LENGTH)
    return buildString(FINGERPRINT_HEX_LENGTH) {
        for (byte in bytes) append("%02x".format(java.util.Locale.ROOT, byte.toInt() and 255))
    }
}

/** Rejects late results when a card identity attempt is cancelled or superseded. */
internal class CardAttemptGate {
    private var generation = 0L

    fun begin(): Long {
        generation = if (generation == Long.MAX_VALUE) 1L else generation + 1L
        return generation
    }

    fun invalidate(): Long = begin()

    fun accepts(token: Long): Boolean = token == generation
}

private const val AUTHENTIKEY_LENGTH = 33
private const val AUTHENTIKEY_HEX_LENGTH = AUTHENTIKEY_LENGTH * 2
private const val FINGERPRINT_LENGTH = 4
private const val FINGERPRINT_HEX_LENGTH = FINGERPRINT_LENGTH * 2
