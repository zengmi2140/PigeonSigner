package org.oms.signer.camera

import java.nio.ByteBuffer

/** The output, including a partially copied image, is always erased on return. */
fun <T> withClearedLuma(
    source:ByteBuffer,width:Int,height:Int,rowStride:Int,pixelStride:Int,
    left:Int=0,top:Int=0,cropWidth:Int=width,cropHeight:Int=height,rotation:Int=0,
    consume:(ByteArray,Int,Int)->T,
):T {
    require(width>0 && height>0 && width.toLong()*height<=4096L*4096)
    require(rowStride>0 && pixelStride>0 && rotation in intArrayOf(0,90,180,270))
    require(left>=0 && top>=0 && cropWidth>0 && cropHeight>0)
    require(left.toLong()+cropWidth<=width && top.toLong()+cropHeight<=height)
    require((width.toLong()-1)*pixelStride<rowStride)
    val base=source.position().toLong()
    val last=base+(top.toLong()+cropHeight-1)*rowStride+(left.toLong()+cropWidth-1)*pixelStride
    require(last<source.limit())
    val rotated=rotation==90 || rotation==270
    val outputWidth=if(rotated) cropHeight else cropWidth
    val outputHeight=if(rotated) cropWidth else cropHeight
    val frame=ByteArray(cropWidth*cropHeight)
    try {
        for(y in 0 until cropHeight) for(x in 0 until cropWidth) {
            val destination=when(rotation) {
                90 -> x*cropHeight+(cropHeight-1-y)
                180 -> (cropHeight-1-y)*cropWidth+(cropWidth-1-x)
                270 -> (cropWidth-1-x)*cropHeight+y
                else -> y*cropWidth+x
            }
            frame[destination]=source.get((base+(top.toLong()+y)*rowStride+(left.toLong()+x)*pixelStride).toInt())
        }
        return consume(frame,outputWidth,outputHeight)
    } finally {frame.fill(0)}
}
