package org.oms.signer.session

/** Formats the public, session-locked compressed Authentikey for display. */
internal fun authentikeyHex(bytes: ByteArray): String {
    require(bytes.size == AUTHENTIKEY_LENGTH)
    return buildString(AUTHENTIKEY_HEX_LENGTH) {
        for (byte in bytes) append("%02x".format(java.util.Locale.ROOT, byte.toInt() and 255))
    }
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
