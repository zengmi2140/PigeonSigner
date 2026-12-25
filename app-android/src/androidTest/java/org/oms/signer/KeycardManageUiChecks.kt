package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController

/**
 * Scripted public responses only; no card is present. The identity sample is the
 * `initialized_applet_4_0` SELECT vector, and the IdentApplet answers with the same
 * certificate, as the pinned applet does.
 */
internal class ManageUiChannel(
    private val hasIdentity: Boolean,
    private val pinSet: Boolean = true,
    private val hasWallet: Boolean = true,
) : CardChannel {
    val instructions = mutableListOf<Int>()
    var closed = false

    override fun transmit(apdu: ByteArray): ByteArray {
        instructions += apdu[1].toInt() and 0xff
        check(apdu[1] == 0xa4.toByte()) { "management identification must only SELECT" }
        val identApplet = apdu.size >= 14 && apdu[12] == 0x04.toByte()
        return when {
            !hasIdentity && !identApplet -> byteArrayOf(0x69, 0x85.toByte())
            !hasIdentity && identApplet -> byteArrayOf(0x90.toByte(), 0)
            !identApplet -> selectResponse()
            else -> concatBytes(unhex(CERTIFICATE), byteArrayOf(0x90.toByte(), 0))
        }
    }

    /** The applet 4.0 template, with the PIN and key-UID facts the next page must route on. */
    private fun selectResponse(): ByteArray {
        val header = bytes(0x02, 0x02, 0x04, 0x00, 0x8c, 0x01, if (pinSet) 0x11 else 0x01)
        val uid = if (hasWallet) concatBytes(bytes(0x8e, 0x20), unhex(KEY_UID)) else bytes(0x8e, 0x00)
        val tail = concatBytes(bytes(0x8d, 0x01, 0x1f, 0x8a, 0x62), unhex(CERTIFICATE))
        val content = concatBytes(header, uid, tail)
        return concatBytes(bytes(0xa4, 0x81, content.size - 1), content, bytes(0x90, 0x00))
    }

    override fun isConnected() = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() { closed = true }
}

private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

private const val KEY_UID =
        "101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f"

private const val CERTIFICATE =
        "02904fc446a088f2fe2970ad73096183e7ad491c218e91ad4e31462f44b62bc9e5" +
        "13d521d534ec6f3b7179c915b8fe0960a89960f3f467c4951b8baf58d1ff3fe34e" +
        "014a9cd5a65e96ab99d56e2946a390aff71e414839f884c9a0eeb85eee5f6101"

private fun unhex(text: String): ByteArray = decodeTestHex(text)

private lateinit var managePlatform: ResetTestPlatform

private fun tapManage(test: Instrumentation, ui: UiActions, host: SessionController, channel: CardChannel) {
    ui.await { host.state.value.keycardManage?.waitingForTap == true }
    ui.await { managePlatform.discover != null }
    test.runOnMainSync { checkNotNull(managePlatform.discover).invoke(ResetTestTag(channel)) }
    ui.await {
        val current = host.state.value.keycardManage
        !host.state.value.busy && current?.waitingForTap == false &&
            current.stage != org.oms.signer.session.KeycardManageStage.IDENTIFY
    }
}

private fun tapResetIdentify(test: Instrumentation, ui: UiActions, host: SessionController, channel: CardChannel) {
    ui.await { host.state.value.cardReset?.waitingForTap == true }
    ui.await { managePlatform.discover != null }
    test.runOnMainSync { checkNotNull(managePlatform.discover).invoke(ResetTestTag(channel)) }
    ui.await { !host.state.value.busy && host.state.value.cardReset?.waitingForTap == false }
}

/** Opens an identified manage state with the PIN/wallet combination the caller's flow needs. */
internal fun tapManageCard(
    test: Instrumentation,
    ui: UiActions,
    host: SessionController,
    platform: ResetTestPlatform,
    pinSet: Boolean,
    hasWallet: Boolean,
): ManageUiChannel {
    if (host.state.value.keycardManage?.waitingForTap != true) ui.click(R.string.card_manage_tap_identify)
    ui.await { host.state.value.keycardManage?.waitingForTap == true }
    ui.await { platform.discover != null }
    val channel = ManageUiChannel(hasIdentity = true, pinSet = pinSet, hasWallet = hasWallet)
    test.runOnMainSync { checkNotNull(platform.discover).invoke(ResetTestTag(channel)) }
    ui.await { !host.state.value.busy && host.state.value.keycardManage?.waitingForTap == false }
    ui.await {
        val current = host.state.value.keycardManage
        if (current?.stage == org.oms.signer.session.KeycardManageStage.STOPPED) {
            error("tapManageCard stopped: notice=${current.notice}")
        }
        current?.stage == org.oms.signer.session.KeycardManageStage.STATE
    }
    return channel
}

/**
 * Card management. Identification outcomes run as separate cases: 0 is the missing-identity
 * state, 1 the identified card with no registration gate, and 2 the direct reset entry.
 */
fun checkKeycardManageUi(test: Instrumentation, manageCase: Int): String {
    val home = startEntryHome(test)
    val action = if (manageCase == 2) SessionAction.KEYCARD_RESET else SessionAction.KEYCARD_MANAGE
    launchSessionFromHome(home, action, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_MANAGE_STATUS, 600_000)
}

/** Session side: the management and reset pages the handoff opens. */
internal fun keycardManageSession(test: Instrumentation, manageCase: Int) {
    val (activity, platform) = openKeycardPage(test, HostPage.KEYCARD_MANAGE)
    managePlatform = platform
    val ui = UiActions(test)
    val host = activity.session
    ui.seek(R.string.card_manage_tap_identify)
    UiSnapshots.capture(test, "20-keycard-manage-entry")

    if (manageCase == 0) {
        ui.click(R.string.card_manage_tap_identify)
        val missing = ManageUiChannel(hasIdentity = false)
        tapManage(test, ui, host, missing)
        check(missing.instructions == java.util.Arrays.asList(0xa4, 0xa4)) { "identification must only send two SELECTs" }
        check(missing.closed)
        ui.await { host.state.value.keycardManage?.stage == org.oms.signer.session.KeycardManageStage.STATE }
        ui.seek(R.string.card_manage_not_written)
        ui.seek(R.string.card_manage_write_identity)
        check(host.state.value.keycardManage?.card?.hasIdentity == false)
        UiSnapshots.capture(test, "20-keycard-manage-no-identity")
        finishKeycardSuite(test, activity, KEYCARD_MANAGE_STATUS, "keycardmanage",
            "PASS: manage entry and read-only identification without a card identity; no physical NFC")
    }

    ui.click(R.string.card_manage_tap_identify)
    val present = ManageUiChannel(hasIdentity = true)
    tapManage(test, ui, host, present)
    check(present.instructions == java.util.Arrays.asList(0xa4, 0xa4))
    ui.await { host.state.value.keycardManage?.stage == org.oms.signer.session.KeycardManageStage.STATE }
    ui.seek("Keycard 4.0")
    ui.seek(R.string.card_manage_written)
    if (manageCase != 2) {
        ui.seek(R.string.card_manage_existing_wallet)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "确认本次使用该身份") == null) {
            "initialization must not ask for registration trust"
        }
        check(ui.find(test.uiAutomation.rootInActiveWindow, "恢复出厂") == null) {
            "reset is a separate task, not an initialization shortcut"
        }
        UiSnapshots.capture(test, "20-keycard-manage-identified")
        if (manageCase == 1) {
            finishKeycardSuite(test, activity, KEYCARD_MANAGE_STATUS, "keycardmanage",
                "PASS: manage entry and wallet action without a registration gate; no physical NFC")
        }
    } else {
        check(host.state.value.keycardResetIntent) { "case 2 must use the direct reset entry" }
        ui.seek(R.string.card_manage_reset_title)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "确认本次使用该身份") == null) {
            "reset must not ask for registration trust"
        }
        check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_manage_existing_wallet) == null) {
            "reset entry must not offer the manage wallet action"
        }
        UiSnapshots.capture(test, "20-keycard-manage-reset-entry")
    }

    ui.click(R.string.card_manage_reset_title)
    ui.await { host.state.value.page == HostPage.CARD_RESET }
    check(host.state.value.cardReset?.model == CardModel.KEYCARD4)
    ui.seek(R.string.card_manage_tap_identify)
    ui.click(R.string.card_manage_tap_identify)
    val resetTap = ManageUiChannel(hasIdentity = true)
    tapResetIdentify(test, ui, host, resetTap)
    ui.await { host.state.value.cardReset?.stage == org.oms.signer.session.CardResetStage.CONFIRM }
    check(host.state.value.cardReset?.totalSteps == 1)
    check(host.state.value.cardReset?.outcome == org.oms.signer.bindings.CardResetOutcome.NOT_SENT)
    ui.seek(R.string.card_manage_keycard_reset_warning)
    ui.seek(R.string.card_manage_backup_ack)
    UiSnapshots.capture(test, "20-keycard-reset-confirm")

    // Request end confirmation once, keep session so the suite finishes on the expected page.
    test.runOnMainSync { host.requestEnd() }
    ui.await { host.state.value.endConfirmation }
    ui.click(R.string.common_continue_reset)
    ui.await { !host.state.value.endConfirmation && host.state.value.page == HostPage.CARD_RESET }
    finishKeycardSuite(test, activity, KEYCARD_MANAGE_STATUS, "keycardmanage",
        "PASS: direct reset entry from an identified card without registration trust; no physical NFC")
}
