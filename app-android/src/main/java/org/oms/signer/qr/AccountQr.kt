package org.oms.signer.qr

import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PathComponent
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType

internal val AccountType.isMultisig: Boolean
    get() = this == AccountType.P2SH_MULTISIG || this == AccountType.P2SH_P2WSH || this == AccountType.P2WSH

private fun originComponents(origin: String): List<PathComponent> {
    val stripped = origin.removePrefix("m").removePrefix("/")
    if (stripped.isEmpty()) return emptyList()
    return stripped.split('/').map { segment ->
        val hardened = segment.endsWith("h") || segment.endsWith("'")
        val index = segment.trimEnd('h', '\'').toInt()
        IndexPathComponent(index, hardened)
    }
}

private fun buildHdKey(account: AccountExportView): CryptoHDKey {
    val origin = CryptoKeypath(
        originComponents(account.origin),
        account.fingerprint,
        account.depth.toInt(),
    )
    return CryptoHDKey(
        false,
        account.publicKey,
        account.chainCode,
        if (account.coinType == 0u) null else CryptoCoinInfo(null, 1),
        origin,
        null,
        account.parentFingerprint,
    )
}

/** Registry mapping of already confirmed core account data, never an import path. */
fun hdkeyCbor(account: AccountExportView): ByteArray = buildHdKey(account).toUR().cborBytes

/** Registry mapping of already confirmed core account data, never an import path. */
fun accountCbor(account: AccountExportView): ByteArray {
    val key = buildHdKey(account)
    val expressions = when (account.accountType) {
        AccountType.P2PKH -> listOf(ScriptExpression.PUBLIC_KEY_HASH)
        AccountType.P2SH_P2WPKH -> listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
        AccountType.P2WPKH -> listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
        AccountType.P2TR -> listOf(ScriptExpression.TAPROOT)
        AccountType.P2SH_MULTISIG -> listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.COSIGNER)
        AccountType.P2SH_P2WSH -> listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.COSIGNER)
        AccountType.P2WSH -> listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.COSIGNER)
    }
    return CryptoAccount(account.fingerprint, listOf(CryptoOutput(expressions, key))).toUR().cborBytes
}
