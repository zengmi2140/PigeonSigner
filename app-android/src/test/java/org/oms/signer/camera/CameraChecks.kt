package org.oms.signer.camera

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Paths
import org.oms.signer.bindings.AppNetwork

fun main() {
    val source=ByteBuffer.wrap(byteArrayOf(9,1,8,2,8,3,8,9,4,8,5,8,6,8,9))
    source.position(1)
    val expected=mapOf(0 to byteArrayOf(2,3,5,6),90 to byteArrayOf(5,2,6,3),180 to byteArrayOf(6,5,3,2),270 to byteArrayOf(3,6,2,5))
    for ((rotation,want) in expected) {
        var retained:ByteArray?=null
        withClearedLuma(source,3,2,7,2,1,0,2,2,rotation) { bytes,w,h ->
            check(w==2 && h==2 && bytes.contentEquals(want));retained=bytes
        }
        check(retained!!.all { it==0.toByte() })
    }
    withClearedLuma(source,3,2,7,2,rotation=90) {bytes,w,h ->
        check(w==2 && h==3 && bytes.contentEquals(byteArrayOf(4,1,5,2,6,3)))
    }
    check(source.position()==1)
    var retained:ByteArray?=null
    check(runCatching { withClearedLuma(source,3,2,7,2,0,0,3,2,0) { bytes,_,_ ->retained=bytes;error("test") } }.isFailure)
    check(retained!!.all { it==0.toByte() })
    for(params in listOf(intArrayOf(0,2,7,2),intArrayOf(3,2,0,2),intArrayOf(3,2,7,0),intArrayOf(Int.MAX_VALUE,2,7,2),intArrayOf(3,3,7,2))) {
        check(runCatching { withClearedLuma(source,params[0],params[1],params[2],params[3]) { _,_,_ ->error("unexpected") } }.isFailure)
    }
    for(name in arrayOf("vector1_standard.luma","vector1_compact.luma")) {
        val scanner=SeedFrameScanner()
        val bytes=Files.readAllBytes(Paths.get("../test-vectors/seedqr-images",name))
        try {
            check(scanner.scan(bytes,240,240)==SeedFrameResult.IMPORTED)
            check(bytes.all { it==0.toByte() })
            val entry=checkNotNull(scanner.takeImported())
            scanner.close()
            try {
                check(entry.wordCount()==24u)
                val fp=entry.chooseEmptyPassphrase()
                val wallet=entry.confirm(fp,AppNetwork.BITCOIN,0u)
                try { check(wallet.snapshot().fingerprint.contentEquals(fp)) } finally {wallet.endSession();wallet.close()}
            } finally {entry.endImport();entry.close()}
            check(scanner.takeImported()==null)
        } finally {scanner.close();bytes.fill(0)}
    }
    val closed=SeedFrameScanner();closed.close();val bytes=byteArrayOf(1,2,3)
    check(closed.scan(bytes,1,3)==SeedFrameResult.CLOSED);check(bytes.all {it==0.toByte()})
    // The seed and card-initialization scanners are twins: same result mapping,
    // same frame wipe and same closed behaviour. Keep them in step: a fix
    // applied to one without the other must fail here.
    for(frame in arrayOf(ByteArray(64),ByteArray(240*240) {0x7f})) {
        val seed=SeedFrameScanner();val card=CardInitFrameScanner()
        try {
            val seedBytes=frame.copyOf();val cardBytes=frame.copyOf()
            val seedResult=seed.scan(seedBytes,240,240)
            val cardResult=card.scan(cardBytes,240,240)
            check(seedResult==cardResult) { "twin scanners disagree: $seedResult vs $cardResult" }
            check(seedResult==SeedFrameResult.NO_CODE||seedResult==SeedFrameResult.INVALID_FRAME) { "unexpected $seedResult" }
            check(seedBytes.all { it==0.toByte() }) { "seed scanner left frame bytes" }
            check(cardBytes.all { it==0.toByte() }) { "card init scanner left frame bytes" }
        } finally {seed.close();card.close()}
        val closedSeed=byteArrayOf(1,2,3);val closedCard=byteArrayOf(4,5,6)
        check(seed.scan(closedSeed,1,3)==SeedFrameResult.CLOSED)
        check(card.scan(closedCard,1,3)==SeedFrameResult.CLOSED)
        check(closedSeed.all { it==0.toByte() }&&closedCard.all { it==0.toByte() })
    }
    checkSeedQrRejectionAndRetry()
    checkAddressScanResults()
    println("PASS: strided/cropped/rotated luma; success/error wiping; native seed image import and transfer/close isolation; seed and card-init scanner parity")
}

private fun checkAddressScanResults() {
    val addresses = listOf(
        "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
        "tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl",
    )
    for (address in addresses) {
        for (input in listOf(address, "BITCOIN:$address?amount=0.001&label=Fixture")) {
            PublicQrScanner(addressMode = true, clock = { 0L }).use { scanner ->
                check(scanner.receive(input.encodeToByteArray()) == PublicScanResult.Address(address))
            }
        }
    }
    PublicQrScanner(addressMode = true, clock = { 0L }).use { scanner ->
        val result = scanner.receive("Wallet backup placeholder".encodeToByteArray())
        check(result == PublicScanResult.Error("未识别到比特币地址，请确认二维码后重扫"))
        check(scanner.receive(addresses.first().encodeToByteArray()) == PublicScanResult.NoCode)
    }
    println("PASS: address scanner rejects unrelated text and returns only the normalized address")
}

private fun checkSeedQrRejectionAndRetry() {
    val fixtures = Paths.get("../test-vectors/seedqr-images")
    val url = Files.readAllBytes(fixtures.resolve("not-seed-short-https-url.luma"))
    val mnemonic = Files.readAllBytes(fixtures.resolve("mnemonic-text-51-bytes.luma"))
    SeedFrameScanner().use { seed ->
        CardInitFrameScanner().use { card ->
            val seedBytes = url.copyOf()
            val cardBytes = url.copyOf()
            check(seed.scan(seedBytes, 160, 160) == SeedFrameResult.NOT_SEED_QR)
            check(card.scan(cardBytes, 160, 160) == SeedFrameResult.NOT_SEED_QR)
            check(seed.takeImported() == null && card.takeImported() == null)
            check(seedBytes.all { it == 0.toByte() } && cardBytes.all { it == 0.toByte() })

            check(seed.scan(mnemonic.copyOf(), 160, 160) == SeedFrameResult.IMPORTED)
            check(card.scan(mnemonic.copyOf(), 160, 160) == SeedFrameResult.IMPORTED)
        }
    }
}
