package org.oms.signer.session

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class AndroidWalletProfileFile(private val noBackupDirectory: () -> File) : WalletProfileFile {
    private val base get() = File(noBackupDirectory(), "wallet-profiles")
    private val pending get() = File(base.path + ".pending")
    private val presentMarker get() = File(base.path + ".present")

    override fun present(): Boolean {
        val path = base
        check(path.parentFile?.isDirectory == true && path.parentFile?.canRead() == true)
        return path.existsStrictly() || presentMarker.existsStrictly() || pending.existsStrictly() ||
            File(path.path + ".new").existsStrictly() || File(path.path + ".bak").existsStrictly()
    }

    override fun read(): ByteArray? {
        val path = base
        check(!pending.existsStrictly())
        check(!File(path.path + ".new").existsStrictly() && !File(path.path + ".bak").existsStrictly())
        return if (path.existsStrictly()) readBounded(path) else null
    }

    override fun beginWrite(rebuild: Boolean) {
        val path = base
        if (!rebuild || !pending.existsStrictly()) check(pending.createNewFile())
        if (!presentMarker.existsStrictly()) check(presentMarker.createNewFile())
        if (rebuild) {
            // Discard only the staging paths of a previously interrupted update.
            Files.deleteIfExists(File(path.path + ".bak").toPath())
            Files.deleteIfExists(File(path.path + ".new").toPath())
        }
    }

    override fun replaceAndReadBack(bytes: ByteArray): ByteArray {
        val path = base
        val atomic = AtomicFile(path)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        check(!File(path.path + ".new").existsStrictly() && !File(path.path + ".bak").existsStrictly())
        return readBounded(path)
    }

    override fun commit() {
        check(pending.delete())
    }

    override fun replaceProtection(bytes: ByteArray, verify: (ByteArray) -> Unit) {
        val path = base
        val staged = File(path.path + ".protection")
        check(path.existsStrictly() && !pending.existsStrictly())
        try {
            Files.deleteIfExists(staged.toPath())
            check(staged.createNewFile())
            FileOutputStream(staged).use {
                it.write(bytes)
                it.fd.sync()
            }
            verify(readBounded(staged))
            Files.move(staged.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncStorageDirectory(path)
        } finally {
            Files.deleteIfExists(staged.toPath())
        }
    }

    private fun readBounded(path: File): ByteArray = path.inputStream().use { input ->
        val bytes = ByteArray(MAX_FILE_BYTES + 1)
        var size = 0
        while (size < bytes.size) {
            val read = input.read(bytes, size, bytes.size - size)
            if (read < 0) break
            check(read > 0)
            size += read
        }
        check(size <= MAX_FILE_BYTES)
        bytes.copyOf(size)
    }

    private fun File.existsStrictly(): Boolean = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java)
        true
    } catch (_: NoSuchFileException) {
        false
    }
}

internal fun syncStorageDirectory(path: File) {
    val directory = android.system.Os.open(checkNotNull(path.parent), android.system.OsConstants.O_RDONLY, 0)
    try { android.system.Os.fsync(directory) } finally { android.system.Os.close(directory) }
}

internal class AndroidWalletProfileCrypto(private val cardRecords: Boolean = false) : WalletProfileCrypto {
    private val keyLock = Any()
    private val random = SecureRandom()
    private var unlockedDek: ByteArray? = null
    private var unlockedMak: ByteArray? = null
    private var unlockedWrap: ByteArray? = null
    private val authAlias get() = if (cardRecords) "oms_card_registry_auth_kek_v1" else AUTH_KEK_ALIAS

    override fun isProtected(bytes: ByteArray): Boolean {
        if (cardRecords) {
            require(WalletProfileEnvelope.isV2Protected(bytes))
            return true
        }
        return WalletProfileEnvelope.isProtected(bytes)
    }

    override fun hasKeys(): Boolean {
        val store = keyStore()
        if (cardRecords) return store.containsAlias(authAlias)
        return store.containsAlias(OPEN_AES_ALIAS) || store.containsAlias(OPEN_MAC_ALIAS) ||
            store.containsAlias(AUTH_KEK_ALIAS) || store.containsAlias(LEGACY_AES_ALIAS) ||
            store.containsAlias(LEGACY_MAC_ALIAS)
    }

    override fun lock() {
        synchronized(keyLock) {
            unlockedDek?.fill(0)
            unlockedDek = null
            unlockedMak?.fill(0)
            unlockedMak = null
            unlockedWrap?.fill(0)
            unlockedWrap = null
        }
    }

    override fun open(bytes: ByteArray): ByteArray = synchronized(keyLock) { openLocked(bytes) }

    override fun openInSession(bytes: ByteArray): ByteArray = synchronized(keyLock) {
        check(!isProtected(bytes) || (WalletProfileEnvelope.isV2Protected(bytes) && unlockedWrap != null)) { "Wallet profile session is locked" }
        openLocked(bytes)
    }

    private fun openLocked(bytes: ByteArray): ByteArray = when {
        WalletProfileEnvelope.isV2Open(bytes) -> {
            check(!cardRecords)
            val store = keyStore()
            WalletProfileEnvelope.openV2Open(
                bytes,
                existingKey(store, OPEN_AES_ALIAS, requireAuth = false),
                existingKey(store, OPEN_MAC_ALIAS, requireAuth = false),
            )
        }
        WalletProfileEnvelope.isV2Protected(bytes) -> {
            val wrap = unlockedWrap
            if (wrap != null) {
                WalletProfileEnvelope.openV2ProtectedReuse(bytes, checkNotNull(unlockedDek), checkNotNull(unlockedMak), wrap)
            } else {
                val kek = existingKey(keyStore(), authAlias, requireAuth = true)
                val opened = WalletProfileEnvelope.openV2Protected(bytes, kek)
                unlockedDek = opened.dek
                unlockedMak = opened.mak
                unlockedWrap = opened.wrappedBlock
                opened.plaintext
            }
        }
        else -> {
            check(!cardRecords && WalletProfileEnvelope.isLegacyV1(bytes))
            val store = keyStore()
            val plaintext = WalletProfileEnvelope.openLegacyV1(
                bytes,
                existingKey(store, LEGACY_AES_ALIAS, requireAuth = true),
                existingKey(store, LEGACY_MAC_ALIAS, requireAuth = true),
            )
            // Keep the migration unlocked only after legacy auth-required read succeeds; callers re-seal on write.
            plaintext
        }
    }

    override fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean): ByteArray =
        seal(plaintext, protected, newKeys, preservePrevious = false)

    override fun sealProtection(plaintext: ByteArray, protected: Boolean): ByteArray =
        seal(plaintext, protected, newKeys = true, preservePrevious = true)

    private fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean, preservePrevious: Boolean): ByteArray {
        check(protected || !cardRecords)
        val store = keyStore()
        if (!protected) {
            lock()
            if (newKeys) {
                if (preservePrevious) {
                    store.deleteEntry(OPEN_AES_ALIAS)
                    store.deleteEntry(OPEN_MAC_ALIAS)
                } else deleteAllAliases(store)
                generateOpenKeys()
            } else {
                check(store.containsAlias(OPEN_AES_ALIAS) && store.containsAlias(OPEN_MAC_ALIAS))
            }
            return WalletProfileEnvelope.sealV2Open(
                plaintext,
                existingKey(store, OPEN_AES_ALIAS, requireAuth = false),
                existingKey(store, OPEN_MAC_ALIAS, requireAuth = false),
            )
        }
        synchronized(keyLock) {
            if (newKeys) {
                lock()
                if (preservePrevious) store.deleteEntry(authAlias) else deleteAllAliases(store)
                val kek = generateAuthKek()
                val dek = ByteArray(32).also { random.nextBytes(it) }
                val mak = ByteArray(32).also { random.nextBytes(it) }
                val sealed = WalletProfileEnvelope.sealV2ProtectedNew(plaintext, kek, dek, mak)
                unlockedDek = dek
                unlockedMak = mak
                unlockedWrap = sealed.wrappedBlock
                return sealed.bytes
            }
            val dek = checkNotNull(unlockedDek) { "Wallet profile session key is locked" }
            val mak = checkNotNull(unlockedMak) { "Wallet profile session key is locked" }
            val wrap = checkNotNull(unlockedWrap) { "Wallet profile session key is locked" }
            return WalletProfileEnvelope.sealV2ProtectedReuse(plaintext, dek, mak, wrap)
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @Suppress("DEPRECATION")
    private fun existingKey(store: KeyStore, alias: String, requireAuth: Boolean): SecretKey {
        val key = checkNotNull(store.getKey(alias, null) as? SecretKey)
        val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val hardware = if (Build.VERSION.SDK_INT >= 31) {
            info.securityLevel in setOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_STRONGBOX)
        } else info.isInsideSecureHardware
        check(hardware)
        if (requireAuth) {
            check(info.isUserAuthenticationRequired && info.isUserAuthenticationRequirementEnforcedBySecureHardware)
            check(info.userAuthenticationValidityDurationSeconds == AUTH_SECONDS)
        } else {
            check(!info.isUserAuthenticationRequired)
        }
        return key
    }

    private fun deleteAllAliases(store: KeyStore) {
        for (alias in if (cardRecords) listOf(authAlias) else listOf(OPEN_AES_ALIAS, OPEN_MAC_ALIAS, authAlias, LEGACY_AES_ALIAS, LEGACY_MAC_ALIAS)) {
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        }
    }

    override fun retireInactive(protected: Boolean) {
        val store = keyStore()
        check(!cardRecords)
        if (protected) {
            store.deleteEntry(OPEN_AES_ALIAS)
            store.deleteEntry(OPEN_MAC_ALIAS)
        } else store.deleteEntry(authAlias)
        store.deleteEntry(LEGACY_AES_ALIAS)
        store.deleteEntry(LEGACY_MAC_ALIAS)
    }

    fun retireCardKey() {
        check(cardRecords)
        lock()
        keyStore().deleteEntry(authAlias)
    }

    private fun generateOpenKeys() {
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(
                    OPEN_AES_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false).build(),
            )
        }.generateKey()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(
                    OPEN_MAC_ALIAS, KeyProperties.PURPOSE_SIGN,
                ).setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256)
                    .setUserAuthenticationRequired(false).build(),
            )
        }.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun generateAuthKek(): SecretKey {
        val builder = KeyGenParameterSpec.Builder(
            authAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setUserAuthenticationParameters(
                AUTH_SECONDS, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG,
            )
        } else {
            builder.setUserAuthenticationValidityDurationSeconds(AUTH_SECONDS)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(builder.build())
        }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val OPEN_AES_ALIAS = "oms_wallet_profiles_open_aes_v2"
        const val OPEN_MAC_ALIAS = "oms_wallet_profiles_open_hmac_v2"
        const val AUTH_KEK_ALIAS = "oms_wallet_profiles_auth_kek_v2"
        const val LEGACY_AES_ALIAS = "oms_wallet_profiles_aes_v1"
        const val LEGACY_MAC_ALIAS = "oms_wallet_profiles_hmac_v1"
        const val AUTH_SECONDS = 30
    }
}

internal object WalletProfileEnvelope {
    private const val IV_SIZE = 12
    private const val MAC_SIZE = 32
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    private const val KEY_MATERIAL_BYTES = 64 // 32B AES-256 DEK || 32B HMAC-SHA256 MAK
    private const val WRAPPED_BLOCK_SIZE = IV_SIZE + KEY_MATERIAL_BYTES + GCM_TAG_BYTES
    private val headerV1 = byteArrayOf(0x4F, 0x4D, 0x53, 0x57, 1) // "OMSW\x01"
    private val headerV2Open = byteArrayOf(0x4F, 0x4D, 0x53, 0x57, 2, 0) // "OMSW\x02\x00"
    private val headerV2Protected = byteArrayOf(0x4F, 0x4D, 0x53, 0x57, 2, 1) // "OMSW\x02\x01"

    class OpenedProtected(val plaintext: ByteArray, val dek: ByteArray, val mak: ByteArray, val wrappedBlock: ByteArray)
    class SealedProtected(val bytes: ByteArray, val wrappedBlock: ByteArray)

    fun isV2Open(bytes: ByteArray): Boolean =
        bytes.size >= headerV2Open.size && bytes.copyOfRange(0, headerV2Open.size).contentEquals(headerV2Open)

    fun isV2Protected(bytes: ByteArray): Boolean =
        bytes.size >= headerV2Protected.size && bytes.copyOfRange(0, headerV2Protected.size).contentEquals(headerV2Protected)

    fun isLegacyV1(bytes: ByteArray): Boolean =
        bytes.size >= headerV1.size && bytes.copyOfRange(0, headerV1.size).contentEquals(headerV1)

    fun isProtected(bytes: ByteArray): Boolean = when {
        isV2Open(bytes) -> false
        isV2Protected(bytes) || isLegacyV1(bytes) -> true
        else -> error("Unknown wallet profile header")
    }

    fun openLegacyV1(bytes: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray =
        openAuthenticated(bytes, headerV1, aesKey, macKey)

    fun sealLegacyV1(plaintext: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray =
        sealAuthenticated(plaintext, headerV1, aesKey, macKey)

    fun openV2Open(bytes: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray =
        openAuthenticated(bytes, headerV2Open, aesKey, macKey)

    fun sealV2Open(plaintext: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray =
        sealAuthenticated(plaintext, headerV2Open, aesKey, macKey)

    fun sealV2ProtectedNew(plaintext: ByteArray, kek: SecretKey, dek: ByteArray, mak: ByteArray): SealedProtected {
        require(dek.size == 32 && mak.size == 32)
        val combined = dek + mak
        val wrappedBlock = try {
            val wrapCipher = Cipher.getInstance("AES/GCM/NoPadding")
            wrapCipher.init(Cipher.ENCRYPT_MODE, kek)
            wrapCipher.updateAAD(headerV2Protected)
            val wrapIv = wrapCipher.iv
            check(wrapIv.size == IV_SIZE)
            wrapIv + wrapCipher.doFinal(combined)
        } finally {
            Arrays.fill(combined, 0)
        }
        check(wrappedBlock.size == WRAPPED_BLOCK_SIZE)
        val bytes = sealV2ProtectedReuse(plaintext, dek, mak, wrappedBlock)
        return SealedProtected(bytes, wrappedBlock)
    }

    fun sealV2ProtectedReuse(plaintext: ByteArray, dek: ByteArray, mak: ByteArray, wrappedBlock: ByteArray): ByteArray {
        require(dek.size == 32 && mak.size == 32 && wrappedBlock.size == WRAPPED_BLOCK_SIZE)
        val dekSpec = SecretKeySpec(dek, "AES")
        val makSpec = SecretKeySpec(mak, "HmacSHA256")
        val aad = headerV2Protected + wrappedBlock
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, dekSpec)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        val body = aad + iv + cipher.doFinal(plaintext)
        val bytes = body + mac(body, makSpec)
        check(bytes.size <= MAX_FILE_BYTES)
        return bytes
    }

    fun openV2Protected(bytes: ByteArray, kek: SecretKey): OpenedProtected {
        check(bytes.size in (headerV2Protected.size + WRAPPED_BLOCK_SIZE + IV_SIZE + GCM_TAG_BYTES + MAC_SIZE)..MAX_FILE_BYTES)
        check(isV2Protected(bytes))
        val wrapStart = headerV2Protected.size
        val wrapEnd = wrapStart + WRAPPED_BLOCK_SIZE
        val wrappedBlock = bytes.copyOfRange(wrapStart, wrapEnd)
        val unwrapCipher = Cipher.getInstance("AES/GCM/NoPadding")
        unwrapCipher.init(
            Cipher.DECRYPT_MODE,
            kek,
            GCMParameterSpec(GCM_TAG_BITS, wrappedBlock, 0, IV_SIZE),
        )
        unwrapCipher.updateAAD(headerV2Protected)
        val keyMaterial = unwrapCipher.doFinal(wrappedBlock, IV_SIZE, WRAPPED_BLOCK_SIZE - IV_SIZE)
        check(keyMaterial.size == KEY_MATERIAL_BYTES)
        val dek = keyMaterial.copyOfRange(0, 32)
        val mak = keyMaterial.copyOfRange(32, 64)
        Arrays.fill(keyMaterial, 0)
        return try {
            val plaintext = openV2ProtectedReuse(bytes, dek, mak, wrappedBlock)
            OpenedProtected(plaintext, dek, mak, wrappedBlock)
        } catch (error: Exception) {
            Arrays.fill(dek, 0)
            Arrays.fill(mak, 0)
            Arrays.fill(wrappedBlock, 0)
            throw error
        }
    }

    fun openV2ProtectedReuse(bytes: ByteArray, dek: ByteArray, mak: ByteArray, wrappedBlock: ByteArray): ByteArray {
        val aad = headerV2Protected + wrappedBlock
        check(bytes.size in (aad.size + IV_SIZE + GCM_TAG_BYTES + MAC_SIZE)..MAX_FILE_BYTES)
        check(bytes.copyOfRange(0, aad.size).contentEquals(aad))
        return openAuthenticated(bytes, aad, SecretKeySpec(dek, "AES"), SecretKeySpec(mak, "HmacSHA256"))
    }

    private fun openAuthenticated(bytes: ByteArray, header: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        check(bytes.size in (header.size + IV_SIZE + GCM_TAG_BYTES + MAC_SIZE)..MAX_FILE_BYTES)
        val body = bytes.copyOfRange(0, bytes.size - MAC_SIZE)
        val tag = bytes.copyOfRange(body.size, bytes.size)
        check(MessageDigest.isEqual(tag, mac(body, macKey)))
        check(body.copyOfRange(0, header.size).contentEquals(header))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = body.copyOfRange(header.size, header.size + IV_SIZE)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header)
        return cipher.doFinal(body, header.size + IV_SIZE, body.size - header.size - IV_SIZE)
    }

    private fun sealAuthenticated(plaintext: ByteArray, header: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey)
        cipher.updateAAD(header)
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        val body = header + iv + cipher.doFinal(plaintext)
        val bytes = body + mac(body, macKey)
        check(bytes.size <= MAX_FILE_BYTES)
        return bytes
    }

    private fun mac(bytes: ByteArray, key: SecretKey): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes)
}

private const val MAX_FILE_BYTES = 1024 * 1024
