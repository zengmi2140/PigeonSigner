package org.oms.signer.account

import java.io.DataInputStream
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.*
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.UrEncoder
import org.oms.signer.session.SessionController
import org.oms.signer.session.HostPage
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.ScriptExpression

fun main()=runBlocking {
    val input=DataInputStream(FileInputStream("build/generated/qr-fixtures/account.bin"))
    val fingerprint:String;val text:String;val receive:List<String>;val change:List<String>;val frames:List<String>
    try {
        fingerprint=input.readUTF();text=input.readUTF();receive=List(3){input.readUTF()};change=List(3){input.readUTF()}
        frames=List(input.readInt()){input.readUTF()}
    } finally {input.close()}
    data class Native(val network:AppNetwork,val account:UInt,val fp:String,val text:String,val parent:String,val chain:String,val key:String,val receive:List<String>,val change:List<String>)
    val nativeInput=DataInputStream(FileInputStream("build/generated/qr-fixtures/native-accounts.bin"))
    val native=try {List(nativeInput.readInt()) {
        val network=if(nativeInput.readUTF()=="bitcoin")AppNetwork.BITCOIN else AppNetwork.SIGNET
        Native(network,nativeInput.readInt().toUInt(),nativeInput.readUTF(),nativeInput.readUTF(),nativeInput.readUTF(),nativeInput.readUTF(),nativeInput.readUTF(),List(3){nativeInput.readUTF()},List(3){nativeInput.readUTF()})
    }} finally {nativeInput.close()}
    val expectedNative=native.single {it.network==AppNetwork.SIGNET && it.account==0u}
    val dispatcher=coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits=0
    val host=SessionController(true,{100L},dispatcher,{exits++})
    suspend fun idle()=withTimeout(5000) {while(host.state.value.busy)delay(1)}
    host.beginImport();idle();host.showSeedScanner()
    val candidate=SeedEntry()
    repeat(11){candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
    host.acceptScannedSeed(candidate);host.choosePassphrase(byteArrayOf());idle()
    check(host.state.value.fingerprint==fingerprint)
    host.confirmFingerprint();idle();host.changeAccount(AppNetwork.SIGNET,0u);idle()
    host.showAccountQr();idle()
    val exported=checkNotNull(host.state.value.accountExport)
    check(exported.text==expectedNative.text)
    val expected=URDecoder();for(frame in frames)check(expected.receivePart(frame))
    val restored=expected.result.ur.decodeFromRegistry() as CryptoAccount
    val legacyKey=restored.outputDescriptors[0].hdKey
    val legacy=AccountExportView(restored.masterFingerprint,legacyKey.parentFingerprint,legacyKey.key,legacyKey.chainCode,1u,0u,text)
    check(accountCbor(legacy).contentEquals(expected.result.ur.cborBytes)) {"registry mapping differs from external Sparrow-accepted payload"}
    check(restored.outputDescriptors.size==1)
    check(restored.outputDescriptors[0].scriptExpressions==listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH))
    check(legacyKey.useInfo.network==CryptoCoinInfo.Network.TESTNET)
    fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
    for(case in native) {
        host.returnToWallet();host.showAccountSettings();host.changeAccount(case.network,case.account);idle()
        host.showAccountQr();idle();val value=checkNotNull(host.state.value.accountExport)
        check(value.text==case.text && hex(value.publicKey)==case.key && hex(value.chainCode)==case.chain && hex(value.parentFingerprint)==case.parent)
        for(density in listOf(10,30,120)) {
            val encoded=UrEncoder("crypto-account",accountCbor(value),density)
            val decoded=URDecoder()
            repeat(encoded.partCount) {check(decoded.receivePart(encoded.nextPart()))};encoded.close()
            val recovered=decoded.result.ur.decodeFromRegistry() as CryptoAccount
            val key=recovered.outputDescriptors[0].hdKey
            check(!key.isPrivateKey && hex(key.key)==case.key && hex(key.chainCode)==case.chain)
            check(hex(recovered.masterFingerprint)==case.fp && key.origin.depth==3)
            check(key.origin.path=="84'/${if(case.network==AppNetwork.BITCOIN) 0 else 1}'/${case.account}'")
        }
        host.returnToWallet();host.showAddress();idle()
        for(chain in listOf(AddressChain.RECEIVE,AddressChain.CHANGE))for(index in 0..2) {
            host.selectAddress(chain,index.toUInt());idle()
            check(host.state.value.selectedAddress==(if(chain==AddressChain.RECEIVE)case.receive else case.change)[index])
        }
    }
    host.returnToWallet();host.showAccountSettings();host.changeAccount(AppNetwork.SIGNET,0u);idle()
    host.returnToWallet()
    check(host.state.value.accountExport==null)
    host.showAddress();idle()
    host.selectAddress(AddressChain.RECEIVE,0x80000000u);idle()
    check(host.state.value.addressError!=null && host.state.value.selectedAddress==null)
    host.selectAddress(AddressChain.RECEIVE,0u);idle()
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address(receive[0]));idle()
    check(host.state.value.addressResult?.matches==false && host.state.value.addressResult?.expected==expectedNative.receive[0])
    for(chain in listOf(AddressChain.RECEIVE,AddressChain.CHANGE))for(index in 0..2) {
        val expectedAddress=(if(chain==AddressChain.RECEIVE)expectedNative.receive else expectedNative.change)[index]
        host.selectAddress(chain,index.toUInt());idle()
        check(host.state.value.selectedAddress==expectedAddress)
        host.showAddressScanner()
        host.publicScanResult(PublicScanResult.Address("bitcoin:$expectedAddress?amount=0.001&label=OMS"));idle()
        check(host.state.value.addressResult?.matches==true)
        host.showAddressScanner()
        host.publicScanResult(PublicScanResult.Address(if(index==0)expectedNative.receive[1] else expectedNative.receive[0]));idle()
        check(host.state.value.addressResult?.matches==false)
        check(host.state.value.addressResult?.expected==expectedAddress)
    }
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address("bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"));idle()
    check(host.state.value.addressResult?.matches==false)
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address("invalid"));idle()
    check(host.state.value.addressError!=null && host.state.value.selectedAddress==expectedNative.change[2])
    host.returnToWallet();host.showAccountSettings();host.changeAccount(AppNetwork.BITCOIN,0u);idle()
    check(host.state.value.accountExport==null && host.state.value.addressResult==null)
    host.showAccountQr();idle()
    val main=checkNotNull(host.state.value.accountExport)
    check(main.coinType==0u && main.text!=text)
    val decoder=URDecoder();val encoder=UrEncoder("crypto-account",accountCbor(main),30)
    repeat(encoder.partCount) {decoder.receivePart(encoder.nextPart())};encoder.close()
    val mainKey=(decoder.result.ur.decodeFromRegistry() as CryptoAccount).outputDescriptors[0].hdKey
    check(mainKey.useInfo==null || mainKey.useInfo.network==CryptoCoinInfo.Network.MAINNET)
    host.endSession();withTimeout(5000){while(exits==0)delay(1)}
    check(host.state.value.accountExport==null)
    println("PASS: four external account exports and Sparrow-accepted registry mapping; 24 independent addresses; URI/network/index mismatch; account invalidation and session close")
}
