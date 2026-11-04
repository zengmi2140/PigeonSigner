package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitGeneration
import org.oms.signer.bindings.CardInitMaterial
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardInitSession
import org.oms.signer.bindings.CardInitStep
import org.oms.signer.bindings.CardSetupSession
import org.oms.signer.bindings.CardProfile
import org.oms.signer.bindings.CardEntropyHandle
import org.oms.signer.bindings.inspectInitializationCardForProfile
import org.oms.signer.bindings.PendingCardPin
import org.oms.signer.bindings.inspectInitializationCard

/** Production ports over the generated UniFFI objects. */
internal object FfiCardInitPorts : CardInitPorts {
    override fun generateV016(entropy: CardEntropyPort?): CardInitGenerationPort =
        FfiGeneration(CardInitGeneration.newForV016((entropy as FfiEntropy?)?.inner))
    override fun generate(wordCount: Int): CardInitGenerationPort = FfiGeneration(CardInitGeneration(wordCount.toUInt()))
    override fun backupEntry(): CardInitBackupPort = FfiBackupEntry(CardInitBackupEntry())
    override fun inspect(channel: CardChannel): CardInitCardState = inspectInitializationCard(CardChannelAdapter(channel))
    override fun inspectForProfile(channel: CardChannel, profile: CardProfile): CardInitCardState =
        inspectInitializationCardForProfile(CardChannelAdapter(channel), profile)
    override fun setupForProfile(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, profile: CardProfile): CardSetupPort =
        FfiSetup(CardSetupSession.newForProfile(pin, confirmation, kind, profile))
    override fun setup(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardSetupPort =
        FfiSetup(CardSetupSession(pin, confirmation, kind))
}

private class FfiEntropy(val inner: CardEntropyHandle) : CardEntropyPort {
    override fun discard() = inner.discard()
    override fun close() = inner.close()
}

private class FfiSetup(private val inner: CardSetupSession) : CardSetupPort {
    override fun cardRandomAvailability() = inner.cardRandomAvailability()
    override fun cardRandomFailure() = inner.cardRandomFailure()
    override fun takeCardEntropy(): CardEntropyPort = FfiEntropy(inner.takeCardEntropy())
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
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

private class FfiGeneration(private val inner: CardInitGeneration) : CardInitGenerationPort {
    override fun regenerate(wordCount: Int) = inner.regenerate(wordCount.toUInt())
    override fun regenerateV016() = inner.regenerateV016()
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun setVerificationWord(position: Int, index: Int) = inner.setVerificationWord(position.toUInt(), index.toUShort())
    override fun verifyBackup() = inner.verifyBackup()
    override fun finish(passphrase: ByteArray, confirmation: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.finish(passphrase, confirmation, network, account))
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

/** Also adopted from the SeedQR scanner, which owns its entry until the page accepts it. */
internal class FfiBackupEntry(private val inner: CardInitBackupEntry) : CardInitBackupPort {
    override fun beginWords(count: Int) = inner.beginWords(count.toUInt())
    override fun replaceWord(position: Int, index: Int) = inner.replaceWord(position.toUInt(), index.toUShort())
    override fun wordAt(position: Int): Int = inner.wordAt(position.toUInt()).toInt()
    override fun pushWord(index: Int) = inner.pushWord(index.toUShort())
    override fun popWord() = inner.popWord()
    override fun clearWords() = inner.clearWords()
    override fun finishWords() = inner.finishWords()
    override fun wordCount(): Int = inner.wordCount().toInt()
    override fun choosePassphrase(passphrase: ByteArray, network: AppNetwork, account: UInt): CardInitMaterialPort =
        FfiMaterial(inner.choosePassphrase(passphrase, network, account))
    override fun cancel() = inner.cancel()
    override fun close() = inner.close()
}

private class FfiMaterial(private val inner: CardInitMaterial) : CardInitMaterialPort {
    override fun account(): CardInitAccount = inner.account()
    override fun begin(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind): CardInitSessionPort =
        FfiSession(inner.begin(pin, confirmation, kind))
    override fun beginForProfile(pin: PendingCardPin, confirmation: PendingCardPin?, kind: CardInitPinKind, profile: CardProfile): CardInitSessionPort =
        FfiSession(inner.beginForProfile(pin, confirmation, kind, profile))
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
    override fun cancel(): CardInitOutcome = inner.cancel()
    override fun close() = inner.close()
}
