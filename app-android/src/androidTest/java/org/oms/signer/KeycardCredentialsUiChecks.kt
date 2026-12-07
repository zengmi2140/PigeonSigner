package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardCredentialStatus
import org.oms.signer.session.HostPage
import org.oms.signer.session.KeycardCredentialStage
import org.oms.signer.session.KeycardCredentialView

/** Scripted public identity only; no physical card and no credential leaves the app. */
internal class KeycardCredentialUiChannel(private val certificate: ByteArray) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray {
        val ins = apdu[1].toInt() and 0xff
        instructions += ins
        if (ins != 0xa4) error("unexpected credential UI instruction")
        return concatBytes(byteArrayOf(0xa4.toByte(), 111, 2, 2, 4, 0, 0x8c.toByte(), 1, 0, 0x8e.toByte(), 0,
            0x8d.toByte(), 1, 1, 0x8a.toByte(), 98), certificate, byteArrayOf(0x90.toByte(), 0))
    }
    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private fun credentialHex(text: String): ByteArray = decodeTestHex(text)

fun checkKeycardCredentialsUi(test: Instrumentation): String {
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_MANAGE, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_CREDENTIALS_STATUS, 600_000)
}

/** Session side: the identified card's no-PIN route to the credential pages. */
internal fun keycardCredentialsSession(test: Instrumentation) {
    val certificate = credentialHex(
        "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" +
            "ebbaed6f0203e3fe193538f047ecb28f68dcbb2aa31eadb8fa0db947d74fc87426" +
            "8dd2a2c9ba354c678e363ceebb1b09d4186c6e1d418c006efbf92589f734f900")
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    val host = activity.session
    val ui = UiActions(test)
    val windowCapture = WindowProtectionAssertions(test, activity)
    windowCapture.expectSensitive(false, "KEYCARD_MANAGE")
    tapManageCard(test, ui, host, platform, pinSet = false, hasWallet = false)
    ui.click("设置 PIN / PUK")
    ui.await { host.state.value.page == HostPage.KEYCARD_CREDENTIALS && host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WARNING }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/WARNING")
    ui.seek("为这张 Keycard 设置 6 位日常解锁 PIN；下一步将生成仅显示一次的 12 位 PUK 解锁码，本机不会保存。")
    ui.click("关于 PIN / PUK 传输")
    ui.seek("凭据仅在已核验卡片身份的加密连接中发送，身份不符的卡片收不到任何凭据。")
    ui.seek("卡片已有 PIN 时不会发送凭据，也不会覆盖。")
    ui.click("关于 PIN / PUK 传输")
    UiSnapshots.capture(test, "keycard-credentials-warning")
    ui.click("开始设置 PIN")
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/PIN")
    ui.seek("设置 6 位卡片 PIN")
    for (digit in intArrayOf(1, 2, 3, 4, 5, 6)) ui.click("数字键 $digit")
    UiSnapshots.capture(test, "keycard-credentials-pin")
    ui.click("继续")
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PIN_CONFIRM }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/PIN_CONFIRM")
    ui.seek("再次输入 6 位 PIN")
    for (digit in intArrayOf(1, 2, 3, 4, 5, 6)) ui.click("数字键 $digit")
    ui.click("查看 12 位 PUK")
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.PUK }
    windowCapture.expectSensitive(true, "KEYCARD_CREDENTIALS/PUK")
    ui.seek("PUK 共 12 位")
    ui.seek("已抄写，贴卡设置")
    UiSnapshots.capture(test, "keycard-credentials-puk")
    ui.click("已抄写，贴卡设置")
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.WAIT_WRITE && platform.discover != null }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/WAIT_WRITE")
    val refused = KeycardCredentialUiChannel(certificate)
    test.runOnMainSync { platform.discover?.invoke(ResetTestTag(refused)) }
    ui.await { host.state.value.keycardCredentials?.stage == KeycardCredentialStage.STOPPED && !host.state.value.busy }
    windowCapture.expectSensitive(false, "KEYCARD_CREDENTIALS/STOPPED")
    ui.seek("这张卡不是本次识别的卡，或身份核验失败。本次没有发送任何凭据。")
    check(refused.closed && refused.instructions == java.util.Arrays.asList(0xa4))
    UiSnapshots.capture(test, "keycard-credentials-refused")
    check(host.state.value.keycardCredentials?.waitingForTap == false)
    UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
        stage = KeycardCredentialStage.REVIEW,
        status = KeycardCredentialStatus(true, 3u, 5u, false),
        pukAvailable = true,
        verifyAvailable = true)), "keycard-credentials-review") {
        ui.seek("PIN / PUK 已设置")
        ui.seek("PIN 剩余次数")
        ui.seek("3 次")
        ui.seek("验证 PIN（消耗 1 次机会）")
        ui.seek("继续写入密钥")
        ui.seek("返回")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardCredentials = KeycardCredentialView(
        stage = KeycardCredentialStage.VERIFIED,
        status = KeycardCredentialStatus(true, 3u, 5u, false),
        verifyRemaining = 2)), "keycard-credentials-wrong-pin") {
        ui.seek("PIN 不正确，剩余 2 次尝试机会。请核对后谨慎输入。")
        ui.seek("返回查看状态")
    }
    finishKeycardSuite(test, activity, KEYCARD_CREDENTIALS_STATUS, "keycardcredentials",
        "PASS: manage no-PIN route, credential warning, PIN keyboard, PUK backup and identity-mismatch refusal; no physical NFC")
}
