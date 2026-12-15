package org.oms.signer.account

import org.oms.signer.i18n.chineseString
import java.io.DataInputStream
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.MultiKey
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.WalletSession
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.PublicQrScanner
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.QrImage
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.hdkeyCbor
import org.oms.signer.ui.cbor
import org.oms.signer.ui.defaultAccountExportMode
import org.oms.signer.ui.urType
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.MemoryRegistryFile
import org.oms.signer.session.SessionController
import org.oms.signer.session.TestCardIdentityCrypto
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding

private const val ACCOUNT_CARD_KEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun checkDefaultAccountQr(data: AccountExportView, expectedType: String) {
    val mode = defaultAccountExportMode(data.accountType)
    val urDecoder = URDecoder()
    val qrReader = com.google.zxing.qrcode.QRCodeReader()
    UrEncoder(mode.urType, checkNotNull(mode.cbor(data)), 30).use { encoder ->
        repeat(encoder.partCount * 6) {
            if (urDecoder.result == null) {
                val matrix = QrImage.matrix(encoder.nextPart())
                val side = matrix.width
                val pixels = IntArray(side * side) { i -> if (matrix[i % side, i / side]) 0x000000 else 0xffffff }
                val image = com.google.zxing.RGBLuminanceSource(side, side, pixels)
                val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(image))
                val frame = qrReader.decode(bitmap, mapOf(com.google.zxing.DecodeHintType.PURE_BARCODE to true)).text
                urDecoder.receivePart(frame)
            }
        }
    }
    val ur = checkNotNull(urDecoder.result).ur
    check(ur.type == expectedType)
    val key = when (val decoded = ur.decodeFromRegistry()) {
        is CryptoAccount -> decoded.outputDescriptors.single().hdKey
        is CryptoHDKey -> decoded
        else -> error("Unexpected account QR type")
    }
    check(key.key.contentEquals(data.publicKey) && key.chainCode.contentEquals(data.chainCode))
    check(key.origin.path == data.origin.removePrefix("m/").replace('h', '\''))
}

fun main() = runBlocking {
    org.oms.signer.i18n.installCardLanguage()
    val permittedSignetLiterals = mapOf(
        "session/SessionCardRegistry.kt" to listOf("if (summary.network == AppNetwork.SIGNET)"),
        "session/SessionTransactions.kt" to listOf("scannedNetwork == AppNetwork.SIGNET", "activeNetwork == AppNetwork.SIGNET"),
        "MainActivity.kt" to listOf("AppNetwork.SIGNET"),
        "ui/CardRegistryScreens.kt" to listOf("if (wallet.network == AppNetwork.SIGNET)"),
        "ui/SettingsScreen.kt" to listOf("homeNetwork == AppNetwork.SIGNET", "onSelectHomeNetwork(AppNetwork.SIGNET)"),
        "ui/WalletWorkbench.kt" to listOf("if (homeNetwork == AppNetwork.SIGNET)"),
        "ui/WalletScreens.kt" to listOf("if (network == AppNetwork.SIGNET)"),
        "ui/transaction/ReviewScreen.kt" to listOf("if (review.network == AppNetwork.SIGNET)"),
        "ui/SignerApp.kt" to listOf("if (network == AppNetwork.SIGNET && !paused"),
    )
    val sources = java.io.File("src/main/java/org/oms/signer")
    check(sources.isDirectory)
    sources.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
        val allowed = permittedSignetLiterals[file.relativeTo(sources).invariantSeparatorsPath].orEmpty()
        file.readLines().filter { "AppNetwork.SIGNET" in it }.forEach { line ->
            check(allowed.any { it in line }) { "unexpected fixed Signet in ${file.name}: $line" }
        }
    }

    val input = DataInputStream(FileInputStream("build/generated/qr-fixtures/account.bin"))
    val fingerprint: String
    val text: String
    val receive: List<String>
    val change: List<String>
    val frames: List<String>
    try {
        fingerprint = input.readUTF(); text = input.readUTF()
        receive = List(3) { input.readUTF() }; change = List(3) { input.readUTF() }
        frames = List(input.readInt()) { input.readUTF() }
    } finally { input.close() }

    data class Native(
        val network: AppNetwork,
        val account: UInt,
        val fp: String,
        val text: String,
        val parent: String,
        val chain: String,
        val key: String,
        val receive: List<String>,
        val change: List<String>,
    )
    val nativeInput = DataInputStream(FileInputStream("build/generated/qr-fixtures/native-accounts.bin"))
    val native = try {
        List(nativeInput.readInt()) {
            val network = if (nativeInput.readUTF() == "bitcoin") AppNetwork.BITCOIN else AppNetwork.SIGNET
            Native(
                network, nativeInput.readInt().toUInt(), nativeInput.readUTF(), nativeInput.readUTF(),
                nativeInput.readUTF(), nativeInput.readUTF(), nativeInput.readUTF(),
                List(3) { nativeInput.readUTF() }, List(3) { nativeInput.readUTF() },
            )
        }
    } finally { nativeInput.close() }
    val expectedNative = native.single { it.network == AppNetwork.SIGNET && it.account == 0u }

    val cardKey = ACCOUNT_CARD_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val cardRegistry = CardIdentityRegistry(MemoryRegistryFile(), TestCardIdentityCrypto())
        .apply { addFirstUseConfirmed(CardModel.SATOCHIP_V0_16, cardKey) }
    val cardBinding = WalletSignerBinding(ACCOUNT_CARD_KEY_HEX, CardModel.SATOCHIP_V0_16)

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var exits = 0
    var host = SessionController(dispatcher, { exits++ }, keycardRegistry = cardRegistry)
    suspend fun idle() = withTimeout(5000) { while (host.state.value.busy) delay(1) }

    suspend fun openProfile(account: PublicWalletAccount) {
        if (host.state.value.wallet != null || host.state.value.page != HostPage.HOME) {
            val prior = exits
            host.endSession()
            withTimeout(5000) { while (exits == prior) delay(1) }
            host = SessionController(dispatcher, { exits++ }, keycardRegistry = cardRegistry)
        }
        host.selectHomeNetwork(account.network)
        val stateField = SessionController::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(host) as kotlinx.coroutines.flow.MutableStateFlow<HostState>
        val pendingPolicy = account.accountType == AccountType.P2WSH && account.multisigDescriptor == null
        host.configureSelectedProfile(WalletEnrollmentResult(account, cardBinding))
        if (pendingPolicy) {
            host.openSavedCardProfile()
            check(host.state.value.page == HostPage.HOME && !host.state.value.busy)
        }
        host.openSavedCardProfile(allowUnverified = pendingPolicy); idle()
        check(host.state.value.page == HostPage.PSBT_SCAN && host.state.value.transaction.unverifiedMultisigScan == pendingPolicy)
        flow.value = flow.value.copy(page = HostPage.WALLET, temporaryCard = true, savedProfile = false)
        host.selectedProfile = null
        check(host.state.value.wallet?.network == account.network)
    }

    fun signetP2wpkhAccount(accountNum: UInt, xpubText: String): PublicWalletAccount {
        val xpub = xpubText.substringAfter(']').substringBefore(')').substringBefore('/')
        return PublicWalletAccount(
            network = AppNetwork.SIGNET,
            accountType = AccountType.P2WPKH,
            derivationPath = "m/84h/1h/${accountNum}h",
            masterFingerprint = fingerprint.uppercase(),
            accountXpub = xpub,
            multisigDescriptor = null,
        )
    }

    openProfile(signetP2wpkhAccount(0u, expectedNative.text))
    host.showAccountQr(); idle()
    val exported = checkNotNull(host.state.value.accountExport)
    check(exported.text == expectedNative.text)
    val expected = URDecoder()
    for (frame in frames) check(expected.receivePart(frame))
    val restored = expected.result.ur.decodeFromRegistry() as CryptoAccount
    val legacyKey = restored.outputDescriptors[0].hdKey
    val legacy = AccountExportView(
        AccountType.P2WPKH, 84u, 3u, "m/84h/1h/0h", "",
        restored.masterFingerprint, legacyKey.parentFingerprint, legacyKey.key, legacyKey.chainCode,
        1u, 0u, text,
    )
    check(accountCbor(legacy).contentEquals(expected.result.ur.cborBytes)) {
        "registry mapping differs from external Sparrow-accepted payload"
    }
    check(restored.outputDescriptors.size == 1)
    check(restored.outputDescriptors[0].scriptExpressions == listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH))
    check(legacyKey.useInfo.network == CryptoCoinInfo.Network.TESTNET)

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    for (case in native) {
        val coin = if (case.network == AppNetwork.BITCOIN) "0h" else "1h"
        openProfile(
            PublicWalletAccount(
                network = case.network,
                accountType = AccountType.P2WPKH,
                derivationPath = "m/84h/$coin/${case.account}h",
                masterFingerprint = case.fp.uppercase(),
                accountXpub = case.text.substringAfter(']').substringBefore(')').substringBefore('/'),
                multisigDescriptor = null,
            ),
        )
        host.showAccountQr(); idle()
        val value = checkNotNull(host.state.value.accountExport)
        check(value.text == case.text && hex(value.publicKey) == case.key && hex(value.chainCode) == case.chain && hex(value.parentFingerprint) == case.parent)
        for (density in listOf(10, 30, 120)) {
            val encoded = UrEncoder("crypto-account", accountCbor(value), density)
            val decoded = URDecoder()
            repeat(encoded.partCount) { check(decoded.receivePart(encoded.nextPart())) }; encoded.close()
            val recovered = decoded.result.ur.decodeFromRegistry() as CryptoAccount
            val key = recovered.outputDescriptors[0].hdKey
            check(!key.isPrivateKey && hex(key.key) == case.key && hex(key.chainCode) == case.chain)
            check(hex(recovered.masterFingerprint) == case.fp && key.origin.depth == 3)
            check(key.origin.path == "84'/${if (case.network == AppNetwork.BITCOIN) 0 else 1}'/${case.account}'")
        }
        host.returnToWallet(); host.showAddress(); idle()
        for (chain in listOf(AddressChain.RECEIVE, AddressChain.CHANGE)) {
            host.showAddressPage(chain, 0); idle()
            check(host.state.value.addressBook.rows.size == 10)
            check(host.state.value.addressBook.rows.take(3) == (if (chain == AddressChain.RECEIVE) case.receive else case.change))
        }
    }

    DataInputStream(FileInputStream("build/generated/qr-fixtures/single-sig-accounts.bin")).use { sigInput ->
        fun readStr(): String = sigInput.readUTF()
        repeat(sigInput.readInt()) {
            val network = if (readStr() == "bitcoin") AppNetwork.BITCOIN else AppNetwork.SIGNET
            val purpose = sigInput.readInt()
            val account = sigInput.readInt().toUInt()
            val fp = readStr()
            val expectedText = readStr()
            val parent = readStr()
            val chainCode = readStr()
            val publicKey = readStr()
            val receiveList = List(3) { readStr() }
            val changeList = List(3) { readStr() }
            val kind = when (purpose) {
                44 -> AccountType.P2PKH
                49 -> AccountType.P2SH_P2WPKH
                84 -> AccountType.P2WPKH
                86 -> AccountType.P2TR
                else -> error("purpose")
            }
            val coin = if (network == AppNetwork.BITCOIN) "0h" else "1h"
            openProfile(
                PublicWalletAccount(
                    network = network,
                    accountType = kind,
                    derivationPath = "m/${purpose}h/$coin/${account}h",
                    masterFingerprint = fp.uppercase(),
                    accountXpub = expectedText.substringAfter(']').substringBefore(')').substringBefore('/'),
                    multisigDescriptor = null,
                ),
            )
            check(host.state.value.wallet?.accountType == kind)
            host.showAccountQr(); idle()
            val value = checkNotNull(host.state.value.accountExport)
            check(value.text == expectedText && hex(value.publicKey) == publicKey && hex(value.chainCode) == chainCode && hex(value.parentFingerprint) == parent && hex(value.fingerprint) == fp)
            val field = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            val session = field.get(host) as WalletSession
            PublicWallet.restore(session.confirmedProfileAccount()).use { public ->
                val restoredExport = public.exportAccount()
                check(restoredExport.text == expectedText && accountCbor(restoredExport).contentEquals(accountCbor(value)))
                check(hdkeyCbor(restoredExport).contentEquals(hdkeyCbor(value)))
                check(public.address(AddressChain.RECEIVE, 0u) == receiveList[0])
                check(public.address(AddressChain.CHANGE, 0u) == changeList[0])
            }
            check(value.depth == 3.toUByte() && value.purpose == purpose.toUInt())
            val recovered = com.sparrowwallet.hummingbird.UR("crypto-account", accountCbor(value)).decodeFromRegistry() as CryptoAccount
            val expressions = when (kind) {
                AccountType.P2PKH -> listOf(ScriptExpression.PUBLIC_KEY_HASH)
                AccountType.P2SH_P2WPKH -> listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
                AccountType.P2WPKH -> listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH)
                AccountType.P2TR -> listOf(ScriptExpression.TAPROOT)
                else -> error("single-signature fixture")
            }
            check(recovered.outputDescriptors.single().scriptExpressions == expressions)
            check(recovered.outputDescriptors.single().hdKey.origin.path == "${purpose}'/${if (network == AppNetwork.BITCOIN) 0 else 1}'/${account}'")
            val recoveredHdKey = com.sparrowwallet.hummingbird.UR("crypto-hdkey", hdkeyCbor(value)).decodeFromRegistry() as CryptoHDKey
            check(!recoveredHdKey.isPrivateKey && hex(recoveredHdKey.key) == publicKey && hex(recoveredHdKey.chainCode) == chainCode)
            check(recoveredHdKey.origin.path == "${purpose}'/${if (network == AppNetwork.BITCOIN) 0 else 1}'/${account}'")
            host.returnToWallet(); host.showAddress(); idle()
            check(host.state.value.addressBook.rows.take(3) == receiveList)
            host.showAddressPage(AddressChain.CHANGE, 0); idle()
            check(host.state.value.addressBook.rows.take(3) == changeList)
        }
    }

    openProfile(signetP2wpkhAccount(0u, expectedNative.text))
    host.showAddress(); idle()
    check(host.state.value.page == HostPage.ADDRESS && host.state.value.addressBook.rows.take(3) == expectedNative.receive)
    host.showAddressPage(AddressChain.CHANGE, 19); idle()
    check(host.state.value.addressBook.page == 19 && host.state.value.addressBook.rows.size == 10 && host.state.value.addressBook.chain == AddressChain.CHANGE)
    host.showAddressPage(AddressChain.CHANGE, 20); host.showAddressPage(AddressChain.CHANGE, -1); idle()
    check(host.state.value.addressBook.page == 19)
    host.showAddressQr(5u); check(host.state.value.addressBook.qrIndex == null)
    host.showAddressQr(195u); check(host.state.value.addressBook.qrIndex == 195u)
    host.hideAddressQr(); check(host.state.value.addressBook.qrIndex == null)
    host.showAddressPage(AddressChain.RECEIVE, 0); idle()
    host.showAddressScanner(); host.publicScanResult(PublicScanResult.Address(receive[0])); idle()
    check(host.state.value.page == HostPage.ADDRESS_RESULT)
    check(host.state.value.addressBook.lookup?.match == null && host.state.value.addressBook.lookup?.invalid == false)
    for (chain in listOf(AddressChain.RECEIVE, AddressChain.CHANGE)) for (index in 0..2) {
        val expectedAddress = (if (chain == AddressChain.RECEIVE) expectedNative.receive else expectedNative.change)[index]
        host.showAddressScanner()
        PublicQrScanner(addressMode = true, clock = { 0L }).use { scanner ->
            val uri = "bitcoin:$expectedAddress?amount=0.001&label=Fixture"
            host.publicScanResult(scanner.receive(uri.encodeToByteArray()))
        }
        idle()
        check(host.state.value.addressBook.lookup?.address == expectedAddress)
        val match = checkNotNull(host.state.value.addressBook.lookup?.match)
        check(match.chain == chain && match.index == index.toUInt() && match.address == expectedAddress)
        check(match.path.endsWith("/${if (chain == AddressChain.RECEIVE) 0 else 1}/$index")) { match.path }
    }
    host.showAddressScanner(); host.publicScanResult(PublicScanResult.Address("bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu")); idle()
    check(host.state.value.addressBook.lookup?.match == null && host.state.value.addressBook.lookup?.invalid == false)
    host.showAddressScanner()
    PublicQrScanner(addressMode = true, clock = { 0L }).use { scanner ->
        host.publicScanResult(scanner.receive("unrelated text".encodeToByteArray()))
    }
    check(host.state.value.page == HostPage.ADDRESS_SCAN && host.state.value.addressBook.lookup == null)
    check(host.state.value.scanError?.resolve(::chineseString) == "未识别到比特币地址，请确认二维码后重扫")
    host.restartScanner()
    check(host.state.value.scanError == null)
    host.publicScanResult(PublicScanResult.Address("invalid")); idle()
    check(host.state.value.addressBook.lookup?.invalid == true)
    check(host.state.value.addressBook.lookup?.address == null)
    host.returnToAddressList(); check(host.state.value.page == HostPage.ADDRESS && host.state.value.addressBook.lookup == null)

    val mainnetCase = native.single { it.network == AppNetwork.BITCOIN && it.account == 0u }
    openProfile(
        PublicWalletAccount(
            network = AppNetwork.BITCOIN,
            accountType = AccountType.P2WPKH,
            derivationPath = "m/84h/0h/0h",
            masterFingerprint = mainnetCase.fp.uppercase(),
            accountXpub = mainnetCase.text.substringAfter(']').substringBefore(')').substringBefore('/'),
            multisigDescriptor = null,
        ),
    )
    check(host.state.value.accountExport == null && host.state.value.addressBook.lookup == null && host.state.value.addressBook.rows.isEmpty())
    host.showAccountQr(); idle()
    val main = checkNotNull(host.state.value.accountExport)
    check(main.coinType == 0u && main.text != text)
    val decoder = URDecoder(); val encoder = UrEncoder("crypto-account", accountCbor(main), 30)
    repeat(encoder.partCount) { decoder.receivePart(encoder.nextPart()) }; encoder.close()
    val mainKey = (decoder.result.ur.decodeFromRegistry() as CryptoAccount).outputDescriptors[0].hdKey
    check(mainKey.useInfo == null || mainKey.useInfo.network == CryptoCoinInfo.Network.MAINNET)
    checkDefaultAccountQr(main, "crypto-account")

    DataInputStream(FileInputStream("build/generated/qr-fixtures/multisig-account.bin")).use { fixture ->
        val descriptor = fixture.readUTF()
        val receiveAddress = fixture.readUTF()
        val changeAddress = fixture.readUTF()
        val cosigner = fixture.readUTF()
        val p2shMultisigAccount = PublicWalletAccount(
            network = AppNetwork.SIGNET,
            accountType = AccountType.P2SH_MULTISIG,
            derivationPath = "m/45h",
            masterFingerprint = "73C5DA0A",
            accountXpub = cosigner.substringAfter(']').substringBefore('/'),
            multisigDescriptor = descriptor,
        )
        check(runCatching { PublicWallet.restore(p2shMultisigAccount) }.exceptionOrNull() is org.oms.signer.bindings.SessionException.InvalidAccount)

        fun decodeBase58(s: String): ByteArray {
            val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
            var num = java.math.BigInteger.ZERO
            val base = java.math.BigInteger.valueOf(58)
            for (ch in s) {
                val idx = alphabet.indexOf(ch)
                check(idx >= 0)
                num = num.multiply(base).add(java.math.BigInteger.valueOf(idx.toLong()))
            }
            val raw = num.toByteArray().let { if (it.isNotEmpty() && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            val pad = ByteArray(82 - raw.size)
            return pad + raw
        }

        DataInputStream(FileInputStream("build/generated/qr-fixtures/multisig-native.bin")).use { nativeFixture ->
            val nativePolicy = nativeFixture.readUTF()
            val nativeCosigner = nativeFixture.readUTF()
            val wshPaired = PublicWalletAccount(
                network = AppNetwork.SIGNET,
                accountType = AccountType.P2WSH,
                derivationPath = "m/48h/1h/0h/2h",
                masterFingerprint = "73C5DA0A",
                accountXpub = nativeCosigner.substringAfter(']').substringBefore(')').substringBefore('/'),
                multisigDescriptor = nativePolicy,
            )
            openProfile(wshPaired)
            check(!host.state.value.wallet?.descriptor.isNullOrEmpty()) { "wallet=${host.state.value.wallet}" }
            host.showAccountQr(); idle()
            val nativeExport = checkNotNull(host.state.value.accountExport)
            checkDefaultAccountQr(nativeExport, "crypto-hdkey")
            check(nativeExport.text == nativeCosigner)
            val wshAccount = com.sparrowwallet.hummingbird.UR("crypto-account", accountCbor(nativeExport)).decodeFromRegistry() as CryptoAccount
            check(wshAccount.outputDescriptors.single().scriptExpressions == listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.COSIGNER))
            check(wshAccount.outputDescriptors.single().hdKey.origin.path == "48'/1'/0'/2'")
            host.returnToWallet()

            val body = nativePolicy.substringBefore('#').removePrefix("wsh(sortedmulti(").substringBeforeLast("))")
            val segs = body.split(',')
            val threshold = segs[0].toInt()
            val hdKeys = segs.drop(1).map { expr ->
                val bracket = expr.substringAfter('[').substringBefore(']')
                val fpHex = bracket.substringBefore('/')
                val fpBytes = fpHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val pathParts = bracket.substringAfter('/').split('/').map { s ->
                    com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent(s.trimEnd('h', '\'').toInt(), s.endsWith('h') || s.endsWith('\''))
                }
                val xpubText = expr.substringAfter(']').substringBefore('/')
                val decoded58 = decodeBase58(xpubText)
                val parentFp = decoded58.copyOfRange(5, 9)
                val chainCode = decoded58.copyOfRange(13, 45)
                val pubKey = decoded58.copyOfRange(45, 78)
                CryptoHDKey(
                    false, pubKey, chainCode,
                    CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
                    com.sparrowwallet.hummingbird.registry.CryptoKeypath(pathParts, fpBytes, pathParts.size),
                    null, parentFp,
                )
            }
            val outputCbor = CryptoOutput(
                listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.SORTED_MULTISIG),
                MultiKey(threshold, null, hdKeys),
            ).toUR().cborBytes
            val inspected = inspectMultisig(AppNetwork.SIGNET, nativePolicy, byteArrayOf())
            check(inspectMultisig(AppNetwork.SIGNET, "", outputCbor) == inspected)
            val bsmsNative = "BSMS 1.0\n${nativePolicy.substringBefore('#').replace("/<0;1>/*", "/**")}\nNo path restrictions\n${inspected.firstAddress}"
            check(inspectMultisig(AppNetwork.SIGNET, bsmsNative, byteArrayOf()) == inspected)
            check(runCatching { inspectMultisig(AppNetwork.BITCOIN, "", outputCbor) }.isFailure)
            val urEncoder = UrEncoder("crypto-output", outputCbor, 30)
            var scanned: PublicScanResult = PublicScanResult.NoCode
            var tick = 0L
            PublicQrScanner.policy(clock = { ++tick }).use { scanner ->
                repeat(urEncoder.partCount * 3 + 5) {
                    if (scanned !is PublicScanResult.PolicyUrOutput) {
                        scanned = scanner.receive(urEncoder.nextPart().toByteArray())
                        check(scanned !is PublicScanResult.Error) { "unexpected error: $scanned" }
                    }
                }
            }
            urEncoder.close()
            check(scanned is PublicScanResult.PolicyUrOutput) { "did not recover crypto-output: $scanned" }
            val field = SessionController::class.java.getDeclaredField("wallet").apply { isAccessible = true }
            val session = field.get(host) as WalletSession
            PublicWallet.restore(session.confirmedProfileAccount()).use { public ->
                val restoredExport = public.exportAccount()
                check(restoredExport.text == nativeCosigner)
                check(accountCbor(restoredExport).contentEquals(accountCbor(nativeExport)))
                check(hdkeyCbor(restoredExport).contentEquals(hdkeyCbor(nativeExport)))
                check(public.address(AddressChain.RECEIVE, 0u) == inspected.firstAddress)
                val chg = public.address(AddressChain.CHANGE, 199u)
                check(public.findAddress("bitcoin:$chg?amount=1")?.let { it.chain == AddressChain.CHANGE && it.index == 199u } == true)
                check(public.findAddress(public.address(AddressChain.CHANGE, 200u)) == null)
            }
            // Cross-network address lookup & multisig scan rejection on Signet/Mainnet profiles.
            host.showAddress(); idle()
            host.showAddressScanner()
            val mainnetAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
            PublicQrScanner(addressMode = true, clock = { 0L }, expectedNetwork = AppNetwork.SIGNET).use { scanner ->
                host.publicScanResult(scanner.receive("bitcoin:$mainnetAddress?label=Fixture".encodeToByteArray()))
            }
            idle()
            check(host.state.value.page == HostPage.ADDRESS_RESULT)
            check(host.state.value.addressBook.lookup?.let {
                !it.invalid && it.match == null && it.address == mainnetAddress && it.networkHint == AppNetwork.BITCOIN
            } == true)
            host.returnToAddressList(); host.returnToWallet()

            openProfile(wshPaired.copy(multisigDescriptor = null))
            host.showAddress()
            check(host.state.value.page == HostPage.WALLET)
            host.showAccountQr(); idle()
            check(host.state.value.accountExport?.xpub == wshPaired.accountXpub)
            host.showMultisigScanner()
            host.publicScanResult(PublicScanResult.Psbt(byteArrayOf(1)))
            check(host.state.value.page == HostPage.POLICY_SCAN && host.state.value.scanError?.resolve(::chineseString)?.contains("不是多签配置") == true)
            host.restartScanner()
            host.publicScanResult(PublicScanResult.PolicyText("invalid")); idle()
            check(host.state.value.page == HostPage.POLICY_SCAN && host.state.value.scanError?.resolve(::chineseString)?.contains("配置无效") == true)
            host.restartScanner()
            host.publicScanResult(PublicScanResult.PolicyText(nativePolicy)); idle()
            check(host.state.value.page == HostPage.POLICY_REVIEW)
            host.returnToMultisigScanner()
            check(host.state.value.page == HostPage.POLICY_SCAN && host.state.value.multisigPreview == null)
            host.leaveScanner()
            check(host.state.value.page == HostPage.ACCOUNT_QR)

            openProfile(wshPaired.copy(masterFingerprint = "00000000", multisigDescriptor = null))
            host.showMultisigScanner()
            host.publicScanResult(PublicScanResult.PolicyText(nativePolicy)); idle()
            check(host.state.value.page == HostPage.POLICY_SCAN && host.state.value.scanError?.resolve(::chineseString)?.contains("未包含当前卡片公钥") == true)
        }
        val scannedHint = org.oms.signer.bindings.detectQrTextNetworkHint(descriptor)
        val crossMsg = org.oms.signer.session.crossNetworkScanMessage(AppNetwork.BITCOIN, scannedHint)
        check(crossMsg?.contains("Signet 测试网数据") == true) {
            "expected cross-network multisig scan error on mainnet wallet, got $crossMsg"
        }
    }

    var crossTick = 0L
    PublicQrScanner(false, clock = { ++crossTick }, expectedNetwork = AppNetwork.BITCOIN).use { scanner ->
        val err = scanner.receive("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx".toByteArray())
        check(err is PublicScanResult.Error && "Signet 测试网数据" in err.message && "主网模式" in err.message)
    }
    PublicQrScanner(false, clock = { ++crossTick }, expectedNetwork = AppNetwork.SIGNET).use { scanner ->
        val err = scanner.receive("wpkh(xpub6BosfCnifzxcFwrSzQiqu2DBVTshkCXacvNsWGYJVVhhawA7d4R5WSWGFNbi8Aw6ZRc1brxMyWMzG3DSSSSoekkudhUd9yLb6qx39T9nMdj)".toByteArray())
        check(err is PublicScanResult.Error && "比特币主网数据" in err.message && "Signet 测试网模式" in err.message)
    }
    val grouped = org.oms.signer.ui.formatGroupedAddress("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
    check(grouped.text.replace(" ", "") == "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
    check(grouped.spanStyles.size >= 4)
    check(grouped.spanStyles.all { it.item.fontWeight == null })
    check(grouped.spanStyles[0].item.color == org.oms.signer.ui.TextPrimary)
    check(grouped.spanStyles[1].item.color == org.oms.signer.ui.TextSecondary)
    check(!org.oms.signer.ui.shouldShowScannerRestart(0, null))
    check(org.oms.signer.ui.shouldShowScannerRestart(10, null))
    check(org.oms.signer.ui.shouldShowScannerRestart(0, "err"))
    val prior = exits
    host.endSession(); withTimeout(5000) { while (exits == prior) delay(1) }
    check(host.state.value.accountExport == null)
    println("PASS: four external account exports and Sparrow-accepted registry mapping; 24 independent addresses; paged lists; bounded scan lookup with URI/network/invalid cases; account invalidation, multisig configuration confirmation and session close")
}
