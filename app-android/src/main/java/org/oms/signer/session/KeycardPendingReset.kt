package org.oms.signer.session

import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest

/**
 * The identity of a card whose factory reset was sent but not verified.
 *
 * Only the 33-byte compressed public key is stored, with a version byte and a
 * checksum; no PIN, wallet or private material. The marker is a reminder to check the
 * card before using it again. It never makes a card trusted and never skips a later
 * reset confirmation.
 */
interface KeycardPendingResetStore {
    fun read(): ByteArray?
    fun write(key: ByteArray)
    fun clear()
}

internal class AndroidKeycardPendingReset(private val directory: File?) : KeycardPendingResetStore {
    private val path get() = File(checkNotNull(directory), "keycard-pending-reset")
    private val backup get() = File(checkNotNull(directory), "keycard-pending-reset.bak")
    private val atomic get() = AtomicFile(path)

    override fun read(): ByteArray? {
        check(path.parentFile?.isDirectory == true && path.parentFile?.canRead() == true)
        if (!path.exists() && !backup.exists()) return null
        val bytes = atomic.openRead().use { input ->
            val buffer = ByteArray(RECORD_SIZE + 1)
            var length = 0
            while (length < buffer.size) {
                val count = input.read(buffer, length, buffer.size - length)
                if (count < 0) break
                check(count > 0)
                length += count
            }
            check(length == RECORD_SIZE)
            buffer.copyOf(length)
        }
        require(bytes[0] == VERSION)
        val body = bytes.copyOfRange(0, 1 + KEY_LEN)
        require(
            MessageDigest.isEqual(
                MessageDigest.getInstance("SHA-256").digest(body),
                bytes.copyOfRange(1 + KEY_LEN, RECORD_SIZE),
            )
        )
        return bytes.copyOfRange(1, 1 + KEY_LEN)
    }

    override fun write(key: ByteArray) {
        require(key.size == KEY_LEN)
        check(read() == null) { "a reset is already awaiting verification" }
        val body = byteArrayOf(VERSION) + key
        val bytes = body + MessageDigest.getInstance("SHA-256").digest(body)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
        check(read()?.contentEquals(key) == true)
    }

    override fun clear() {
        if (path.exists()) check(path.delete())
        if (backup.exists()) check(backup.delete())
    }
}

private const val VERSION: Byte = 1
private const val KEY_LEN = 33
private const val RECORD_SIZE = 1 + KEY_LEN + 32
