package org.oms.signer

import android.content.Context
import java.io.DataInputStream
import org.oms.signer.bindings.QrSession
import org.oms.signer.bindings.QrUpdate
import org.oms.signer.qr.QrCodecBridge
import org.oms.signer.qr.QrImage
import org.oms.signer.qr.UrEncoder
import org.oms.signer.qr.cborBytes

/** Public fixtures only; no camera or secret page capture. */
fun checkQrTransport(context:Context):String {
    var images=0;var fixtures=0
    qrDisposing(DataInputStream(context.assets.open("cases.bin"))) { input ->
        repeat(input.readInt()) {
            val id=input.readUTF();val bytes=ByteArray(input.readInt()).also(input::readFully)
            val frames=List(input.readInt()) { input.readUTF() }
            qrDisposing(QrSession(QrCodecBridge())) { session ->
                val generation=session.restart(0u);var recovered:ByteArray?=null
                for(index in frames.indices) {
                    val frame=frames[index]
                    when(val result=session.receive(generation,frame,index.toULong())) {
                        is QrUpdate.Complete -> recovered=result.bytes
                        is QrUpdate.Rejected -> error("fixture rejected: $id ${result.reason}")
                        else -> Unit
                    }
                    val bitmap=QrImage.encode(frame)
                    try {
                        val read=zxingcpp.BarcodeReader().read(bitmap)
                        check(read.size==1 && read[0].bytes.contentEquals(frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII))) { "image decoder mismatch: $id" }
                        images++
                    } finally {bitmap.recycle()}
                }
                check(recovered.contentEquals(bytes)) { "fixture byte mismatch: $id" };fixtures++
                for(density in intArrayOf(10,30,120)) {
                    val encoded=UrEncoder("crypto-psbt",cborBytes(bytes),density)
                    try {
                        val frame=encoded.nextPart();val bitmap=QrImage.encode(frame)
                        try {
                            val read=zxingcpp.BarcodeReader().read(bitmap)
                            check(read.size==1 && read[0].bytes.contentEquals(frame.toByteArray(java.nio.charset.StandardCharsets.US_ASCII)))
                            images++
                        } finally {bitmap.recycle()}
                    } finally {encoded.close()}
                }
            }
        }
    }
    return "PASS: native QR callbacks; $fixtures external fixtures; $images public QR images independently decoded by ZXing-C++"
}

private inline fun <T:AutoCloseable> qrDisposing(value:T,action:(T)->Unit) {
    try {action(value)} finally {value.close()}
}
