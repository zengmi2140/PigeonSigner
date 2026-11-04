package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.cborBytes
import java.io.DataInputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Test APK only: no wallet/seed, no signing, no file input in the product. */
class OpticalChecks(private val test: Instrumentation) {
    fun run(arguments: Bundle) = with(test) {
        val result = Bundle()
        var activity: MainActivity? = null
        var drain: CompletableFuture<Unit>? = null
        try {
            check(targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                "Optical workbench requires the recorded debug companion, never the release app"
            }
            val mode = arguments.getString("mode") ?: "scan"
            check(mode in listOf("scan", "play", "check", "check-scan"))
            val scanMode = mode == "scan" || mode == "check-scan"
            val id = arguments.getString("case") ?: "test_bbqr_psbt_p2wsh_qr"
            val bytes = fixture(id)
            val density = arguments.getString("density")?.toInt() ?: 30
            check(density in listOf(10, 30, 120))
            val current = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = current
            check(current.session.state.value.wallet == null) { "Start from an empty process" }
            val done = CountDownLatch(1)
            val count = AtomicInteger()
            val running = AtomicBoolean()
            var message by mutableStateOf("公开传输夹具 · 不签名")
            var paused by mutableStateOf(false)
            var interval by mutableStateOf(200L)
            var revision by mutableStateOf(0L)
            var scanning by mutableStateOf(scanMode)
            val payload = cborBytes(bytes)
            runOnMainSync {
                current.setContent {
                    var visible by remember { mutableStateOf(true) }
                    DisposableEffect(current) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_PAUSE) visible = false
                            if (event == Lifecycle.Event.ON_RESUME) visible = true
                        }
                        current.lifecycle.addObserver(observer)
                        onDispose { current.lifecycle.removeObserver(observer) }
                    }
                    MaterialTheme {
                        Column {
                            Text("M3 独立测试工具：$id / ${bytes.size} 字节")
                            Text(message)
                            if (visible && scanning) QrScanPreview(
                                Modifier.fillMaxWidth().height(340.dp), CameraScanMode.PSBT, revision,
                                onSeed = { it.endImport(); it.close(); error("Unexpected seed") },
                                onPublic = { event ->
                                    when (event) {
                                        is PublicScanResult.Progress -> message = "扫描 ${event.percent}%"
                                        is PublicScanResult.Psbt -> {
                                            scanning = false
                                            val equal = event.bytes.contentEquals(bytes)
                                            message = if (equal) "字节一致；请保存主机取证输出" else "失败：字节不一致"
                                            sendStatus(0, Bundle().apply {
                                                putString("optical_case", id)
                                                putString("byte_equal", equal.toString())
                                                putString("sha256", digest(event.bytes))
                                                putString("psbt_base64", Base64.encodeToString(event.bytes, Base64.NO_WRAP))
                                            })
                                        }
                                        is PublicScanResult.Error -> { scanning = false; message = event.message }
                                        else -> Unit
                                    }
                                },
                                onFailure = { scanning = false; message = it },
                                onRunning = { running.set(it) },
                                onDrain = { drain = it; true },
                            )
                            if (visible && !scanMode) QrPlayer("crypto-psbt", payload, null,
                                density, paused, interval, onFrame = { count.set(it); message = "第 $it 帧 · $density · $interval ms" },
                                onFailure = { message = "失败：播放组件生成错误"; count.set(-1) }, height = 340.dp)
                            if (scanMode) Button(onClick = { revision++; scanning = true; message = "重新开始" }) { Text("重新开始") }
                            else {
                                Button(onClick = { paused = !paused }) { Text(if (paused) "继续播放" else "暂停播放") }
                                Button(onClick = { interval = if (interval == 200L) 500L else 200L }) { Text("$interval ms") }
                            }
                            Button(onClick = { done.countDown() }) { Text("结束本组") }
                        }
                    }
                }
            }
            sendStatus(0, Bundle().apply { putString("ready", "$mode/$id/$density"); putInt("pid", android.os.Process.myPid()) })
            if (mode == "check-scan") {
                val deadline = SystemClock.elapsedRealtime() + 15000
                while (!running.get() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
                check(running.get()) { "Production camera did not start" }
                result.putString("result", "PASS: production camera streams; optical payload not scanned")
            } else if (mode == "check") {
                val deadline = SystemClock.elapsedRealtime() + 15000
                while (count.get() in 0..2 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
                check(count.get() >= 3) { "Production player did not advance" }
                runOnMainSync { paused = true }
                SystemClock.sleep(300)
                val stable = count.get()
                SystemClock.sleep(300)
                check(count.get() == stable) { "Paused player advanced" }
                // Public fixtures only; inspect the actual view without saving a screenshot.
                lateinit var bitmap: Bitmap
                runOnMainSync {
                    val view = current.window.decorView
                    bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                }
                try {
                    val codes = zxingcpp.BarcodeReader().read(bitmap)
                    check(codes.size == 1 && codes[0].text?.startsWith("UR:CRYPTO-PSBT/", ignoreCase = true) == true) {
                        "Rendered production player frame is not readable"
                    }
                } finally { bitmap.recycle() }
                result.putString("result", "PASS: production player advances, pauses and rendered frame independently decodes; $id/$density; optical not run")
            } else {
                check(done.await(25, TimeUnit.MINUTES)) { "Operator session expired" }
                result.putString("result", "Operator ended public fixture session; use recorded per-attempt evidence, not this exit as pass")
            }
        } catch (failure: Throwable) {
            result.putString("result", "FAIL: " + failure.toString())
        } finally {
            activity?.let { current -> runOnMainSync { current.setContent {} } }
            drain?.get(10, TimeUnit.SECONDS)
            activity?.let { current -> runOnMainSync { current.finish() } }
        }
        finish(if (result.getString("result")?.startsWith("FAIL") == true) Activity.RESULT_CANCELED else Activity.RESULT_OK, result)
    }

    private fun fixture(id: String): ByteArray {
        // try/finally, not kotlin .use{}: the shrunken release app does not keep kotlin.io.CloseableKt.
        val input = DataInputStream(test.context.assets.open("cases.bin"))
        try {
            repeat(input.readInt()) {
                val name = input.readUTF()
                val bytes = ByteArray(input.readInt()).also(input::readFully)
                repeat(input.readInt()) { input.readUTF() }
                if (name == id) return bytes
            }
        } finally { input.close() }
        error("Unknown approved public fixture")
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
