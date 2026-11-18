package org.oms.signer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.qr.QrPlayer
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRecordSource
import org.oms.signer.session.SessionController

@Composable internal fun KeycardRegistryScreen(state: HostState, session: SessionController, nfc: NfcAvailability) {
    Page {
        Title("已保存的常用卡")
        Sub("这里保存着本机记住的卡片识别码（受系统硬件密钥保护）。你可以导出备份，方便在另一台离线手机上恢复识别。")
        if (state.keycardRegistryError != null) {
            HintCard(state.keycardRegistryError)
            if (state.keycardResetConfirmation) {
                HintCard("重建会删除这台手机的全部卡片身份记录，不会修改卡片。请先确认每张卡都有独立可信备份。")
                Primary("确认清除全部记录并重建", onClick = session::confirmKeycardRegistryReset)
                Ghost("取消重建", onClick = session::cancelKeycardRegistryReset)
            } else {
                Primary("重试读取", onClick = session::showKeycardRegistry)
                if (state.keycardRegistryDamaged) Ghost("重建登记库", onClick = session::requestKeycardRegistryReset)
            }
        } else {
            if (state.keycardRecords.isEmpty()) Sub("这台手机还没有登记记录。可以从独立备份恢复。")
            state.keycardRecords.forEach { record ->
                val source = record.sourceListLabel()
                val summary = if (record.model == CardModel.KEYCARD4) {
                    "$source · 查看完整公钥"
                } else {
                    "${record.model.displayLabel()} · $source"
                }
                ModeCard("卡片 ${record.fingerprint}", summary, enabled = !state.busy, appIcon = IconKind.SIGN) {
                    session.showKeycardDetail(record.key, record.model)
                }
            }
            Primary("从备份恢复", onClick = session::showKeycardBackupScanner)
            Ghost("核验其他卡", enabled = nfc == NfcAvailability.ENABLED, onClick = session::beginKeycardVerify)
        }
    }
}

@Composable private fun IdentityDetails(record: KeycardRecord) {
    Tiny("卡片型号：${record.model.displayLabel()}")
    Tiny("卡片识别码 ${record.fingerprint}，仅用于辨认实体卡")
    Tiny("完整卡片识别公钥", mono = false)
    Tiny(record.keyHex.chunked(22).joinToString("\n"), mono = true)
}

@Composable internal fun KeycardDetailScreen(state: HostState, session: SessionController) {
    val record = state.keycardSelected ?: return
    var deleting by remember(record.keyHex) { mutableStateOf(false) }
    Page {
        Title("卡片识别码")
        Sub("保存来源：${record.sourceLabel()}。卡片识别码与钱包主指纹是不同的信息。")
        IdentityDetails(record)
        when {
            record.model == CardModel.KEYCARD4 && record.source == KeycardRecordSource.NFC_SETUP ->
                Tiny("由本机经 NFC 明文写入自签身份，不含官方 CA 认证；证书签发类别在每次贴卡核验时实时判定。")
            record.source == KeycardRecordSource.BACKUP ->
                Tiny("仅保存独立备份中的公开身份公钥；卡片所持证书的签发类别在每次贴卡核验时实时判定。")
        }
        state.keycardRegistryError?.let { HintCard(it) }
        if (deleting) {
            HintCard("删除只影响这台手机，不会修改卡片。请确认已另行保存身份备份。")
            Primary("确认删除本机记录", onClick = session::deleteKeycardRecord)
            Ghost("取消删除") { deleting = false }
        } else {
            Tiny("日常使用请回到上一级，点击「签名交易」先贴卡核验身份。")
            Tiny("设置 PIN、创建或导入钱包请走「卡片管理 → 初始化卡片」；这里只管理本机绑定记录。")
            Ghost("导出身份备份", onClick = session::showKeycardBackup)
            Ghost("删除本机记录") { deleting = true }
        }
    }
}

internal fun KeycardRecord.sourceLabel(): String = when (source) {
    KeycardRecordSource.BACKUP -> "独立可信备份"
    KeycardRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 明文写入" else "本机 NFC 初始化"
    KeycardRecordSource.FIRST_USE_CONFIRMED -> "首次核对确认"
}

internal fun KeycardRecord.sourceListLabel(): String = when (source) {
    KeycardRecordSource.BACKUP -> "来自独立备份"
    KeycardRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 明文写入" else "本机 NFC 初始化"
    KeycardRecordSource.FIRST_USE_CONFIRMED -> "首次核对确认"
}

private fun CardModel.displayLabel() = when (this) {
    CardModel.SATOCHIP_V0_12 -> "Satochip v0.12"
    CardModel.SATOCHIP_V0_16 -> "Satochip v0.16"
    CardModel.KEYCARD4 -> "Keycard 4.0"
}

@Composable internal fun KeycardBackupScreen(state: HostState) {
    val text = state.keycardBackupText ?: return
    var failed by remember(text) { mutableStateOf(false) }
    Page {
        Title("备份卡片身份")
        Sub("这是公开身份，不含钱包或 PIN。请通过独立可信渠道保存；检错码不能证明来源可信。")
        if (failed) HintCard("无法生成二维码，请返回重试。") else QrPlayer("", null, text, 0, false,
            onFrame = {}, onFailure = { failed = true }, description = "卡片身份备份二维码")
    }
}

@Composable internal fun KeycardRecoveryScreen(state: HostState, session: SessionController, nfc: NfcAvailability) {
    val record = state.keycardSelected ?: return
    Page {
        Title("确认身份备份")
        Sub("二维码的检错码不能证明来源。只有你确认备份来自独立可信渠道，才能继续。")
        IdentityDetails(record)
        HintCard("接下来请贴同一张卡。新握手与完整公钥匹配后才保存，不会发送 PIN。")
        Primary("确认来源可信并贴卡", enabled = nfc == NfcAvailability.ENABLED,
            onClick = session::confirmKeycardBackupSource)
    }
}
