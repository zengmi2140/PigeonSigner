package org.oms.signer.qr

import androidx.compose.ui.unit.dp
import org.oms.signer.i18n.installCardLanguage
import org.oms.signer.bindings.CodecResult
import org.oms.signer.bindings.QrFormat
import org.oms.signer.bindings.QrSession
import org.oms.signer.bindings.QrUpdate
import org.oms.signer.bindings.qrBudget
import com.sparrowwallet.hummingbird.Bytewords
import com.sparrowwallet.hummingbird.fountain.FountainEncoder
import java.io.File
import java.util.Base64

fun main() {
    installCardLanguage()
    val records=File("build/generated/qr-fixtures/cases.bin").inputStream().use { raw ->
        java.io.DataInputStream(raw).use { input ->
            List(input.readInt()) {
                val id=input.readUTF()
                val expected=ByteArray(input.readInt()).also(input::readFully)
                val frames=List(input.readInt()) { input.readUTF() }
                Triple(id,expected,frames)
            }
        }
    }
    for ((id,expected,frames) in records) {
        val bridge=QrCodecBridge()
        QrSession(bridge).use { scan ->
            val generation=scan.restart(0u)
            var recovered:ByteArray?=null
            var now=0uL
            for (frame in frames.reversed()) {
                val result=scan.receive(generation,frame,++now)
                check(result !is QrUpdate.Rejected) { "fixture rejected: $id $result" }
                if (result is QrUpdate.Complete) recovered=result.bytes
                check(scan.receive(generation,frame,++now) !is QrUpdate.Rejected)
            }
            check(recovered.contentEquals(expected)) { "external fixture mismatch: $id" }
        }
        for (density in listOf(10,30,120)) {
            val encoder=UrEncoder("crypto-psbt",cborBytes(expected),density)
            val decoder=QrCodecBridge();decoder.startDecode(QrFormat.UR,qrBudget())
            val seen=mutableSetOf<String>();var completed:ByteArray?=null
            // Skip the first systematic cycle: recovery must work from fountain frames.
            repeat(encoder.partCount) { encoder.nextPart() }
            repeat(encoder.partCount*12+10) {
                val frame=encoder.nextPart();seen+=frame
                if (completed==null) {
                    when(val result=decoder.receivePart(frame)) {
                        is CodecResult.Complete -> completed=result.bytes
                        is CodecResult.Progress -> Unit
                        else -> error("UR recovery failed: $id $density ${result.javaClass.simpleName}")
                    }
                }
            }
            check(seen.size>encoder.partCount) { "encoder repeats only first cycle" }
            check(completed.contentEquals(cborBytes(expected))) { "UR fountain recovery: $id $density" }
            check(encoder.maximumFragmentLength<=density)
            encoder.close();decoder.stopDecode()
        }
    }
    fun base32(bytes:ByteArray):String {
        val alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";val out=StringBuilder();var bits=0;var value=0
        for (b in bytes) { value=(value shl 8) or (b.toInt() and 255);bits+=8
            while(bits>=5) {bits-=5;out.append(alphabet[(value ushr bits) and 31])}
        }
        if(bits>0)out.append(alphabet[(value shl (5-bits)) and 31]);return out.toString()
    }
    fun deflate(bytes:ByteArray):ByteArray {
        val encoder=java.util.zip.Deflater(9,true)
        return try { encoder.setInput(bytes);encoder.finish()
            val out=java.io.ByteArrayOutputStream();val b=ByteArray(8192)
            while(!encoder.finished()) {val n=encoder.deflate(b);check(n>0);out.write(b,0,n)}
            out.toByteArray()
        } finally {encoder.end()}
    }
    val sample=records.first().second
    val previousLocale = java.util.Locale.getDefault()
    val localeFrames = mutableMapOf<Pair<Boolean, Int>, List<String>>()
    try {
        java.util.Locale.setDefault(java.util.Locale.FRANCE)
        for (english in listOf(false, true)) for (density in listOf(10, 30, 120)) {
            installCardLanguage(english)
            val encoder = UrEncoder("crypto-psbt", cborBytes(sample), density)
            val frames = mutableListOf<String>()
            var recovered: ByteArray? = null
            QrSession(QrCodecBridge(setOf("crypto-psbt", "bytes"))).use { scanner ->
                val generation = scanner.restart(0u)
                var now = 0uL
                while (recovered == null && frames.size < encoder.partCount * 4 + 20) {
                    val frame = encoder.nextPart()
                    frames += frame
                    when (val update = scanner.receive(generation, frame, ++now)) {
                        is QrUpdate.Rejected -> error("localized PSBT QR rejected at density $density: $update")
                        is QrUpdate.Complete -> recovered = update.bytes
                        else -> Unit
                    }
                }
            }
            check(recovered.contentEquals(sample)) { "PSBT payload changed in locale=$english density=$density" }
            localeFrames[english to density] = frames
            encoder.close()
        }
        for (density in listOf(10, 30, 120)) {
            check(localeFrames.getValue(false to density) == localeFrames.getValue(true to density)) {
                "QR frames changed with locale at density $density"
            }
        }
    } finally {
        java.util.Locale.setDefault(previousLocale)
        installCardLanguage()
    }
    fun bbqr(frame:String):CodecResult = QrCodecBridge().also { it.startDecode(QrFormat.BBQR,qrBudget()) }.receivePart(frame)
    check((bbqr("B\$HP0100"+sample.joinToString("") { "%02X".format(it) }) as CodecResult.Complete).bytes.contentEquals(sample))
    for (bad in listOf("B\$2P0000AA","B\$2P0101AA","B\$2J0100AA","B\$HP0100A","B\$2P0100A","B\$2P0100AB","B\$ZP0100AA","B\$2PZZZZAA")) {
        check(bbqr(bad) !is CodecResult.Complete && bbqr(bad) !is CodecResult.Progress) { "bad BBQr accepted" }
    }
    val packed=deflate(sample)
    check((bbqr("B\$ZP0100"+base32(packed)) as CodecResult.Complete).bytes.contentEquals(sample))
    check(bbqr("B\$ZP0100"+base32(packed+byteArrayOf(0)))==CodecResult.Malformed)
    check(bbqr("B\$ZP0100"+base32(packed.copyOf(packed.size-1)))==CodecResult.Malformed)
    val limited=QrCodecBridge();limited.startDecode(QrFormat.BBQR,qrBudget().copy(maxPayloadBytes=100u))
    check(limited.receivePart("B\$ZP0100"+base32(deflate(ByteArray(101))))==CodecResult.TooLarge)
    val atLimit=QrCodecBridge();atLimit.startDecode(QrFormat.BBQR,qrBudget().copy(maxPayloadBytes=100u))
    check((atLimit.receivePart("B\$ZP0100"+base32(deflate(ByteArray(100)))) as CodecResult.Complete).bytes.size==100)
    val bridge=QrCodecBridge();bridge.startDecode(QrFormat.BBQR,qrBudget())
    check(bridge.receivePart("B\$HP02007073") is CodecResult.Progress)
    check(bridge.receivePart("B\$HP02007073") is CodecResult.Progress)
    check(bridge.receivePart("B\$HP02000000") == CodecResult.Conflict)
    bridge.startDecode(QrFormat.UR,qrBudget())
    val part=FountainEncoder.Part(1,2,100,1,ByteArray(50))
    fun ur(part:FountainEncoder.Part)="ur:crypto-psbt/${part.seqNum}-${part.seqLen}/"+Bytewords.encode(part.toCborBytes(),Bytewords.Style.MINIMAL)
    check(bridge.receivePart(ur(part)) is CodecResult.Progress)
    check(bridge.receivePart(ur(FountainEncoder.Part(2,2,100,2,ByteArray(50)))) == CodecResult.Conflict)
    for (part in listOf(FountainEncoder.Part(1,4097,100,1,ByteArray(50)),FountainEncoder.Part(1,2,Int.MAX_VALUE,1,ByteArray(50)))) {
        bridge.startDecode(QrFormat.UR,qrBudget());check(bridge.receivePart(ur(part))==CodecResult.TooLarge)
    }
    bridge.startDecode(QrFormat.UR,qrBudget())
    check(bridge.receivePart(ur(FountainEncoder.Part(1,4096,4096,1,ByteArray(1)))) is CodecResult.Progress)
    bridge.startDecode(QrFormat.BBQR,qrBudget())
    check(bridge.receivePart("B\$2PZZZYAA") is CodecResult.Progress)
    // A custom part budget is the codec's responsibility: the two-char header
    // cannot exceed 1295, so only a smaller budget binds BBQr below that. The
    // codec folds an over-budget part count into Malformed (the same bounded()
    // guard as a bad index), while the core reports Specter's over-budget total
    // as TooLarge; both fail closed, only the reported reason differs.
    val twoParts=QrCodecBridge();twoParts.startDecode(QrFormat.BBQR,qrBudget().copy(maxParts=2u))
    check(twoParts.receivePart("B\$2P0200AA") is CodecResult.Progress)
    twoParts.startDecode(QrFormat.BBQR,qrBudget().copy(maxParts=2u))
    check(twoParts.receivePart("B\$2P0300AA")==CodecResult.Malformed)
    val belowFormatMax=QrCodecBridge();belowFormatMax.startDecode(QrFormat.BBQR,qrBudget().copy(maxParts=1294u))
    check(belowFormatMax.receivePart("B\$2PZZZYAA")==CodecResult.Malformed)
    val formatMax=QrCodecBridge();formatMax.startDecode(QrFormat.BBQR,qrBudget().copy(maxParts=4096u))
    check(formatMax.receivePart("B\$2PZZZYAA") is CodecResult.Progress)
    // Decompression probes: a small compressed frame may inflate to the
    // payload budget, and the bounded inflater must stop at the limit instead of
    // materializing a larger payload.
    fun used():Long { val runtime=Runtime.getRuntime(); return runtime.totalMemory()-runtime.freeMemory() }
    val big=ByteArray(4*1024*1024).also { it[0]=1 }
    val packedBig=deflate(big)
    System.gc();val before=used();val started=System.nanoTime()
    val inflated=bbqr("B\$ZP0100"+base32(packedBig)) as CodecResult.Complete
    val elapsed=(System.nanoTime()-started)/1_000_000
    check(inflated.bytes.size==big.size)
    println("bbqr inflate at limit: ${packedBig.size} compressed -> ${inflated.bytes.size} bytes, ${elapsed} ms, heap delta ${(used()-before)/1024} KiB (indicative)")
    val double=deflate(ByteArray(8*1024*1024))
    System.gc();val beforeDouble=used();val startedDouble=System.nanoTime()
    check(bbqr("B\$ZP0100"+base32(double))==CodecResult.TooLarge)
    println("bbqr inflate over limit: ${double.size} compressed -> bounded at 4 MiB, ${(System.nanoTime()-startedDouble)/1_000_000} ms, heap delta ${(used()-beforeDouble)/1024} KiB (indicative)")
    val bomb=byteArrayOf(0x85.toByte(),1,2,0x18,100,1,0x5a,0x7f,-1,-1,-1)
    bridge.startDecode(QrFormat.UR,qrBudget())
    val malformed="ur:crypto-psbt/1-2/"+Bytewords.encode(bomb,Bytewords.Style.MINIMAL)
    check(bridge.receivePart(malformed)==CodecResult.TooLarge)
    val tiny=qrBudget().copy(maxEncodedBytes=12u,maxUrFrames=1u)
    bridge.startDecode(QrFormat.BBQR,tiny)
    check(bridge.receivePart("B\$HP02007073") is CodecResult.Progress)
    check(bridge.receivePart("B\$HP020174ff")==CodecResult.TooLarge)
    check(runCatching { UrEncoder("crypto-psbt",cborBytes(sample),11) }.isFailure)
    QrSession(QrCodecBridge()).use { session ->
        check(session.startEncoding("crypto-psbt",cborBytes(sample),30u))
        check(session.nextEncodedPart()?.startsWith("UR:CRYPTO-PSBT/")==true)
        session.stopEncoding();check(session.nextEncodedPart()==null)
        check(!session.startEncoding("crypto-psbt",cborBytes(sample),11u))
    }
    // BlueWallet / Nunchuk interoperability: ur:bytes raw PSBT & base64-in-ur:bytes, plus conflict rejection.
    val base64Sample=Base64.getEncoder().encode(sample)
    for (bytesPayload in listOf(sample, base64Sample)) {
        val encoder=UrEncoder("bytes",cborBytes(bytesPayload),30)
        QrSession(QrCodecBridge(setOf("crypto-psbt","bytes"))).use { session ->
            val g=session.restart(0u)
            var out:ByteArray?=null
            var t=0uL
            repeat(encoder.partCount*3+5) {
                if (out==null) {
                    val res=session.receive(g,encoder.nextPart(),++t)
                    check(res !is QrUpdate.Rejected) { "ur:bytes PSBT failed: $res" }
                    if (res is QrUpdate.Complete) out=res.bytes
                }
            }
            check(out.contentEquals(sample)) { "ur:bytes PSBT content mismatch" }
        }
        encoder.close()
    }
    QrSession(QrCodecBridge(setOf("crypto-psbt","bytes"))).use { mixed ->
        val g=mixed.restart(0u)
        val e1=UrEncoder("crypto-psbt",cborBytes(sample),10)
        val e2=UrEncoder("bytes",cborBytes(sample),10)
        check(mixed.receive(g,e1.nextPart(),1u) is QrUpdate.Progress)
        check(mixed.receive(g,e2.nextPart(),2u) is QrUpdate.Rejected)
        e1.close();e2.close()
    }
    // Multi-part ur:bytes policy scanning via QrSession.newPolicy
    val bsmsText="BSMS 1.0\nwsh(sortedmulti(2,[73c5da0a/48'/1'/0'/2']tpub/**))\nNo path restrictions\ntb1qexample"
    val bsmsEncoder=UrEncoder("bytes",cborBytes(bsmsText.toByteArray()),30)
    QrSession.newPolicy(QrCodecBridge(setOf("bytes","crypto-output"))).use { policyScan ->
        val g=policyScan.restart(0u)
        var recoveredText:String?=null
        var t=0uL
        repeat(bsmsEncoder.partCount*3+5) {
            if (recoveredText==null) {
                val res=policyScan.receive(g,bsmsEncoder.nextPart(),++t)
                check(res !is QrUpdate.Rejected) { "ur:bytes policy failed: $res" }
                if (res is QrUpdate.PolicyText) recoveredText=res.text
            }
        }
        check(recoveredText==bsmsText) { "ur:bytes BSMS mismatch" }
    }
    bsmsEncoder.close()
    QrSession.newUniversal(QrCodecBridge(setOf("crypto-psbt", "bytes", "crypto-output"))).use { universal ->
        val sampleB64 = Base64.getEncoder().encodeToString(sample)
        var g = universal.restart(0u)
        val singlePsbt = universal.receive(g, sampleB64, 1u)
        check(singlePsbt is QrUpdate.Complete && singlePsbt.bytes.contentEquals(sample)) {
            "universal single PSBT failed: $singlePsbt"
        }

        val urPsbtEncoder = UrEncoder("crypto-psbt", cborBytes(sample), 30)
        g = universal.restart(10u)
        var multipartPsbt: QrUpdate? = null
        var t = 11uL
        repeat(urPsbtEncoder.partCount * 3 + 5) {
            if (multipartPsbt == null) {
                val res = universal.receive(g, urPsbtEncoder.nextPart(), ++t)
                check(res !is QrUpdate.Rejected) { "universal UR PSBT rejected: $res" }
                if (res is QrUpdate.Complete) multipartPsbt = res
            }
        }
        urPsbtEncoder.close()
        val donePsbt = multipartPsbt
        check(donePsbt is QrUpdate.Complete && donePsbt.bytes.contentEquals(sample))

        g = universal.restart(100u)
        val btcAddr = universal.receive(g, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", 101u)
        check(btcAddr is QrUpdate.Address && btcAddr.network == org.oms.signer.bindings.AppNetwork.BITCOIN)

        g = universal.restart(102u)
        val signetUri = universal.receive(g, "bitcoin:tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx?amount=1.25", 103u)
        check(signetUri is QrUpdate.Address && signetUri.network == org.oms.signer.bindings.AppNetwork.SIGNET)

        g = universal.restart(104u)
        check(universal.receive(g, "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080", 105u) is QrUpdate.Rejected)

        g = universal.restart(106u)
        val bsmsDirect = universal.receive(g, bsmsText, 107u)
        check(bsmsDirect is QrUpdate.PolicyText && bsmsDirect.text == bsmsText)

        g = universal.restart(108u)
        check(universal.receive(g, "PIGEON-KC1:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:ece92f9f", 109u) is QrUpdate.Rejected)

        g = universal.restart(110u)
        check(universal.receive(g, "PIGEON-SC1:16:0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798:00000000", 111u) is QrUpdate.Rejected)

        g = universal.restart(112u)
        check(universal.receive(g, "not-a-bitcoin-payload", 113u) is QrUpdate.Rejected)
    }
    // The live export keeps frame progress visible while format controls are folded.
    check(formatQrFrameProgress(1, 1) == "单张静态码")
    check(formatQrFrameProgress(0, 1) == "单张静态码")
    check(formatQrFrameProgress(1, 5) == "动态二维码 · 第 1 / 5 帧")
    check(formatQrFrameProgress(4, 5) == "动态二维码 · 第 4 / 5 帧")
    installCardLanguage(english = true)
    check(formatQrFrameProgress(1, 1) == "Single static QR code")
    check(formatQrFrameProgress(1, 5) == "Frame 1 of 5")
    check(formatQrFrameProgress(5, 5) == "Frame 5 of 5")
    installCardLanguage()
    val singleDefault = org.oms.signer.ui.defaultAccountExportMode(org.oms.signer.bindings.AccountType.P2WPKH)
    val multisigDefault = org.oms.signer.ui.defaultAccountExportMode(org.oms.signer.bindings.AccountType.P2WSH)
    check(singleDefault == org.oms.signer.ui.AccountExportMode.TEXT)
    check(multisigDefault == org.oms.signer.ui.AccountExportMode.TEXT)
    check(org.oms.signer.ui.exportQrSize(320.dp, 520.dp) == 320.dp)
    check(org.oms.signer.ui.exportQrSize(372.dp, 640.dp) == 372.dp)
    check(org.oms.signer.ui.exportQrSize(390.dp, 690.dp) == 390.dp)
    check(org.oms.signer.ui.exportQrSize(600.dp, 900.dp) == 420.dp)
    check(org.oms.signer.ui.exportQrSize(372.dp, 400.dp) == 260.dp)
    check(org.oms.signer.ui.exportQrSize(372.dp, 250.dp) == 160.dp)
    check(org.oms.signer.ui.exportQrSize(100.dp, 500.dp) == 120.dp)
    check(org.oms.signer.ui.scannerViewportSize(320.dp, 520.dp) == 320.dp)
    check(org.oms.signer.ui.scannerViewportSize(372.dp, 640.dp) == 372.dp)
    check(org.oms.signer.ui.scannerViewportSize(600.dp, 900.dp) == 420.dp)
    check(org.oms.signer.ui.scannerViewportSize(372.dp, 400.dp) == 260.dp)
    check(org.oms.signer.ui.scannerViewportSize(372.dp, 250.dp) == 160.dp)
    check(org.oms.signer.ui.scannerViewportSize(100.dp, 500.dp) == 120.dp)
    println("PASS: eight external QR fixtures; 24 density fountain recoveries beyond systematic frames; malformed, conflicts, header, compression limits and ur:bytes interop")
}
