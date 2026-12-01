package org.oms.signer.session

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.validateCardIdentityKey
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

internal interface RegistryFile {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun reset(bytes: ByteArray)
}

internal interface CardIdentityCrypto {
    fun open(bytes: ByteArray): ByteArray
    fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray
    fun hasKeys(): Boolean = false
}

internal interface CardIdentityStorage {
    fun read(): ByteArray?
    fun write(payload: ByteArray)
    fun reset(payload: ByteArray)
}

internal class EncryptedCardIdentityStorage(
    private val file: RegistryFile,
    private val crypto: CardIdentityCrypto,
) : CardIdentityStorage {
    override fun read(): ByteArray? {
        val raw = file.read()
        if (raw == null) check(!crypto.hasKeys()) { "Missing card registry file" }
        return raw?.let(crypto::open)
    }

    override fun write(payload: ByteArray) = file.write(crypto.seal(payload, allowNewKey = false))

    override fun reset(payload: ByteArray) = file.reset(crypto.seal(payload, allowNewKey = true))
}

internal object CardIdentityEnvelope {
    private const val IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    val header = byteArrayOf(0x4F, 0x4D, 0x53, 0x43, 1) // "OMSC\x01"

    fun matches(bytes: ByteArray): Boolean =
        bytes.size >= header.size && bytes.copyOfRange(0, header.size).contentEquals(header)

    fun open(bytes: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        require(bytes.size in (header.size + IV_SIZE + GCM_TAG_BITS / 8 + MAC_SIZE)..MAX_CARD_REGISTRY_BYTES)
        val body = bytes.copyOfRange(0, bytes.size - MAC_SIZE)
        val tag = bytes.copyOfRange(body.size, bytes.size)
        val expectedTag = Mac.getInstance("HmacSHA256").apply { init(macKey) }.doFinal(body)
        require(MessageDigest.isEqual(tag, expectedTag)) { "Card registry MAC verification failed" }
        require(body.copyOfRange(0, header.size).contentEquals(header))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = body.copyOfRange(header.size, header.size + IV_SIZE)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header)
        return cipher.doFinal(body, header.size + IV_SIZE, body.size - header.size - IV_SIZE)
    }

    fun seal(plaintext: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey)
        cipher.updateAAD(header)
        val iv = cipher.iv
        require(iv.size == IV_SIZE)
        val body = header + iv + cipher.doFinal(plaintext)
        val tag = Mac.getInstance("HmacSHA256").apply { init(macKey) }.doFinal(body)
        require(tag.size == MAC_SIZE)
        val sealed = body + tag
        require(sealed.size <= MAX_CARD_REGISTRY_BYTES)
        return sealed
    }
}

internal class AndroidCardIdentityCrypto : CardIdentityCrypto {
    override fun hasKeys(): Boolean = keyStore().let { it.containsAlias(AES_ALIAS) || it.containsAlias(MAC_ALIAS) }

    fun retire() = keyStore().let { store ->
        store.deleteEntry(AES_ALIAS)
        store.deleteEntry(MAC_ALIAS)
    }

    override fun open(bytes: ByteArray): ByteArray {
        require(CardIdentityEnvelope.matches(bytes))
        val store = keyStore()
        val aesKey = existingKey(store, AES_ALIAS) ?: error("Missing card registry AES key")
        val macKey = existingKey(store, MAC_ALIAS) ?: error("Missing card registry HMAC key")
        return CardIdentityEnvelope.open(bytes, aesKey, macKey)
    }

    override fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray {
        val store = keyStore()
        val (aesKey, macKey) = if (allowNewKey) {
            store.deleteEntry(AES_ALIAS)
            store.deleteEntry(MAC_ALIAS)
            generateKeys()
        } else {
            val existingAes = existingKey(store, AES_ALIAS)
            val existingMac = existingKey(store, MAC_ALIAS)
            if (existingAes != null && existingMac != null) {
                existingAes to existingMac
            } else {
                check(!store.containsAlias(AES_ALIAS) && !store.containsAlias(MAC_ALIAS)) {
                    "Incomplete card registry key pair"
                }
                generateKeys()
            }
        }
        return CardIdentityEnvelope.seal(plaintext, aesKey, macKey)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @Suppress("DEPRECATION")
    private fun existingKey(store: KeyStore, alias: String): SecretKey? {
        val key = store.getKey(alias, null) as? SecretKey ?: return null
        val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val hardware = if (Build.VERSION.SDK_INT >= 31) {
            info.securityLevel in setOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_STRONGBOX)
        } else info.isInsideSecureHardware
        check(hardware && !info.isUserAuthenticationRequired)
        return key
    }

    private fun generateKeys(): Pair<SecretKey, SecretKey> {
        val aesGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        aesGen.init(
            KeyGenParameterSpec.Builder(
                AES_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        val macGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER)
        macGen.init(
            KeyGenParameterSpec.Builder(
                MAC_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            ).setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return aesGen.generateKey() to macGen.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val AES_ALIAS = "oms_card_registry_aes_v2"
        const val MAC_ALIAS = "oms_card_registry_hmac_v2"
    }
}

internal class AndroidRegistryFile(private val directory: File?, name: String = "card-identities") : RegistryFile {
    private val name = name
    private val path get() = File(checkNotNull(directory), name)
    private val backup get() = File(checkNotNull(directory), "$name.bak")
    private val pending get() = File(checkNotNull(directory), "$name.pending")
    private val atomic get() = AtomicFile(path)

    override fun read(): ByteArray? {
        check(path.parentFile?.isDirectory == true && path.parentFile?.canRead() == true)
        check(!pending.exists())
        return readCommitted()
    }

    private fun readCommitted(): ByteArray? {
        if (!path.exists() && !backup.exists()) return null
        return atomic.openRead().use { input ->
            val bytes = ByteArray(MAX_CARD_REGISTRY_BYTES + 1)
            var length = 0
            while (length < bytes.size) {
                val count = input.read(bytes, length, bytes.size - length)
                if (count < 0) break
                check(count > 0)
                length += count
            }
            check(length <= MAX_CARD_REGISTRY_BYTES)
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

    fun retire() {
        atomic.delete()
        check(!backup.exists() || backup.delete())
        check(!pending.exists() || pending.delete())
        check(!path.exists())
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
        syncStorageDirectory(path)
        check(pending.delete())
        syncStorageDirectory(path)
    }
}

private const val MAX_RECORDS = 128
private const val MAX_LABEL_UTF8_BYTES = 96
private const val RECORD_HEADER_SIZE = 36
private const val RECORD_MAX_SIZE = RECORD_HEADER_SIZE + MAX_LABEL_UTF8_BYTES + 1
private const val MAC_SIZE = 32
internal const val MAX_CARD_REGISTRY_BYTES = 256 + MAX_RECORDS * RECORD_MAX_SIZE + MAC_SIZE
private const val CARD_COLORS = 3
private const val VERSION_V4: Byte = 4
private const val VERSION_V3: Byte = 3
private const val MODEL_KEYCARD4: Byte = 1
private const val MODEL_SATOCHIP_V0_12: Byte = 2
private const val MODEL_SATOCHIP_V0_16: Byte = 3
private const val SOURCE_BACKUP: Byte = 1
private const val SOURCE_NFC: Byte = 2
private const val SOURCE_FIRST_USE: Byte = 3

internal const val CARD_LABEL_MAX_LENGTH = 24

enum class CardIdentityRecordSource { BACKUP, NFC_SETUP, FIRST_USE_CONFIRMED }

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

internal fun defaultCardLabel(model: CardModel, existing: List<CardIdentityRecord>): String {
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

data class CardIdentityRecord(
    val key: ByteArray,
    val source: CardIdentityRecordSource = CardIdentityRecordSource.BACKUP,
    val model: CardModel = CardModel.KEYCARD4,
    val label: String = "",
    val colorSlot: Int = 0,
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
class CardIdentityRegistry internal constructor(
    private val storage: CardIdentityStorage,
    private val journal: KeycardSetupJournal? = null,
) {
    internal constructor(file: RegistryFile, crypto: CardIdentityCrypto, journal: KeycardSetupJournal? = null) :
        this(EncryptedCardIdentityStorage(file, crypto), journal)

    internal constructor(file: RegistryFile, journal: KeycardSetupJournal? = null) :
        this(file, AndroidCardIdentityCrypto(), journal)

    fun read(): List<CardIdentityRecord> = readFor(CardModel.KEYCARD4)

    fun readAll(): List<CardIdentityRecord> {
        val pending = journal?.read()?.copyOfRange(0, 33)
        return readRecords().filterNot { record ->
            record.model == CardModel.KEYCARD4 && pending != null && record.key.contentEquals(pending)
        }
    }

    fun readFor(model: CardModel): List<CardIdentityRecord> = readAll().filter { it.model == model }

    fun readSatochip(): List<SatochipRegistration> = readAll()
        .filter { it.model == CardModel.SATOCHIP_V0_12 || it.model == CardModel.SATOCHIP_V0_16 }
        .map { SatochipRegistration(it.model, it.key.copyOf()) }

    fun nextDefaultLabel(model: CardModel): String = runCatching {
        defaultCardLabel(model, readRecords())
    }.getOrDefault("${defaultCardPrefix(model)} #1")

    private fun readRecords(): List<CardIdentityRecord> = storage.read()?.let(::decodeRecords).orEmpty()

    internal fun decodeRecords(payload: ByteArray): List<CardIdentityRecord> {
        require(payload.size >= 3)
        val version = payload[0]
        require(version == VERSION_V3 || version == VERSION_V4)
        val count = ((payload[1].toInt() and 0xff) shl 8) or (payload[2].toInt() and 0xff)
        require(count <= MAX_RECORDS)
        val payloadSize = payload.size
        val records = mutableListOf<CardIdentityRecord>()
        var offset = 3
        repeat(count) { index ->
            require(offset + RECORD_HEADER_SIZE <= payloadSize)
            val model = decodeModel(payload[offset])
            val key = payload.copyOfRange(offset + 1, offset + 34)
            val source = decodeSource(payload[offset + 34])
            val labelLen = payload[offset + 35].toInt() and 0xff
            require(labelLen in 1..MAX_LABEL_UTF8_BYTES)
            val labelStart = offset + RECORD_HEADER_SIZE
            val labelEnd = labelStart + labelLen
            require(labelEnd <= payloadSize)
            val rawLabel = payload.decodeToString(labelStart, labelEnd, throwOnInvalidSequence = true)
            val label = normalizeCardLabel(rawLabel) ?: error("Invalid card label")
            require(label == rawLabel)
            validatePublicKey(model, key)
            offset = labelEnd
            val slot = if (version == VERSION_V4) {
                require(offset < payloadSize)
                payload[offset++].toInt().also { require(it in 0 until CARD_COLORS) }
            } else index % CARD_COLORS
            records += CardIdentityRecord(key, source, model, label, slot)
        }
        require(offset == payloadSize)
        require(records.map { it.model to it.keyHex }.distinct().size == records.size)
        return records
    }

    private fun decodeModel(code: Byte): CardModel = when (code) {
        MODEL_KEYCARD4 -> CardModel.KEYCARD4
        MODEL_SATOCHIP_V0_12 -> CardModel.SATOCHIP_V0_12
        MODEL_SATOCHIP_V0_16 -> CardModel.SATOCHIP_V0_16
        else -> error("Unknown card model")
    }

    private fun decodeSource(code: Byte): CardIdentityRecordSource = when (code) {
        SOURCE_BACKUP -> CardIdentityRecordSource.BACKUP
        SOURCE_NFC -> CardIdentityRecordSource.NFC_SETUP
        SOURCE_FIRST_USE -> CardIdentityRecordSource.FIRST_USE_CONFIRMED
        else -> error("Unknown registration source")
    }

    fun addFromBackup(key: ByteArray, model: CardModel = CardModel.KEYCARD4, label: String? = null) {
        add(model, key, CardIdentityRecordSource.BACKUP, label)
    }

    fun addSatochipConfirmed(
        model: CardModel,
        key: ByteArray,
        source: CardIdentityRecordSource,
        label: String? = null,
    ) {
        require(model == CardModel.SATOCHIP_V0_12 || model == CardModel.SATOCHIP_V0_16)
        add(model, key, source, label)
    }

    fun addFirstUseConfirmed(model: CardModel, key: ByteArray, label: String? = null) {
        add(model, key, CardIdentityRecordSource.FIRST_USE_CONFIRMED, label)
    }

    @Synchronized fun addFromNfc(key: ByteArray, label: String? = null) {
        validateCardIdentityKey(key)
        val pending = journal?.read()
        require(pending != null && pending.copyOfRange(0, 33).contentEquals(key))
        val existing = readRecords().singleOrNull { it.model == CardModel.KEYCARD4 && it.key.contentEquals(key) }
        if (existing != null) {
            require(existing.source == CardIdentityRecordSource.NFC_SETUP)
            return
        }
        add(CardModel.KEYCARD4, key, CardIdentityRecordSource.NFC_SETUP, label)
    }

    @Synchronized private fun add(model: CardModel, key: ByteArray, source: CardIdentityRecordSource, label: String?) {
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
        val slot = (0 until CARD_COLORS).firstOrNull { slot -> records.none { it.colorSlot == slot } }
            ?: (records.size % CARD_COLORS)
        write(records + CardIdentityRecord(key.copyOf(), source, model, resolvedLabel, slot))
    }

    @Synchronized fun rename(key: ByteArray, model: CardModel, label: String): CardIdentityRecord {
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

    @Synchronized fun delete(key: ByteArray, model: CardModel? = null) {
        journal?.read()
        val records = readRecords()
        val matches: (CardIdentityRecord) -> Boolean = { record ->
            record.key.contentEquals(key) && (model == null || record.model == model)
        }
        require(records.any(matches))
        write(records.filterNot(matches))
    }

    @Synchronized fun reset() {
        check(journal?.read() == null) { "Card setup is pending" }
        storage.reset(encode(emptyList()))
    }

    private fun write(records: List<CardIdentityRecord>) {
        storage.write(encode(records))
    }

    private fun validatePublicKey(@Suppress("UNUSED_PARAMETER") model: CardModel, key: ByteArray) {
        validateCardIdentityKey(key)
    }

    internal fun encode(records: List<CardIdentityRecord>): ByteArray {
        val encodedLabels = records.map { record ->
            val normalized = requireNotNull(normalizeCardLabel(record.label)) { "Invalid card label" }
            val utf8 = normalized.toByteArray(Charsets.UTF_8)
            require(utf8.size in 1..MAX_LABEL_UTF8_BYTES)
            utf8
        }
        val payloadSize = 3 + records.indices.sumOf { RECORD_HEADER_SIZE + encodedLabels[it].size + 1 }
        val payload = ByteArray(payloadSize)
        payload[0] = VERSION_V4
        payload[1] = (records.size shr 8).toByte()
        payload[2] = records.size.toByte()
        var offset = 3
        records.forEachIndexed { index, record ->
            payload[offset] = when (record.model) {
                CardModel.KEYCARD4 -> MODEL_KEYCARD4
                CardModel.SATOCHIP_V0_12 -> MODEL_SATOCHIP_V0_12
                CardModel.SATOCHIP_V0_16 -> MODEL_SATOCHIP_V0_16
            }
            record.key.copyInto(payload, offset + 1)
            payload[offset + 34] = when (record.source) {
                CardIdentityRecordSource.BACKUP -> SOURCE_BACKUP
                CardIdentityRecordSource.NFC_SETUP -> SOURCE_NFC
                CardIdentityRecordSource.FIRST_USE_CONFIRMED -> SOURCE_FIRST_USE
            }
            val labelBytes = encodedLabels[index]
            payload[offset + 35] = labelBytes.size.toByte()
            labelBytes.copyInto(payload, offset + 36)
            offset += RECORD_HEADER_SIZE + labelBytes.size
            require(record.colorSlot in 0 until CARD_COLORS)
            payload[offset++] = record.colorSlot.toByte()
        }
        check(offset == payloadSize)
        return payload
    }
}
