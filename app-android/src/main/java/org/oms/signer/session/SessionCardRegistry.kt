package org.oms.signer.session

import org.oms.signer.bindings.CardModel

internal fun SessionController.showKeycardRegistryImpl() {
    checkOwner()
    if (!available() || state.value.page !in setOf(
            HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_REGISTRY)) return
    val records = try { requireNotNull(keycardRegistry).readAll() } catch (_: Exception) {
        updateCardRegistry(page = HostPage.KEYCARD_REGISTRY) {
            it.copy(
                records = emptyList(),
                selected = null,
                error = "无法读取「我的卡片」记录，请检查设备存储后重试。",
            )
        }
        return
    }
    updateCardRegistry(page = HostPage.KEYCARD_REGISTRY) {
        it.copy(
            records = records,
            selected = null,
            error = null,
        )
    }
}

internal fun SessionController.backFromKeycardRegistryImpl() = navigate(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY)

internal fun SessionController.clearCardRegistryForLock() {
    checkOwner()
    val page = HostPage.KEYCARD_REGISTRY.takeIf { state.value.page == HostPage.KEYCARD_DETAIL }
    updateCardRegistry(page) { CardRegistryUiState() }
}

internal fun SessionController.rebuildCardRegistryImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.busy || current.page != HostPage.KEYCARD_REGISTRY ||
        current.cardRegistry.error == null) return
    val rebuild: (DeviceAuthResult) -> Unit = { result ->
        if (result == DeviceAuthResult.AUTHENTICATED &&
            state.value.page == HostPage.KEYCARD_REGISTRY && state.value.cardRegistry.error != null) {
            try {
                requireNotNull(keycardRegistry).reset()
                showKeycardRegistry()
            } catch (_: Exception) {
                updateCardRegistry { it.copy(error = "无法重建卡片清单，请检查设备存储后重试。") }
            }
        }
    }
    if (cardRegistryProtected) deviceAuthenticator.authenticate(
        "重建卡片清单", "请验证锁屏凭据后重建这台手机的卡片记录。", rebuild,
    ) else rebuild(DeviceAuthResult.AUTHENTICATED)
}

internal fun SessionController.nextDefaultCardLabelImpl(model: CardModel): String =
    keycardRegistry?.nextDefaultLabel(model) ?: "${defaultCardPrefix(model)} #1"

internal fun SessionController.canHostDeviceAuthenticationImpl(): Boolean {
    if (closing) return false
    val current = state.value
    return current.page == HostPage.KEYCARD_DETAIL ||
        (current.page == HostPage.KEYCARD_REGISTRY && current.cardRegistry.error != null)
}

internal fun SessionController.authenticateRegistryWrite(
    @Suppress("UNUSED_PARAMETER") title: String,
    @Suppress("UNUSED_PARAMETER") description: String,
    onResult: (DeviceAuthResult) -> Unit,
) {
    checkOwner()
    if (closing || !canHostDeviceAuthentication()) {
        onResult(DeviceAuthResult.UNAVAILABLE)
        return
    }
    onResult(DeviceAuthResult.AUTHENTICATED)
}

internal fun deviceAuthFailureMessage(result: DeviceAuthResult, suffix: String): String =
    if (result == DeviceAuthResult.UNAVAILABLE) "设备未设置安全锁屏，$suffix"
    else "未通过设备锁屏凭据认证，$suffix"

internal fun SessionController.showKeycardDetailImpl(key: ByteArray, model: CardModel? = null) {
    checkOwner()
    if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY || state.value.cardRegistry.error != null) return
    try {
        val all = requireNotNull(keycardRegistry).readAll()
        val record = all.single { it.key.contentEquals(key) && (model == null || it.model == model) }
        updateCardRegistry(page = HostPage.KEYCARD_DETAIL) { it.copy(selected = record, error = null) }
    } catch (_: Exception) { showKeycardRegistry() }
}

internal fun SessionController.renameKeycardRecordImpl(newLabel: String) {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    val normalized = normalizeCardLabel(newLabel) ?: run {
        updateCardRegistry { it.copy(error = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。") }
        return
    }
    authenticateRegistryWrite(
        title = "修改卡片名称",
        description = "验证设备锁屏凭据后更新卡片名称。",
    ) { authResult ->
        if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.cardRegistry.selected?.keyHex != selected.keyHex) {
            return@authenticateRegistryWrite
        }
        if (authResult != DeviceAuthResult.AUTHENTICATED) {
            updateCardRegistry { it.copy(error = deviceAuthFailureMessage(authResult, "尚未修改卡片名称。")) }
            return@authenticateRegistryWrite
        }
        try {
            val registry = requireNotNull(keycardRegistry)
            val updated = registry.rename(selected.key, selected.model, normalized)
            val records = registry.readAll()
            updateCardRegistry { it.copy(selected = updated, records = records, error = null) }
        } catch (_: Exception) {
            updateCardRegistry { it.copy(error = "无法修改卡片名称，请检查设备存储后重试。") }
        }
    }
}

internal fun SessionController.deleteKeycardRecordImpl() {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    authenticateRegistryWrite(
        title = "从本机移除卡片",
        description = "验证设备锁屏凭据后移除本机卡片记录。",
    ) { authResult ->
        if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.cardRegistry.selected?.keyHex != selected.keyHex) {
            return@authenticateRegistryWrite
        }
        if (authResult != DeviceAuthResult.AUTHENTICATED) {
            updateCardRegistry { it.copy(error = deviceAuthFailureMessage(authResult, "尚未移除本机记录。")) }
            return@authenticateRegistryWrite
        }
        try {
            requireNotNull(keycardRegistry).delete(selected.key, selected.model)
            showKeycardRegistry()
        } catch (_: Exception) {
            updateCardRegistry { it.copy(error = "无法移除本机记录，请检查设备存储后重试。") }
        }
    }
}

internal fun hexToBytesOrNull(hex: String): ByteArray? {
    if (hex.length != 66 || hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
        val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
