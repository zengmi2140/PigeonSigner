package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardReadiness
import org.oms.signer.bindings.CrossFamilyCardProbe
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.SessionException
import java.util.Locale

internal data class CardTapProbeSnapshot(
    val model: CardModel,
    val readiness: CardReadiness,
    val identityPublicKeyHex: String?,
)

internal sealed interface HomeCardTapOutcome {
    data class SingleBoundWallet(
        val model: CardModel,
        val identityPublicKeyHex: String,
        val profile: WalletProfile,
    ) : HomeCardTapOutcome

    data class MultipleBoundWallets(
        val model: CardModel,
        val identityPublicKeyHex: String,
        val profiles: List<WalletProfile>,
    ) : HomeCardTapOutcome

    data class BlankCard(
        val model: CardModel,
    ) : HomeCardTapOutcome

    data class UnenrolledReadyCard(
        val model: CardModel,
        val identityPublicKeyHex: String?,
    ) : HomeCardTapOutcome

    data object RegistryDamaged : HomeCardTapOutcome

    data class TapError(val message: String) : HomeCardTapOutcome
}

internal object HomeCardTapRouter {
    fun probe(
        channel: CardChannel,
        profiles: List<WalletProfile>,
        registry: CardIdentityRegistry?,
        probeCard: (CardChannel, List<SatochipRegistration>, List<ByteArray>) -> CardTapProbeSnapshot = ::defaultProbe,
    ): HomeCardTapOutcome {
        try {
            val records = try {
                registry?.readAll() ?: emptyList()
            } catch (_: Exception) {
                return HomeCardTapOutcome.RegistryDamaged
            }
            val satoRegistered = records.filter { it.model != CardModel.KEYCARD4 }
                .map { SatochipRegistration(it.model, it.key) }
            val keycardRegistered = records.filter { it.model == CardModel.KEYCARD4 }
                .map { it.key }

            val snapshot = try {
                probeCard(channel, satoRegistered, keycardRegistered)
            } catch (failure: Exception) {
                return HomeCardTapOutcome.TapError(probeErrorMessage(failure))
            }

            if (snapshot.readiness == CardReadiness.UNINITIALIZED) {
                return HomeCardTapOutcome.BlankCard(snapshot.model)
            }

            val keyHex = snapshot.identityPublicKeyHex?.lowercase(Locale.ROOT)
            val bound = if (keyHex == null) {
                emptyList()
            } else {
                profiles.filter { profile ->
                    val binding = profile.signerBinding as? WalletSignerBinding.BoundCard ?: return@filter false
                    binding.cardModel == snapshot.model &&
                        binding.cardIdentityPublicKeyHex.equals(keyHex, ignoreCase = true)
                }
            }

            return when {
                bound.size == 1 && keyHex != null -> HomeCardTapOutcome.SingleBoundWallet(snapshot.model, keyHex, bound.single())
                bound.size > 1 && keyHex != null -> HomeCardTapOutcome.MultipleBoundWallets(snapshot.model, keyHex, bound)
                else -> HomeCardTapOutcome.UnenrolledReadyCard(snapshot.model, keyHex)
            }
        } finally {
            runCatching { channel.close() }
        }
    }

    private fun defaultProbe(
        channel: CardChannel,
        satoRegistered: List<SatochipRegistration>,
        keycardRegistered: List<ByteArray>,
    ): CardTapProbeSnapshot {
        val probe = CardChannelAdapter(channel).use { adapter ->
            CrossFamilyCardProbe.verifyOtherCard(adapter, satoRegistered, keycardRegistered)
        }
        return try {
            val model = probe.model()
            val readiness = probe.readiness()
            val keyBytes = if (readiness == CardReadiness.READY) {
                when (model) {
                    CardModel.KEYCARD4 -> probe.keycardState()?.identityPublicKey?.takeIf { it.size == 33 }
                        ?: probe.takeKeycardProbe()?.use { it.identityPublicKey().takeIf { b -> b.size == 33 } }
                    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
                        probe.takeSatochipProbe()?.use { it.identityPublicKey() }
                }
            } else {
                null
            }
            CardTapProbeSnapshot(
                model = model,
                readiness = readiness,
                identityPublicKeyHex = keyBytes?.let(::authentikeyHex)?.lowercase(Locale.ROOT),
            )
        } finally {
            runCatching { probe.cancel() }
            runCatching { probe.close() }
        }
    }

    private fun probeErrorMessage(failure: Exception): String = when (failure) {
        is SessionException.CardPinBlocked -> "卡片 PIN 已锁定，请前往「卡片工具」核查或重置卡片。"
        is SessionException.CardTwoFactorEnabled -> "此卡开启了 2FA，暂不支持在本机直接探测，请前往「卡片工具」。"
        is SessionException.CardNfcDisabled -> "此卡的 NFC 功能不可用。"
        is SessionException.CardUnsupportedVersion -> "不支持的卡片 Applet 版本。"
        is SessionException.CardAppletUnavailable -> "未识别到 Satochip 或 Keycard 钱包 Applet，请保持贴卡重试。"
        is SessionException.CardChannelFailed -> "贴卡连接中断，请将卡片稳定贴近手机背面重试。"
        else -> "无法读取卡片状态，请保持贴卡重试。"
    }
}
