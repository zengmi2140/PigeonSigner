package org.oms.signer.ui

import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.CARD_LABEL_MAX_LENGTH
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.HostState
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
    PaperTextField(
        value = value,
        onValueChange = { candidate ->
            val sanitized = candidate.replace("\n", "").replace("\r", "")
            if (sanitized.codePointCount(0, sanitized.length) <= CARD_LABEL_MAX_LENGTH) {
                onValueChange(sanitized)
            }
        },
        label = label,
        maxLength = CARD_LABEL_MAX_LENGTH,
        placeholder = placeholder,
        enabled = enabled,
    )
    Tiny("公开名称（1–${CARD_LABEL_MAX_LENGTH} 字符），仅用于区分实体卡，不含密钥信息。")
}

@Composable internal fun CardRegistryScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    openNfcSettings: () -> Unit = {},
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    var rebuilding by remember { mutableStateOf(false) }
    Page {
        Sub("这里保存着本机记住的硬件卡片记录。")
        if (state.cardRegistry.error != null) {
            HintCard(state.cardRegistry.error, kind = HintKind.DANGER)
            if (rebuilding) {
                HintCard("重建会清除手机上的卡片登记。之后可重新核对并登记实体卡。", kind = HintKind.WARNING)
                DangerPrimary("确认重建", enabled = !state.busy) {
                    rebuilding = false
                    session.rebuildCardRegistry()
                }
                Ghost("取消重建") { rebuilding = false }
            } else {
                Primary("重试读取", onClick = session::showKeycardRegistry)
                DangerGhost("重建卡片清单") { rebuilding = true }
            }
        } else {
            if (state.cardRegistry.records.isEmpty()) Sub("这台手机还没有记住任何硬件卡片。在初始化新卡或添加钱包时会自动记录。")
            state.cardRegistry.records.forEach { record ->
                HardwareCardFace(
                    record,
                    modifier = Modifier.clickable(enabled = !state.busy, role = Role.Button) {
                        session.showKeycardDetail(record.key, record.model)
                    },
                    subtitle = "${cardSessionLabel(record.model)} · ${record.sourceListLabel()}",
                )
            }
            Ghost("贴卡检查是否已记住", enabled = !state.busy) {
                if (nfc != NfcAvailability.ENABLED) nfcGuide = nfc else session.beginKeycardVerify()
            }
        }
    }
    nfcGuide?.let { availability ->
        NfcGuideSheet(availability, openNfcSettings) { nfcGuide = null }
    }
}

@Composable private fun CardPublicKeyDetails(record: CardIdentityRecord) {
    SubtleCard {
        KeyValue("卡片型号", cardSessionLabel(record.model), mono = false)
        KeyValue("保存来源", record.sourceLabel(), mono = false)
    }
    Disclosure(
        "查看卡片身份信息",
        listOf(
            "卡片身份信息（仅用于核对实体卡身份，不同于 8 位钱包指纹）：",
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
        HardwareCardFace(record)
        Sub("${cardSessionLabel(record.model)} · 保存来源：${record.sourceLabel()}。卡片身份与 8 位钱包指纹是不同的信息。")
        CardPublicKeyDetails(record)
        when {
            record.model == CardModel.KEYCARD4 && record.source == CardIdentityRecordSource.NFC_SETUP ->
                Tiny("由本机经 NFC 明文写入自签身份，不含官方 CA 认证；证书签发类别在每次贴卡核验时实时判定。")
            record.source == CardIdentityRecordSource.BACKUP ->
                Tiny("仅保存独立备份中的公开身份公钥；卡片所持证书的签发类别在每次贴卡核验时实时判定。")
        }
        state.cardRegistry.error?.let { HintCard(it, kind = HintKind.DANGER) }
        if (renaming) {
            CardLabelField(
                value = draftLabel,
                onValueChange = { draftLabel = it },
                enabled = !state.busy,
                label = "修改卡片名称",
                placeholder = record.displayName,
            )
            Primary("保存", enabled = !state.busy && normalizeCardLabel(draftLabel) != null) {
                session.renameKeycardRecord(draftLabel)
                renaming = false
            }
            Ghost("取消修改") {
                draftLabel = record.displayName
                renaming = false
            }
        } else if (deleting) {
            HintCard("移除只影响这台手机，不会修改卡片。", kind = HintKind.WARNING)
            DangerPrimary("从本机移除", onClick = session::deleteKeycardRecord)
            Ghost("取消移除") { deleting = false }
        } else {
            Ghost("修改卡片名称") {
                draftLabel = record.displayName
                renaming = true
            }
            DangerGhost("从本机移除") { deleting = true }
            Tiny("设置 PIN、创建或导入钱包请走「卡片工具 → 初始化新卡」。")
        }
    }
}

internal fun CardIdentityRecord.sourceLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "历史导入记录"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 写入" else "本机初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对保存"
}

internal fun CardIdentityRecord.sourceListLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "历史导入"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机写入" else "本机初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对保存"
}
