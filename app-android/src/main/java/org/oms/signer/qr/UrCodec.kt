package org.oms.signer.qr

import com.sparrowwallet.hummingbird.Bytewords
import com.sparrowwallet.hummingbird.ResultType
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import org.oms.signer.bindings.CodecResult
import org.oms.signer.bindings.QrBudget
import org.oms.signer.bindings.qrBudget
import java.util.Locale

/** The bounded bytewords buffer is inspected before Hummingbird parses CBOR. */
private class FountainHeader(private val bytes:ByteArray) {
    private var offset=0
    private fun head(major:Int):Long {
        bounded(offset<bytes.size)
        val h=bytes[offset++].toInt() and 255
        bounded(h shr 5==major)
        val n=h and 31
        if(n<24) return n.toLong()
        bounded(n in 24..27)
        val count=1 shl (n-24)
        bounded(bytes.size-offset>=count)
        var value=0L
        repeat(count) {
            // All admitted UR integers and lengths are unsigned 32-bit.
            bounded(value<=0xFFFFFF,CodecResult.TooLarge)
            value=(value shl 8) or (bytes[offset++].toLong() and 255)
        }
        bounded(value>=listOf(24L,256L,65536L,4294967296L)[n-24])
        return value
    }
    fun inspect(budget:QrBudget,sequence:Long,count:Long):List<Long> {
        bounded(head(4)==5L)
        val seq=head(0);val parts=head(0);val length=head(0);val checksum=head(0);val fragment=head(2)
        bounded(parts<=budget.maxParts.toLong() && length<=budget.maxPayloadBytes.toLong()+5,CodecResult.TooLarge)
        bounded(parts>0 && seq in 1..0xFFFFFFFFL && sequence==seq && count==parts)
        bounded(fragment>0 && fragment<=budget.maxFrameBytes.toLong()/2,CodecResult.TooLarge)
        bounded(length>0 && (parts-1)*fragment<length && length<=parts*fragment)
        bounded(bytes.size-offset==fragment.toInt())
        return listOf(parts,length,checksum,fragment)
    }
}
internal class UrCodec(
    private val budget: QrBudget,
    private val allowedTypes: Set<String> = DEFAULT_UR_TYPES,
) {
    private val decoder=URDecoder()
    private var identity:List<Long>?=null
    private var single:Boolean?=null
    private var urType:String?=null
    fun receive(frame:String):CodecResult {
        val parts=frame.lowercase(Locale.ROOT).split('/')
        bounded(parts.size in 2..3 && parts[0].startsWith("ur:"))
        val type=parts[0].removePrefix("ur:")
        bounded(type in allowedTypes)
        bounded(urType==null || urType==type,CodecResult.Conflict)
        val body=parts.last()
        bounded(body.isNotEmpty() && body.length%2==0 && body.all { it in 'a'..'z' })
        // Bytewords allocation is bounded by the already checked frame bytes.
        val bytes=Bytewords.decode(body,Bytewords.Style.MINIMAL)
        val multi=parts.size==3
        bounded(single==null || single==!multi,CodecResult.Conflict)
        if(multi) {
            val seq=parts[1].split('-')
            bounded(seq.size==2 && seq.all { it.isNotEmpty() && it.all { c -> c in '0'..'9' } })
            val number=seq[0].toLongOrNull() ?: throw QrFailure(CodecResult.TooLarge)
            val count=seq[1].toLongOrNull() ?: throw QrFailure(CodecResult.TooLarge)
            val header=FountainHeader(bytes).inspect(budget,number,count)
            bounded(identity==null || identity==header,CodecResult.Conflict)
            identity=header
        } else bounded(bytes.size<=budget.maxPayloadBytes.toLong()+5,CodecResult.TooLarge)
        urType=type
        single=!multi
        bounded(decoder.receivePart(frame))
        val result=decoder.result
        if(result!=null) {
            bounded(result.type==ResultType.SUCCESS)
            val recovered=result.ur.cborBytes
            bounded(recovered.size<=budget.maxPayloadBytes.toLong()+5,CodecResult.TooLarge)
            return CodecResult.Complete(result.ur.type,recovered)
        }
        return CodecResult.Progress(minOf(99,(decoder.estimatedPercentComplete*100).toInt()).toUByte(),decoder.receivedPartIndexes.size.toUInt())
    }
    companion object {
        val DEFAULT_UR_TYPES = setOf("crypto-psbt", "bytes", "crypto-output")
    }
}

/** One live fountain encoder. Every call advances beyond the systematic cycle. */
class UrEncoder(type:String,cbor:ByteArray,density:Int):AutoCloseable {
    private var encoder:UREncoder?
    val partCount:Int
    val maximumFragmentLength:Int
    init {
        val budget=qrBudget()
        require(density in listOf(10,30,120))
        require(cbor.isNotEmpty() && cbor.size<=budget.maxPayloadBytes.toLong()+5)
        require((cbor.size.toLong()+density-1)/density<=budget.maxParts.toLong())
        val created=UREncoder(UR(type,cbor),density,1,0)
        encoder=created;partCount=created.seqLen
        maximumFragmentLength=(cbor.size+partCount-1)/partCount
        require(maximumFragmentLength<=density)
    }
    @Synchronized fun nextPart():String=checkNotNull(encoder).nextPart().uppercase(Locale.ROOT)
    @Synchronized override fun close() { encoder=null }
}

/** Definite CBOR byte string for public registry data. */
fun cborBytes(bytes:ByteArray):ByteArray {
    val size=bytes.size
    val head=when {
        size<24 -> byteArrayOf((0x40+size).toByte())
        size<=255 -> byteArrayOf(0x58,size.toByte())
        size<=65535 -> byteArrayOf(0x59,(size ushr 8).toByte(),size.toByte())
        else -> byteArrayOf(0x5a,(size ushr 24).toByte(),(size ushr 16).toByte(),(size ushr 8).toByte(),size.toByte())
    }
    return head+bytes
}
