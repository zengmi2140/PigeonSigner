package org.oms.signer.camera

fun main() {
    checkAddressScanResults()
    println("PASS: public address scanner")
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
