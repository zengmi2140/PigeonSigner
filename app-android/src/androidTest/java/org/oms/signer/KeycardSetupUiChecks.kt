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
        val key = decodeTestHex(SETUP_KEY_HEX)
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
    ui.seek(R.string.card_manage_setup_blank)
    ui.click(R.string.card_manage_identity_transfer)
    ui.seek(R.string.card_manage_identity_risk)
    ui.click(R.string.card_manage_identity_transfer)
    check(nfc.discover == null)
    UiSnapshots.capture(test, "keycard-setup-warning")
    ui.click(R.string.card_manage_tap_write)
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.WAIT_WRITE && nfc.discover != null }
    UiSnapshots.capture(test, "keycard-setup-tap")
    val refused = ResetUiChannel()
    test.runOnMainSync { nfc.discover?.invoke(ResetTestTag(refused)) }
    ui.await { host.state.value.keycardSetup?.stage == KeycardSetupStage.STOPPED && !host.state.value.busy }
    ui.seek(R.string.card_manage_identity_pending)
    check(refused.closed && refused.instructions == java.util.Arrays.asList(0xa4))
    check(!java.io.File(test.targetContext.noBackupFilesDir, "keycard-identity-write").exists())
    UiSnapshots.capture(test, "keycard-setup-refused")
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.REVIEW, oldSettings = true)), "keycard-setup-old-settings") {
        ui.seek(R.string.card_manage_existing_pin)
        ui.seek(R.string.card_manage_confirm_save_card)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.PENDING)), "keycard-setup-pending") {
        ui.seek(R.string.card_manage_write_interrupted)
        ui.seek(R.string.card_manage_tap_check)
    }
    UiSnapshots.state(test, activity, host.state.value.copy(keycardSetup = KeycardSetupView(
        stage = KeycardSetupStage.SUCCESS)), "keycard-setup-success") {
        ui.seek(R.string.card_manage_identity_saved)
        ui.seek(R.string.card_manage_continue_pin)
    }
    finishKeycardSuite(test, activity, KEYCARD_SETUP_STATUS, "keycardsetup",
        "PASS: identity risk and one-tap refusal UI; no physical NFC")
}
