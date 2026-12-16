package org.oms.signer.camera

import org.oms.signer.R
import org.oms.signer.i18n.CardText
import org.oms.signer.i18n.chineseString
import org.oms.signer.i18n.englishString
import org.oms.signer.i18n.installCardLanguage

fun main() {
    installCardLanguage()
    checkAddressScanResults()
    checkQrRejectionCopy()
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
        check(result == PublicScanResult.Error(chineseString(R.string.scan_error_address_not_found)))
        check(scanner.receive(addresses.first().encodeToByteArray()) == PublicScanResult.NoCode)
    }
    installCardLanguage(english = true)
    PublicQrScanner(addressMode = true, clock = { 0L }).use { scanner ->
        check(scanner.receive("Wallet backup placeholder".encodeToByteArray()) ==
            PublicScanResult.Error(englishString(R.string.scan_error_address_not_found)))
    }
    installCardLanguage()
    println("PASS: address scanner rejects unrelated text and returns only the normalized address")
}

private fun checkQrRejectionCopy() {
    val cases = listOf(
        R.string.scan_ffi_error_malformed to R.string.scan_error_qr_malformed,
        R.string.scan_ffi_error_conflict to R.string.scan_error_qr_conflict,
        R.string.scan_ffi_error_too_large to R.string.scan_error_qr_too_large,
        R.string.scan_ffi_error_timeout to R.string.scan_error_qr_timeout,
        R.string.scan_ffi_error_stale_generation to R.string.scan_error_stale_result,
        R.string.scan_ffi_error_clock_reversed to R.string.scan_error_clock_reversed,
        R.string.scan_ffi_error_not_psbt to R.string.scan_error_not_psbt,
        R.string.scan_ffi_error_codec to R.string.scan_error_codec,
        R.string.scan_ffi_error_unsupported_network to R.string.scan_error_network_unsupported,
        R.string.scan_ffi_error_other_text to R.string.scan_error_unknown,
    )
    for ((sourceId, resultId) in cases) {
        check(qrRejectionMessage(CardText.get(sourceId)) == chineseString(resultId))
    }
    check(qrRejectionMessage("unrecognized native detail") == chineseString(R.string.scan_error_unknown))
    installCardLanguage(english = true)
    for ((sourceId, resultId) in cases) {
        val translated = qrRejectionMessage(CardText.get(sourceId))
        check(translated == englishString(resultId))
        check(translated.none { it in '\u3400'..'\u9fff' })
    }
    check(CardText.get(R.string.scan_error_unknown) == englishString(R.string.scan_error_unknown))
    installCardLanguage()
}
