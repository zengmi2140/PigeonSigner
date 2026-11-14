package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import org.oms.signer.bindings.CardChannel
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController

/**
 * Scripted public responses only; no card is present. The identity sample is the
 * `initialized_applet_4_0` SELECT vector, and the IdentApplet answers with the same
 * certificate, as the pinned applet does.
 */
internal class ManageUiChannel(private val hasIdentity: Boolean) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false

    override fun transmit(apdu: ByteArray): ByteArray {
        instructions += apdu[1].toInt() and 0xff
        check(apdu[1] == 0xa4.toByte()) { "management identification must only SELECT" }
        val identApplet = apdu.size >= 14 && apdu[12] == 0x04.toByte()
        return when {
            !hasIdentity && !identApplet -> byteArrayOf(0x69, 0x85.toByte())
            !hasIdentity && identApplet -> byteArrayOf(0x90.toByte(), 0)
            !identApplet -> unhex(SELECT_RESPONSE)
            else -> unhex(CERTIFICATE) + byteArrayOf(0x90.toByte(), 0)
        }
    }

    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private const val SELECT_RESPONSE =
        "a4818f020204008c01118e20101112131415161718191a1b1c1d1e1f2021222324" +
        "25262728292a2b2c2d2e2f8d011f8a6202904fc446a088f2fe2970ad73096183e7" +
        "ad491c218e91ad4e31462f44b62bc9e513d521d534ec6f3b7179c915b8fe0960a8" +
        "9960f3f467c4951b8baf58d1ff3fe34e014a9cd5a65e96ab99d56e2946a390aff7" +
        "1e414839f884c9a0eeb85eee5f61019000"

private const val CERTIFICATE =
        "02904fc446a088f2fe2970ad73096183e7ad491c218e91ad4e31462f44b62bc9e5" +
        "13d521d534ec6f3b7179c915b8fe0960a89960f3f467c4951b8baf58d1ff3fe34e" +
        "014a9cd5a65e96ab99d56e2946a390aff71e414839f884c9a0eeb85eee5f6101"

private fun unhex(text: String): ByteArray =
    ByteArray(text.length / 2) { index ->
        text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

private lateinit var managePlatform: ResetTestPlatform

private fun tapManage(test: Instrumentation, ui: UiActions, host: SessionController, channel: CardChannel) {
    ui.await { host.state.value.keycardManage?.waitingForTap == true }
    ui.await { managePlatform.discover != null }
    test.runOnMainSync { checkNotNull(managePlatform.discover).invoke(ResetTestTag(channel)) }
    ui.await { !host.state.value.busy && host.state.value.keycardManage?.waitingForTap == false }
}

private fun tapResetIdentify(test: Instrumentation, ui: UiActions, host: SessionController, channel: CardChannel) {
    ui.await { host.state.value.cardReset?.waitingForTap == true }
    ui.await { managePlatform.discover != null }
    test.runOnMainSync { checkNotNull(managePlatform.discover).invoke(ResetTestTag(channel)) }
    ui.await { !host.state.value.busy && host.state.value.cardReset?.waitingForTap == false }
}

/** Card management: identify, show the reported state, then choose the next step. */
fun checkKeycardManageUi(test: Instrumentation) {
    val activity = test.startActivitySync(
        Intent(test.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    ) as MainActivity
    val ui = UiActions(test)
    ui.await { activity.hasWindowFocus() }
    val host = activity.session
    check(host.state.value.page == HostPage.HOME)
    managePlatform = isolateCardUiNfc(test, activity)
    ui.acknowledgeStartup()
    ui.click("卡片钱包，贴卡签名，私钥不离开卡片")
    ui.click("Keycard 4.0，先贴卡核验身份")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    ui.click("设置或管理卡片，先识别卡片状态，再设置 PIN、钱包或恢复出厂")
    ui.await { host.state.value.page == HostPage.KEYCARD_MANAGE }
    ui.seek("贴卡识别")
    UiSnapshots.capture(test, "20-keycard-manage-entry")

    ui.click("贴卡识别")
    val missing = ManageUiChannel(hasIdentity = false)
    tapManage(test, ui, host, missing)
    check(missing.instructions == listOf(0xa4, 0xa4)) { "identification must only send two SELECTs" }
    check(missing.closed)
    ui.await { host.state.value.keycardManage?.stage == org.oms.signer.session.KeycardManageStage.STATE }
    ui.seek("未发现卡片身份；PIN 和钱包状态暂时无法判断。")
    ui.seek("初始化身份")
    check(host.state.value.keycardManage?.card?.hasIdentity == false)
    UiSnapshots.capture(test, "20-keycard-manage-no-identity")

    ui.click("返回卡片操作")
    ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
    ui.click("设置或管理卡片，先识别卡片状态，再设置 PIN、钱包或恢复出厂")
    ui.await { host.state.value.page == HostPage.KEYCARD_MANAGE }
    ui.click("贴卡识别")
    val present = ManageUiChannel(hasIdentity = true)
    tapManage(test, ui, host, present)
    check(present.instructions == listOf(0xa4, 0xa4))
    ui.await { host.state.value.keycardManage?.stage == org.oms.signer.session.KeycardManageStage.STATE }
    ui.seek("已识别的未登记身份")
    ui.seek("这个身份不在本机登记库。确认只对本次操作有效，不会登记为可信卡。")
    ui.seek("确认本次使用该身份")
    check(host.state.value.keycardManage?.registered == false)
    check(host.state.value.keycardManage?.trustedForOperation == false)
    UiSnapshots.capture(test, "20-keycard-manage-identified")

    ui.click("确认本次使用该身份")
    ui.seek("使用已有钱包")
    ui.seek("恢复出厂")
    check(host.state.value.keycardManage?.trustedForOperation == true)
    ui.seek("返回卡片操作")
    UiSnapshots.capture(test, "20-keycard-manage-confirmed")

    ui.click("恢复出厂")
    ui.await { host.state.value.page == HostPage.CARD_RESET }
    check(host.state.value.cardReset?.model == org.oms.signer.bindings.CardModel.KEYCARD4)
    ui.seek("贴卡识别")
    ui.click("贴卡识别")
    val resetTap = ManageUiChannel(hasIdentity = true)
    tapResetIdentify(test, ui, host, resetTap)
    ui.await { host.state.value.cardReset?.stage == org.oms.signer.session.CardResetStage.CONFIRM }
    check(host.state.value.cardReset?.totalSteps == 1)
    check(host.state.value.cardReset?.outcome == org.oms.signer.bindings.CardResetOutcome.NOT_SENT)
    ui.seek("重置会清除卡内钱包密钥与 PIN／PUK，无法撤销。")
    ui.seek("身份证书按固定 Applet 源码预计保留，实际结果只以随后的只读核对为准。")
    UiSnapshots.capture(test, "20-keycard-reset-confirm")

    ui.click("结束会话")
    ui.await { host.state.value.endConfirmation }
    ui.click("继续使用")
    ui.await { !host.state.value.endConfirmation && host.state.value.page == HostPage.CARD_RESET }
    test.sendStatus(1, Bundle().apply {
        putString("keycard_manage_checks",
            "PASS: manage entry, read-only identification, no-identity state, operation-only trust and Keycard reset entry")
        putInt("pid", android.os.Process.myPid())
        putString("ready", "keycardmanage")
    })
    test.runOnMainSync { host.background() }
    android.os.SystemClock.sleep(15000)
    error("card management UI process survived shutdown")
}
