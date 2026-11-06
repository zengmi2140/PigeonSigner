package org.oms.signer.input

import org.oms.signer.bindings.PassphraseInput
import org.oms.signer.bindings.SessionException

/** Rust owns the input. The shell carries only scalar values and public progress. */
internal class SecretPassphrase : AutoCloseable {
    private val input = PassphraseInput()
    private var closed = false
    private var reviewToken: ULong? = null
    val characterCount: Int get() = if (closed) 0 else input.characterCount().toInt()
    val revision: ULong get() = if (closed) 0uL else input.revision()
    val reviewing: Boolean get() = reviewToken != null && !closed

    fun appendScalar(point: Int): Boolean {
        check(!closed) { "Input is closed" }
        if (point !in 0..0x10ffff || point in 0xd800..0xdfff || reviewing) return false
        return try { input.appendScalar(point.toUInt()); true } catch (_: SessionException) { false }
    }
    fun deleteLast(): Boolean {
        check(!closed) { "Input is closed" }
        if (characterCount == 0 || reviewing) return false
        return try { input.deleteLast(); true } catch (_: SessionException) { false }
    }
    fun read(position: Int, expectedRevision: ULong): Int {
        if (closed || position < 0) return -1
        return input.readScalar(position.toUInt(), expectedRevision)?.toInt() ?: -1
    }
    fun beginReview() {
        check(!closed) { "Input is closed" }
        reviewToken = input.beginReview()
    }
    fun resumeEditing() {
        if (closed) return
        input.resumeEditing()
        reviewToken = null
    }
    /** One reviewed revision transfers ownership. The caller must fill(0) in finally. */
    fun takeBytes(): ByteArray {
        check(!closed) { "Input is closed" }
        val token = checkNotNull(reviewToken) { "Input must be reviewed" }
        return try { input.takeConfirmed(token) } finally { reviewToken = null }
    }
    fun clear() {
        if (closed) return
        input.clear()
        reviewToken = null
    }
    override fun close() {
        if (closed) return
        input.endInput()
        input.destroy()
        reviewToken = null
        closed = true
    }
    override fun toString(): String = "<redacted>"
}
