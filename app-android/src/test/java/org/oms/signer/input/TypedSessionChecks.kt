package org.oms.signer.input

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AccountType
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

    // A: a full 24-word entry waits for confirmation; a bad checksum keeps words for positional editing
    // and wipes the display buffer once cleared or accepted.
    session.beginImport(); idle()
    session.startWords(24, words); idle()
    for (index in 0 until 24) { session.selectWord(if (index == 0) 1 else 0); idle() }
    check(session.state.value.page == HostPage.WORDS && session.state.value.wordCount == 24) { "entry was validated before confirmation" }
    session.selectWord(5); idle()
    check(session.state.value.wordCount == 24 && session.displayedWord(23) == 0) { "a full entry accepted another word" }
    val rejectedDisplay = privateBuffer(session, "shownWords")
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.WORDS && session.state.value.wordCount == 24 && session.state.value.wordsRejected)
    check(rejectedDisplay.any { it != 0.toByte() } && session.displayedWord(0) == 1 && session.displayedWord(23) == 0)
    session.resetWords(); idle()
    check(session.state.value.wordCount == 0 && rejectedDisplay.all { it == 0.toByte() } && session.displayedWord(0) == -1)

    // B: twelve words with a bad checksum stay editable in place and pass after fixing the 12th word.
    session.beginImport(); idle()
    session.startWords(12, words); idle()
    for (index in 0 until 11) { session.selectWord(0); idle() }
    session.selectWord(1); idle()
    val twelveDisplay = privateBuffer(session, "shownWords")
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.WORDS && session.state.value.wordCount == 12 && session.state.value.wordsRejected)
    check(twelveDisplay.any { it != 0.toByte() } && session.displayedWord(11) == 1)
    session.editWord(11)
    check(!session.state.value.wordsRejected && session.state.value.editingWord == 11)
    session.selectWord(3); idle()
    check(session.displayedWord(11) == 3 && session.state.value.wordCount == 12)
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE && twelveDisplay.all { it == 0.toByte() })
    check(session.displayedWord(0) == -1)
    session.choosePassphrase(byteArrayOf()); idle()
    check(session.state.value.page == HostPage.FINGERPRINT && session.state.value.fingerprint == "73c5da0a")

    // E: positional corrections show what Rust holds; switching the count asks first and clears everything.
    session.beginImport(); idle()
    session.startWords(12, words); idle()
    for (index in 0 until 11) { session.selectWord(if (index == 4) 9 else 0); idle() }
    session.selectWord(5); idle()
    check(session.displayedWord(4) == 9 && session.displayedWord(11) == 5 && session.displayedWord(12) == -1)
    session.editWord(12)
    check(session.state.value.editingWord == null) { "an empty position became editable" }
    session.editWord(11)
    check(session.state.value.editingWord == 11)
    session.popWord(); idle()
    check(session.state.value.wordCount == 12) { "undo ran while correcting a word" }
    session.cancelWordEdit()
    check(session.state.value.editingWord == null && session.displayedWord(11) == 5)
    session.editWord(11); session.selectWord(3); idle()
    check(session.state.value.editingWord == null && session.state.value.wordCount == 12 && session.displayedWord(11) == 3)
    session.editWord(4); session.selectWord(0); idle()
    check(session.displayedWord(4) == 0)
    session.requestWordTarget(24)
    check(session.state.value.pendingWordTarget == 24 && session.state.value.wordCount == 12)
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.WORDS) { "validation ran while a count switch was pending" }
    session.cancelWordTarget()
    check(session.state.value.pendingWordTarget == null && session.state.value.targetWords == 12 && session.displayedWord(11) == 3)
    val switchedDisplay = privateBuffer(session, "shownWords")
    session.requestWordTarget(24); session.confirmWordTarget(); idle()
    check(session.state.value.targetWords == 24 && session.state.value.wordCount == 0 && switchedDisplay.all { it == 0.toByte() })
    session.requestWordTarget(12); idle()
    check(session.state.value.targetWords == 12 && session.state.value.pendingWordTarget == null) { "an empty entry asked to confirm" }
    for (index in 0 until 11) { session.selectWord(0); idle() }
    session.selectWord(3); idle()
    val acceptedDisplay = privateBuffer(session, "shownWords")
    check(acceptedDisplay.any { it != 0.toByte() })
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE && acceptedDisplay.all { it == 0.toByte() })
    check(session.displayedWord(11) == -1)
    checkPublicStateHoldsNoWords()
    session.choosePassphrase(byteArrayOf()); idle()
    check(session.state.value.fingerprint == "73c5da0a") { "corrected entry does not match the external BIP84 fingerprint" }
    // C: corrections mid-entry, a typed passphrase, an invalid codepoint, then restart from the fingerprint page.
    session.beginImport(); idle()
    session.startWords(12, words); idle()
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
    session.confirmWords(); idle()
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
    check(session.state.value.page == HostPage.PASSPHRASE && session.state.value.passphraseReviewing)
    val lockedRevision = session.state.value.passphraseRevision
    session.typeScalar(0x41)
    check(session.state.value.passphraseLength == 6)
    session.resumePassphraseEditing()
    check(!session.state.value.passphraseReviewing && session.state.value.passphraseLength == 6)
    check(session.readPassphrase(0, lockedRevision) == -1)
    session.submitTypedPassphrase()
    session.confirmTypedPassphrase(); idle()
    val secretFingerprint = session.state.value.fingerprint
    checkNotNull(secretFingerprint)
    check(secretFingerprint.length == 8 && secretFingerprint.all { it in "0123456789abcdef" })
    check(secretFingerprint == "b4e3f5ed" && session.state.value.passphraseUsed) { "fingerprint differs from fixed external seed-ui TREZOR vector" }
    session.beginImport(); idle()
    check(session.state.value.page == HostPage.IMPORT && session.state.value.wordCount == 0)

    // D: abandoning a typed passphrase, empty passphrase pins the public fingerprint and address.
    session.startWords(12, words); idle()
    for (index in 0 until 11) { session.selectWord(0); idle() }
    session.selectWord(3); idle()
    session.confirmWords(); idle()
    check(session.state.value.page == HostPage.PASSPHRASE_CHOICE)
    session.showPassphraseEntry()
    session.typeScalar(0x41)
    check(session.state.value.passphraseLength == 1)
    session.deleteScalar()
    check(session.state.value.passphraseLength == 0)
    session.typeScalar(0x42)
    val abandoned = privatePassphrase(session)
    session.backToPassphraseChoice()
    check(abandoned.characterCount == 0)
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
        session.startWords(count, words); idle()
        repeat(count) { session.selectWord(vectors.readUnsignedShort()); idle() }
        session.confirmWords(); idle()
        val points = IntArray(vectors.readInt()) { vectors.readInt() }
        val id = vectors.readUTF()
        val fingerprint = vectors.readUTF()
        val address = vectors.readUTF()
        if (points.isEmpty()) session.choosePassphrase(byteArrayOf()) else {
            session.showPassphraseEntry()
            for (point in points) session.typeScalar(point)
            val buffer = privatePassphrase(session)
            check(buffer.characterCount == points.size)
            val revision = session.state.value.passphraseRevision
            points.forEachIndexed { index, point -> check(session.readPassphrase(index, revision) == point) }
            session.submitTypedPassphrase()
            check(session.state.value.passphraseReviewing && buffer.characterCount == points.size)
            session.confirmTypedPassphrase()
            check(buffer.characterCount == 0) { "confirmed transfer retained input" }
        }
        idle()
        check(session.state.value.fingerprint == fingerprint) { "external fingerprint: $id" }
        session.confirmFingerprint(); idle()
        session.applyAccountSelection(0u, AccountType.P2WPKH); idle()
        check(session.state.value.receiveAddress == address) { "external address: $id" }
        // A new isolated host is used for the next wallet; changing seeds requires ending the session.
        session.endSession()
        withTimeout(5000) { while (session.state.value.busy) delay(1) }
        return@repeat
    }
    vectors.close()
    session = SessionController(true, dispatcher, { exited = true })
    session.beginImport(); idle(); session.startWords(12, words); idle(); session.typeLetter('a')
    val abandonedPrefix = privateBuffer(session, "prefix")
    session.beginImport(); idle()
    check(abandonedPrefix.all { it == 0.toByte() })
    session.startWords(12, words); idle()
    repeat(11) { session.selectWord(0); idle() }; session.selectWord(3); idle(); session.confirmWords(); idle()
    session.showPassphraseEntry(); session.typeScalar(0x41); session.typeUnicodeDigit(15)
    val ended = privatePassphrase(session)
    exited = false; session.endSession()
    check(ended.characterCount == 0 && ended.read(0, 0uL) == -1)
    withTimeout(5000) { while (!exited) delay(1) }
    session = SessionController(true, dispatcher, { exited = true })
    session.beginImport(); idle(); session.startWords(12, words); idle()
    repeat(11) { session.selectWord(0); idle() }; session.selectWord(3); idle(); session.confirmWords(); idle()
    session.showPassphraseEntry(); session.typeScalar(65)
    val failedBuffer = privatePassphrase(session)
    val entry = SessionController::class.java.getDeclaredField("entry").apply { isAccessible = true }.get(session)
        as org.oms.signer.bindings.SeedEntry
    entry.endImport()
    session.submitTypedPassphrase(); session.confirmTypedPassphrase(); idle()
    check(session.state.value.error == HostError.INTERNAL) // Native InvalidState after test-only early close.
    check(session.state.value.passphraseLength == 0 && failedBuffer.characterCount == 0)
    session.endSession()
    withTimeout(5000) { while (session.state.value.busy) delay(1) }
    println("PASS: 7 external seed UI fingerprint/address vectors, NFKD, 12/24 checksums, positional corrections, confirm-then-validate, count switch, transfer/cancel/restart/end wiping")
}

private fun privateBuffer(session: SessionController, field: String): ByteArray {
    val input = SessionController::class.java.getDeclaredField(field).apply { isAccessible = true }.get(session)
    return input.javaClass.getDeclaredField("storage").apply { isAccessible = true }.get(input) as ByteArray
}

/** Public UI state may carry counts and positions, never word indices or other secret-shaped containers. */
private fun checkPublicStateHoldsNoWords() {
    val allowed = setOf("wordCount", "targetWords", "editingWord", "pendingWordTarget", "wordsRejected",
        "prefixLength", "inputRevision")
    for (field in org.oms.signer.session.HostState::class.java.declaredFields) {
        if (field.name.contains("word", ignoreCase = true) || field.name.contains("prefix", ignoreCase = true)) {
            check(field.name in allowed) { "unexpected word field ${field.name}" }
            check(field.type in setOf(Int::class.javaPrimitiveType, Int::class.javaObjectType, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType)) {
                "word field ${field.name} is not a public scalar"
            }
        }
        check(field.type !in setOf(IntArray::class.java, ShortArray::class.java, CharArray::class.java)) { "array field ${field.name}" }
    }
}

private fun privatePassphrase(session: SessionController): org.oms.signer.input.SecretPassphrase =
    SessionController::class.java.getDeclaredField("typedPassphrase").apply { isAccessible = true }.get(session) as org.oms.signer.input.SecretPassphrase
