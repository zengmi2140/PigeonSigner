package org.oms.signer.input

/** Candidate labels come from the public dictionary; the entered prefix never becomes a String. */
internal class WordPrefix(private val words: List<String>) : AutoCloseable {
    private val storage = ByteArray(8)
    var length: Int = 0
        private set
    private var closed = false

    init {
        require(words.size == 2048 && words.all { word -> word.isNotEmpty() && word.length <= storage.size })
    }
    fun matches(word: String): Boolean {
        if (closed || word.length < length) return false
        for (index in 0 until length) if (word[index].code != storage[index].toInt()) return false
        return true
    }
    fun matchesIndex(index: Int): Boolean = index in words.indices && matches(words[index])
    fun canAppend(letter: Char): Boolean {
        if (closed || letter !in 'a'..'z' || length == storage.size) return false
        return words.any { it.length > length && matches(it) && it[length] == letter }
    }
    fun appendLetter(letter: Char): Boolean {
        if (!canAppend(letter)) return false
        storage[length++] = letter.code.toByte()
        return true
    }
    fun deleteLast(): Boolean {
        if (closed || length == 0) return false
        storage[--length] = 0
        return true
    }
    fun clear() {
        storage.fill(0)
        length = 0
    }
    override fun close() { clear(); closed = true }
    override fun toString(): String = "<redacted>"
}
