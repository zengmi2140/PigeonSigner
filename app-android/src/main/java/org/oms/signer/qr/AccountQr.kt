package org.oms.signer.qr

import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType

internal val AccountType.isMultisig: Boolean
    get() = this == AccountType.P2SH_MULTISIG || this == AccountType.P2SH_P2WSH || this == AccountType.P2WSH

/** Registry mapping of already confirmed core account data, never an import path. */
fun accountCbor(account:AccountExportView):ByteArray {
    val origin=CryptoKeypath(listOf(IndexPathComponent(account.purpose.toInt(),true),IndexPathComponent(account.coinType.toInt(),true),
        IndexPathComponent(account.account.toInt(),true)),account.fingerprint,account.depth.toInt())
    val key=CryptoHDKey(false,account.publicKey,account.chainCode,
        if(account.coinType==0u)null else CryptoCoinInfo(null,1),origin,null,account.parentFingerprint)
    val expressions=when(account.accountType) {
        AccountType.P2PKH -> listOf(ScriptExpression.PUBLIC_KEY_HASH)
        AccountType.P2SH_P2WPKH -> listOf(ScriptExpression.SCRIPT_HASH,ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
        AccountType.P2WPKH -> listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
        AccountType.P2TR -> listOf(ScriptExpression.TAPROOT)
        else -> error("Multisig cosigners use origin and xpub text")
    }
    return CryptoAccount(account.fingerprint,listOf(CryptoOutput(expressions,key))).toUR().cborBytes
}
