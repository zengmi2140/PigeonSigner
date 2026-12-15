package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R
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
                error = CardText.get(R.string.card_access_records_unreadable),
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
                updateCardRegistry { it.copy(error = CardText.get(R.string.card_access_records_rebuild_error)) }
            }
        }
    }
    if (cardRegistryProtected) deviceAuthenticator.authenticate(
        CardText.get(R.string.card_access_records_rebuild), CardText.get(R.string.card_access_records_auth), rebuild,
    ) else rebuild(DeviceAuthResult.AUTHENTICATED)
}

internal fun SessionController.canHostDeviceAuthenticationImpl(): Boolean {
    if (closing) return false
    val current = state.value
    return current.page == HostPage.KEYCARD_DETAIL ||
        (current.page == HostPage.KEYCARD_REGISTRY && current.cardRegistry.error != null)
}

private fun SessionController.canWriteSelectedCard(selected: CardIdentityRecord, unavailable: String): Boolean {
    if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.cardRegistry.selected?.keyHex != selected.keyHex) {
        return false
    }
    if (canHostDeviceAuthentication()) return true
    updateCardRegistry { it.copy(error = unavailable) }
    return false
}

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
        AssociatedWalletsLookup.Unavailable(CardText.get(R.string.common_unlock_linked))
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
        val targetLabel = if (summary.network == AppNetwork.SIGNET) CardText.get(R.string.common_signet) else CardText.get(R.string.account_network_bitcoin)
        updateCardRegistry {
            it.copy(
                crossNetworkNotice = CardText.get(R.string.card_access_network_switch, targetLabel),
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
        updateCardRegistry { it.copy(error = CardText.get(R.string.card_access_name_invalid, CARD_LABEL_MAX_LENGTH)) }
        return
    }
    if (!canWriteSelectedCard(selected, CardText.get(R.string.card_access_rename_locked))) return
    try {
        val registry = requireNotNull(keycardRegistry)
        val updated = registry.rename(selected.key, selected.model, normalized)
        val records = registry.readAll()
        updateCardRegistry { it.copy(selected = updated, records = records, error = null) }
    } catch (_: Exception) {
        updateCardRegistry { it.copy(error = CardText.get(R.string.card_access_rename_error)) }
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
                    error = CardText.quantity(R.plurals.card_access_linked_wallets, lookup.wallets.size, lookup.wallets.size),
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
                    error = CardText.quantity(R.plurals.card_access_linked_wallets, latestLookup.wallets.size, latestLookup.wallets.size),
                )
            }
            return
        }
    }
    if (!canWriteSelectedCard(selected, CardText.get(R.string.card_access_remove_locked))) return
    val guard = guardedCardDelete
    if (guard != null) {
        when (val result = guard(selected) { requireNotNull(keycardRegistry).delete(selected.key, selected.model) }) {
            GuardedCardWriteResult.Committed -> showKeycardRegistry()
            is GuardedCardWriteResult.Blocked -> updateCardRegistry {
                it.copy(
                    associatedWallets = AssociatedWalletsLookup.Ready(result.wallets),
                    deleteBlockedExpandWallets = true,
                    error = CardText.quantity(R.plurals.card_access_linked_wallets, result.wallets.size, result.wallets.size),
                )
            }
            is GuardedCardWriteResult.Unavailable -> updateCardRegistry {
                it.copy(
                    associatedWallets = AssociatedWalletsLookup.Unavailable(result.reason),
                    error = result.reason,
                )
            }
            GuardedCardWriteResult.WriteFailed -> updateCardRegistry {
                it.copy(error = CardText.get(R.string.card_access_remove_error))
            }
        }
        return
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
                    error = CardText.quantity(R.plurals.card_access_linked_wallets, fallbackLookup.wallets.size, fallbackLookup.wallets.size),
                )
            }
        } else {
            try {
                requireNotNull(keycardRegistry).delete(selected.key, selected.model)
                showKeycardRegistry()
            } catch (_: Exception) {
                updateCardRegistry { it.copy(error = CardText.get(R.string.card_access_remove_error)) }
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
