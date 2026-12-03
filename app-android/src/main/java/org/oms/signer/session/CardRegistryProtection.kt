package org.oms.signer.session

import java.io.File

internal class CardRegistryProtection(
    private val openStore: CardIdentityStorage,
    private val protectedStore: CardIdentityStorage,
    private val retireOpen: () -> Unit,
    private val retireProtected: () -> Unit,
    private val lockProtected: () -> Unit,
    private val protectedKeyExists: () -> Boolean = { false },
) : CardIdentityStorage {
    private var mode: Boolean? = null
    private var unavailable = false

    @Synchronized fun activate(protected: Boolean) {
        mode = protected
        unavailable = false
        try {
            if (!protected) {
                openStore.read()?.let(::validate)
                retireProtected()
                return
            }
            val saved = protectedStore.read()
            if (saved == null) {
                // The current encrypted card list may predate shared password protection.
                copy(openStore.read(), protectedStore)
            } else {
                validate(saved)
            }
            retireOpen()
        } catch (_: Exception) {
            lockProtected()
            unavailable = true
        }
    }

    @Synchronized fun stage(protected: Boolean) {
        check(mode == !protected && !unavailable)
        copy(current().read(), store(protected))
    }

    @Synchronized fun verifyActive() {
        check(!unavailable)
        checkNotNull(read())
    }

    @Synchronized fun checkAvailable() {
        check(!unavailable)
    }

    @Synchronized fun hasProtectedData(): Boolean = protectedKeyExists()

    @Synchronized fun lock() {
        mode = null
        lockProtected()
    }

    @Synchronized override fun read(): ByteArray? {
        val payload = current().read()
        if (unavailable) {
            if (mode == true) checkNotNull(payload)
            payload?.let(::validate)
            if (mode == true) retireOpen() else retireProtected()
            unavailable = false
        }
        return payload
    }

    @Synchronized override fun write(payload: ByteArray) {
        check(!unavailable)
        validate(payload)
        current().write(payload)
    }

    @Synchronized override fun reset(payload: ByteArray) {
        validate(payload)
        val protected = checkNotNull(mode)
        copy(payload, store(protected))
        if (protected) retireOpen() else retireProtected()
        unavailable = false
    }

    private fun current() = store(checkNotNull(mode) { "Card registry is locked" })

    private fun store(protected: Boolean) = if (protected) protectedStore else openStore

    private fun validate(payload: ByteArray) {
        CardIdentityRegistry(openStore).decodeRecords(payload)
    }

    private fun copy(payload: ByteArray?, target: CardIdentityStorage) {
        val codec = CardIdentityRegistry(openStore)
        val data = codec.encode(payload?.let(codec::decodeRecords).orEmpty())
        target.reset(data)
        check(checkNotNull(target.read()).contentEquals(data))
    }
}

internal fun androidCardRegistryProtection(directory: File): CardRegistryProtection {
    val openFile = AndroidRegistryFile(directory)
    val openCrypto = AndroidCardIdentityCrypto()
    val protectedFile = AndroidRegistryFile(directory, "card-identities.protected")
    val protectedCrypto = AndroidWalletProfileCrypto(cardRecords = true)
    val protectedStorage = EncryptedCardIdentityStorage(protectedFile, object : CardIdentityCrypto {
        override fun hasKeys() = protectedCrypto.hasKeys()
        override fun open(bytes: ByteArray) = protectedCrypto.open(bytes)
        override fun seal(plaintext: ByteArray, allowNewKey: Boolean) =
            protectedCrypto.seal(plaintext, protected = true, newKeys = allowNewKey)
    })
    return CardRegistryProtection(
        EncryptedCardIdentityStorage(openFile, openCrypto),
        protectedStorage,
        retireOpen = { openCrypto.retire(); openFile.retire() },
        retireProtected = { protectedCrypto.retireCardKey(); protectedFile.retire() },
        lockProtected = protectedCrypto::lock,
        protectedKeyExists = protectedCrypto::hasKeys,
    )
}
