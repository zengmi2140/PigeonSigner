package org.oms.signer

import android.app.Instrumentation
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.validateCardIdentityKey
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.HostPage
import org.oms.signer.session.CardIdentityRegistry

private const val REGISTRY_KEY_HEX =
    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"

private fun decodeRegistryKey(hex: String = REGISTRY_KEY_HEX): ByteArray =
    ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        .also(::validateCardIdentityKey)

/** Test APK only: synthetic public record and verify-other-card route, no physical card. */
fun checkKeycardRegistryUi(test: Instrumentation): String {
    val context = test.targetContext
    check(try { CardIdentityRegistry(AndroidRegistryFile(null)).read(); false } catch (_: Throwable) { true })
    val key = decodeRegistryKey()
    val registry = CardIdentityRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    check(registry.read().none { it.key.contentEquals(key) })
    registry.addFirstUseConfirmed(org.oms.signer.bindings.CardModel.KEYCARD4, key)
    val pending = java.io.File(context.noBackupFilesDir, "card-identities.pending")
    check(pending.createNewFile())
    try { check(try { registry.read(); false } catch (_: Throwable) { true }) } finally { check(pending.delete()) }
    try {
        val home = startEntryHome(test)
        launchSessionFromHome(home, SessionAction.KEYCARD_REGISTRY, CardModel.KEYCARD4)
        return awaitSessionStatus(test, KEYCARD_REGISTRY_STATUS, 600_000)
    } finally {
        if (registry.read().any { it.key.contentEquals(key) }) registry.delete(key)
    }
}

/** Session side: the my-cards pages the handoff opens. */
internal fun keycardRegistrySession(test: Instrumentation) {
    val context = test.targetContext
    val key = decodeRegistryKey()
    val registry = CardIdentityRegistry(AndroidRegistryFile(context.noBackupFilesDir))
    val (activity, nfc) = openKeycardPage(test, HostPage.KEYCARD_REGISTRY)
    val host = activity.session
    val ui = UiActions(test)
    UiSnapshots.capture(test, "keycard-registry-list")
    ui.click(R.string.card_manage_check_written)
    ui.seek(R.string.card_access_tap_verify)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "继续选择账户") == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "接受风险并选择账户") == null)
    ui.click(R.string.common_back)
    ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY }
    val cardTitle = registry.read().single { it.key.contentEquals(key) }.displayName
    ui.click(cardTitle)
    ui.await { host.state.value.page == HostPage.KEYCARD_DETAIL }
    ui.seek(R.string.card_manage_identity_info)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "迁移与备份（导出二维码）") == null)
    ui.click(R.string.card_manage_remove_local)
    ui.seek(R.string.card_manage_remove_warning)
    ui.click(R.string.card_manage_remove_local)
    ui.await { host.state.value.page == HostPage.KEYCARD_REGISTRY && registry.read().none { it.key.contentEquals(key) } }
    ui.seek(R.string.card_manage_empty)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_manage_check_written) == null)
    UiSnapshots.capture(test, "keycard-registry-empty")
    check(nfc.discover == null)
    finishKeycardSuite(test, activity, KEYCARD_REGISTRY_STATUS, "keycardregistry",
        "PASS: my-cards list, verify-other-card and remove UI; no real NFC or optical scan")
}
