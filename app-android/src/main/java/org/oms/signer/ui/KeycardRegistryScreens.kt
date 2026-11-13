package org.oms.signer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.oms.signer.card.NfcAvailability
import org.oms.signer.qr.QrPlayer
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRecordSource
import org.oms.signer.session.SessionController

@Composable internal fun KeycardRegistryScreen(state: HostState, session: SessionController) {
    Page {
        Title("已登记的 Keycard")
        Sub("身份记录只保存在这台手机。备份可用于在另一台离线手机上恢复。")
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
                val source = if (record.source == KeycardRecordSource.BACKUP) "来自独立备份" else "本机 NFC 初始化"
                ModeCard("卡片 ${record.fingerprint}", "$source · 查看完整公钥", enabled = !state.busy, appIcon = IconKind.SIGN) {
                    session.showKeycardDetail(record.key)
                }
            }
            Primary("从备份恢复", onClick = session::showKeycardBackupScanner)
        }
    }
}

@Composable private fun IdentityDetails(record: KeycardRecord) {
    Tiny("卡片标识 ${record.fingerprint}，仅用于辨认")
    Tiny("完整身份公钥", mono = false)
    Tiny(record.keyHex.chunked(22).joinToString("\n"), mono = true)
}

@Composable internal fun KeycardDetailScreen(state: HostState, session: SessionController, nfc: NfcAvailability, words: List<String>) {
    val record = state.keycardSelected ?: return
    var deleting by remember(record.keyHex) { mutableStateOf(false) }
    Page {
        Title("卡片身份")
        Sub("登记来源：${record.source.label()}。身份公钥与钱包指纹是不同的信息。")
        IdentityDetails(record)
        state.keycardRegistryError?.let { HintCard(it) }
        if (deleting) {
            HintCard("删除只影响这台手机，不会修改卡片。请确认已另行保存身份备份。")
            Primary("确认删除本机记录", onClick = session::deleteKeycardRecord)
            Ghost("取消删除") { deleting = false }
        } else {
            Primary("使用这张卡", enabled = nfc == NfcAvailability.ENABLED, onClick = session::useRegisteredKeycard)
            Ghost("生成或导入钱包", enabled = nfc == NfcAvailability.ENABLED, onClick = { session.beginKeycardWallet(words) })
            Ghost("设置 PIN／PUK", enabled = nfc == NfcAvailability.ENABLED, onClick = session::beginKeycardCredentials)
            Ghost("导出身份备份", onClick = session::showKeycardBackup)
            Ghost("删除本机记录") { deleting = true }
        }
    }
}

private fun KeycardRecordSource.label() = when (this) {
    KeycardRecordSource.BACKUP -> "独立可信备份"
    KeycardRecordSource.NFC_SETUP -> "本机 NFC 初始化"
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
