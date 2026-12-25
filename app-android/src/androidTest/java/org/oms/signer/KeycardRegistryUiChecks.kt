package org.oms.signer

import android.app.Instrumentation
import android.os.Bundle
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.validateCardIdentityKey
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.HostPage

private const val REGISTRY_KEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun decodeRegistryKey(hex: String = REGISTRY_KEY_HEX): ByteArray =
    decodeTestHex(hex).also(::validateCardIdentityKey)

/** Main-process UI check: synthetic public record lifecycle without disturbing existing cards or NFC. */
fun checkKeycardRegistryUi(test: Instrumentation): String {
    val context = test.targetContext
    check(try { CardIdentityRegistry(AndroidRegistryFile(null)).read(); false } catch (_: Throwable) { true })
    val key = decodeRegistryKey()
    val registry = CardIdentityRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    val existingCount = registry.readAll().size
    check(registry.read().none { it.key.contentEquals(key) })
    registry.addFirstUseConfirmed(CardModel.KEYCARD4, key)
    val pending = java.io.File(context.noBackupFilesDir, "card-identities.pending")
    check(pending.createNewFile())
    try { check(try { registry.read(); false } catch (_: Throwable) { true }) } finally { check(pending.delete()) }
    try {
        val home = startEntryHome(test)
        val nfc = isolateCardUiNfc(test, home)
        val host = home.session
        val ui = UiActions(test)
        test.runOnMainSync { host.showCardTools() }
        ui.await { host.state.value.page == HostPage.CARD_ACTIONS }
        ui.click(R.string.common_my_cards)
        ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
        ui.seek(R.string.card_manage_check_written)
        val cardTitle = registry.read().single { it.key.contentEquals(key) }.displayName
        ui.click(cardTitle)
        ui.await { host.state.value.page == HostPage.KEYCARD_DETAIL }
        ui.seek(R.string.card_manage_identity_info)
        check(ui.find(test.uiAutomation.rootInActiveWindow, "迁移与备份（导出二维码）") == null)
        ui.click(R.string.card_manage_remove_local)
        ui.seek(R.string.card_manage_remove_warning)
        ui.click(R.string.card_manage_remove_local)
        ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY && registry.read().none { it.key.contentEquals(key) } }
        check(registry.readAll().size == existingCount) { "existing card records must remain untouched" }
        if (existingCount == 0) {
            ui.seek(R.string.card_manage_empty)
            check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_manage_check_written) == null)
        } else {
            check(ui.find(test.uiAutomation.rootInActiveWindow, cardTitle) == null)
        }
        check(nfc.discover == null)
        val summary = "PASS: main-process my-cards list, detail, guarded remove and pending-file refusal; existing cards preserved"
        test.sendStatus(1, Bundle().apply {
            putInt("pid", android.os.Process.myPid())
            putString("ready", "keycardregistry")
            putString("result", summary)
        })
        return summary
    } finally {
        if (registry.read().any { it.key.contentEquals(key) }) registry.delete(key)
    }
}
