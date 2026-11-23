package org.oms.signer.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.qr.QrPlayer
import org.oms.signer.session.CARD_LABEL_MAX_LENGTH
import org.oms.signer.session.HostState
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.normalizeCardLabel

/** Public non-secret card label input (1-24 characters). */
@Composable internal fun CardLabelField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean = true,
    label: String = "卡片名称",
    placeholder: String = "例如：Satochip #1",
) {
    OutlinedTextField(
        value = value,
        onValueChange = { candidate ->
            val sanitized = candidate.replace("\n", "").replace("\r", "")
            if (sanitized.codePointCount(0, sanitized.length) <= CARD_LABEL_MAX_LENGTH) {
                onValueChange(sanitized)
            }
        },
        enabled = enabled,
        singleLine = true,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        supportingText = { Text("公开名称（1–${CARD_LABEL_MAX_LENGTH} 字符），仅用于区分实体卡，不含密钥信息。") },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable internal fun CardRegistryScreen(state: HostState, session: SessionController, nfc: NfcAvailability) {
    Page {
        Title("已登记卡片")
        Sub("这里保存着本机登记的硬件卡片记录（受系统硬件密钥保护）。新增、恢复、重命名或删除前须通过设备锁屏凭据认证。")
        if (state.cardRegistry.error != null) {
            HintCard(state.cardRegistry.error)
            if (state.cardRegistry.resetConfirmation) {
                HintCard("重建会删除这台手机的全部卡片身份记录，不会修改卡片。请先确认每张卡都有独立可信备份。")
                Primary("确认清除全部记录并重建", onClick = session::confirmKeycardRegistryReset)
                Ghost("取消重建", onClick = session::cancelKeycardRegistryReset)
            } else {
                Primary("重试读取", onClick = session::showKeycardRegistry)
                if (state.cardRegistry.damaged) Ghost("重建登记库", onClick = session::requestKeycardRegistryReset)
            }
        } else {
            if (state.cardRegistry.records.isEmpty()) Sub("这台手机还没有登记记录。可以从独立备份恢复。")
            state.cardRegistry.records.forEach { record ->
                val summary = "${cardSessionLabel(record.model)} · ${record.sourceListLabel()}"
                ModeCard(record.displayName, summary, enabled = !state.busy, appIcon = IconKind.CARD) {
                    session.showKeycardDetail(record.key, record.model)
                }
            }
            Primary("从备份恢复", onClick = session::showKeycardBackupScanner)
            Ghost("核验其他卡", enabled = nfc == NfcAvailability.ENABLED, onClick = session::beginKeycardVerify)
        }
    }
}

@Composable private fun CardPublicKeyDetails(record: CardIdentityRecord) {
    SubtleCard {
        KeyValue("卡片型号", cardSessionLabel(record.model), mono = false)
        KeyValue("保存来源", record.sourceLabel(), mono = false)
    }
    Disclosure(
        "查看卡片公钥",
        listOf(
            "完整公开身份公钥（仅用于核对实体卡身份，不同于 8 位钱包指纹）：",
            record.keyHex.chunked(22).joinToString("\n"),
        ),
        dropdown = true,
    )
}

@Composable internal fun CardRegistryDetailScreen(state: HostState, session: SessionController) {
    val record = state.cardRegistry.selected ?: return
    var deleting by remember(record.keyHex) { mutableStateOf(false) }
    var renaming by remember(record.keyHex) { mutableStateOf(false) }
    var draftLabel by remember(record.keyHex, record.label) { mutableStateOf(record.displayName) }
    Page {
        Title(record.displayName)
        Sub("${cardSessionLabel(record.model)} · 保存来源：${record.sourceLabel()}。卡片身份与 8 位钱包指纹是不同的信息。")
        CardPublicKeyDetails(record)
        when {
            record.model == CardModel.KEYCARD4 && record.source == CardIdentityRecordSource.NFC_SETUP ->
                Tiny("由本机经 NFC 明文写入自签身份，不含官方 CA 认证；证书签发类别在每次贴卡核验时实时判定。")
            record.source == CardIdentityRecordSource.BACKUP ->
                Tiny("仅保存独立备份中的公开身份公钥；卡片所持证书的签发类别在每次贴卡核验时实时判定。")
        }
        state.cardRegistry.error?.let { HintCard(it) }
        if (renaming) {
            CardLabelField(
                value = draftLabel,
                onValueChange = { draftLabel = it },
                enabled = !state.busy,
                label = "修改卡片名称",
                placeholder = record.displayName,
            )
            Primary("验证设备锁屏并保存名称", enabled = !state.busy && normalizeCardLabel(draftLabel) != null) {
                session.renameKeycardRecord(draftLabel)
                renaming = false
            }
            Ghost("取消修改") {
                draftLabel = record.displayName
                renaming = false
            }
        } else if (deleting) {
            HintCard("删除只影响这台手机，不会修改卡片。确认前须验证设备锁屏凭据；请确认已另行保存身份备份。")
            Primary("验证设备锁屏并删除记录", onClick = session::deleteKeycardRecord)
            Ghost("取消删除") { deleting = false }
        } else {
            Label("卡片名称与迁移备份")
            Ghost("修改卡片名称") {
                draftLabel = record.displayName
                renaming = true
            }
            Ghost("迁移与备份（导出二维码）", onClick = session::showKeycardBackup)
            Ghost("删除本机记录") { deleting = true }
            Tiny("回到首页可将这张卡添加为常用钱包，或选择「临时使用」。")
            Tiny("设置 PIN、创建或导入钱包请走「卡片工具 → 初始化新卡」；这里只管理本机已登记卡片。")
        }
    }
}

internal fun CardIdentityRecord.sourceLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "独立可信备份"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 明文写入" else "本机 NFC 初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对确认"
}

internal fun CardIdentityRecord.sourceListLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "来自独立备份"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 明文写入" else "本机 NFC 初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对确认"
}

@Composable internal fun CardRegistryBackupScreen(state: HostState) {
    val text = state.cardRegistry.backupText ?: return
    var failed by remember(text) { mutableStateOf(false) }
    Page {
        Title("迁移与备份")
        Sub("这是公开身份备份码（PIGEON-SC1 / PIGEON-KC1），不含钱包或 PIN。请通过独立可信渠道保存；检错码不能证明来源可信。")
        if (failed) HintCard("无法生成二维码，请返回重试。") else QrPlayer("", null, text, 0, false,
            onFrame = {}, onFailure = { failed = true }, description = "卡片身份备份二维码")
    }
}

@Composable internal fun CardRegistryRecoveryScreen(state: HostState, session: SessionController, nfc: NfcAvailability) {
    val record = state.cardRegistry.selected ?: return
    var label by remember(record.keyHex, state.cardRegistry.recoveryLabel) {
        mutableStateOf(state.cardRegistry.recoveryLabel.ifBlank { session.nextDefaultCardLabel(record.model) })
    }
    Page {
        Title("恢复已登记卡片")
        Sub("二维码的检错码不能证明来源。只有你确认备份来自独立可信渠道，才能继续。")
        CardLabelField(
            value = label,
            onValueChange = { label = it },
            enabled = !state.busy,
            placeholder = session.nextDefaultCardLabel(record.model),
        )
        CardPublicKeyDetails(record)
        state.cardRegistry.error?.let { HintCard(it) }
        HintCard("接下来请贴同一张卡。新握手与卡片公钥匹配后，验证设备锁屏凭据才保存记录，不会发送卡 PIN。")
        Primary(
            "确认来源可信并贴卡",
            enabled = nfc == NfcAvailability.ENABLED && !state.busy && normalizeCardLabel(label) != null,
        ) {
            session.confirmKeycardBackupSource(label)
        }
    }
}
