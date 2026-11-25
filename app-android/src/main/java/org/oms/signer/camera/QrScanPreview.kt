package org.oms.signer.camera

import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.SeedEntry
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// A detached analyzer may still be inside JNI when the next preview starts.
private val frameInFlight=AtomicBoolean(false)

enum class CameraScanMode { SEED,PSBT,POLICY,ADDRESS,INIT_SEED,UNIVERSAL }

/** One analyzer thread and at most one in-flight ImageProxy; never saves frames. */
@Composable
fun QrScanPreview(
    modifier:Modifier,mode:CameraScanMode,revision:Long,
    onSeed:(SeedEntry)->Unit,onPublic:(PublicScanResult)->Unit,onFailure:(String)->Unit,
    onRunning:(Boolean)->Unit={},
    onDrain:(java.util.concurrent.CompletableFuture<Unit>)->Boolean,
    registerCleanup: ((() -> Unit) -> (() -> Unit))? = null,
    onInitSeed:(CardInitBackupEntry)->Unit={it.cancel();it.close()},
    expectedNetwork:AppNetwork? = null,
) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current
    val view=remember(context) {PreviewView(context).apply {implementationMode=PreviewView.ImplementationMode.COMPATIBLE}}
    AndroidView(factory={view},modifier=modifier)
    DisposableEffect(view,lifecycle,mode,revision,expectedNetwork) {
        val drained=java.util.concurrent.CompletableFuture<Unit>()
        if(!onDrain(drained)) {
            drained.complete(Unit)
            return@DisposableEffect onDispose {}
        }
        val active=AtomicBoolean(true);val terminal=AtomicBoolean(false)
        val observer=Observer<PreviewView.StreamState> { if(active.get())onRunning(it==PreviewView.StreamState.STREAMING) }
        view.previewStreamState.observe(lifecycle,observer)
        val main=Handler(Looper.getMainLooper())
        val worker=Executors.newSingleThreadScheduledExecutor { task -> Thread(task,"oms-qr-scan") }
        val seed=if(mode==CameraScanMode.SEED) SeedFrameScanner() else null
        val initSeed=if(mode==CameraScanMode.INIT_SEED) CardInitFrameScanner() else null
        val public=when(mode) {
            CameraScanMode.PSBT -> PublicQrScanner(false, expectedNetwork = expectedNetwork)
            CameraScanMode.ADDRESS -> PublicQrScanner(true, expectedNetwork = expectedNetwork)
            CameraScanMode.POLICY -> PublicQrScanner.policy(expectedNetwork = expectedNetwork)
            CameraScanMode.UNIVERSAL -> PublicQrScanner.universal(expectedNetwork = expectedNetwork)
            CameraScanMode.SEED, CameraScanMode.INIT_SEED -> null
        }
        val preview=Preview.Builder().build()
        val analysis=ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var provider:ProcessCameraProvider?=null
        fun fail(message:String) {
            terminal.set(true)
            main.post {if(active.get())onFailure(message)}
        }
        fun deliver(result:PublicScanResult) {
            if(result is PublicScanResult.NoCode)return
            if(result !is PublicScanResult.Progress)terminal.set(true)
            main.post {if(active.get())onPublic(result)}
        }
        analysis.setAnalyzer(worker) { image ->
            var ownsFrame=false
            try {
                if(active.get() && !terminal.get() && frameInFlight.compareAndSet(false,true)) {
                    ownsFrame=true
                    if(seed!=null || initSeed!=null) {
                        val plane=image.planes[0];val crop=image.cropRect
                        val result=withClearedLuma(plane.buffer,image.width,image.height,plane.rowStride,plane.pixelStride,
                            crop.left,crop.top,crop.width(),crop.height(),image.imageInfo.rotationDegrees) {bytes,w,h ->
                            seed?.scan(bytes,w,h) ?: checkNotNull(initSeed).scan(bytes,w,h)}
                        when(result) {
                            SeedFrameResult.NO_CODE -> Unit
                            SeedFrameResult.IMPORTED -> {
                                terminal.set(true)
                                main.post { if(active.get()) {
                                    seed?.takeImported()?.let(onSeed)
                                    initSeed?.takeImported()?.let(onInitSeed)
                                } }
                            }
                            SeedFrameResult.MULTIPLE_CODES -> fail("同一画面有多个二维码，请只保留一个")
                            SeedFrameResult.INVALID_FRAME -> fail("相机帧格式无效，请重新开始")
                            SeedFrameResult.NOT_SEED_QR -> fail("这不是种子备份，请重新扫描备份二维码")
                            else -> fail("不是有效的种子二维码，或助记词校验和有误")
                        }
                    } else deliver(checkNotNull(public).scan(image))
                }
            } catch(_:Exception) {if(active.get())fail("扫码失败，请重新开始")}
            finally {try {image.close()} finally {if(ownsFrame)frameInFlight.set(false)}}
        }
        if(public!=null)worker.scheduleWithFixedDelay({
            if(active.get() && !terminal.get())try {deliver(public.tick())}catch(_:Exception){fail("扫码失败，请重新开始")}
        },250,250,TimeUnit.MILLISECONDS)
        val future=ProcessCameraProvider.getInstance(context)
        future.addListener({
            if(active.get())try {
                provider=future.get();preview.surfaceProvider=view.surfaceProvider
                provider?.bindToLifecycle(lifecycle,CameraSelector.DEFAULT_BACK_CAMERA,preview,analysis)
            } catch(_:Exception){fail("无法启动相机，请检查权限或关闭其他相机应用后重试")}
        },{main.post(it)})
        fun release() {
            if(active.getAndSet(false)) {
                terminal.set(true)
                view.previewStreamState.removeObserver(observer);onRunning(false)
                try {analysis.clearAnalyzer();provider?.unbind(preview,analysis)} finally {
                    worker.execute {try {try {seed?.close();initSeed?.close()} finally {public?.close()}} finally {drained.complete(Unit)}}
                    worker.shutdown()
                }
            }
        }
        val unregister = registerCleanup?.invoke(::release)
        val lifecycleObserver=LifecycleEventObserver {_,event ->
            if(event==Lifecycle.Event.ON_PAUSE || event==Lifecycle.Event.ON_STOP || event==Lifecycle.Event.ON_DESTROY)release()
        }
        lifecycle.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            unregister?.invoke()
            lifecycle.lifecycle.removeObserver(lifecycleObserver)
            release()
        }
    }
}
