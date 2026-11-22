package org.oms.signer.session

import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PsbtMatchKind
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.inspectMultisigAuto
import org.oms.signer.bindings.validatePsbtBytes
import java.util.Locale

internal sealed interface HomeQrRoute {
    data class PsbtSingleMatch(
        val profile: WalletProfile,
        val psbt: ByteArray,
        val signable: Boolean,
    ) : HomeQrRoute

    data class PsbtMultipleMatches(
        val profiles: List<WalletProfile>,
        val psbt: ByteArray,
        val signable: Boolean,
    ) : HomeQrRoute

    data class PsbtNoMatch(
        val psbt: ByteArray,
    ) : HomeQrRoute

    data class AddressFound(
        val profile: WalletProfile,
        val scanned: String,
        val match: AddressMatch,
    ) : HomeQrRoute

    data class AddressNotFound(
        val scanned: String,
        val network: AppNetwork,
        val searchedWalletNames: List<String>,
    ) : HomeQrRoute

    data class PolicyInspected(
        val network: AppNetwork,
        val policy: ImportedMultisigView,
        val exactMatchedProfiles: List<WalletProfile>,
        val fingerprintHintProfiles: List<WalletProfile>,
        val alreadySavedProfiles: List<WalletProfile>,
    ) : HomeQrRoute

    data class CardBackup(
        val text: String,
        val model: CardModel,
        val identityPublicKey: ByteArray,
    ) : HomeQrRoute

    data class Rejected(val message: String) : HomeQrRoute
}

internal object HomeQrRouter {
    fun routePsbt(psbt: ByteArray, profiles: List<WalletProfile>): HomeQrRoute {
        try {
            validatePsbtBytes(psbt)
        } catch (failure: SessionException) {
            val detail = (failure as? SessionException.ReviewRejected)?.reason
            return HomeQrRoute.Rejected(detail ?: "PSBT 格式无效或包含不支持的数据。")
        } catch (_: Exception) {
            return HomeQrRoute.Rejected("无法解析 PSBT 数据。")
        }

        val signable = mutableListOf<WalletProfile>()
        val otherOwned = mutableListOf<WalletProfile>()
        for (profile in profiles) {
            val match = runCatching {
                PublicWallet.restore(profile.account).use { it.matchPsbt(psbt) }
            }.getOrDefault(PsbtMatchKind.NOT_MATCHED)
            when (match) {
                PsbtMatchKind.OWNED_SIGNABLE -> signable += profile
                PsbtMatchKind.OWNED_NOT_SIGNABLE -> otherOwned += profile
                PsbtMatchKind.NOT_MATCHED -> Unit
            }
        }

        return when {
            signable.size == 1 -> HomeQrRoute.PsbtSingleMatch(signable.single(), psbt, signable = true)
            signable.size > 1 -> HomeQrRoute.PsbtMultipleMatches(signable, psbt, signable = true)
            otherOwned.size == 1 -> HomeQrRoute.PsbtSingleMatch(otherOwned.single(), psbt, signable = false)
            otherOwned.size > 1 -> HomeQrRoute.PsbtMultipleMatches(otherOwned, psbt, signable = false)
            else -> HomeQrRoute.PsbtNoMatch(psbt)
        }
    }

    fun routeAddress(
        scanned: String,
        network: AppNetwork,
        profiles: List<WalletProfile>,
    ): HomeQrRoute {
        val networkProfiles = profiles.filter { it.account.network == network }
        for (profile in networkProfiles) {
            val match = runCatching {
                PublicWallet.restore(profile.account).use { it.findAddress(scanned) }
            }.getOrNull()
            if (match != null) {
                return HomeQrRoute.AddressFound(profile, scanned, match)
            }
        }
        return HomeQrRoute.AddressNotFound(
            scanned = scanned,
            network = network,
            searchedWalletNames = networkProfiles.map { it.name },
        )
    }

    fun routePolicy(
        text: String,
        urOutput: ByteArray,
        profiles: List<WalletProfile>,
    ): HomeQrRoute {
        val inspected = try {
            inspectMultisigAuto(text, urOutput)
        } catch (_: Exception) {
            return HomeQrRoute.Rejected("多签配置格式不受支持或校验和错误。")
        }
        val network = inspected.network
        val policy = inspected.policy
        val networkProfiles = profiles.filter { it.account.network == network }
        val alreadySaved = networkProfiles.filter { it.account.multisigDescriptor == policy.descriptor }
        val exactMatched = policy.matchProfiles(network, networkProfiles).filter { it !in alreadySaved }
        val fingerprintHints = networkProfiles.filter { profile ->
            profile !in alreadySaved &&
                profile !in exactMatched &&
                policy.cosigners.any { cosigner ->
                    cosigner.fingerprint.equals(profile.account.masterFingerprint, ignoreCase = true)
                }
        }
        return HomeQrRoute.PolicyInspected(
            network = network,
            policy = policy,
            exactMatchedProfiles = exactMatched,
            fingerprintHintProfiles = fingerprintHints,
            alreadySavedProfiles = alreadySaved,
        )
    }

    fun routeCardBackup(
        text: String,
        model: CardModel,
        identityPublicKey: ByteArray,
    ): HomeQrRoute = HomeQrRoute.CardBackup(text, model, identityPublicKey)
}
