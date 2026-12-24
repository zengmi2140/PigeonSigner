package org.oms.signer

import android.app.Instrumentation
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlinx.coroutines.runBlocking
import org.oms.signer.session.AlwaysAllowDeviceAuthenticator
import org.oms.signer.session.AndroidWalletProfileFile
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileCrypto
import org.oms.signer.session.WalletProfileEnvelope
import org.oms.signer.session.WalletProfileRegistry
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartup

private const val PROVIDER = "AndroidKeyStore"

@Suppress("DEPRECATION")
private fun hardware(key: SecretKey, authenticated: Boolean): String {
    val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
        .getKeySpec(key, KeyInfo::class.java) as KeyInfo
    check(key.encoded == null && info.keySize == 256 && info.isUserAuthenticationRequired == authenticated)
    if (authenticated) check(info.isUserAuthenticationRequirementEnforcedBySecureHardware &&
        info.userAuthenticationValidityDurationSeconds == 30)
    if (Build.VERSION.SDK_INT < 31) {
        check(info.isInsideSecureHardware)
        return "hardware"
    }
    return when (info.securityLevel) {
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
        else -> error("Software-backed key")
    }
}

// Product crypto has fixed aliases. Exercise its envelope codec with disposable device keys instead.
private class IsolatedCrypto(private val aes: SecretKey, private val mac: SecretKey) : WalletProfileCrypto {
    private val codec = WalletProfileEnvelope
    private var unlocked = false
    override fun hasKeys() = true
    override fun isProtected(bytes: ByteArray) = codec.isProtected(bytes)
    override fun lock() { unlocked = false }
    override fun openInSession(bytes: ByteArray): ByteArray {
        check(!isProtected(bytes) || unlocked)
        return open(bytes)
    }

    override fun open(bytes: ByteArray): ByteArray = when {
        codec.isLegacyV1(bytes) -> codec.openLegacyV1(bytes, aes, mac)
        codec.isV2Open(bytes) -> codec.openV2Open(bytes, aes, mac)
        else -> {
            val result = codec.openV2Protected(bytes, aes)
            result.dek.fill(0)
            result.mak.fill(0)
            unlocked = true
            result.plaintext
        }
    }

    override fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean): ByteArray {
        if (!protected) return codec.sealV2Open(plaintext, aes, mac)
        check(newKeys)
        val dek = ByteArray(32)
        val mak = ByteArray(32)
        return try {
            val random = SecureRandom()
            random.nextBytes(dek)
            random.nextBytes(mak)
            codec.sealV2ProtectedNew(plaintext, aes, dek, mak).bytes.also { unlocked = true }
        } finally {
            dek.fill(0)
            mak.fill(0)
        }
    }
}

/** No activity, user authentication, production file writes or production key mutations. */
internal fun checkIsolatedProfileStorage(test: Instrumentation): String = runBlocking {
    val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
    val prefix = "androidTest.profiles." + UUID.randomUUID()
    val aesAlias = prefix + ".aes"
    val macAlias = prefix + ".mac"
    check(!store.containsAlias(aesAlias) && !store.containsAlias(macAlias))
    val directory = Files.createTempDirectory(test.targetContext.cacheDir.toPath(), "profile-check-").toFile()
    try {
        val aes = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(KeyGenParameterSpec.Builder(aesAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        val mac = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER).apply {
            init(KeyGenParameterSpec.Builder(macAlias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKey()
        val levels = "AES=" + hardware(aes, false) + " HMAC=" + hardware(mac, false)
        val fixture = publicSignetEnrollment()
        val first = WalletProfile(UUID.randomUUID(), "Signet A", fixture.account, fixture.binding, 1L)
        val second = first.copy(profileId = UUID.randomUUID(), name = "Signet B", colorSlot = 1)
        val file = AndroidWalletProfileFile { directory }
        fun replace(bytes: ByteArray) {
            file.beginWrite(false)
            check(file.replaceAndReadBack(bytes).contentEquals(bytes))
            file.commit()
        }
        // This authenticator belongs exclusively to the temporary registry.
        fun registry() = WalletProfileRegistry(test.targetContext::getString, file, IsolatedCrypto(aes, mac),
            AlwaysAllowDeviceAuthenticator, { it == fixture.binding })
        val codec = WalletProfileEnvelope
        val initial = registry()
        check(initial.rebuild().profiles.isEmpty())
        initial.add(first)
        initial.add(second)
        initial.reorder(first.account.network, listOf(second.profileId, first.profileId))
        val expected = listOf(second, first)
        check(registry().openIfUnprotected()?.profiles == expected)
        val open = checkNotNull(file.read())
        val payload = codec.openV2Open(open, aes, mac)
        val legacy = codec.sealLegacyV1(payload, aes, mac)
        replace(legacy)
        val migrating = registry()
        check(migrating.openIfUnprotected() == null && checkNotNull(file.read()).contentEquals(legacy))
        check(migrating.unlock().profiles == expected)
        val protected = checkNotNull(file.read())
        check(codec.isV2Protected(protected) && registry().unlock().profiles == expected)
        fun flip(bytes: ByteArray, index: Int) = bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
        // Modify only the temporary file. A rejected read must not rewrite it or silently return an empty list.
        for (bad in listOf(flip(open, open.lastIndex), flip(open, 18), flip(open, 4),
                flip(protected, protected.lastIndex), flip(protected, 5))) {
            replace(bad)
            val startup = WalletProfileStartup(registry())
            startup.checkPresence()
            if (startup.state.value.stage == WalletProfileStage.Locked) startup.unlock()
            check(startup.state.value.stage == WalletProfileStage.Failed)
            check(checkNotNull(file.read()).contentEquals(bad))
        }
        check(registry().rebuild().profiles.isEmpty())
        check(registry().openIfUnprotected()?.profiles?.isEmpty() == true)
        registry().add(first)
        check(registry().openIfUnprotected()?.profiles == listOf(first))
        "PASS: isolated $levels; reorder, V1 migration, MAC/body/header rejection, mode downgrade rejection, rebuild; simulated auth"
    } finally {
        try {
            store.deleteEntry(aesAlias)
        } finally {
            try { store.deleteEntry(macAlias) } finally { check(directory.deleteRecursively()) }
        }
        check(!store.containsAlias(aesAlias) && !store.containsAlias(macAlias))
    }
}

internal fun checkProfileWrappingKey(): String {
    val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
    val key = store.getKey("oms_wallet_profiles_auth_kek_v2", null) as SecretKey
    check(key.algorithm == KeyProperties.KEY_ALGORITHM_AES)
    return hardware(key, true)
}

// The authenticated test never writes to the product registry or registers a card.
private class FixtureKey(private val store: KeyStore, private val alias: String) : WalletProfileCrypto {
    private val envelope = WalletProfileEnvelope
    private var session: WalletProfileEnvelope.OpenedProtected? = null
    override fun hasKeys() = store.containsAlias(alias)
    override fun isProtected(bytes: ByteArray): Boolean {
        check(envelope.isV2Protected(bytes))
        return true
    }
    fun key() = store.getKey(alias, null) as SecretKey
    override fun open(bytes: ByteArray): ByteArray {
        lock()
        val value = envelope.openV2Protected(bytes, key())
        session = value
        return value.plaintext
    }
    override fun openInSession(bytes: ByteArray): ByteArray {
        val value = checkNotNull(session)
        return envelope.openV2ProtectedReuse(bytes, value.dek, value.mak, value.wrappedBlock)
    }
    override fun seal(plaintext: ByteArray, protected: Boolean, newKeys: Boolean): ByteArray {
        check(protected)
        if (!newKeys) {
            val value = checkNotNull(session)
            return envelope.sealV2ProtectedReuse(plaintext, value.dek, value.mak, value.wrappedBlock)
        }
        check(!hasKeys() && Build.VERSION.SDK_INT >= 30)
        val kek = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true).setUserAuthenticationParameters(30,
                    KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG).build())
        }.generateKey()
        val dek = ByteArray(32)
        val mak = ByteArray(32)
        return try {
            val random = SecureRandom()
            random.nextBytes(dek)
            random.nextBytes(mak)
            val bytes = envelope.sealV2ProtectedNew(plaintext, kek, dek, mak).bytes
            check(open(bytes).contentEquals(plaintext))
            bytes
        } finally {
            dek.fill(0)
            mak.fill(0)
        }
    }
    override fun lock() {
        session?.let { it.dek.fill(0); it.mak.fill(0); it.plaintext.fill(0); it.wrappedBlock.fill(0) }
        session = null
    }
}

internal fun checkIsolatedAuth(
    test: Instrumentation, phase: String, expectedId: UUID?, fixture: org.oms.signer.session.WalletEnrollmentResult,
): String = runBlocking {
    val id = expectedId ?: UUID.randomUUID()
    val alias = "androidTest.auth.$id"
    val dir = java.io.File(test.targetContext.noBackupFilesDir, alias)
    val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
    val crypto = FixtureKey(store, alias)
    if (phase == "create") check(!crypto.hasKeys() && dir.mkdir())
    else check(dir.isDirectory && crypto.hasKeys())
    val file = AndroidWalletProfileFile { dir }
    val noPrompt = object : org.oms.signer.session.DeviceAuthenticator {
        override fun authenticate(title: String, description: String, onResult: (org.oms.signer.session.DeviceAuthResult) -> Unit) {
            error("Unexpected second authentication in the same foreground session")
        }
    }
    val registry = WalletProfileRegistry(test.targetContext::getString, file, crypto, noPrompt,
        { it == fixture.binding }, preferenceProtected = { true })
    val first = WalletProfile(id, "160-UI-TEST-Signet", fixture.account, fixture.binding, 1L)
    val renamed = first.copy(name = "160-UI-TEST-Renamed")
    var passed = false
    try {
        check(registry.openIfUnprotected() == null)
        when (phase) {
            "create" -> check(registry.add(first).single() == first)
            "rename" -> {
                check(registry.resumeProtectedSession().profiles.single() == first)
                val before = checkNotNull(file.read())
                check(registry.rename(id, renamed.name).single() == renamed)
                check(!before.contentEquals(file.read()))
            }
            "verify" -> check(registry.resumeProtectedSession().profiles.single() == renamed)
            else -> error("Unknown phase")
        }
        check(WalletProfileEnvelope.isV2Protected(checkNotNull(file.read())))
        val level = hardware(crypto.key(), true)
        val productLevel = checkProfileWrappingKey()
        test.sendStatus(1, android.os.Bundle().apply { putString("fixture_id", id.toString()) })
        passed = true
        "PASS: protected public Signet fixture $phase, KEK=$level, product KEK=$productLevel, isolated"
    } finally {
        registry.lock()
        if (phase == "verify" || !passed) {
            store.deleteEntry(alias)
            check(dir.deleteRecursively() && !crypto.hasKeys())
        }
    }
}
