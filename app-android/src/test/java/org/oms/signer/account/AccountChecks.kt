package org.oms.signer.account

import java.io.DataInputStream
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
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
    val permittedSignetLiterals = mapOf(
        "session/SessionController.kt" to listOf("private val DEFAULT_HOME_NETWORK = AppNetwork.SIGNET"),
        "ui/WalletScreens.kt" to listOf("if (network == AppNetwork.SIGNET)"),
        "ui/transaction/ReviewScreen.kt" to listOf("if (review.network == AppNetwork.SIGNET)"),
        "ui/SignerApp.kt" to listOf("state.wallet?.network == AppNetwork.SIGNET", "it.network == AppNetwork.SIGNET",
            "network == AppNetwork.SIGNET", "onNetwork(AppNetwork.SIGNET)"),
    )
    val sources=java.io.File("src/main/java/org/oms/signer")
    check(sources.isDirectory)
    sources.walkTopDown().filter { it.extension=="kt" }.forEach { file ->
        val allowed=permittedSignetLiterals[file.relativeTo(sources).invariantSeparatorsPath].orEmpty()
        file.readLines().filter { "AppNetwork.SIGNET" in it }.forEach { line ->
            check(allowed.any { it in line }) { "unexpected fixed Signet in ${file.name}: $line" }
        }
    }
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
    var host=SessionController(true,dispatcher,{exits++})
    suspend fun idle()=withTimeout(5000) {while(host.state.value.busy)delay(1)}
    suspend fun startWallet(network:AppNetwork) {
        host.selectHomeNetwork(network)
        host.beginImport();idle();host.showSeedScanner()
        val candidate=SeedEntry()
        repeat(11){candidate.pushWord(0u)};candidate.pushWord(3u);candidate.finishWords()
        host.acceptScannedSeed(candidate);host.choosePassphrase(byteArrayOf());idle()
        check(host.state.value.fingerprint==fingerprint)
        host.confirmFingerprint();idle();host.applyAccountSelection(0u, AccountType.P2WPKH);idle()
        check(host.state.value.wallet?.network==network)
    }
    suspend fun restartWallet(network:AppNetwork) {
        val prior=exits
        host.endSession();withTimeout(5000){while(exits==prior)delay(1)}
        host=SessionController(true,dispatcher,{exits++})
        startWallet(network)
    }
    startWallet(AppNetwork.SIGNET)
    host.showAccountQr();idle()
    val exported=checkNotNull(host.state.value.accountExport)
    check(exported.text==expectedNative.text)
    val expected=URDecoder();for(frame in frames)check(expected.receivePart(frame))
    val restored=expected.result.ur.decodeFromRegistry() as CryptoAccount
    val legacyKey=restored.outputDescriptors[0].hdKey
    val legacy=AccountExportView(AccountType.P2WPKH,84u,3u,"m/84h/1h/0h","",restored.masterFingerprint,legacyKey.parentFingerprint,legacyKey.key,legacyKey.chainCode,1u,0u,text)
    check(accountCbor(legacy).contentEquals(expected.result.ur.cborBytes)) {"registry mapping differs from external Sparrow-accepted payload"}
    check(restored.outputDescriptors.size==1)
    check(restored.outputDescriptors[0].scriptExpressions==listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH))
    check(legacyKey.useInfo.network==CryptoCoinInfo.Network.TESTNET)
    fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
    for(case in native) {
        if(host.state.value.wallet?.network!=case.network) restartWallet(case.network)
        host.returnToWallet();host.showAccountSettings();host.changeAccount(case.account);idle()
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
        for(chain in listOf(AddressChain.RECEIVE,AddressChain.CHANGE)) {
            host.showAddressPage(chain,0);idle()
            check(host.state.value.addressRows.size==10)
            check(host.state.value.addressRows.take(3)==(if(chain==AddressChain.RECEIVE)case.receive else case.change))
        }
    }
    DataInputStream(FileInputStream("build/generated/qr-fixtures/single-sig-accounts.bin")).use { input ->
        fun text():String = input.readUTF()
        repeat(input.readInt()) {
            val network=if(text()=="bitcoin")AppNetwork.BITCOIN else AppNetwork.SIGNET
            val purpose=input.readInt();val account=input.readInt().toUInt()
            val fp=text();val expectedText=text();val parent=text();val chainCode=text();val publicKey=text()
            val receive=List(3){text()};val change=List(3){text()}
            val kind=when(purpose){44->AccountType.P2PKH;49->AccountType.P2SH_P2WPKH;84->AccountType.P2WPKH;86->AccountType.P2TR;else->error("purpose")}
            if(host.state.value.wallet?.network!=network)restartWallet(network)
            host.returnToWallet();host.showAccountSettings();host.changeAccount(account,kind);idle()
            check(host.state.value.wallet?.accountType==kind)
            host.showAccountQr();idle();val value=checkNotNull(host.state.value.accountExport)
            check(value.text==expectedText && hex(value.publicKey)==publicKey && hex(value.chainCode)==chainCode && hex(value.parentFingerprint)==parent && hex(value.fingerprint)==fp)
            check(value.depth==3.toUByte() && value.purpose==purpose.toUInt())
            val recovered=com.sparrowwallet.hummingbird.UR("crypto-account",accountCbor(value)).decodeFromRegistry() as CryptoAccount
            val expressions=when(kind){AccountType.P2PKH->listOf(ScriptExpression.PUBLIC_KEY_HASH);AccountType.P2SH_P2WPKH->listOf(ScriptExpression.SCRIPT_HASH,ScriptExpression.WITNESS_PUBLIC_KEY_HASH);AccountType.P2WPKH->listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH);AccountType.P2TR->listOf(ScriptExpression.TAPROOT);else->error("single-signature fixture")}
            check(recovered.outputDescriptors.single().scriptExpressions==expressions)
            check(recovered.outputDescriptors.single().hdKey.origin.path=="${purpose}'/${if(network==AppNetwork.BITCOIN)0 else 1}'/${account}'")
            host.returnToWallet();host.showAddress();idle()
            check(host.state.value.addressRows.take(3)==receive)
            host.showAddressPage(AddressChain.CHANGE,0);idle();check(host.state.value.addressRows.take(3)==change)
        }
    }
    if(host.state.value.wallet?.network!=AppNetwork.SIGNET) restartWallet(AppNetwork.SIGNET)
    host.returnToWallet();host.showAccountSettings();host.changeAccount(0u,AccountType.P2WPKH);idle()
    host.returnToWallet()
    check(host.state.value.accountExport==null)
    host.showAddress();idle()
    check(host.state.value.page==HostPage.ADDRESS && host.state.value.addressRows.take(3)==expectedNative.receive)
    // Paging stops at the core lookup range: pages 0..19 cover indices 0..199.
    host.showAddressPage(AddressChain.CHANGE,19);idle()
    check(host.state.value.addressPage==19 && host.state.value.addressRows.size==10 && host.state.value.addressChain==AddressChain.CHANGE)
    host.showAddressPage(AddressChain.CHANGE,20);host.showAddressPage(AddressChain.CHANGE,-1);idle()
    check(host.state.value.addressPage==19)
    host.showAddressQr(5u);check(host.state.value.addressQr==null)
    host.showAddressQr(195u);check(host.state.value.addressQr==195u)
    host.hideAddressQr();check(host.state.value.addressQr==null)
    host.showAddressPage(AddressChain.RECEIVE,0);idle()
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address(receive[0]));idle()
    check(host.state.value.page==HostPage.ADDRESS_RESULT)
    check(host.state.value.addressLookup?.match==null && host.state.value.addressLookup?.invalid==false)
    for(chain in listOf(AddressChain.RECEIVE,AddressChain.CHANGE))for(index in 0..2) {
        val expectedAddress=(if(chain==AddressChain.RECEIVE)expectedNative.receive else expectedNative.change)[index]
        host.showAddressScanner()
        host.publicScanResult(PublicScanResult.Address("bitcoin:$expectedAddress?amount=0.001&label=OMS"));idle()
        val match=checkNotNull(host.state.value.addressLookup?.match)
        check(match.chain==chain && match.index==index.toUInt() && match.address==expectedAddress)
        check(match.path.endsWith("/${if(chain==AddressChain.RECEIVE) 0 else 1}/$index")) {match.path}
    }
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address("bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"));idle()
    check(host.state.value.addressLookup?.match==null && host.state.value.addressLookup?.invalid==false)
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address("invalid"));idle()
    check(host.state.value.addressLookup?.invalid==true)
    host.returnToAddressList();check(host.state.value.page==HostPage.ADDRESS && host.state.value.addressLookup==null)
    host.showAddressScanner();host.publicScanResult(PublicScanResult.Address(expectedNative.change[1]));idle()
    restartWallet(AppNetwork.BITCOIN)
    check(host.state.value.accountExport==null && host.state.value.addressLookup==null && host.state.value.addressRows.isEmpty())
    host.showAccountQr();idle()
    val main=checkNotNull(host.state.value.accountExport)
    check(main.coinType==0u && main.text!=text)
    val decoder=URDecoder();val encoder=UrEncoder("crypto-account",accountCbor(main),30)
    repeat(encoder.partCount) {decoder.receivePart(encoder.nextPart())};encoder.close()
    val mainKey=(decoder.result.ur.decodeFromRegistry() as CryptoAccount).outputDescriptors[0].hdKey
    check(mainKey.useInfo==null || mainKey.useInfo.network==CryptoCoinInfo.Network.MAINNET)
    restartWallet(AppNetwork.SIGNET)
    DataInputStream(FileInputStream("build/generated/qr-fixtures/multisig-account.bin")).use { fixture ->
        val descriptor = fixture.readUTF()
        val receiveAddress = fixture.readUTF()
        val changeAddress = fixture.readUTF()
        val cosigner = fixture.readUTF()
        host.showAccountSettings()
        host.changeAccount(0u, AccountType.P2SH_MULTISIG)
        idle()
        check(host.state.value.wallet?.descriptor == "")
        host.showPsbtScanner()
        host.showAddress()
        check(host.state.value.page == HostPage.WALLET)
        host.showAccountQr()
        idle()
        check(host.state.value.accountExport?.text == cosigner)
        host.returnToWallet()
        host.showMultisigScanner()
        host.publicScanResult(PublicScanResult.Address(descriptor.substringBefore('#')))
        idle()
        check(host.state.value.page == HostPage.POLICY_SCAN && host.state.value.scanError != null)
        host.restartScanner()
        host.publicScanResult(PublicScanResult.Address(descriptor))
        idle()
        check(host.state.value.page == HostPage.POLICY_REVIEW && host.state.value.wallet?.descriptor == "")
        host.confirmMultisig()
        idle()
        check(host.state.value.page == HostPage.WALLET && host.state.value.multisigPreview == null)
        host.showAddress()
        idle()
        check(host.state.value.addressRows.first() == receiveAddress)
        host.showAddressPage(AddressChain.CHANGE, 0)
        idle()
        check(host.state.value.addressRows.first() == changeAddress)
    }
    val prior=exits
    host.endSession();withTimeout(5000){while(exits==prior)delay(1)}
    check(host.state.value.accountExport==null)
    println("PASS: four external account exports and Sparrow-accepted registry mapping; 24 independent addresses; paged lists; bounded scan lookup with URI/network/invalid cases; account invalidation, multisig configuration confirmation and session close")
}
