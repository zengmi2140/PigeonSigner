package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardEntropyHandle
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardInitGeneration
import org.oms.signer.bindings.CardInitInspection
import org.oms.signer.bindings.CardInitMaterial
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitSession
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardSetupSession
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.KeycardWalletSetup
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.fetchKeycardCardEntropy
import org.oms.signer.bindings.inspectInitializationCardAuto
import org.oms.signer.bindings.inspectInitializationCardForModel
import org.oms.signer.bindings.inspectSatochipInitWithIdentity

/** Production ports over the generated UniFFI objects; [trusted] is the identity this operation must match. */
internal class FfiCardInitPorts(
    private val trusted: ByteArray = ByteArray(0),
    private val registry: KeycardRegistry? = null,
) : CardInitPorts {
    override fun generate(wordCount: Int): CardInitGenerationPort = FfiGeneration(CardInitGeneration(wordCount.toUInt()), trusted)
    override fun fetchCardEntropy(channel: CardChannel): CardEntropyPort =
        CardChannelAdapter(channel).use { FfiCardEntropy(fetchKeycardCardEntropy(it, trusted)) }
    override fun generateMixed(entropy: CardEntropyPort): CardInitGenerationPort {
        val handle = (entropy as FfiCardEntropy).inner
        return FfiGeneration(CardInitGeneration.newMixed(handle), trusted)
    }
    override fun backupEntry(): CardInitBackupPort = FfiBackupEntry(CardInitBackupEntry(), trusted)
    override fun satochipRegistry(): List<SatochipRegistration> = registry?.readSatochip() ?: emptyList()
    override fun registerSatochipSetup(model: CardModel, key: ByteArray): Boolean {
        val store = registry ?: return false
        store.addSatochipConfirmed(model, key, KeycardRecordSource.NFC_SETUP)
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
    override fun setup(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardSetupPort =
        FfiSetup(CardSetupSession(pin, confirmation, kind), trusted)
}

private class FfiSetup(val inner: CardSetupSession, private val trusted: ByteArray = ByteArray(0)) : CardSetupPort {
    override fun fetchCardRandom(channel: CardChannel) = inner.fetchCardRandom(CardChannelAdapter(channel))
    override fun hasSessionPin() = inner.hasSessionPin()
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
    override fun finishSetup(): CardInitStep = inner.finishSetup()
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
    override fun regenerate(wordCount: Int) = inner.regenerate(wordCount.toUInt())
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun setVerificationWord(position: Int, index: Int) = inner.setVerificationWord(position.toUInt(), index.toUShort())
    override fun verifyBackup() = inner.verifyBackup()
    override fun finish(passphrase: ByteArray, confirmation: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.finish(passphrase, confirmation, network, account), trusted)
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

/** Also adopted from the SeedQR scanner, which owns its entry until the page accepts it. */
internal class FfiBackupEntry(private val inner: CardInitBackupEntry, private val trusted: ByteArray) : CardInitBackupPort {
    override fun beginWords(count: Int) = inner.beginWords(count.toUInt())
    override fun replaceWord(position: Int, index: Int) = inner.replaceWord(position.toUInt(), index.toUShort())
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun pushWord(index: Int) = inner.pushWord(index.toUShort())
    override fun popWord() = inner.popWord()
    override fun clearWords() = inner.clearWords()
    override fun finishWords() = inner.finishWords()
    override fun wordCount(): Int = inner.wordCount().toInt()
    override fun choosePassphrase(passphrase: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.choosePassphrase(passphrase, network, account), trusted)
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
