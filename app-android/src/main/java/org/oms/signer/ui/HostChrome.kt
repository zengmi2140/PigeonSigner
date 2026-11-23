package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.cardErrorAction
import org.oms.signer.session.hostErrorMessage

@Composable
internal fun WalletProfileGate(state: WalletProfileStartupState, onAction: (WalletProfileAction) -> Unit) {
    var confirmRebuild by remember(state.stage) { mutableStateOf(false) }
    Page(spacing = 12.dp) {
        when (state.stage) {
            WalletProfileStage.Checking, WalletProfileStage.Working -> {
                Title(if (state.stage == WalletProfileStage.Checking) "正在检查钱包档案库" else "正在验证钱包档案库")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            WalletProfileStage.Locked -> {
                Title("解锁钱包工作台")
                Sub("使用系统锁屏凭据打开本机钱包档案。")
                Primary("解锁钱包档案") { onAction(WalletProfileAction.Unlock) }
                Ghost("跳过解锁，仅临时使用") { onAction(WalletProfileAction.Skip) }
            }
            WalletProfileStage.Failed -> {
                if (confirmRebuild) {
                    Title("清空并重建钱包档案库？")
                    Sub("此操作会删除本机保存的全部钱包档案。操作前需要再次通过系统认证。")
                    Primary("确认清空并重建") {
                        confirmRebuild = false
                        onAction(WalletProfileAction.Rebuild)
                    }
                    Ghost("返回") { confirmRebuild = false }
                } else {
                    Title("无法读取钱包档案库")
                    Sub("档案库可能已损坏，或系统密钥不可用。")
                    Primary("重试解锁") { onAction(WalletProfileAction.Unlock) }
                    Ghost("跳过解锁，仅临时使用") { onAction(WalletProfileAction.Skip) }
                    TextButton(onClick = { confirmRebuild = true }) { Text("清空并重建档案库") }
                }
            }
            WalletProfileStage.Temporary, WalletProfileStage.Disabled, WalletProfileStage.Open -> Unit
        }
        if (state.authenticationUnavailable) {
            Sub("系统认证暂不可用，请检查安全锁屏设置后重试。")
        }
    }
}

internal fun barTitle(state: HostState, @Suppress("UNUSED_PARAMETER") model: CardModel): String? = when (state.page) {
    HostPage.CAMERA_CHECK -> "检查相机"
    HostPage.CARD_IDENTIFY, HostPage.CARD_VERSION -> null
    HostPage.CARD_ACTIONS -> "卡片工具"
    HostPage.KEYCARD_REGISTRY -> "已登记卡片"
    HostPage.KEYCARD_DETAIL -> "卡片详情"
    HostPage.KEYCARD_BACKUP -> "迁移与备份"
    HostPage.KEYCARD_SCAN -> "扫描卡片备份"
    HostPage.KEYCARD_RECOVERY -> "恢复卡片记录"
    HostPage.KEYCARD_SETUP -> "写入卡片身份"
    HostPage.KEYCARD_CREDENTIALS -> "卡片 PIN／PUK"
    HostPage.CARD_PIN_MANAGE -> "修改 PIN / PUK 解锁"
    HostPage.IMPORT -> "导入助记词"
    HostPage.SEED_SCAN -> "扫描种子二维码"
    HostPage.WORDS -> "输入助记词"
    HostPage.PASSPHRASE_CHOICE -> "使用密码短语？"
    HostPage.PASSPHRASE -> "输入密码短语"
    HostPage.FINGERPRINT -> "核对钱包指纹"
    HostPage.CARD_FINGERPRINT -> if (state.cardSession.walletReference?.unknownIdentity == true) "核对钱包资料" else "核对钱包指纹"
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE ->
        if (state.page == HostPage.CARD_FIRST_TAP && !state.cardSession.pinAllowed) "识别卡片"
        else if (state.cardSession.waitingForTap || state.busy) "卡片授权" else "输入卡片 PIN"
    HostPage.PSBT_SCAN -> "扫描交易"
    HostPage.ADDRESS -> "钱包地址"
    HostPage.ADDRESS_SCAN -> "扫描地址二维码"
    HostPage.ADDRESS_RESULT -> "核验结果"
    HostPage.POLICY_SCAN -> "扫描多签配置"
    HostPage.POLICY_REVIEW -> "核对多签钱包"
    HostPage.ACCOUNT_QR -> if (state.wallet?.accountType in setOf(AccountType.P2WSH, AccountType.P2SH_MULTISIG, AccountType.P2SH_P2WSH)) "导出多签公钥" else "导出账户"
    HostPage.ACCOUNT -> if (state.wallet == null) "选择地址类型" else "账户设置"
    HostPage.WALLET -> "当前钱包"
    HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> "审核交易"
    HostPage.SIGNING -> "正在签名"
    HostPage.INTERRUPTED -> "签名已暂停"
    HostPage.SIGNED_QR -> if (state.transaction.unverifiedMultisigScan || state.transaction.review?.multisigThreshold != null) "本机签名已完成" else "已签交易"
    HostPage.REJECTED -> "交易未签名"
    HostPage.CARD_INIT -> state.cardInit?.let(::cardInitTitle)
    HostPage.CARD_RESET -> cardResetPageTitle(state.cardReset)
    else -> null
}

@Composable internal fun TopBar(
    title: String?,
    showBack: Boolean,
    connectivity: Connectivity,
    home: Boolean,
    showEnd: Boolean,
    endLabel: String,
    busy: Boolean,
    onBack: () -> Unit,
    onEnd: () -> Unit,
    onInfo: () -> Unit,
) {
    val offline = connectivity.offline
    Box(
        Modifier.fillMaxWidth().height(56.dp).background(PaperColor)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !busy, role = Role.Button, onClick = onBack)
                        .semantics { contentDescription = "返回" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(IconKind.BACK, DeepInk, size = 22.dp)
                }
            } else if (home) {
                Text(
                    "Pigeon Signer",
                    Modifier.padding(start = 12.dp),
                    fontSize = 17.sp,
                    fontFamily = FontFamily.Serif,
                    color = DeepInk,
                )
            } else {
                Spacer(Modifier.size(48.dp))
            }
            Spacer(Modifier.weight(1f))
            if (offline) {
                Row(
                    Modifier.height(48.dp).semantics(mergeDescendants = true) {
                        contentDescription = "离线与安全锁屏设置符合要求"
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(IconKind.AIRPLANE, OfflineGreen, size = 18.dp)
                    if (home) Text("离线", fontSize = 12.sp, color = OfflineGreen)
                }
            } else {
                Text(
                    if (connectivity.radiosOffline && !connectivity.deviceSecure) "未设锁屏" else "未断网",
                    fontSize = 12.sp,
                    color = AirmailRed,
                )
            }
            if (home) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !busy, role = Role.Button, onClick = onInfo)
                        .semantics { contentDescription = "应用设置" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(IconKind.SETTINGS, size = 20.dp)
                }
            }
            if (showEnd) {
                TextButton(
                    onClick = onEnd,
                    modifier = Modifier.height(48.dp).semantics { contentDescription = "结束会话" },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(endLabel, fontSize = 13.sp, color = Mid, maxLines = 1)
                }
            } else if (!home) {
                Spacer(Modifier.size(12.dp))
            }
        }
        if (title != null) {
            Box(
                Modifier.align(Alignment.Center).height(48.dp).fillMaxWidth().padding(horizontal = 96.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    title,
                    Modifier.fillMaxWidth(),
                    fontSize = 18.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DeepInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable internal fun NetworkSegment(label: String, active: Boolean, color: Color, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(34.dp).clip(RoundedCornerShape(16.dp))
            .background(if (active) color else Color.Transparent)
            .clickable(enabled = enabled && !active, role = Role.Tab, onClick = onClick)
            .semantics { selected = active }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (active) PaperWhite else Mid)
    }
}

@Composable internal fun OfflineGate(
    connectivity: Connectivity,
    openSystemSettings: () -> Unit,
    openSecuritySettings: () -> Unit,
) {
    Page(foot = {
        if (!connectivity.radiosOffline) {
            Primary("打开系统设置", onClick = openSystemSettings)
            if (!connectivity.deviceSecure) {
                Ghost("打开安全／锁屏设置", onClick = openSecuritySettings)
            }
        } else {
            Primary("打开安全／锁屏设置", onClick = openSecuritySettings)
        }
        Tiny("调整完成后，返回本应用将自动检测", center = true)
    }) {
        Title("开启离线与安全保护")
        Sub("为确保私钥与本机卡片登记库安全，使用前请先切断无线连接并设置系统安全锁屏。")
        RoundIllustration("✈")
        SubtleCard {
            CheckRow("飞行模式", connectivity.airplane, if (connectivity.airplane) "已开启" else "请开启飞行模式", IconKind.AIRPLANE)
            CheckRow("Wi-Fi", !connectivity.wifi, if (connectivity.wifi) "请关闭 Wi-Fi" else "已关闭", IconKind.WIFI)
            CheckRow("蓝牙", !connectivity.bluetooth, if (connectivity.bluetooth) "请关闭蓝牙" else "已关闭", IconKind.BLUETOOTH)
            CheckRow(
                "系统安全锁屏",
                connectivity.deviceSecure,
                if (connectivity.deviceSecure) "已设置（PIN / 图案 / 密码）" else "请设置系统安全锁屏（PIN / 图案 / 密码）",
                IconKind.LOCK,
            )
        }
    }
}

@Composable private fun CheckRow(name: String, pass: Boolean, status: String, icon: IconKind) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier.size(45.dp).clip(RoundedCornerShape(14.dp)).background(PaperWhite)
                    .border(1.dp, Line, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, color = Color(0xff2a5a9c), size = 24.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Text(status, fontSize = 12.sp, color = if (pass) OfflineGreen else AirmailRed)
            }
            StatusBadge(
                if (pass) "✓ 已就绪" else "待调整",
                color = if (pass) OfflineGreen else SignetOchre,
                backgroundColor = if (pass) OfflineBg else SignetBg,
            )
        }
    }
}

internal fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) "飞行模式已关闭" else null,
    if (connectivity.wifi) "Wi-Fi 已开启" else null,
    if (connectivity.bluetooth) "蓝牙已开启" else null,
    if (!connectivity.deviceSecure) "未设置系统安全锁屏" else null,
).joinToString("、")

@Composable internal fun EndedPage(state: HostState) {
    Page {
        if (state.error == HostError.INTERNAL) {
            Title("会话已结束")
            Sub("内部网络状态不一致。会话正在清理。")
        } else if (state.externalConnection) {
            BigMark(Mark.ALERT)
            Title(if (state.connectivity.radiosOffline && !state.connectivity.deviceSecure) "安全锁屏已移除" else "检测到外部连接")
            Sub("${connectionSummary(state.connectivity).ifEmpty { "设备安全条件已失守" }}。正在结束本次会话。")
        } else {
            Title(if (state.timedOut) "会话已到期" else "正在结束会话")
            Sub("正在释放当前会话。重新使用时请再次导入种子或贴卡。")
        }
    }
}

@Composable internal fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    if (state.seedOnDemandSigning && error == HostError.WALLET_ACCOUNT_MISMATCH) {
        Page(foot = {
            Primary("重新输入密码短语", enabled = !state.busy, onClick = session::retrySeedProfilePassphrase)
            Ghost("重新输入助记词", enabled = !state.busy, onClick = session::reenterSeedProfileWords)
            Quiet("返回交易审核", enabled = !state.busy, onClick = session::cancelSeedProfileSigning)
        }) {
            BigMark(Mark.ALERT)
            Title("账户不一致")
            Sub(hostErrorMessage(error, session.selectedCardModel))
        }
        return
    }
    val cardAction = cardErrorAction(error)
    Page(foot = {
        if (state.savedProfile && error == HostError.CARD_WALLET_MISMATCH) {
            Primary("返回重试", enabled = !state.busy) { session.endSession() }
        } else if (cardAction == null) {
            Primary("返回重试", enabled = !state.busy, onClick = session::dismissError)
            Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet("结束并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title("无法继续")
        Sub(hostErrorMessage(error, session.selectedCardModel))
    }
}
