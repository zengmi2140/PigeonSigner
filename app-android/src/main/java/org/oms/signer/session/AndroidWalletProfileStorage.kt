package org.oms.signer.session

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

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

internal class AndroidWalletProfileCrypto : WalletProfileCrypto {
    override fun hasKeys(): Boolean {
        val store = keyStore()
        return store.containsAlias(AES_ALIAS) || store.containsAlias(MAC_ALIAS)
    }

    override fun open(bytes: ByteArray): ByteArray {
        val store = keyStore()
        return WalletProfileEnvelope.open(bytes, key(store, AES_ALIAS), key(store, MAC_ALIAS))
    }

    override fun seal(plaintext: ByteArray, newKeys: Boolean): ByteArray {
        val store = keyStore()
        if (newKeys) generateKeys(store)
        return WalletProfileEnvelope.seal(plaintext, key(store, AES_ALIAS), key(store, MAC_ALIAS))
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @Suppress("DEPRECATION")
    private fun key(store: KeyStore, alias: String): SecretKey {
        val key = checkNotNull(store.getKey(alias, null) as? SecretKey)
        val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val hardware = if (Build.VERSION.SDK_INT >= 31) {
            info.securityLevel in setOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_STRONGBOX)
        } else info.isInsideSecureHardware
        check(hardware && info.isUserAuthenticationRequired && info.isUserAuthenticationRequirementEnforcedBySecureHardware)
        check(info.userAuthenticationValidityDurationSeconds == AUTH_SECONDS)
        return key
    }

    private fun generateKeys(store: KeyStore) {
        store.deleteEntry(AES_ALIAS)
        store.deleteEntry(MAC_ALIAS)
        generate(KeyProperties.KEY_ALGORITHM_AES, KeyGenParameterSpec.Builder(
            AES_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE))
        generate(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KeyGenParameterSpec.Builder(
            MAC_ALIAS, KeyProperties.PURPOSE_SIGN,
        ).setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256))
    }

    @Suppress("DEPRECATION")
    private fun generate(algorithm: String, builder: KeyGenParameterSpec.Builder) {
        builder.setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setUserAuthenticationParameters(
                AUTH_SECONDS, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG,
            )
        } else {
            builder.setUserAuthenticationValidityDurationSeconds(AUTH_SECONDS)
        }
        KeyGenerator.getInstance(algorithm, PROVIDER).apply { init(builder.build()) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val AES_ALIAS = "oms_wallet_profiles_aes_v1"
        const val MAC_ALIAS = "oms_wallet_profiles_hmac_v1"
        const val AUTH_SECONDS = 30
    }
}

internal object WalletProfileEnvelope {
    private const val IV_SIZE = 12
    private const val MAC_SIZE = 32
    private const val GCM_TAG_BITS = 128
    private val header = byteArrayOf(0x4F, 0x4D, 0x53, 0x57, 1)

    fun open(bytes: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
        check(bytes.size in (header.size + IV_SIZE + GCM_TAG_BITS / 8 + MAC_SIZE)..MAX_FILE_BYTES)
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

    fun seal(plaintext: ByteArray, aesKey: SecretKey, macKey: SecretKey): ByteArray {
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
