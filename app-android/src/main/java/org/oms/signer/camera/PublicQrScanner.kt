package org.oms.signer.camera

import android.os.SystemClock
import androidx.camera.core.ImageProxy
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.QrSession
import org.oms.signer.bindings.QrUpdate
import org.oms.signer.bindings.detectQrTextNetworkHint
import org.oms.signer.bindings.qrBudget
import org.oms.signer.qr.QrCodecBridge
import org.oms.signer.session.crossNetworkScanMessage

sealed class PublicScanResult {
    data object NoCode:PublicScanResult()
    data class Progress(val percent:Int):PublicScanResult()
    data class Psbt(val bytes:ByteArray):PublicScanResult()
    data class Address(val text:String):PublicScanResult()
    data class RoutedAddress(val text:String, val network:org.oms.signer.bindings.AppNetwork):PublicScanResult()
    data class PolicyText(val text:String):PublicScanResult()
    data class PolicyUrOutput(val cbor:ByteArray):PublicScanResult()
    data class CardIdentityBackup(val text:String, val model:org.oms.signer.bindings.CardModel, val identityPublicKey:ByteArray):PublicScanResult()
    data class Error(val message:String):PublicScanResult()
}

private enum class PublicScanKind { PSBT, ADDRESS, POLICY, UNIVERSAL }

/** Public data only. Seed pages never instantiate this scanner or ZXing-C++. */
class PublicQrScanner private constructor(
    private val kind:PublicScanKind,
    private val clock:()->Long,
    private val expectedNetwork:AppNetwork? = null,
):AutoCloseable {
    constructor(
        addressMode:Boolean=false,
        clock:()->Long=SystemClock::elapsedRealtime,
        expectedNetwork:AppNetwork? = null,
    ):this(
        if(addressMode) PublicScanKind.ADDRESS else PublicScanKind.PSBT, clock, expectedNetwork
    )
    companion object {
        fun policy(
            clock:()->Long=SystemClock::elapsedRealtime,
            expectedNetwork:AppNetwork? = null,
        ):PublicQrScanner = PublicQrScanner(PublicScanKind.POLICY,clock,expectedNetwork)
        fun universal(
            clock:()->Long=SystemClock::elapsedRealtime,
            expectedNetwork:AppNetwork? = null,
        ):PublicQrScanner = PublicQrScanner(PublicScanKind.UNIVERSAL,clock,expectedNetwork)
    }
    private val native=when(kind) {
        PublicScanKind.POLICY -> QrSession.newPolicy(QrCodecBridge(setOf("bytes","crypto-output")))
        PublicScanKind.UNIVERSAL -> QrSession.newUniversal(QrCodecBridge(setOf("crypto-psbt","bytes","crypto-output")))
        PublicScanKind.PSBT -> QrSession(QrCodecBridge(setOf("crypto-psbt","bytes")))
        PublicScanKind.ADDRESS -> QrSession(QrCodecBridge(emptySet()))
    }
    private val generation=native.restart(clock().toULong())
    private val reader by lazy { zxingcpp.BarcodeReader() }
    private val maxFrame=qrBudget().maxFrameBytes.toInt()
    private var terminal=false
    private var closed=false
    fun scan(image:ImageProxy):PublicScanResult {
        if(terminal)return PublicScanResult.NoCode
        val codes=reader.read(image)
        if(codes.isEmpty())return tick()
        if(codes.size!=1) {terminal=true;return PublicScanResult.Error("同一画面有多个二维码，请只保留一个")}
        val bytes=codes[0].bytes ?: return PublicScanResult.Error("无法读取二维码")
        return try {receive(bytes)} finally {bytes.fill(0)}
    }
    fun receive(bytes:ByteArray):PublicScanResult {
        if(terminal)return PublicScanResult.NoCode
        if(bytes.isEmpty() || bytes.size>maxFrame || bytes.any {it.toInt() !in 0..127}) {
            terminal=true;native.stop();return PublicScanResult.Error("二维码文本格式无效或超过大小限制")
        }
        val text=String(bytes,java.nio.charset.StandardCharsets.US_ASCII)
        if(kind==PublicScanKind.ADDRESS) {
            val deadline=native.tick(generation,clock().toULong())
            if(deadline is QrUpdate.Rejected)return event(deadline)
            terminal=true;native.stop();return PublicScanResult.Address(text)
        }
        val update = native.receive(generation,text,clock().toULong())
        if(update is QrUpdate.Rejected && expectedNetwork != null) {
            val hint = runCatching { detectQrTextNetworkHint(text) }.getOrNull()
            crossNetworkScanMessage(expectedNetwork, hint)?.let { message ->
                terminal=true;return PublicScanResult.Error(message)
            }
        }
        return event(update)
    }
    fun tick():PublicScanResult=if(terminal) PublicScanResult.NoCode else event(native.tick(generation,clock().toULong()))
    private fun event(value:QrUpdate):PublicScanResult=when(value) {
        is QrUpdate.Ignored -> PublicScanResult.NoCode
        is QrUpdate.Progress -> PublicScanResult.Progress(value.percent.toInt())
        is QrUpdate.Complete -> {terminal=true;PublicScanResult.Psbt(value.bytes)}
        is QrUpdate.Address -> {terminal=true;PublicScanResult.RoutedAddress(value.text,value.network)}
        is QrUpdate.PolicyText -> {terminal=true;PublicScanResult.PolicyText(value.text)}
        is QrUpdate.PolicyUrOutput -> {terminal=true;PublicScanResult.PolicyUrOutput(value.bytes)}
        is QrUpdate.CardIdentityBackup -> {terminal=true;PublicScanResult.CardIdentityBackup(value.text,value.model,value.identityPublicKey)}
        is QrUpdate.Rejected -> {terminal=true;PublicScanResult.Error(value.reason)}
    }
    override fun close() {if(!closed) {closed=true;terminal=true;try {native.stop()} finally {native.close()}}}
}
