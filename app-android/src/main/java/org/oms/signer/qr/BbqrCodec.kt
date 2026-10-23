package org.oms.signer.qr

import org.oms.signer.bindings.CodecResult
import org.oms.signer.bindings.QrBudget
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

internal class QrFailure(val result: CodecResult) : RuntimeException()
internal fun bounded(condition: Boolean, result: CodecResult = CodecResult.Malformed) {
    if (!condition) throw QrFailure(result)
}

/** Public file transport. No transaction parsing or ownership decisions. */
internal class BbqrCodec(private val budget: QrBudget) {
    private var header: String? = null
    private val pieces = sortedMapOf<Int, String>()
    private var cached = 0L
    fun receive(frame: String): CodecResult {
        bounded(frame.length > 8 && frame.startsWith("B$") && frame[2] in "2HZ" && frame[3] == 'P')
        bounded(frame.substring(4,8).all { it in '0'..'9' || it in 'A'..'Z' })
        val total = frame.substring(4,6).toIntOrNull(36) ?: throw QrFailure(CodecResult.Malformed)
        val index = frame.substring(6,8).toIntOrNull(36) ?: throw QrFailure(CodecResult.Malformed)
        bounded(total in 1..minOf(1295,budget.maxParts.toInt()) && index in 0 until total)
        val incoming = frame.substring(0,6)
        bounded(header == null || header == incoming, CodecResult.Conflict)
        val data = frame.substring(8)
        bounded(data.all { if (frame[2]=='H') it in "0123456789ABCDEF" else it in "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567" })
        bounded(pieces[index] == null || pieces[index] == data,CodecResult.Conflict)
        header = incoming
        if (pieces[index] == null) {
            bounded(cached+data.length <= budget.maxEncodedBytes.toLong(),CodecResult.TooLarge)
            cached+=data.length;pieces[index]=data
        }
        if (pieces.size != total) return CodecResult.Progress((pieces.size*100/total).toUByte(),pieces.size.toUInt())
        val encoded = pieces.values.joinToString("")
        val packed = if(frame[2]=='H') {
            bounded(encoded.length%2==0)
            bounded(encoded.length/2<=budget.maxPayloadBytes.toLong(),CodecResult.TooLarge)
            ByteArray(encoded.length/2) { encoded.substring(it*2,it*2+2).toInt(16).toByte() }
        } else decodeBase32(encoded)
        return CodecResult.Complete("P",if(frame[2]=='Z') inflate(packed) else packed)
    }
    private fun decodeBase32(text:String):ByteArray {
        // Unpadded RFC 4648 base32 only admits these length residues.
        bounded(text.length%8 in listOf(0,2,4,5,7))
        val size=text.length.toLong()*5/8
        bounded(size<=budget.maxPayloadBytes.toLong(),CodecResult.TooLarge)
        val output=ByteArray(size.toInt());var offset=0;var buffer=0;var bits=0
        for(c in text) {
            buffer=(buffer shl 5) or "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c);bits+=5
            if(bits>=8) { bits-=8;output[offset++]=(buffer shr bits).toByte();buffer=buffer and ((1 shl bits)-1) }
        }
        bounded(buffer==0);return output
    }
    private fun inflate(packed:ByteArray):ByteArray {
        val inflater=Inflater(true)
        try {
            inflater.setInput(packed)
            val out=ByteArrayOutputStream();val block=ByteArray(8192)
            while(!inflater.finished()) {
                val n=inflater.inflate(block)
                bounded(n>0)
                bounded(out.size().toLong()+n<=budget.maxPayloadBytes.toLong(),CodecResult.TooLarge)
                out.write(block,0,n)
            }
            bounded(inflater.remaining==0)
            return out.toByteArray()
        } finally { inflater.end() }
    }
}
