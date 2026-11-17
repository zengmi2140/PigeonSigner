package org.oms.signer.qr

import org.oms.signer.bindings.CodecResult
import org.oms.signer.bindings.QrBudget
import org.oms.signer.bindings.QrCodec
import org.oms.signer.bindings.QrFormat

/** Serialized by QrSession. No callback reentry into Rust. */
class QrCodecBridge(
    private val allowedUrTypes: Set<String> = UrCodec.DEFAULT_UR_TYPES,
):QrCodec {
    private var encoder:UrEncoder?=null
    @Synchronized override fun startUrEncode(urType:String,cbor:ByteArray,maxFragmentLen:UInt):Boolean {
        stopUrEncode()
        return try { encoder=UrEncoder(urType,cbor,maxFragmentLen.toInt());true } catch(_:Exception) {false}
    }
    @Synchronized override fun nextUrPart():String?=encoder?.nextPart()
    @Synchronized override fun stopUrEncode() {encoder?.close();encoder=null}
    private var budget:QrBudget?=null
    private var ur:UrCodec?=null
    private var bbqr:BbqrCodec?=null
    private val seen=mutableSetOf<String>()
    private var cached=0L
    private var progress:CodecResult=CodecResult.Progress(0u,0u)
    @Synchronized override fun startDecode(format:QrFormat,budget:QrBudget) {
        stopDecode();this.budget=budget
        when(format) {QrFormat.UR -> ur=UrCodec(budget,allowedUrTypes);QrFormat.BBQR -> bbqr=BbqrCodec(budget)}
    }
    @Synchronized override fun stopDecode() { ur=null;bbqr=null;budget=null;seen.clear();cached=0;progress=CodecResult.Progress(0u,0u) }
    @Synchronized override fun receivePart(part:String):CodecResult {
        try {
            val b=budget ?: return CodecResult.Failed
            bounded(part.length<=b.maxFrameBytes.toLong(),CodecResult.TooLarge)
            bounded(part.all { it.code in 0..127 })
            val key=if(ur!=null) part.lowercase(java.util.Locale.ROOT) else part
            if(key in seen) return progress
            bounded(seen.size<b.maxUrFrames.toLong() && cached+key.length<=b.maxEncodedBytes.toLong(),CodecResult.TooLarge)
            val result=ur?.receive(key) ?: bbqr?.receive(key) ?: CodecResult.Failed
            seen+=key;cached+=key.length;progress=result
            if(result is CodecResult.Complete) stopDecode()
            return result
        } catch(failure:QrFailure) { stopDecode();return failure.result }
        catch(_:Exception) { stopDecode();return CodecResult.Malformed }
    }
}
