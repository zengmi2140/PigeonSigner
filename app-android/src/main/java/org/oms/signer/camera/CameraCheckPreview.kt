package org.oms.signer.camera

import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executor

/** Preview only. Seed and public QR analyzers are attached by their dedicated scanners. */
@Composable
fun CameraCheckPreview(modifier: Modifier, onRunning: (Boolean) -> Unit, onFailure: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val view = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    AndroidView(factory = { view }, modifier = modifier)
    DisposableEffect(view, lifecycle) {
        var active = true
        var provider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build()
        val observer = Observer<PreviewView.StreamState> { state ->
            if (active) onRunning(state == PreviewView.StreamState.STREAMING)
        }
        view.previewStreamState.observe(lifecycle, observer)
        val executor = Executor { Handler(Looper.getMainLooper()).post(it) }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (active) {
                try {
                    provider = future.get()
                    preview.surfaceProvider = view.surfaceProvider
                    provider?.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                } catch (_: Exception) { onFailure() }
            }
        }, executor)
        onDispose {
            active = false
            view.previewStreamState.removeObserver(observer)
            provider?.unbind(preview)
            onRunning(false)
        }
    }
}
