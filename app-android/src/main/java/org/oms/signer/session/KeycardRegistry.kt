package org.oms.signer.session

import android.util.AtomicFile
import org.oms.signer.bindings.keycardIdentityBackup
import java.io.File
import java.io.FileOutputStream

internal interface RegistryFile {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun reset(bytes: ByteArray)
}

internal class AndroidRegistryFile(private val directory: File?) : RegistryFile {
    private val path get() = File(checkNotNull(directory), "keycard-identities")
    private val backup get() = File(checkNotNull(directory), "keycard-identities.bak")
    private val pending get() = File(checkNotNull(directory), "keycard-identities.pending")
    private val atomic get() = AtomicFile(path)

    override fun read(): ByteArray? {
        check(path.parentFile?.isDirectory == true && path.parentFile?.canRead() == true)
        check(!pending.exists())
        return readCommitted()
    }

    private fun readCommitted(): ByteArray? {
        if (!path.exists() && !backup.exists()) return null
        return atomic.openRead().use { input ->
            val bytes = ByteArray(MAX_REGISTRY_BYTES + 1)
            var length = 0
            while (length < bytes.size) {
                val count = input.read(bytes, length, bytes.size - length)
                if (count < 0) break
                check(count > 0)
                length += count
            }
            check(length <= MAX_REGISTRY_BYTES)
            bytes.copyOf(length)
        }
    }

    override fun write(bytes: ByteArray) {
        check(pending.createNewFile())
        FileOutputStream(pending).use { it.fd.sync() }
        writePending(bytes)
    }

    override fun reset(bytes: ByteArray) {
        if (!pending.exists()) {
            check(pending.createNewFile())
            FileOutputStream(pending).use { it.fd.sync() }
        }
        writePending(bytes)
    }

    private fun writePending(bytes: ByteArray) {
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
        check(readCommitted()?.contentEquals(bytes) == true)
        check(pending.delete())
    }
}

private const val MAX_RECORDS = 128
private const val RECORD_SIZE = 34
private const val CHECKSUM_SIZE = 32
private const val MAX_REGISTRY_BYTES = 3 + MAX_RECORDS * RECORD_SIZE + CHECKSUM_SIZE
private const val VERSION: Byte = 1
private const val SOURCE_BACKUP: Byte = 1
private const val SOURCE_NFC: Byte = 2

enum class KeycardRecordSource { BACKUP, NFC_SETUP }

data class KeycardRecord(val key: ByteArray, val source: KeycardRecordSource = KeycardRecordSource.BACKUP) {
    val keyHex: String get() = key.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val fingerprint: String get() = java.security.MessageDigest.getInstance("SHA-256").digest(key)
        .take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** Stores public card identities; invalid files never become an empty registry. */
class KeycardRegistry internal constructor(private val file: RegistryFile, private val journal: KeycardSetupJournal? = null) {
    fun read(): List<KeycardRecord> {
        val pending = journal?.read()?.copyOfRange(0, 33)
        return readRecords().filterNot { pending != null && it.key.contentEquals(pending) }
    }

    private fun readRecords(): List<KeycardRecord> {
        val bytes = file.read() ?: return emptyList()
        require(bytes.size >= 3 + CHECKSUM_SIZE && bytes[0] == VERSION)
        val count = ((bytes[1].toInt() and 0xff) shl 8) or (bytes[2].toInt() and 0xff)
        val payloadSize = 3 + count * RECORD_SIZE
        require(count <= MAX_RECORDS && bytes.size == payloadSize + CHECKSUM_SIZE)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(payloadSize))
        require(java.security.MessageDigest.isEqual(digest, bytes.copyOfRange(payloadSize, bytes.size)))
        val records = (0 until count).map { index ->
            val offset = 3 + index * RECORD_SIZE
            val key = bytes.copyOfRange(offset, offset + 33)
            val source = when (bytes[offset + 33]) {
                SOURCE_BACKUP -> KeycardRecordSource.BACKUP
                SOURCE_NFC -> KeycardRecordSource.NFC_SETUP
                else -> error("Unknown registration source")
            }
            keycardIdentityBackup(key)
            KeycardRecord(key, source)
        }
        require(records.map { it.keyHex }.distinct().size == records.size)
        return records
    }

    fun addFromBackup(key: ByteArray) {
        add(key, KeycardRecordSource.BACKUP)
    }

    fun addFromNfc(key: ByteArray) {
        keycardIdentityBackup(key)
        val pending = journal?.read()
        require(pending != null && pending.copyOfRange(0, 33).contentEquals(key))
        val existing = readRecords().singleOrNull { it.key.contentEquals(key) }
        if (existing != null) {
            require(existing.source == KeycardRecordSource.NFC_SETUP)
            return
        }
        add(key, KeycardRecordSource.NFC_SETUP)
    }

    private fun add(key: ByteArray, source: KeycardRecordSource) {
        keycardIdentityBackup(key)
        journal?.read()
        val records = readRecords()
        require(records.size < MAX_RECORDS && records.none { it.key.contentEquals(key) })
        write(records + KeycardRecord(key.copyOf(), source))
    }

    fun delete(key: ByteArray) {
        journal?.read()
        val records = readRecords()
        require(records.any { it.key.contentEquals(key) })
        write(records.filterNot { it.key.contentEquals(key) })
    }

    fun reset() {
        file.reset(encode(emptyList()))
    }

    private fun write(records: List<KeycardRecord>) {
        file.write(encode(records))
    }

    private fun encode(records: List<KeycardRecord>): ByteArray {
        val payloadSize = 3 + records.size * RECORD_SIZE
        val bytes = ByteArray(payloadSize + CHECKSUM_SIZE)
        bytes[0] = VERSION
        bytes[1] = (records.size shr 8).toByte()
        bytes[2] = records.size.toByte()
        records.forEachIndexed { index, record ->
            val offset = 3 + index * RECORD_SIZE
            record.key.copyInto(bytes, offset)
            bytes[offset + 33] = when (record.source) {
                KeycardRecordSource.BACKUP -> SOURCE_BACKUP
                KeycardRecordSource.NFC_SETUP -> SOURCE_NFC
            }
        }
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(payloadSize))
            .copyInto(bytes, payloadSize)
        return bytes
    }
}
