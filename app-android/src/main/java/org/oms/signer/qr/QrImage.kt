package org.oms.signer.qr

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Public data only. Whole modules and four quiet-zone modules, no interpolation. */
object QrImage {
    fun matrix(frame:String):com.google.zxing.common.BitMatrix =
        QRCodeWriter().encode(frame,BarcodeFormat.QR_CODE,0,0,mapOf(EncodeHintType.MARGIN to 4))
    fun encode(frame:String):Bitmap {
        val matrix=matrix(frame)
        val scale=maxOf(1,720/matrix.width)
        val side=matrix.width*scale
        val pixels=IntArray(side*side) { i -> if(matrix[(i%side)/scale,(i/side)/scale]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels,side,side,Bitmap.Config.ARGB_8888)
    }
}
