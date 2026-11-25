package org.oms.signer.qr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.common.BitMatrix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.floor

/** Human-readable live frame status shown underneath static or animated UR QR codes. */
internal fun formatQrFrameProgress(current: Int, total: Int): String =
    if (total <= 1) "单张静态码" else "动态二维码 · 第 ${current.coerceIn(1, total)} / $total 帧"

/** Draws whole modules directly; old frames contain no bitmap/native allocation. */
@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun QrPlayer(type:String,cbor:ByteArray?,text:String?,density:Int,paused:Boolean,interval:Long=200,
    onFrame:(Int)->Unit,onFailure:()->Unit,description:String="账户二维码",height:Dp=280.dp,
    onFrameProgress:((Int,Int)->Unit)?=null,
) {
    val configured=remember(type,cbor,text,density) {runCatching {if(cbor!=null)UrEncoder(type,cbor,density) else null}}
    val encoder=configured.getOrNull()
    var matrix by remember(encoder,text) {mutableStateOf<BitMatrix?>(null)}
    var count by remember(encoder,text) {mutableStateOf(0)}
    DisposableEffect(encoder) {onDispose {encoder?.close()}}
    LaunchedEffect(encoder,text,paused,interval) {
        if(paused && matrix!=null)return@LaunchedEffect
        if(configured.isFailure) {onFailure();return@LaunchedEffect}
        val total = encoder?.partCount ?: 1
        try {
            while(isActive) {
                val next=withContext(Dispatchers.Default) {QrImage.matrix(encoder?.nextPart() ?: checkNotNull(text))}
                matrix=next;count++
                onFrame(count)
                val current = if (total <= 1) 1 else ((count - 1) % total) + 1
                onFrameProgress?.invoke(current, total)
                if(encoder==null || paused)return@LaunchedEffect
                delay(interval)
            }
        } catch(cancel:CancellationException) {throw cancel}
        catch(_:Exception) {onFailure()}
    }
    // Public frame identity lets device tests check pause/resume without visible frame counters.
    Canvas(Modifier.fillMaxWidth().height(height).testTag("qr-frame-$count")
        .semantics {contentDescription=description;testTagsAsResourceId=true}) {
        drawRect(Color.White)
        val qr=matrix ?: return@Canvas
        val scale=floor(minOf(size.width/qr.width,size.height/qr.height))
        if(scale<1f)return@Canvas
        val left=floor((size.width-qr.width*scale)/2);val top=floor((size.height-qr.height*scale)/2)
        for(y in 0 until qr.height)for(x in 0 until qr.width)if(qr[x,y]) {
            drawRect(Color.Black,Offset(left+x*scale,top+y*scale),Size(scale,scale))
        }
    }
}
