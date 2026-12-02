package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.validateCardIdentityKey
import org.oms.signer.session.AndroidKeycardSetupJournal
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.KeycardSetupStage
import org.oms.signer.session.KeycardSetupView

private const val SETUP_KEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

/** Public UI and scripted refusal only; never connects to a physical card. */
fun checkKeycardSetupUi(test: Instrumentation): String {
    val context = test.targetContext
    val testDirectory = java.io.File.createTempFile("keycard-journal-", "", context.cacheDir)
    check(testDirectory.delete() && testDirectory.mkdir())
    try {
        val key = ByteArray(SETUP_KEY_HEX.length / 2) { index ->
            SETUP_KEY_HEX.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        validateCardIdentityKey(key)
        val certificate = java.util.Arrays.copyOf(key, key.size + 65)
        val journal = AndroidKeycardSetupJournal(testDirectory)
        val journalCrypto = object : org.oms.signer.session.CardIdentityCrypto {
            override fun open(bytes: ByteArray): ByteArray = bytes
            override fun seal(plaintext: ByteArray, allowNewKey: Boolean): ByteArray = plaintext
        }
        val registry = CardIdentityRegistry(AndroidRegistryFile(testDirectory), journalCrypto, journal)
        journal.begin(certificate)
        registry.addFromNfc(key)
        check(registry.read().isEmpty())
        val reopenedJournal = AndroidKeycardSetupJournal(testDirectory)
        val reopenedRegistry = CardIdentityRegistry(AndroidRegistryFile(testDirectory), journalCrypto, reopenedJournal)
        check(reopenedJournal.read()?.contentEquals(certificate) == true && reopenedRegistry.read().isEmpty())
        reopenedJournal.clear(certificate)
        val records = reopenedRegistry.read()
        check(records.size == 1 && records[0].source == CardIdentityRecordSource.NFC_SETUP)
    } finally {
        testDirectory.listFiles()?.forEach { it.delete() }
        testDirectory.delete()
    }
    val home = startEntryHome(test)
    launchSessionFromHome(home, SessionAction.KEYCARD_SETUP, CardModel.KEYCARD4)
    return awaitSessionStatus(test, KEYCARD_SETUP_STATUS, 600_000)
}

/** Session side: the identity write pages the handoff opens. */
internal fun keycardSetupSession(test: Instrumentation) {
    val (activity, nfc) = openKeycardPage(test, HostPage.KEYCARD_SETUP)
    val host = activity.session
    val ui = UiActions(test)
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.WARNING }
    ui.seek("为这张空白 Keycard 写入不可更改的身份信息，请在无人旁观的私密离线环境贴卡完成。")
    ui.click("关于身份私钥传输")
    ui.seek("身份私钥在首次写入时经 NFC 明文发送，请确认卡片物理来源与操作环境可信。")
    ui.click("关于身份私钥传输")
    check(nfc.discover == null)
    UiSnapshots.capture(test, "keycard-setup-warning")
    ui.click("贴卡写入")
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.WAIT_WRITE && nfc.discover != null }
    UiSnapshots.capture(test, "keycard-setup-tap")
    val refused = ResetUiChannel()
    test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(refused)) }
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.STOPPED && !host.state.value.busy }
    ui.seek("卡片可能已有身份，或连接和状态不符合要求。本次没有发送写入命令，已有有效身份不可覆盖。")
    check(refused.closed && refused.instructions == java.util.Arrays.asList(0xa4))
    check(!java.io.File(test.targetContext.noBackupFilesDir, "keycard-identity-write").exists())
    UiSnapshots.capture(test, "keycard-setup-refused")
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.REVIEW, oldSettings = true)), "keycard-setup-old-settings") {
        ui.seek("卡片报告已有 PIN 或钱包。新身份已写入且未改动原有设置，请确认这是你的卡片。")
        ui.seek("确认记住这张卡")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.PENDING)), "keycard-setup-pending") {
        ui.seek("写入途中连接中断，请贴回同一张卡只读核对状态，不会重复写入身份。")
        ui.seek("贴卡只读核对")
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.SUCCESS)), "keycard-setup-success") {
        ui.seek("卡片身份已保存到本机「我的卡片」。")
        ui.seek("继续设置 PIN / PUK")
    }
    finishKeycardSuite(test, activity, KEYCARD_SETUP_STATUS, "keycardsetup",
        "PASS: identity risk and one-tap refusal UI; no physical NFC")
}
