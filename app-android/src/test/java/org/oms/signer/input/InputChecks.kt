package org.oms.signer.input

import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

private fun storage(value: Any): ByteArray {
    val field = value.javaClass.getDeclaredField("storage")
    field.isAccessible = true
    return field.get(value) as ByteArray
}
fun main() {
    val asset = File("src/main/assets/bip39-english.txt").readBytes()
    val digest = MessageDigest.getInstance("SHA-256").digest(asset).joinToString("") { "%02x".format(it.toInt() and 255) }
    check(digest == "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda")
    val words = File("src/main/assets/bip39-english.txt").readLines()
    check(words.size == 2048 && words.distinct().size == 2048 && words == words.sorted())
    check(words.map { it.take(4) }.distinct().size == 2048)
    val prefix = WordPrefix(words)
    check(prefix.toString() == "<redacted>")
    check(!prefix.appendLetter('A') && !prefix.appendLetter('-'))
    for (letter in charArrayOf('a', 'b', 'a', 'n')) check(prefix.appendLetter(letter))
    check(prefix.toString() == "<redacted>")
    check(prefix.matches(words[0]) && !prefix.matches(words[3]))
    check(!prefix.canAppend('z'))
    check(prefix.deleteLast() && prefix.length == 3)
    check(storage(prefix)[3] == 0.toByte())
    prefix.clear()
    check(storage(prefix).all { it == 0.toByte() })
    for (letter in charArrayOf('a', 'b', 'o')) check(prefix.appendLetter(letter))
    check(prefix.matches(words[3]) && prefix.matches(words[4]) && !prefix.matches(words[0]))
    prefix.close()
    check(storage(prefix).all { it == 0.toByte() } && !prefix.canAppend('a'))
    prefix.close()
    val shown = EnteredWords()
    check(shown.toString() == "<redacted>" && shown[0] == 0 && shown[24] == -1)
    val scratch = EnteredWords.scratch()
    EnteredWords.store(scratch, 2047)
    shown.take(23, scratch)
    check(shown[23] == 2047 && scratch.all { it == 0.toByte() })
    EnteredWords.store(scratch, 300)
    shown.take(0, scratch)
    shown.clear(23)
    check(shown[0] == 300 && shown[23] == 0 && storage(shown).count { it != 0.toByte() } > 0)
    shown.close()
    check(storage(shown).all { it == 0.toByte() })
    val fixtureFile = File("../test-vectors/input/utf8.bin")
    val fixtureDigest = MessageDigest.getInstance("SHA-256").digest(fixtureFile.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    check(fixtureDigest == "0e4ae029aa20e662131257134906a4fc13a19168411ebbea8694eaa7ddaec32b")
    var vectorCount = 0
    val fixture = DataInputStream(fixtureFile.inputStream())
    try {
        while (fixture.available() > 0) {
            vectorCount++
            val point = fixture.readInt()
            val expected = ByteArray(fixture.readUnsignedByte())
            fixture.readFully(expected)
            val input = SecretPassphrase()
            check(input.appendScalar(point))
            check(input.characterCount == 1)
            val revision = input.revision
            check(input.read(0, revision) == point)
            var unreviewed = false
            try { input.takeReviewed() } catch (_: IllegalStateException) { unreviewed = true }
            check(unreviewed && input.characterCount == 1)
            input.beginReview()
            check(!input.appendScalar(0x41) && !input.deleteLast())
            input.resumeEditing()
            check(input.read(0, revision) == -1 && input.characterCount == 1)
            input.beginReview()
            val (handle, token) = input.takeReviewed()
            val repeat = SecretPassphrase()
            check(repeat.appendScalar(point))
            repeat.beginReview()
            val (repeatHandle, repeatToken) = repeat.takeReviewed()
            try {
                // Verify Rust consumes the reviewed handle directly without exporting UTF-8 bytes to JVM.
                val entry = org.oms.signer.bindings.CardInitBackupEntry()
                try {
                    repeat(11) { entry.pushWord(0u) }
                    entry.pushWord(3u)
                    entry.finishWords()
                    val material = entry.choosePassphraseInput(
                        handle, token, repeatHandle, repeatToken, org.oms.signer.bindings.AppNetwork.SIGNET, 0u,
                    )
                    try {
                        check(material.account().masterFingerprint.size == 4)
                        check(handle.characterCount() == 0u && repeatHandle.characterCount() == 0u)
                    } finally {
                        material.close()
                    }
                } finally {
                    entry.cancel()
                    entry.close()
                }
            } finally {
                handle.endInput()
                handle.destroy()
                repeatHandle.endInput()
                repeatHandle.destroy()
            }
            check(input.characterCount == 0 && repeat.characterCount == 0)
            input.close()
            repeat.close()
        }
    } finally { fixture.close() }
    check(vectorCount == 17)
    val input = SecretPassphrase()
    check(input.toString() == "<redacted>")
    check(!input.appendScalar(-1) && !input.appendScalar(0xd800) && !input.appendScalar(0xdfff) && !input.appendScalar(0x110000))
    repeat(80) { check(input.appendScalar(0x41)) }
    check(input.toString() == "<redacted>")
    check(input.appendScalar(0x10348))
    check(input.deleteLast() && input.characterCount == 80)
    input.beginReview()
    val (ownedHandle, ownedToken) = input.takeReviewed()
    try {
        check(ownedHandle.characterCount() == 80u && ownedHandle.readScalar(79u, ownedToken) == 0x41u)
    } finally {
        ownedHandle.endInput()
        ownedHandle.destroy()
    }
    check(input.characterCount == 0)
    input.close()
    var rejected = false
    try { input.appendScalar(0x41) } catch (_: IllegalStateException) { rejected = true }
    check(rejected)
    val combining = SecretPassphrase()
    check(combining.appendScalar(0x65) && combining.appendScalar(0x301))
    check(combining.characterCount == 2 && combining.deleteLast())
    combining.beginReview()
    val (unnormHandle, unnormToken) = combining.takeReviewed()
    try {
        check(unnormHandle.characterCount() == 1u && unnormHandle.readScalar(0u, unnormToken) == 0x65u)
    } finally {
        unnormHandle.endInput()
        unnormHandle.destroy()
    }
    combining.close()
    val cleared = SecretPassphrase()
    check(cleared.appendScalar(0x41))
    cleared.beginReview()
    val frozen = cleared.revision
    cleared.clear()
    check(cleared.characterCount == 0 && !cleared.reviewing && cleared.read(0, frozen) == -1)
    var stale = false
    try { cleared.takeReviewed() } catch (_: IllegalStateException) { stale = true }
    check(stale)
    cleared.close()
    checkTypedSession()
    println("PASS: official wordlist, prefix constraints, 17 independent UTF-8 boundary vectors, Rust-owned growth/delete/review/transfer/close and redacted diagnostics")
}
