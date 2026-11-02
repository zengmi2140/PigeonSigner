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
            val before = storage(input)
            val owned = input.takeBytes()
            check(owned.contentEquals(expected))
            check(before.all { it == 0.toByte() })
            owned.fill(0)
            check(input.appendScalar(point) && input.deleteLast())
            check(input.byteCount == 0 && input.characterCount == 0 && storage(input).all { it == 0.toByte() })
            input.close()
        }
    } finally { fixture.close() }
    check(vectorCount == 17)
    val input = SecretPassphrase()
    check(input.toString() == "<redacted>")
    check(!input.appendScalar(-1) && !input.appendScalar(0xd800) && !input.appendScalar(0xdfff) && !input.appendScalar(0x110000))
    val first = storage(input)
    repeat(80) { check(input.appendScalar(0x41)) }
    check(input.toString() == "<redacted>")
    check(first.all { it == 0.toByte() })
    check(input.appendScalar(0x10348))
    val current = storage(input)
    check(input.deleteLast() && input.characterCount == 80 && input.byteCount == 80)
    check((80 until 84).all { current[it] == 0.toByte() })
    val owned = input.takeBytes()
    check(owned.size == 80 && owned.all { it == 65.toByte() })
    check(current.all { it == 0.toByte() } && input.characterCount == 0)
    owned.fill(0)
    check(input.appendScalar(0))
    input.close()
    check(storage(input).all { it == 0.toByte() })
    input.close()
    var rejected = false
    try { input.appendScalar(0x41) } catch (_: IllegalStateException) { rejected = true }
    check(rejected)
    val combining = SecretPassphrase()
    check(combining.appendScalar(0x65) && combining.appendScalar(0x301))
    check(combining.characterCount == 2 && combining.deleteLast())
    val unnormalized = combining.takeBytes()
    check(unnormalized.contentEquals(byteArrayOf(0x65)))
    unnormalized.fill(0)
    combining.close()
    val broken = SecretPassphrase()
    check(broken.appendScalar(0x41))
    val abandonedStorage = storage(broken)
    // Test-only corruption makes the standard-library copy fail before returning ownership.
    val count = broken.javaClass.getDeclaredField("byteCount")
    count.isAccessible = true
    count.setInt(broken, -1)
    var copyFailed = false
    try { broken.takeBytes() } catch (_: NegativeArraySizeException) { copyFailed = true }
    check(copyFailed && abandonedStorage.all { it == 0.toByte() })
    broken.close()
    checkTypedSession()
    println("PASS: official wordlist, prefix constraints, 17 independent UTF-8 boundary vectors, erased growth/delete/transfer/close and redacted diagnostics")
}
