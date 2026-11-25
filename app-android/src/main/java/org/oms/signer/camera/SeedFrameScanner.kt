package org.oms.signer.camera

import org.oms.signer.bindings.SeedEntry
import org.oms.signer.bindings.SessionException
import org.oms.signer.session.scanFrameClearing

enum class SeedFrameResult { NO_CODE,IMPORTED,NOT_SEED_QR,INVALID_SEED,MULTIPLE_CODES,INVALID_FRAME,CLOSED }

/** Owns a candidate seed until the active page explicitly transfers it. */
class SeedFrameScanner:AutoCloseable {
    private var entry:SeedEntry?=SeedEntry()
    private var imported=false
    @Synchronized fun scan(bytes:ByteArray,width:Int,height:Int):SeedFrameResult {
        try {
            val current=entry ?: return SeedFrameResult.CLOSED
            if(imported) return SeedFrameResult.IMPORTED
            return try {
                if(current.scanFrameClearing(bytes,width.toUInt(),height.toUInt())) {
                    imported=true;SeedFrameResult.IMPORTED
                } else SeedFrameResult.NO_CODE
            } catch(failure:SessionException) {
                when(failure) {
                    is SessionException.NotSeedQr -> SeedFrameResult.NOT_SEED_QR
                    is SessionException.MultipleCodes -> SeedFrameResult.MULTIPLE_CODES
                    is SessionException.InvalidFrame -> SeedFrameResult.INVALID_FRAME
                    else -> SeedFrameResult.INVALID_SEED
                }
            }
        } finally {bytes.fill(0)}
    }
    @Synchronized fun takeImported():SeedEntry? {
        if(!imported) return null
        val result=entry;entry=null;imported=false;return result
    }
    @Synchronized override fun close() {
        try {entry?.endImport()} finally {entry?.close();entry=null;imported=false}
    }
}
