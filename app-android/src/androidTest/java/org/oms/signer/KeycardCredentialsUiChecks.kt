package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.KeycardCredentialStatus
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardCredentialStage
import org.oms.signer.session.KeycardCredentialView
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRegistry

/** Scripted public identity only; no physical card and no credential leaves the app. */
internal class KeycardCredentialUiChannel(private val certificate: ByteArray) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        if (ins != 0xa4) error("unexpected credential UI instruction")
        return byteArrayOf(0xa4.toByte(), 111, 2, 2, 4, 0, 0x8c.toByte(), 1, 0, 0x8e.toByte(), 0,
            0x8d.toByte(), 1, 1, 0x8a.toByte(), 98) + certificate + byteArrayOf(0x90.toByte(), 0)
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private fun credentialHex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun checkKeycardCredentialsUi(test: Instrumentation): String {
    val context = test.targetContext
    check(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit()
        .putBoolean("deployment_camera_checked", true).putInt("startup_notice_revision", 1).commit())
    // A registered key that the scripted certificate does not carry, so the trust check refuses it.
    val registered = credentialHex("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")
    keycardIdentityBackup(registered)
    val registry = KeycardRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    if (registry.read().none { it.key.contentEquals(registered) }) registry.addFromBackup(registered)
    val certificate = credentialHex(
        "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" +
            "ebbaed6f0203e3fe193538f047ecb28f68dcbb2aa31eadb8fa0db947d74fc87426" +
            "8dd2a2c9ba354c678e363ceebb1b09d4186c6e1d418c006efbf92589f734f900")
    try {
        val ui = UiActions(test)
        val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val host = activity.session
        ui.await { activity.hasWindowFocus() && host.state.value.page == HostPage.HOME }
        val nfc = isolateCardUiNfc(test, activity)
        ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
        ui.click("Keycard 4.0，先贴卡核验身份")
        ui.click("使用已登记卡，查看、备份或恢复本机卡片身份")
        ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
        ui.click("卡片 ${KeycardRecord(registered).fingerprint}，来自独立备份 · 查看完整公钥")
        ui.click("设置 PIN／PUK")
        ui.await { host.state.value.page == HostPage.KEYCARD_CREDENTIALS && host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WARNING }
        ui.seek("凭据只在已登记身份的 v2 通道发送；未登记或身份不符的卡收不到任何凭据。")
        ui.seek("卡片已有 PIN 时不会发送凭据，也不会覆盖。")
        UiSnapshots.capture(test, "keycard-credentials-warning")
        ui.click("我已了解，输入 PIN")
        ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN }
        ui.seek("设置 6 位 PIN")
        for (digit in listOf(1, 2, 3, 4, 5, 6)) ui.click("数字键 $digit")
        UiSnapshots.capture(test, "keycard-credentials-pin")
        ui.click("下一步")
        ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN_CONFIRM }
        ui.seek("再次输入 PIN")
        for (digit in listOf(1, 2, 3, 4, 5, 6)) ui.click("数字键 $digit")
        ui.click("确认 PIN")
        ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PUK }
        ui.seek("PUK 共 12 位")
        ui.seek("我已抄写 PUK，贴卡设置")
        UiSnapshots.capture(test, "keycard-credentials-puk")
        ui.click("我已抄写 PUK，贴卡设置")
        ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WAIT_WRITE && nfc.discover != null }
        val refused = KeycardCredentialUiChannel(certificate)
        test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(refused)) }
        ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.STOPPED && !host.state.value.busy }
        ui.seek("这张卡不是所选已登记卡，或身份核验失败。本次没有发送任何凭据。")
        check(refused.closed && refused.instructions == listOf(0xa4))
        UiSnapshots.capture(test, "keycard-credentials-refused")
        check(host.state.value.keycardCredentials?.waitingForTap == false)
        UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
            stage = KeycardCredentialStage.REVIEW,
            status = KeycardCredentialStatus(true, 3u, 5u, false),
            pukAvailable = true)), "keycard-credentials-review") {
            ui.seek("卡片报告已设置 PIN：PIN 剩余 3 次，PUK 剩余 5 次。")
            ui.seek("验证 PIN（消耗一次尝试）")
            ui.seek("结束会话")
        }
        UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
            stage = KeycardCredentialStage.VERIFIED,
            status = KeycardCredentialStatus(true, 3u, 5u, false),
            verifyRemaining = 2)), "keycard-credentials-wrong-pin") {
            ui.seek("PIN 不正确，剩余 2 次尝试。没有自动重试。")
        }
        return "PASS: credential warning, PIN keyboard, PUK backup and untrusted-card refusal; no physical NFC"
    } finally {
        if (registry.read().any { it.key.contentEquals(registered) }) registry.delete(registered)
    }
}
