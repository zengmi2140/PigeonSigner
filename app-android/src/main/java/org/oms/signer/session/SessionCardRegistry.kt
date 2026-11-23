package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.keycardIdentityBackup
import org.oms.signer.bindings.parseKeycardIdentityBackup
import org.oms.signer.bindings.parseSatochipIdentityBackup
import org.oms.signer.bindings.satochipIdentityBackup

internal fun SessionController.showKeycardRegistryImpl() {
    checkOwner()
    if (!available() || state.value.page !in setOf(
            HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_RECOVERY,
            HostPage.KEYCARD_REGISTRY)) return
    cardBackupReturnToSign = false
    keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
    val records = try { requireNotNull(keycardRegistry).readAll() } catch (_: Exception) {
        update {
            it.copy(
                page = HostPage.KEYCARD_REGISTRY,
                cardRegistry = it.cardRegistry.copy(
                    records = emptyList(),
                    selected = null,
                    backupText = null,
                    damaged = true,
                    resetConfirmation = false,
                    error = "无法读取卡片登记库，记录可能损坏或不可访问。请检查设备存储后重试。",
                ),
            )
        }
        return
    }
    update {
        it.copy(
            page = HostPage.KEYCARD_REGISTRY,
            cardRegistry = it.cardRegistry.copy(
                records = records,
                selected = null,
                backupText = null,
                error = null,
                damaged = false,
                resetConfirmation = false,
            ),
        )
    }
}

internal fun SessionController.backFromKeycardRegistryImpl() = navigate(HostPage.CARD_ACTIONS, HostPage.KEYCARD_REGISTRY)

internal fun SessionController.requestKeycardRegistryResetImpl() {
    checkOwner()
    if (available() && state.value.page == HostPage.KEYCARD_REGISTRY && state.value.cardRegistry.damaged)
        update { it.copy(cardRegistry = it.cardRegistry.copy(resetConfirmation = true)) }
}

internal fun SessionController.cancelKeycardRegistryResetImpl() {
    checkOwner()
    update { it.copy(cardRegistry = it.cardRegistry.copy(resetConfirmation = false)) }
}

internal fun SessionController.confirmKeycardRegistryResetImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY ||
        !state.value.cardRegistry.damaged || !state.value.cardRegistry.resetConfirmation) return
    authenticateRegistryWrite(
        title = "重建卡片登记库",
        description = "验证设备锁屏凭据后清除全部记录并重建登记库。",
    ) { authResult ->
        if (state.value.page != HostPage.KEYCARD_REGISTRY || !state.value.cardRegistry.damaged) return@authenticateRegistryWrite
        if (authResult != DeviceAuthResult.AUTHENTICATED) {
            update {
                it.copy(
                    cardRegistry = it.cardRegistry.copy(
                        resetConfirmation = false,
                        error = deviceAuthFailureMessage(authResult, "尚未重建登记库。"),
                    ),
                )
            }
            return@authenticateRegistryWrite
        }
        try {
            requireNotNull(keycardRegistry).reset()
            showKeycardRegistry()
        } catch (_: Exception) {
            update {
                it.copy(
                    cardRegistry = it.cardRegistry.copy(
                        resetConfirmation = false,
                        error = "无法重建登记库，请检查设备存储后重试。",
                    ),
                )
            }
        }
    }
}

internal fun SessionController.nextDefaultCardLabelImpl(model: CardModel): String =
    keycardRegistry?.nextDefaultLabel(model) ?: "${defaultCardPrefix(model)} #1"

internal fun SessionController.canHostDeviceAuthenticationImpl(): Boolean {
    if (closing) return false
    val current = state.value
    return when (current.page) {
        HostPage.KEYCARD_REGISTRY, HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_RECOVERY -> true
        HostPage.CARD_FIRST_TAP -> current.cardSession.recovering
        HostPage.CARD_FINGERPRINT -> current.cardSession.canRegisterOnFingerprint && !current.cardSession.cardMode
        HostPage.KEYCARD_SETUP -> current.keycardSetup?.stage == KeycardSetupStage.REVIEW
        HostPage.CARD_INIT -> current.cardInit?.stage == CardInitStage.SETUP_DONE
        else -> false
    }
}

internal fun SessionController.authenticateRegistryWrite(
    title: String,
    description: String,
    onResult: (DeviceAuthResult) -> Unit,
) {
    checkOwner()
    if (closing || !state.value.connectivity.deviceSecure || !canHostDeviceAuthentication()) {
        onResult(DeviceAuthResult.UNAVAILABLE)
        return
    }
    val started = generation
    deviceAuthenticator.authenticate(title, description) { result ->
        checkOwner()
        if (closing || generation != started) return@authenticate
        onResult(result)
    }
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
        update { it.copy(page = HostPage.KEYCARD_DETAIL, cardRegistry = it.cardRegistry.copy(selected = record, error = null)) }
    } catch (_: Exception) { showKeycardRegistry() }
}

internal fun SessionController.showKeycardBackupImpl() {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    try {
        val record = requireNotNull(keycardRegistry).readAll().single {
            it.key.contentEquals(selected.key) && it.model == selected.model
        }
        val text = if (record.model == CardModel.KEYCARD4) {
            keycardIdentityBackup(record.key)
        } else {
            satochipIdentityBackup(record.model, record.key)
        }
        update { it.copy(page = HostPage.KEYCARD_BACKUP, cardRegistry = it.cardRegistry.copy(backupText = text)) }
    } catch (_: Exception) { showKeycardRegistry() }
}

internal fun SessionController.renameKeycardRecordImpl(newLabel: String) {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    val normalized = normalizeCardLabel(newLabel) ?: run {
        update { it.copy(cardRegistry = it.cardRegistry.copy(error = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。")) }
        return
    }
    authenticateRegistryWrite(
        title = "修改卡片名称",
        description = "验证设备锁屏凭据后更新已登记卡片名称。",
    ) { authResult ->
        if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.cardRegistry.selected?.keyHex != selected.keyHex) {
            return@authenticateRegistryWrite
        }
        if (authResult != DeviceAuthResult.AUTHENTICATED) {
            update { it.copy(cardRegistry = it.cardRegistry.copy(error = deviceAuthFailureMessage(authResult, "尚未修改卡片名称。"))) }
            return@authenticateRegistryWrite
        }
        try {
            val registry = requireNotNull(keycardRegistry)
            val updated = registry.rename(selected.key, selected.model, normalized)
            val records = registry.readAll()
            update { it.copy(cardRegistry = it.cardRegistry.copy(selected = updated, records = records, error = null)) }
        } catch (_: Exception) {
            update { it.copy(cardRegistry = it.cardRegistry.copy(error = "无法修改卡片名称，请检查设备存储后重试。")) }
        }
    }
}

internal fun SessionController.deleteKeycardRecordImpl() {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_DETAIL) return
    authenticateRegistryWrite(
        title = "删除已登记卡片",
        description = "验证设备锁屏凭据后删除本机卡片记录。",
    ) { authResult ->
        if (state.value.page != HostPage.KEYCARD_DETAIL || state.value.cardRegistry.selected?.keyHex != selected.keyHex) {
            return@authenticateRegistryWrite
        }
        if (authResult != DeviceAuthResult.AUTHENTICATED) {
            update { it.copy(cardRegistry = it.cardRegistry.copy(error = deviceAuthFailureMessage(authResult, "尚未删除本机记录。"))) }
            return@authenticateRegistryWrite
        }
        try {
            requireNotNull(keycardRegistry).delete(selected.key, selected.model)
            showKeycardRegistry()
        } catch (_: Exception) {
            update { it.copy(cardRegistry = it.cardRegistry.copy(error = "无法删除登记记录，请检查设备存储后重试。")) }
        }
    }
}

internal fun SessionController.showKeycardBackupScannerImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.KEYCARD_REGISTRY || state.value.cardRegistry.error != null ||
        !cameraPermissionGranted || !state.value.connectivity.offline) return
    cardBackupReturnToSign = false
    keycardScanReturnPage = HostPage.KEYCARD_REGISTRY
    update { it.copy(page = HostPage.KEYCARD_SCAN, scanError = null, scanRevision = it.scanRevision + 1) }
}

internal fun SessionController.beginCardBackupRecoveryImpl(text: String) {
    checkOwner()
    if (!available() || state.value.page != HostPage.HOME || wallet != null || !state.value.connectivity.offline) return
    val registry = keycardRegistry
    if (registry == null || runCatching { registry.readAll() }.isFailure) {
        showKeycardRegistry()
        return
    }
    val record = parseIdentityBackupRecord(text)
    if (record == null) {
        update { it.copy(error = HostError.INTERNAL) }
        return
    }
    keycardScanReturnPage = HostPage.HOME
    cardBackupReturnToSign = false
    val defaultLabel = nextDefaultCardLabel(record.model)
    update {
        it.copy(
            page = HostPage.KEYCARD_RECOVERY,
            cardRegistry = it.cardRegistry.copy(selected = record, recoveryLabel = defaultLabel, error = null),
            scanError = null,
            error = null,
        )
    }
}

internal fun SessionController.scanBackupFromProbeImpl() {
    checkOwner()
    val current = state.value
    if (!available() || current.page != HostPage.CARD_FIRST_TAP || current.cardSession.waitingForTap ||
        keycardVerifyOnly || current.cardSession.recovering ||
        !cameraPermissionGranted || !current.connectivity.offline) return
    clearCardIdentityFlow()
    nativeSessionStarted = false
    sessionNetwork = null
    cardBackupReturnToSign = true
    keycardScanReturnPage = HostPage.CARD_FIRST_TAP
    update {
        it.copy(
            page = HostPage.KEYCARD_SCAN, scanError = null, scanRevision = it.scanRevision + 1,
            cardSession = it.cardSession.copy(
                autoDetect = false, blankGuide = null, probeFailed = false,
                satochipIdentityStatus = null, keycardIdentityStatus = null, verifiedKey = null,
                matchedRecord = null, canAcceptRisk = false, message = null,
            ),
        )
    }
}

internal fun SessionController.confirmKeycardBackupSourceImpl(label: String? = null) {
    checkOwner()
    val selected = state.value.cardRegistry.selected ?: return
    if (!available() || state.value.page != HostPage.KEYCARD_RECOVERY) return
    val normalized = if (label == null) {
        normalizeCardLabel(state.value.cardRegistry.recoveryLabel)
    } else {
        normalizeCardLabel(label) ?: run {
            update { it.copy(cardRegistry = it.cardRegistry.copy(error = "卡片名称需为 1–${CARD_LABEL_MAX_LENGTH} 个有效字符。")) }
            return
        }
    }
    update { it.copy(cardRegistry = it.cardRegistry.copy(error = null)) }
    val resumeSigning = cardBackupReturnToSign
    if (selected.model == CardModel.KEYCARD4) {
        cardModel = CardModel.KEYCARD4
        cardVersionResolved = true
        startKeycardTap(selected.key, recovery = true, recoveryLabel = normalized)
        cardBackupReturnToSign = resumeSigning
    } else {
        cardModel = selected.model
        cardVersionResolved = true
        startSatochipTap(
            expectedModel = selected.model, expectedIdentity = selected.key,
            recovery = true, recoveryLabel = normalized,
        )
        cardBackupReturnToSign = resumeSigning
    }
}

internal fun SessionController.leaveKeycardRecoveryImpl() {
    checkOwner()
    if (!available() || state.value.page != HostPage.KEYCARD_RECOVERY) return
    if (cardBackupReturnToSign) {
        cardBackupReturnToSign = false
        beginCardSign()
    } else if (keycardScanReturnPage == HostPage.HOME) {
        update {
            it.copy(
                page = HostPage.HOME,
                cardRegistry = it.cardRegistry.copy(selected = null, recoveryLabel = "", error = null),
            )
        }
    } else {
        showKeycardRegistry()
    }
}

internal fun parseIdentityBackupRecord(text: String): CardIdentityRecord? {
    runCatching { return CardIdentityRecord(parseKeycardIdentityBackup(text), CardIdentityRecordSource.BACKUP, CardModel.KEYCARD4) }
    return runCatching {
        val parsed = parseSatochipIdentityBackup(text)
        CardIdentityRecord(parsed.identityPublicKey, CardIdentityRecordSource.BACKUP, parsed.model)
    }.getOrNull()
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
