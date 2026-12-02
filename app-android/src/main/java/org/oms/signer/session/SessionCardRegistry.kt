package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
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
                associatedWallets = null,
                deleteBlockedExpandWallets = false,
                crossNetworkNotice = null,
            )
        }
        return
    }
    updateCardRegistry(page = HostPage.KEYCARD_REGISTRY) {
        it.copy(
            records = records,
            selected = null,
            error = null,
            associatedWallets = null,
            deleteBlockedExpandWallets = false,
            crossNetworkNotice = null,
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
                updateCardRegistry { it.copy(error = "无法重建「我的卡片」记录，请检查设备存储后重试。") }
            }
        }
    }
    if (cardRegistryProtected) deviceAuthenticator.authenticate(
        "重建「我的卡片」记录", "请验证锁屏凭据后重建这台手机的卡片记录。", rebuild,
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
        val associated = queryAssociatedWalletsFor(record)
        updateCardRegistry(page = HostPage.KEYCARD_DETAIL) {
            it.copy(
                selected = record,
                error = null,
                associatedWallets = associated,
                deleteBlockedExpandWallets = false,
                crossNetworkNotice = null,
            )
        }
    } catch (_: Exception) { showKeycardRegistry() }
}

private fun SessionController.queryAssociatedWalletsFor(record: CardIdentityRecord): AssociatedWalletsLookup {
    val checker = queryAssociatedWallets ?: return AssociatedWalletsLookup.Ready(emptyList())
    return runCatching {
        checker(record.model, record.keyHex)
    }.getOrElse {
        AssociatedWalletsLookup.Unavailable("无法核对本机关联钱包，请先解锁或检查「我的钱包」状态。")
    }
}

internal fun SessionController.dismissCrossNetworkNoticeImpl() {
    checkOwner()
    updateCardRegistry { it.copy(crossNetworkNotice = null) }
}

internal fun SessionController.openFirstAssociatedWalletImpl() {
    checkOwner()
    val wallets = (state.value.cardRegistry.associatedWallets as? AssociatedWalletsLookup.Ready)?.wallets ?: return
    val currentNetwork = state.value.homeNetwork
    val target = wallets.firstOrNull { it.network == currentNetwork } ?: wallets.firstOrNull() ?: return
    openLinkedWalletImpl(target)
}

internal fun SessionController.openLinkedWalletImpl(summary: LinkedWalletSummary) {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.KEYCARD_DETAIL) return
    if (summary.network != current.homeNetwork) {
        val targetLabel = if (summary.network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"
        updateCardRegistry {
            it.copy(
                crossNetworkNotice = "该钱包属于 $targetLabel，请先在「设置 → 比特币网络」切换后再管理或移除。",
            )
        }
        return
    }
    updateCardRegistry { it.copy(crossNetworkNotice = null) }
    val opener = onOpenLinkedWallet
    if (opener != null) {
        opener(summary.profileId)
    } else if (secretsAllowed) {
        pendingOpenProfileId = summary.profileId
        endSession()
    }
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

internal fun SessionController.refreshCardAssociatedWalletsImpl(): AssociatedWalletsLookup? {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return null
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return null
    val lookup = queryAssociatedWalletsFor(selected)
    updateCardRegistry {
        when (lookup) {
            is AssociatedWalletsLookup.Ready -> if (lookup.wallets.isNotEmpty()) {
                it.copy(
                    associatedWallets = lookup,
                    deleteBlockedExpandWallets = true,
                    error = "仍有 ${lookup.wallets.size} 个本机钱包关联此卡，请先在「我的钱包」中移除对应钱包后再移除卡片。",
                )
            } else {
                it.copy(
                    associatedWallets = lookup,
                    deleteBlockedExpandWallets = false,
                    error = null,
                )
            }
            is AssociatedWalletsLookup.Unavailable -> it.copy(
                associatedWallets = lookup,
                error = lookup.reason,
            )
        }
    }
    return lookup
}

internal fun SessionController.deleteKeycardRecordImpl() {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    val latestLookup = queryAssociatedWalletsFor(selected)
    when (latestLookup) {
        is AssociatedWalletsLookup.Unavailable -> {
            updateCardRegistry {
                it.copy(
                    associatedWallets = latestLookup,
                    error = latestLookup.reason,
                )
            }
            return
        }
        is AssociatedWalletsLookup.Ready -> if (latestLookup.wallets.isNotEmpty()) {
            updateCardRegistry {
                it.copy(
                    associatedWallets = latestLookup,
                    deleteBlockedExpandWallets = true,
                    error = "仍有 ${latestLookup.wallets.size} 个本机钱包关联此卡，请先在「我的钱包」中移除对应钱包后再移除卡片。",
                )
            }
            return
        }
    }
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
        val guard = guardedCardDelete
        if (guard != null) {
            when (val result = guard(selected) { requireNotNull(keycardRegistry).delete(selected.key, selected.model) }) {
                GuardedCardWriteResult.Committed -> showKeycardRegistry()
                is GuardedCardWriteResult.Blocked -> updateCardRegistry {
                    it.copy(
                        associatedWallets = AssociatedWalletsLookup.Ready(result.wallets),
                        deleteBlockedExpandWallets = true,
                        error = "仍有 ${result.wallets.size} 个本机钱包关联此卡，请先在「我的钱包」中移除对应钱包后再移除卡片。",
                    )
                }
                is GuardedCardWriteResult.Unavailable -> updateCardRegistry {
                    it.copy(
                        associatedWallets = AssociatedWalletsLookup.Unavailable(result.reason),
                        error = result.reason,
                    )
                }
                GuardedCardWriteResult.WriteFailed -> updateCardRegistry {
                    it.copy(error = "无法移除本机记录，请检查设备存储后重试。")
                }
            }
            return@authenticateRegistryWrite
        }
        when (val fallbackLookup = queryAssociatedWalletsFor(selected)) {
            is AssociatedWalletsLookup.Unavailable -> updateCardRegistry {
                it.copy(associatedWallets = fallbackLookup, error = fallbackLookup.reason)
            }
            is AssociatedWalletsLookup.Ready -> if (fallbackLookup.wallets.isNotEmpty()) {
                updateCardRegistry {
                    it.copy(
                        associatedWallets = fallbackLookup,
                        deleteBlockedExpandWallets = true,
                        error = "仍有 ${fallbackLookup.wallets.size} 个本机钱包关联此卡，请先在「我的钱包」中移除对应钱包后再移除卡片。",
                    )
                }
            } else {
                try {
                    requireNotNull(keycardRegistry).delete(selected.key, selected.model)
                    showKeycardRegistry()
                } catch (_: Exception) {
                    updateCardRegistry { it.copy(error = "无法移除本机记录，请检查设备存储后重试。") }
                }
            }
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
