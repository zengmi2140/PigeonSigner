package org.oms.signer.qr

import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import org.oms.signer.bindings.AccountExportView

/** Registry mapping of already confirmed core account data, never an import path. */
fun accountCbor(account:AccountExportView):ByteArray {
    val origin=CryptoKeypath(listOf(IndexPathComponent(84,true),IndexPathComponent(account.coinType.toInt(),true),
        IndexPathComponent(account.account.toInt(),true)),account.fingerprint,3)
    val key=CryptoHDKey(false,account.publicKey,account.chainCode,
        if(account.coinType==0u)null else CryptoCoinInfo(null,1),origin,null,account.parentFingerprint)
    return CryptoAccount(account.fingerprint,listOf(CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH),key))).toUR().cborBytes
}
