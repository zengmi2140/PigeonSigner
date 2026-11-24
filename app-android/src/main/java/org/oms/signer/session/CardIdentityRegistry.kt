package org.oms.signer.session

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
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

internal interface RegistryMacProvider {
    fun sign(payload: ByteArray, allowNewKey: Boolean): ByteArray
    fun verify(payload: ByteArray, tag: ByteArray): Boolean
}

internal interface CardIdentityCrypto {
    fun open(bytes: ByteArray): ByteArray
    fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray
}

internal class MacOnlyCardIdentityCrypto(private val mac: RegistryMacProvider) : CardIdentityCrypto {
    override fun open(bytes: ByteArray): ByteArray {
        require(bytes.size >= 3 + MAC_SIZE)
        val payloadSize = bytes.size - MAC_SIZE
        val payload = bytes.copyOf(payloadSize)
        require(mac.verify(payload, bytes.copyOfRange(payloadSize, bytes.size))) {
            "Card registry MAC verification failed"
        }
        return payload
    }

    override fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray {
        val tag = mac.sign(plaintext, allowNewKey)
        require(tag.size == MAC_SIZE)
        return plaintext + tag
    }
}

internal object CardIdentityEnvelope {
    private const val IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    val header = byteArrayOf(0x4F, 0x4D, 0x53, 0x43, 1) // "OMSC\x01"

    fun matches(bytes: ByteArray): Boolean =
        bytes.size >= header.size && bytes.copyOfRange(0, header.size).contentEquals(header)

    fun open(bytes: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        require(bytes.size in (header.size + IV_SIZE + GCM_TAG_BITS / 8 + MAC_SIZE)..MAX_REGISTRY_BYTES)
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
        require(sealed.size <= MAX_REGISTRY_BYTES)
        return sealed
    }
}

internal class AndroidCardIdentityCrypto(
    private val legacyMac: RegistryMacProvider = AndroidKeystoreMacProvider(),
) : CardIdentityCrypto {
    override fun open(bytes: ByteArray): ByteArray {
        if (!CardIdentityEnvelope.matches(bytes)) {
            return MacOnlyCardIdentityCrypto(legacyMac).open(bytes)
        }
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
private const val MAX_REGISTRY_BYTES = 128 + MAX_RECORDS * RECORD_V3_MAX_SIZE + MAC_SIZE
private const val VERSION_V2: Byte = 2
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
    private val file: RegistryFile,
    private val crypto: CardIdentityCrypto,
    private val journal: KeycardSetupJournal? = null,
) {
    internal constructor(file: RegistryFile, mac: RegistryMacProvider, journal: KeycardSetupJournal? = null) :
        this(file, MacOnlyCardIdentityCrypto(mac), journal)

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

    private fun readRecords(): List<CardIdentityRecord> {
        val raw = file.read() ?: return emptyList()
        val payload = crypto.open(raw)
        require(payload.size >= 3)
        val version = payload[0]
        require(version == VERSION_V2 || version == VERSION_V3)
        val count = ((payload[1].toInt() and 0xff) shl 8) or (payload[2].toInt() and 0xff)
        require(count <= MAX_RECORDS)
        val payloadSize = payload.size
        val records = mutableListOf<CardIdentityRecord>()
        if (version == VERSION_V2) {
            require(payloadSize == 3 + count * RECORD_V2_SIZE)
            for (index in 0 until count) {
                val offset = 3 + index * RECORD_V2_SIZE
                val model = decodeModel(payload[offset])
                val key = payload.copyOfRange(offset + 1, offset + 34)
                val source = decodeSource(payload[offset + 34])
                validatePublicKey(model, key)
                val migratedLabel = defaultCardLabel(model, records)
                records += CardIdentityRecord(key, source, model, migratedLabel)
            }
        } else {
            var offset = 3
            repeat(count) {
                require(offset + RECORD_V2_SIZE + 1 <= payloadSize)
                val model = decodeModel(payload[offset])
                val key = payload.copyOfRange(offset + 1, offset + 34)
                val source = decodeSource(payload[offset + 34])
                val labelLen = payload[offset + 35].toInt() and 0xff
                require(labelLen in 1..MAX_LABEL_UTF8_BYTES)
                val labelStart = offset + RECORD_V2_SIZE + 1
                val labelEnd = labelStart + labelLen
                require(labelEnd <= payloadSize)
                val rawLabel = payload.copyOfRange(labelStart, labelEnd).toString(Charsets.UTF_8)
                val label = normalizeCardLabel(rawLabel) ?: error("Invalid card label")
                require(label == rawLabel)
                validatePublicKey(model, key)
                records += CardIdentityRecord(key, source, model, label)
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

    fun addFromNfc(key: ByteArray, label: String? = null) {
        keycardIdentityBackup(key)
        val pending = journal?.read()
        require(pending != null && pending.copyOfRange(0, 33).contentEquals(key))
        val existing = readRecords().singleOrNull { it.model == CardModel.KEYCARD4 && it.key.contentEquals(key) }
        if (existing != null) {
            require(existing.source == CardIdentityRecordSource.NFC_SETUP)
            return
        }
        add(CardModel.KEYCARD4, key, CardIdentityRecordSource.NFC_SETUP, label)
    }

    private fun add(model: CardModel, key: ByteArray, source: CardIdentityRecordSource, label: String?) {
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
        write(records + CardIdentityRecord(key.copyOf(), source, model, resolvedLabel))
    }

    fun rename(key: ByteArray, model: CardModel, label: String): CardIdentityRecord {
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
        val matches: (CardIdentityRecord) -> Boolean = { record ->
            record.key.contentEquals(key) && (model == null || record.model == model)
        }
        require(records.any(matches))
        write(records.filterNot(matches))
    }

    fun reset() {
        file.reset(encode(emptyList(), allowNewKey = true))
    }

    private fun write(records: List<CardIdentityRecord>) {
        file.write(encode(records, allowNewKey = false))
    }

    private fun validatePublicKey(model: CardModel, key: ByteArray) {
        when (model) {
            CardModel.KEYCARD4 -> keycardIdentityBackup(key)
            CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> satochipIdentityBackup(model, key)
        }
    }

    private fun encode(records: List<CardIdentityRecord>, allowNewKey: Boolean): ByteArray {
        val encodedLabels = records.map { record ->
            val normalized = requireNotNull(normalizeCardLabel(record.label)) { "Invalid card label" }
            val utf8 = normalized.toByteArray(Charsets.UTF_8)
            require(utf8.size in 1..MAX_LABEL_UTF8_BYTES)
            utf8
        }
        val payloadSize = 3 + records.indices.sumOf { RECORD_V2_SIZE + 1 + encodedLabels[it].size }
        val payload = ByteArray(payloadSize)
        payload[0] = VERSION_V3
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
            offset += RECORD_V2_SIZE + 1 + labelBytes.size
        }
        check(offset == payloadSize)
        return crypto.seal(payload, allowNewKey)
    }
}
