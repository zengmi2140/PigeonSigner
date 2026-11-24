package org.oms.signer.session

import android.util.AtomicFile
import android.system.Os
import android.system.OsConstants
import org.oms.signer.bindings.validateCardIdentityKey
import java.io.File
import java.security.MessageDigest

/** Public certificate only; presence prevents a second identity write after a crash. */
interface KeycardSetupJournal {
    fun read(): ByteArray?
    fun begin(certificate: ByteArray)
    fun clear(certificate: ByteArray)
}

internal class AndroidKeycardSetupJournal(private val directory: File?) : KeycardSetupJournal {
    private val path get() = File(checkNotNull(directory), "keycard-identity-write")
    private val backup get() = File(checkNotNull(directory), "keycard-identity-write.bak")
    private val temporary get() = File(checkNotNull(directory), "keycard-identity-write.new")
    private val atomic get() = AtomicFile(path)

    override fun read(): ByteArray? {
        check(path.parentFile?.isDirectory == true && path.parentFile?.canRead() == true)
        if (!path.exists() && !backup.exists()) {
            check(!temporary.exists())
            return null
        }
        val bytes = atomic.openRead().use { input ->
            val buffer = ByteArray(131)
            var length = 0
            while (length < buffer.size) {
                val count = input.read(buffer, length, buffer.size - length)
                if (count < 0) break
                check(count > 0)
                length += count
            }
            require(length == 130)
            buffer.copyOf(length)
        }
        val certificate = bytes.copyOfRange(0, 98)
        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(certificate), bytes.copyOfRange(98, 130)))
        validateCardIdentityKey(certificate.copyOfRange(0, 33))
        return certificate
    }

    override fun begin(certificate: ByteArray) {
        require(certificate.size == 98 && read() == null)
        validateCardIdentityKey(certificate.copyOfRange(0, 33))
        val bytes = certificate + MessageDigest.getInstance("SHA-256").digest(certificate)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
        syncDirectory()
        check(read()?.contentEquals(certificate) == true)
    }

    override fun clear(certificate: ByteArray) {
        check(read()?.contentEquals(certificate) == true)
        atomic.delete()
        check(!path.exists() && !backup.exists() && !temporary.exists())
    }

    private fun syncDirectory() {
        val descriptor = Os.open(checkNotNull(directory).absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(descriptor) } finally { Os.close(descriptor) }
    }
}
