package org.oms.signer.camera

import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardInitException

/** Card-initialization twin of [SeedFrameScanner]: owns its entry until the page adopts it. */
class CardInitFrameScanner : AutoCloseable {
    private var entry: CardInitBackupEntry? = CardInitBackupEntry()
    private var imported = false

    @Synchronized fun scan(bytes: ByteArray, width: Int, height: Int): SeedFrameResult {
        try {
            val current = entry ?: return SeedFrameResult.CLOSED
            if (imported) return SeedFrameResult.IMPORTED
            return try {
                if (current.scanFrame(bytes, width.toUInt(), height.toUInt())) {
                    imported = true
                    SeedFrameResult.IMPORTED
                } else SeedFrameResult.NO_CODE
            } catch (failure: CardInitException) {
                when (failure) {
                    is CardInitException.NotSeedQr -> SeedFrameResult.NOT_SEED_QR
                    is CardInitException.MultipleCodes -> SeedFrameResult.MULTIPLE_CODES
                    is CardInitException.InvalidFrame -> SeedFrameResult.INVALID_FRAME
                    else -> SeedFrameResult.INVALID_SEED
                }
            }
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized fun takeImported(): CardInitBackupEntry? {
        if (!imported) return null
        val result = entry
        entry = null
        imported = false
        return result
    }

    @Synchronized override fun close() {
        try { entry?.cancel() } finally {
            entry?.close()
            entry = null
            imported = false
        }
    }
}
