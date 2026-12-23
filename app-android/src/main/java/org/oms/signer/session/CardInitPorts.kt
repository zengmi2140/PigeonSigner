package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardEntropyHandle
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitGeneration
import org.oms.signer.bindings.CardInitInspection
import org.oms.signer.bindings.CardInitMaterial
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitSession
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.CardSetupSession
import org.oms.signer.bindings.KeycardWalletSetup
import org.oms.signer.bindings.KeycardWalletStatus
import org.oms.signer.bindings.PassphraseInput
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.fetchKeycardCardEntropy
import org.oms.signer.bindings.inspectInitializationCardAuto
import org.oms.signer.bindings.inspectInitializationCardForModel
import org.oms.signer.bindings.inspectSatochipInitWithIdentity

internal data class CardInitIdentityInspection(
    val inspection: CardInitInspection,
    val identityStatus: SatochipIdentityStatus? = null,
    val identityPublicKey: ByteArray? = null,
)

/** Narrow seams over the generated initialization objects; the JVM checks drive the flow with fakes. */
internal interface CardInitPorts {
    fun verifyInterruptedWrite(channel: CardChannel, pin: PendingCardPin, recovery: CardSetupRecovery): Boolean =
        error("write readback unavailable")
    /** Reads the card's 32 bytes; Keycard only, and a failure never falls back to phone. */
    fun fetchCardEntropy(channel: CardChannel): CardEntropyPort = error("unsupported profile")
    /** Mixed generation from those bytes; the handle is consumed and fixed at 24 words. */
    fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort = error("unsupported profile")
    fun backupEntry(): CardInitBackupPort
    fun satochipRegistry(): List<SatochipRegistration> = emptyList()
    fun registerSatochipSetup(model: CardModel, key: ByteArray, label: String? = null): Boolean = false
    /** SELECT, plus GET_STATUS on 0.12; no PIN is sent and the channel is closed afterwards. */
    fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection
    fun inspectWithIdentity(channel: CardChannel, model: CardModel?): CardInitIdentityInspection =
        CardInitIdentityInspection(inspect(channel, model))
    fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort
    fun setupForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardSetupPort = setupForModel(pin, confirmation, kind, model)
}

internal interface CardSetupPort : AutoCloseable {
    fun fetchCardRandom(channel: CardChannel): CardInitStep = error("unsupported profile")
    fun hasSessionPin(): Boolean = error("unsupported profile")
    fun clearCompletedSetupPin(): Unit = error("unsupported profile")
    fun generateMnemonic(): CardInitGenerationPort = error("unsupported profile")
    fun discardGeneration(): Unit = error("unsupported profile")
    fun cardRandomAvailability(): CardRandomAvailability = error("unsupported profile")
    fun cardRandomFailure(): CardInitException? = error("unsupported profile")
    fun confirmPhoneOnly(): CardInitStep = error("unsupported profile")
    fun finishSetupForImport(): CardInitStep = error("unsupported profile")
    fun retryCardRandom(channel: CardChannel): CardInitStep = error("unsupported profile")
    fun setCardRandomRetryPin(pin: PendingCardPin): Unit = error("unsupported profile")
    fun confirmRisk(accepted: Boolean)
    fun progress(): CardInitStep
    fun connect(channel: CardChannel): CardInitStep
    fun verifyIdentity(): CardInitStep
    fun setupSent(): Boolean
    fun identityPublicKey(): ByteArray? = null
    fun cancel()
}

/** One-use card bytes; discarding before consumption ends that generation round. */
internal interface CardEntropyPort {
    fun discard()
}

internal interface CardInitGenerationPort : AutoCloseable {
    fun wordAt(position: Int): Int
    fun setVerificationWord(position: Int, index: Int)
    fun resetVerification()
    fun verifyBackup()
    fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort
    fun finishWithPassphrase(
        passphrase: PassphraseInput,
        passphraseRevision: ULong,
        confirmation: PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort
    fun cancel()
}

internal interface CardInitBackupPort : AutoCloseable {
    fun beginWords(count: Int)
    fun resizeWordTarget(count: Int)
    fun replaceWord(position: Int, index: Int)
    fun wordAt(position: Int): Int
    fun pushWord(index: Int)
    fun popWord()
    fun finishWords()
    fun wordCount(): Int
    fun chooseEmptyPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort
    fun choosePassphraseInput(
        input: PassphraseInput,
        revision: ULong,
        confirmation: PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort
    fun cancel()
}

/** One Keycard wallet write; the FFI holds the seed, PIN and public expectation. */
internal interface KeycardWalletPort : AutoCloseable {
    fun attempted(): Boolean
    fun write(channel: CardChannel): KeycardWalletStatus
    fun verify(channel: CardChannel): KeycardWalletStatus
    fun retry(pin: ByteArray)
    fun cancel()
}

internal interface CardInitMaterialPort : AutoCloseable {
    fun keycardWallet(pin: ByteArray): KeycardWalletPort = error("unsupported profile")
    fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort = error("unsupported profile")
    fun account(): CardInitAccount
    fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardInitSessionPort
    fun beginForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardInitSessionPort {
        check(model == CardModel.SATOCHIP_V0_12)
        return begin(pin, confirmation, kind)
    }
    fun beginForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardInitSessionPort = beginForModel(pin, confirmation, kind, model)
    fun cancel()
}

internal interface CardInitSessionPort : AutoCloseable {
    fun progress(): CardInitStep
    fun connect(channel: CardChannel): CardInitStep
    fun verifyIdentity(): CardInitStep
    fun confirmRisk(accepted: Boolean): CardInitStep
    fun writeAndVerify(): CardInitStep
    fun outcome(): CardInitOutcome
    fun identityPublicKey(): ByteArray? = null
    fun cancel(): CardInitOutcome
}

/** Owner-thread services the flow borrows from the session controller. */
internal interface CardInitHost {
    fun checkOwner()
    fun available(): Boolean
    /** Runs [work] off the owner thread, one operation at a time; a stale result goes to [discard]. */
    fun <T> run(work: () -> T, discard: (T) -> Unit, done: (Result<T>) -> Unit)
    fun publish(view: CardInitView)
    /** The first read-only tap settled the Satochip protocol version for this session. */
    fun resolveCardModel(model: CardModel) = Unit
    fun leave()
    fun end()
}

/** Production ports over the generated UniFFI objects; [trusted] is the identity this operation must match. */
internal class FfiCardInitPorts(
    private val trusted: ByteArray = ByteArray(0),
    private val registry: CardIdentityRegistry? = null,
) : CardInitPorts {
    override fun verifyInterruptedWrite(channel: CardChannel, pin: PendingCardPin, recovery: CardSetupRecovery): Boolean =
        CardChannelAdapter(channel).use {
            org.oms.signer.bindings.verifyInterruptedCardWrite(it, pin, recovery.model,
                requireNotNull(recovery.identity), requireNotNull(recovery.account))
        }
    override fun fetchCardEntropy(channel: CardChannel): CardEntropyPort =
        CardChannelAdapter(channel).use { FfiCardEntropy(fetchKeycardCardEntropy(it, trusted)) }
    override fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort {
        val handle = (entropy as FfiCardEntropy).inner
        return FfiGeneration(CardInitGeneration.newMixed(handle), trusted)
    }
    override fun backupEntry(): CardInitBackupPort = FfiBackupEntry(CardInitBackupEntry(), trusted)
    override fun satochipRegistry(): List<SatochipRegistration> = registry?.readSatochip() ?: emptyList()
    override fun registerSatochipSetup(model: CardModel, key: ByteArray, label: String?): Boolean {
        val store = registry ?: return false
        store.addSatochipConfirmed(model, key, CardIdentityRecordSource.NFC_SETUP, label)
        return true
    }
    override fun inspect(channel: CardChannel, model: CardModel?): CardInitInspection =
        if (model == null) inspectInitializationCardAuto(CardChannelAdapter(channel))
        else CardInitInspection(model, inspectInitializationCardForModel(CardChannelAdapter(channel), model))
    override fun inspectWithIdentity(channel: CardChannel, model: CardModel?): CardInitIdentityInspection {
        if (model == CardModel.KEYCARD4) {
            return CardInitIdentityInspection(inspect(channel, model), null, null)
        }
        val registered = satochipRegistry()
        val res = inspectSatochipInitWithIdentity(CardChannelAdapter(channel), model, registered)
        return CardInitIdentityInspection(
            CardInitInspection(res.model, res.state),
            res.identityStatus,
            res.identityPublicKey,
        )
    }
    override fun setupForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardSetupPort =
        FfiSetup(CardSetupSession.newForModel(pin, confirmation, kind, model), trusted)
    override fun setupForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardSetupPort = FfiSetup(
        CardSetupSession.newForModelWithExpectedIdentity(pin, confirmation, kind, model, expectedIdentity),
        trusted,
    )
}

private class FfiSetup(val inner: CardSetupSession, private val trusted: ByteArray = ByteArray(0)) : CardSetupPort {
    override fun fetchCardRandom(channel: CardChannel) = inner.fetchCardRandom(CardChannelAdapter(channel))
    override fun hasSessionPin() = inner.hasSessionPin()
    override fun clearCompletedSetupPin() = inner.clearCompletedSetupPin()
    override fun generateMnemonic(): CardInitGenerationPort = FfiGeneration(inner.generateMnemonic(), trusted)
    override fun discardGeneration() = inner.discardGeneration()
    override fun cardRandomAvailability() = inner.cardRandomAvailability()
    override fun cardRandomFailure() = inner.cardRandomFailure()
    override fun confirmPhoneOnly() = inner.confirmPhoneOnly(true)
    override fun finishSetupForImport() = inner.finishSetupForImport()
    override fun retryCardRandom(channel: CardChannel) = inner.retryCardRandom(CardChannelAdapter(channel))
    override fun setCardRandomRetryPin(pin: PendingCardPin) = inner.setCardRandomRetryPin(pin)
    override fun confirmRisk(accepted: Boolean) = inner.confirmRisk(accepted)
    override fun progress(): CardInitStep = inner.progress()
    override fun connect(channel: CardChannel): CardInitStep = inner.connect(CardChannelAdapter(channel))
    override fun verifyIdentity(): CardInitStep = inner.verifyIdentity()
    override fun setupSent(): Boolean = inner.setupSent()
    override fun identityPublicKey(): ByteArray? = inner.identityPublicKey()
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

/** One-use card bytes for the Keycard mixed path; the FFI handle erases them on discard. */
private class FfiCardEntropy(val inner: CardEntropyHandle) : CardEntropyPort {
    override fun discard() = inner.discard()
}

internal class FfiGeneration(private val inner: CardInitGeneration, private val trusted: ByteArray) : CardInitGenerationPort {
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun setVerificationWord(position: Int, index: Int) = inner.setVerificationWord(position.toUInt(), index.toUShort())
    override fun resetVerification() = inner.resetVerification()
    override fun verifyBackup() = inner.verifyBackup()
    override fun finishWithoutPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.finishWithoutPassphrase(network, account), trusted)
    override fun finishWithPassphrase(
        passphrase: PassphraseInput,
        passphraseRevision: ULong,
        confirmation: PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort = FfiMaterial(
        inner.finishWithPassphrase(passphrase, passphraseRevision, confirmation, confirmationRevision, network, account),
        trusted,
    )
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

/** Owns its card-init backup entry until the page accepts it. */
internal class FfiBackupEntry(private val inner: CardInitBackupEntry, private val trusted: ByteArray) : CardInitBackupPort {
    override fun beginWords(count: Int) = inner.beginWords(count.toUInt())
    override fun resizeWordTarget(count: Int) = inner.resizeWordTarget(count.toUInt())
    override fun replaceWord(position: Int, index: Int) = inner.replaceWord(position.toUInt(), index.toUShort())
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun pushWord(index: Int) = inner.pushWord(index.toUShort())
    override fun popWord() = inner.popWord()
    override fun finishWords() = inner.finishWords()
    override fun wordCount(): Int = inner.wordCount().toInt()
    override fun chooseEmptyPassphrase(network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.chooseEmptyPassphrase(network, account), trusted)
    override fun choosePassphraseInput(
        input: PassphraseInput,
        revision: ULong,
        confirmation: PassphraseInput,
        confirmationRevision: ULong,
        network: AppNetwork,
        account: UInt,
    ): CardInitMaterialPort = FfiMaterial(
        inner.choosePassphraseInput(input, revision, confirmation, confirmationRevision, network, account),
        trusted,
    )
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

private class FfiMaterial(private val inner: CardInitMaterial, private val trusted: ByteArray) : CardInitMaterialPort {
    override fun keycardWallet(pin: ByteArray): KeycardWalletPort =
        FfiKeycardWallet(KeycardWalletSetup(inner, pin, trusted))
    override fun beginWithSetup(setup: CardSetupPort): CardInitSessionPort = FfiSession(inner.beginWithSetup((setup as FfiSetup).inner))
    override fun account(): CardInitAccount = inner.account()
    override fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardInitSessionPort =
        FfiSession(inner.begin(pin, confirmation, kind))
    override fun beginForModel(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, model: CardModel): CardInitSessionPort =
        FfiSession(inner.beginForModel(pin, confirmation, kind, model))
    override fun beginForModelWithExpected(
        pin: PendingCardPin,
        confirmation: PendingCardPin?,
        kind: CardInitPinKind,
        model: CardModel,
        expectedIdentity: ByteArray?,
    ): CardInitSessionPort = FfiSession(
        inner.beginForModelWithExpectedIdentity(pin, confirmation, kind, model, expectedIdentity),
    )
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

private class FfiKeycardWallet(private val inner: KeycardWalletSetup) : KeycardWalletPort {
    override fun attempted(): Boolean = inner.attempted()
    override fun write(channel: CardChannel) = CardChannelAdapter(channel).use { inner.write(it) }
    override fun verify(channel: CardChannel) = CardChannelAdapter(channel).use { inner.verify(it) }
    override fun retry(pin: ByteArray) = inner.retry(pin)
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

private class FfiSession(private val inner: CardInitSession) : CardInitSessionPort {
    override fun progress(): CardInitStep = inner.progress()
    override fun connect(channel: CardChannel): CardInitStep = inner.connect(CardChannelAdapter(channel))
    override fun verifyIdentity(): CardInitStep = inner.verifyIdentity()
    override fun confirmRisk(accepted: Boolean): CardInitStep = inner.confirmRisk(accepted)
    override fun writeAndVerify(): CardInitStep = inner.writeAndVerify()
    override fun outcome(): CardInitOutcome = inner.outcome()
    override fun identityPublicKey(): ByteArray? = inner.identityPublicKey()
    override fun cancel(): CardInitOutcome = inner.cancel()
    override fun close() = inner.close()
}
