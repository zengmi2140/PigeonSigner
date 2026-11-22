package org.oms.signer.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.bindings.satochipIdentityBackup
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal interface RegistryFile {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun reset(bytes: ByteArray)
}

internal interface RegistryMacProvider {
    fun sign(payload: ByteArray, allowNewKey: Boolean): ByteArray
    fun verify(payload: ByteArray, tag: ByteArray): Boolean
}

internal class AndroidKeystoreMacProvider(
    private val alias: String = DEFAULT_KEYSTORE_ALIAS,
) : RegistryMacProvider {
    override fun sign(payload: ByteArray, allowNewKey: Boolean): ByteArray {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val key = if (allowNewKey) {
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            generateKey()
        } else {
            (keyStore.getKey(alias, null) as? SecretKey) ?: generateKey()
        }
        return computeHmac(key, payload)
    }

    override fun verify(payload: ByteArray, tag: ByteArray): Boolean {
        if (tag.size != MAC_SIZE) return false
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val key = keyStore.getKey(alias, null) as? SecretKey ?: return false
        val expected = computeHmac(key, payload)
        return MessageDigest.isEqual(expected, tag)
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun computeHmac(key: SecretKey, payload: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        val tag = mac.doFinal(payload)
        check(tag.size == MAC_SIZE)
        return tag
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val DEFAULT_KEYSTORE_ALIAS = "oms_card_registry_hmac_v1"
    }
}

internal class AndroidRegistryFile(private val directory: File?) : RegistryFile {
    private val path get() = File(checkNotNull(directory), "card-identities")
    private val backup get() = File(checkNotNull(directory), "card-identities.bak")
    private val pending get() = File(checkNotNull(directory), "card-identities.pending")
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
private const val RECORD_V2_SIZE = 35
private const val MAX_LABEL_UTF8_BYTES = 96
private const val RECORD_V3_MAX_SIZE = RECORD_V2_SIZE + 1 + MAX_LABEL_UTF8_BYTES
private const val MAC_SIZE = 32
private const val MAX_REGISTRY_BYTES = 3 + MAX_RECORDS * RECORD_V3_MAX_SIZE + MAC_SIZE
private const val VERSION_V2: Byte = 2
private const val VERSION_V3: Byte = 3
private const val MODEL_KEYCARD4: Byte = 1
private const val MODEL_SATOCHIP_V0_12: Byte = 2
private const val MODEL_SATOCHIP_V0_16: Byte = 3
private const val SOURCE_BACKUP: Byte = 1
private const val SOURCE_NFC: Byte = 2
private const val SOURCE_FIRST_USE: Byte = 3

internal const val CARD_LABEL_MAX_LENGTH = 24

enum class KeycardRecordSource { BACKUP, NFC_SETUP, FIRST_USE_CONFIRMED }

internal fun defaultCardPrefix(model: CardModel): String = when (model) {
    CardModel.KEYCARD4 -> "Keycard"
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "Satochip"
}

/** Normalizes a public card label; rejects empty, control characters, or overlong values. */
internal fun normalizeCardLabel(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.any { it.isISOControl() }) return null
    val codePointCount = trimmed.codePointCount(0, trimmed.length)
    if (codePointCount !in 1..CARD_LABEL_MAX_LENGTH) return null
    val utf8 = trimmed.toByteArray(Charsets.UTF_8)
    if (utf8.size > MAX_LABEL_UTF8_BYTES) return null
    return trimmed
}

internal fun defaultCardLabel(model: CardModel, existing: List<KeycardRecord>): String {
    val prefix = defaultCardPrefix(model)
    val used = existing.mapTo(mutableSetOf()) { it.label }
    var number = 1
    while (true) {
        val candidate = "$prefix #$number"
        if (candidate !in used) return candidate
        number++
    }
}

internal fun cardIdentityFingerprintHex(key: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(key)
        .take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun cardIdentityFingerprintFromHex(keyHex: String): String? {
    if (keyHex.length != 66 || keyHex.any { !it.isDigit() && it !in 'a'..'f' && it !in 'A'..'F' }) return null
    val bytes = ByteArray(33) { index -> keyHex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    return try { cardIdentityFingerprintHex(bytes) } finally { bytes.fill(0) }
}

data class KeycardRecord(
    val key: ByteArray,
    val source: KeycardRecordSource = KeycardRecordSource.BACKUP,
    val model: CardModel = CardModel.KEYCARD4,
    val label: String = "",
) {
    val keyHex: String get() = key.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val fingerprint: String get() = cardIdentityFingerprintHex(key)
    val displayName: String get() = label.ifBlank { defaultCardPrefix(model) }
}

/**
 * Stores hardware-authenticated public card identities for Keycard and Satochip.
 * Corrupted records, MAC mismatches or unavailable Keystore keys fail closed and
 * never degrade into an empty registry.
 */
class KeycardRegistry internal constructor(
    private val file: RegistryFile,
    private val mac: RegistryMacProvider,
    private val journal: KeycardSetupJournal? = null,
) {
    internal constructor(file: RegistryFile, journal: KeycardSetupJournal? = null) :
        this(file, AndroidKeystoreMacProvider(), journal)

    fun read(): List<KeycardRecord> = readFor(CardModel.KEYCARD4)

    fun readAll(): List<KeycardRecord> {
        val pending = journal?.read()?.copyOfRange(0, 33)
        return readRecords().filterNot { record ->
            record.model == CardModel.KEYCARD4 && pending != null && record.key.contentEquals(pending)
        }
    }

    fun readFor(model: CardModel): List<KeycardRecord> = readAll().filter { it.model == model }

    fun readSatochip(): List<SatochipRegistration> = readAll()
        .filter { it.model == CardModel.SATOCHIP_V0_12 || it.model == CardModel.SATOCHIP_V0_16 }
        .map { SatochipRegistration(it.model, it.key.copyOf()) }

    fun nextDefaultLabel(model: CardModel): String = runCatching {
        defaultCardLabel(model, readRecords())
    }.getOrDefault("${defaultCardPrefix(model)} #1")

    private fun readRecords(): List<KeycardRecord> {
        val bytes = file.read() ?: return emptyList()
        require(bytes.size >= 3 + MAC_SIZE)
        val version = bytes[0]
        require(version == VERSION_V2 || version == VERSION_V3)
        val count = ((bytes[1].toInt() and 0xff) shl 8) or (bytes[2].toInt() and 0xff)
        require(count <= MAX_RECORDS)
        val payloadSize = bytes.size - MAC_SIZE
        require(mac.verify(bytes.copyOf(payloadSize), bytes.copyOfRange(payloadSize, bytes.size))) {
            "Card registry MAC verification failed"
        }
        val records = mutableListOf<KeycardRecord>()
        if (version == VERSION_V2) {
            require(payloadSize == 3 + count * RECORD_V2_SIZE)
            for (index in 0 until count) {
                val offset = 3 + index * RECORD_V2_SIZE
                val model = decodeModel(bytes[offset])
                val key = bytes.copyOfRange(offset + 1, offset + 34)
                val source = decodeSource(bytes[offset + 34])
                validatePublicKey(model, key)
                val migratedLabel = defaultCardLabel(model, records)
                records += KeycardRecord(key, source, model, migratedLabel)
            }
        } else {
            var offset = 3
            repeat(count) {
                require(offset + RECORD_V2_SIZE + 1 <= payloadSize)
                val model = decodeModel(bytes[offset])
                val key = bytes.copyOfRange(offset + 1, offset + 34)
                val source = decodeSource(bytes[offset + 34])
                val labelLen = bytes[offset + 35].toInt() and 0xff
                require(labelLen in 1..MAX_LABEL_UTF8_BYTES)
                val labelStart = offset + RECORD_V2_SIZE + 1
                val labelEnd = labelStart + labelLen
                require(labelEnd <= payloadSize)
                val rawLabel = bytes.copyOfRange(labelStart, labelEnd).toString(Charsets.UTF_8)
                val label = normalizeCardLabel(rawLabel) ?: error("Invalid card label")
                require(label == rawLabel)
                validatePublicKey(model, key)
                records += KeycardRecord(key, source, model, label)
                offset = labelEnd
            }
            require(offset == payloadSize)
        }
        require(records.map { it.model to it.keyHex }.distinct().size == records.size)
        return records
    }

    private fun decodeModel(code: Byte): CardModel = when (code) {
        MODEL_KEYCARD4 -> CardModel.KEYCARD4
        MODEL_SATOCHIP_V0_12 -> CardModel.SATOCHIP_V0_12
        MODEL_SATOCHIP_V0_16 -> CardModel.SATOCHIP_V0_16
        else -> error("Unknown card model")
    }

    private fun decodeSource(code: Byte): KeycardRecordSource = when (code) {
        SOURCE_BACKUP -> KeycardRecordSource.BACKUP
        SOURCE_NFC -> KeycardRecordSource.NFC_SETUP
        SOURCE_FIRST_USE -> KeycardRecordSource.FIRST_USE_CONFIRMED
        else -> error("Unknown registration source")
    }

    fun addFromBackup(key: ByteArray, model: CardModel = CardModel.KEYCARD4, label: String? = null) {
        add(model, key, KeycardRecordSource.BACKUP, label)
    }

    fun addSatochipConfirmed(
        model: CardModel,
        key: ByteArray,
        source: KeycardRecordSource,
        label: String? = null,
    ) {
        require(model == CardModel.SATOCHIP_V0_12 || model == CardModel.SATOCHIP_V0_16)
        add(model, key, source, label)
    }

    fun addFirstUseConfirmed(model: CardModel, key: ByteArray, label: String? = null) {
        add(model, key, KeycardRecordSource.FIRST_USE_CONFIRMED, label)
    }

    fun addFromNfc(key: ByteArray, label: String? = null) {
        keycardIdentityBackup(key)
        val pending = journal?.read()
        require(pending != null && pending.copyOfRange(0, 33).contentEquals(key))
        val existing = readRecords().singleOrNull { it.model == CardModel.KEYCARD4 && it.key.contentEquals(key) }
        if (existing != null) {
            require(existing.source == KeycardRecordSource.NFC_SETUP)
            return
        }
        add(CardModel.KEYCARD4, key, KeycardRecordSource.NFC_SETUP, label)
    }

    private fun add(model: CardModel, key: ByteArray, source: KeycardRecordSource, label: String?) {
        validatePublicKey(model, key)
        journal?.read()
        val records = readRecords()
        require(
            records.size < MAX_RECORDS &&
                records.none { it.model == model && it.key.contentEquals(key) },
        )
        val resolvedLabel = if (label == null) {
            defaultCardLabel(model, records)
        } else {
            requireNotNull(normalizeCardLabel(label)) { "Invalid card label" }
        }
        write(records + KeycardRecord(key.copyOf(), source, model, resolvedLabel))
    }

    fun rename(key: ByteArray, model: CardModel, label: String): KeycardRecord {
        val normalized = requireNotNull(normalizeCardLabel(label)) { "Invalid card label" }
        journal?.read()
        val records = readRecords()
        val index = records.indexOfFirst { it.model == model && it.key.contentEquals(key) }
        require(index >= 0)
        val updated = records[index].copy(label = normalized)
        val next = records.toMutableList().apply { this[index] = updated }
        write(next)
        return updated
    }

    fun delete(key: ByteArray, model: CardModel? = null) {
        journal?.read()
        val records = readRecords()
        val matches: (KeycardRecord) -> Boolean = { record ->
            record.key.contentEquals(key) && (model == null || record.model == model)
        }
        require(records.any(matches))
        write(records.filterNot(matches))
    }

    fun reset() {
        file.reset(encode(emptyList(), allowNewKey = true))
    }

    private fun write(records: List<KeycardRecord>) {
        file.write(encode(records, allowNewKey = false))
    }

    private fun validatePublicKey(model: CardModel, key: ByteArray) {
        when (model) {
            CardModel.KEYCARD4 -> keycardIdentityBackup(key)
            CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> satochipIdentityBackup(model, key)
        }
    }

    private fun encode(records: List<KeycardRecord>, allowNewKey: Boolean): ByteArray {
        val encodedLabels = records.map { record ->
            val normalized = requireNotNull(normalizeCardLabel(record.label)) { "Invalid card label" }
            val utf8 = normalized.toByteArray(Charsets.UTF_8)
            require(utf8.size in 1..MAX_LABEL_UTF8_BYTES)
            utf8
        }
        val payloadSize = 3 + records.indices.sumOf { RECORD_V2_SIZE + 1 + encodedLabels[it].size }
        val bytes = ByteArray(payloadSize + MAC_SIZE)
        bytes[0] = VERSION_V3
        bytes[1] = (records.size shr 8).toByte()
        bytes[2] = records.size.toByte()
        var offset = 3
        records.forEachIndexed { index, record ->
            bytes[offset] = when (record.model) {
                CardModel.KEYCARD4 -> MODEL_KEYCARD4
                CardModel.SATOCHIP_V0_12 -> MODEL_SATOCHIP_V0_12
                CardModel.SATOCHIP_V0_16 -> MODEL_SATOCHIP_V0_16
            }
            record.key.copyInto(bytes, offset + 1)
            bytes[offset + 34] = when (record.source) {
                KeycardRecordSource.BACKUP -> SOURCE_BACKUP
                KeycardRecordSource.NFC_SETUP -> SOURCE_NFC
                KeycardRecordSource.FIRST_USE_CONFIRMED -> SOURCE_FIRST_USE
            }
            val labelBytes = encodedLabels[index]
            bytes[offset + 35] = labelBytes.size.toByte()
            labelBytes.copyInto(bytes, offset + 36)
            offset += RECORD_V2_SIZE + 1 + labelBytes.size
        }
        check(offset == payloadSize)
        val tag = mac.sign(bytes.copyOf(payloadSize), allowNewKey)
        require(tag.size == MAC_SIZE)
        tag.copyInto(bytes, payloadSize)
        return bytes
    }
}
