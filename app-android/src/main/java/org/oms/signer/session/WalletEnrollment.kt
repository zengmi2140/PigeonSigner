package org.oms.signer.session

import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.bindings.PublicWalletAccount

internal const val MAX_ENROLLMENT_POLICY = 2048

internal data class WalletEnrollmentResult(
    val account: PublicWalletAccount,
    val binding: WalletSignerBinding,
    val initializedCard: Boolean = false,
    val walletName: String? = null,
) {
    fun validate(network: AppNetwork): Boolean = account.network == network &&
        account.derivationPath.length <= 48 && account.masterFingerprint.length == 8 &&
        account.accountXpub.length == 111 &&
        (account.multisigDescriptor?.length ?: 0) <= MAX_ENROLLMENT_POLICY &&
        (!initializedCard || binding is WalletSignerBinding.BoundCard && account.accountType == AccountType.P2WPKH) &&
        (binding is WalletSignerBinding.BoundCard &&
            binding.cardIdentityPublicKeyHex.matches(Regex("0[23][0-9a-fA-F]{64}"))) &&
        runCatching { PublicWallet.restore(account).use { } }.isSuccess
}

internal fun ImportedMultisigView.matchProfiles(
    network: AppNetwork,
    profiles: List<WalletProfile>,
): List<WalletProfile> = profiles.filter { profile ->
    profile.account.network == network && cosigners.any {
        it.path == profile.account.derivationPath &&
            it.fingerprint == profile.account.masterFingerprint && it.xpub == profile.account.accountXpub
    }
}.distinctBy { it.account.accountXpub to it.signerBinding }

internal fun ImportedMultisigView.bind(profile: WalletProfile): WalletEnrollmentResult = WalletEnrollmentResult(
    profile.account.copy(accountType = AccountType.P2WSH, multisigDescriptor = descriptor),
    profile.signerBinding,
)

internal fun validWalletName(name: String): Boolean = name.length <= 64 && name.isNotBlank() &&
    name.codePointCount(0, name.length) in 1..32 &&
    name.codePoints().allMatch { !Character.isISOControl(it) && it !in 0xD800..0xDFFF }
