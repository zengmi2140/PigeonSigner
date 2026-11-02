package org.oms.signer.input

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController

/** Drives the typed import through the host controller against the real native library. */
fun checkTypedSession() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val words = File("src/main/assets/bip39-english.txt").readLines()
    var exited = false
    var session = SessionController(true, dispatcher, { exited = true })
    suspend fun idle() = withTimeout(5000) { while (session.state.value.busy) delay(1) }

    // A: a 24-word entry with a bad checksum is rejected and offers re-entry.
    session.beginImport(); idle()
    session.startWords(24, words)
    for (index in 0 until 23) { session.selectWord(0); idle() }
    session.selectWord(0); idle()
    check(session.state.value.page == HostPage.SEED_ERROR && session.state.value.wordCount == 0)

    // B: twelve identical words fail the checksum the same way.
    session.beginImport(); idle()
    session.startWords(12, words)
    for (index in 0 until 12) { session.selectWord(0); idle() }
    check(session.state.value.page == HostPage.SEED_ERROR && session.state.value.wordCount == 0)

    // C: corrections mid-entry, a typed passphrase, an invalid codepoint, then restart from the fingerprint page.
    session.beginImport(); idle()
    session.startWords(12, words)
    for (letter in "art") session.typeLetter(letter)
    session.selectWord(0); idle()
    check(session.state.value.wordCount == 0 && session.state.value.prefixLength == 3) { "stale candidate was accepted" }
    session.dismissError()
    session.deletePrefix(); session.deletePrefix()
    check(session.state.value.prefixLength == 1)
    session.deletePrefix()
    check(session.state.value.prefixLength == 0)
    session.typeLetter('a')
    val previousPrefix = session.state.value
    session.deletePrefix(); session.typeLetter('a')
    check(session.state.value.prefixLength == previousPrefix.prefixLength && session.state.value != previousPrefix)
    session.selectWord(0, previousPrefix.inputRevision); idle()
    check(session.state.value.wordCount == 0 && session.state.value.prefixLength == 1) { "stale input revision was accepted" }
    session.deletePrefix()
    session.selectWord(0); idle()
    session.selectWord(0); idle()
    check(session.state.value.wordCount == 2)
    session.resetWords(); idle()
    check(session.state.value.wordCount == 0)
    for (index in 0 until 10) { session.selectWord(0); idle() }
    session.popWord(); idle()
    check(session.state.value.wordCount == 9)
    session.selectWord(0); idle()
    check(session.state.value.wordCount == 10)
    session.selectWord(0); idle()
    check(session.state.value.wordCount == 11)
    session.selectWord(3); idle()
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE && session.state.value.wordCount == 12)
    session.showPassphraseEntry()
    check(session.state.value.page == HostPage.PASSPHRASE)
    for (point in intArrayOf(0x54, 0x52, 0x45, 0x5a, 0x4f, 0x52)) session.typeScalar(point)
    check(session.state.value.passphraseLength == 6)
    session.typeUnicodeDigit(0xD)
    session.typeUnicodeDigit(0x8)
    session.deleteUnicodeDigit()
    check(session.state.value.unicodeDigits == 1)
    session.typeUnicodeDigit(0x8)
    session.typeUnicodeDigit(0)
    session.typeUnicodeDigit(0)
    session.commitUnicode()
    check(session.state.value.error == HostError.INVALID_CODEPOINT && session.state.value.unicodeDigits == 0)
    check(session.state.value.passphraseLength == 6)
    session.dismissError()
    session.submitTypedPassphrase(); idle()
    val secretFingerprint = session.state.value.fingerprint
    checkNotNull(secretFingerprint)
    check(secretFingerprint.length == 8 && secretFingerprint.all { it in "0123456789abcdef" })
    check(secretFingerprint != "73c5da0a" && session.state.value.passphraseUsed)
    session.beginImport(); idle()
    check(session.state.value.page == HostPage.IMPORT && session.state.value.wordCount == 0)

    // D: abandoning a typed passphrase, empty passphrase pins the public fingerprint and address.
    session.startWords(12, words)
    for (index in 0 until 11) { session.selectWord(0); idle() }
    session.selectWord(3); idle()
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE)
    session.showPassphraseEntry()
    session.typeScalar(0x41)
    check(session.state.value.passphraseLength == 1)
    session.deleteScalar()
    check(session.state.value.passphraseLength == 0)
    session.typeScalar(0x42)
    val abandoned = privateBuffer(session, "typedPassphrase")
    session.backToPassphraseChoice()
    check(abandoned.all { it == 0.toByte() })
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE && session.state.value.passphraseLength == 0)
    session.choosePassphrase(byteArrayOf()); idle()
    check(session.state.value.fingerprint == "73c5da0a" && !session.state.value.passphraseUsed)
    // All expected values come from pinned external implementations, not this JNI library.
    val vectors = java.io.DataInputStream(File("../test-vectors/input/seed-ui.bin").inputStream())
    repeat(vectors.readInt()) {
        session.endSession()
        withTimeout(5000) { while (session.state.value.busy) delay(1) }
        session = SessionController(true, dispatcher, { exited = true })
        session.selectHomeNetwork(AppNetwork.BITCOIN)
        session.beginImport(); idle()
        val count = vectors.readInt()
        session.startWords(count, words)
        repeat(count) { session.selectWord(vectors.readUnsignedShort()); idle() }
        val points = IntArray(vectors.readInt()) { vectors.readInt() }
        val id = vectors.readUTF()
        val fingerprint = vectors.readUTF()
        val address = vectors.readUTF()
        if (points.isEmpty()) session.choosePassphrase(byteArrayOf()) else {
            session.showPassphraseEntry()
            for (point in points) session.typeScalar(point)
            val buffer = privateBuffer(session, "typedPassphrase")
            check(buffer.any { it != 0.toByte() })
            session.submitTypedPassphrase()
            check(buffer.all { it == 0.toByte() }) { "transfer retained input" }
        }
        idle()
        check(session.state.value.fingerprint == fingerprint) { "external fingerprint: $id" }
        session.confirmFingerprint(); idle()
        session.changeAccount(0u); idle()
        check(session.state.value.receiveAddress == address) { "external address: $id" }
        // A new isolated host is used for the next wallet; changing seeds requires ending the session.
        session.endSession()
        withTimeout(5000) { while (session.state.value.busy) delay(1) }
        return@repeat
    }
    vectors.close()
    session = SessionController(true, dispatcher, { exited = true })
    session.beginImport(); idle(); session.startWords(12, words); session.typeLetter('a')
    val abandonedPrefix = privateBuffer(session, "prefix")
    session.beginImport(); idle()
    check(abandonedPrefix.all { it == 0.toByte() })
    session.startWords(12, words)
    repeat(11) { session.selectWord(0); idle() }; session.selectWord(3); idle()
    session.showPassphraseEntry(); session.typeScalar(0x41); session.typeUnicodeDigit(15)
    val ended = privateBuffer(session, "typedPassphrase")
    exited = false; session.endSession()
    check(ended.all { it == 0.toByte() })
    withTimeout(5000) { while (!exited) delay(1) }
    session = SessionController(true, dispatcher, { exited = true })
    session.beginImport(); idle(); session.startWords(12, words)
    repeat(11) { session.selectWord(0); idle() }; session.selectWord(3); idle()
    session.showPassphraseEntry(); session.typeScalar(65)
    val failedBuffer = privateBuffer(session, "typedPassphrase")
    val entry = SessionController::class.java.getDeclaredField("entry").apply { isAccessible = true }.get(session)
        as org.oms.signer.bindings.SeedEntry
    entry.endImport()
    session.submitTypedPassphrase(); idle()
    check(session.state.value.error == HostError.INTERNAL) // Native InvalidState after test-only early close.
    check(session.state.value.passphraseLength == 0 && failedBuffer.all { it == 0.toByte() })
    session.endSession()
    withTimeout(5000) { while (session.state.value.busy) delay(1) }
    println("PASS: 7 external seed UI fingerprint/address vectors, NFKD, 12/24 checksums, corrections, transfer/cancel/restart/end wiping")
}

private fun privateBuffer(session: SessionController, field: String): ByteArray {
    val input = SessionController::class.java.getDeclaredField(field).apply { isAccessible = true }.get(session)
    return input.javaClass.getDeclaredField("storage").apply { isAccessible = true }.get(input) as ByteArray
}
