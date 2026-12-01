package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.platform.LocalDensity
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
import org.oms.signer.session.hostErrorTechnicalCode
import org.oms.signer.session.hostErrorTitle

@Composable
internal fun WalletProfileGate(state: WalletProfileStartupState, onAction: (WalletProfileAction) -> Unit) {
    var confirmRebuild by remember(state.stage) { mutableStateOf(false) }
    Page(spacing = 12.dp) {
        when (state.stage) {
            WalletProfileStage.Checking, WalletProfileStage.Working -> {
                Title(if (state.stage == WalletProfileStage.Checking) "正在检查本机钱包" else "正在验证本机钱包")
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = DeepInk, trackColor = Soft)
            }
            WalletProfileStage.Locked -> {
                Text("解锁 Pigeon Signer", style = AppText.H1.copy(fontFamily = FontFamily.Serif), color = DeepInk)
                Sub("请验证手机指纹或锁屏密码以访问钱包和卡片记录。")
                Primary("验证指纹或锁屏") { onAction(WalletProfileAction.Unlock) }
            }
            WalletProfileStage.Failed -> {
                if (confirmRebuild) {
                    Title("清空本机钱包列表并重新开始？")
                    Sub("此操作会删除本机保存的全部钱包。")
                    DangerPrimary("确认清空并重新开始") {
                        confirmRebuild = false
                        onAction(WalletProfileAction.Rebuild)
                    }
                    Quiet("返回") { confirmRebuild = false }
                } else {
                    Title("无法读取本机钱包")
                    Sub("本机钱包存储可能已损坏，或系统密钥不可用。")
                    Primary("重试解锁") { onAction(WalletProfileAction.Unlock) }
                    DangerGhost("清空本机钱包列表并重新开始") { confirmRebuild = true }
                }
            }
            WalletProfileStage.Open -> Unit
        }
        if (state.authenticationUnavailable) {
            Sub("系统认证暂不可用，请检查安全锁屏设置后重试。")
        }
    }
}

internal data class WorkbenchChrome(
    val title: String? = null,
    val showBack: Boolean = false,
    val onBack: (() -> Unit)? = null,
    val walletHome: Boolean = false,
    val viewToggle: HomeViewToggle? = null,
)

internal data class HomeViewToggle(val showList: Boolean, val onClick: () -> Unit)

internal fun barTitle(state: HostState, @Suppress("UNUSED_PARAMETER") model: CardModel): String? = when (state.page) {
    HostPage.CARD_IDENTIFY -> "识别卡片"
    HostPage.CARD_FAMILY -> "选择硬件签名卡"
    HostPage.CARD_VERSION -> "选择卡片型号"
    HostPage.CARD_ACTIONS -> "卡片工具"
    HostPage.KEYCARD_REGISTRY -> "我的卡片"
    HostPage.KEYCARD_DETAIL -> "卡片详情"
    HostPage.KEYCARD_SETUP -> "写入卡片身份"
    HostPage.KEYCARD_CREDENTIALS -> "卡片 PIN／PUK"
    HostPage.CARD_PIN_MANAGE -> "修改 PIN / PUK 解锁"
    HostPage.CARD_FINGERPRINT -> if (state.cardSession.walletReference?.unknownIdentity == true) "核对钱包资料" else "核对钱包指纹"
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE ->
        if (state.page == HostPage.CARD_FIRST_TAP && !state.cardSession.pinAllowed) {
            if (state.cardSession.verifyOnly) "核验卡片" else "识别卡片"
        } else if (state.cardSession.wrongCardRetry) "卡片不匹配"
        else if (state.cardSession.waitingForTap || state.busy) "卡片授权" else "输入卡片 PIN"
    HostPage.PSBT_SCAN -> "扫描交易"
    HostPage.ADDRESS -> "收款地址"
    HostPage.ADDRESS_SCAN -> "扫描地址二维码"
    HostPage.ADDRESS_RESULT -> "核验结果"
    HostPage.POLICY_SCAN -> "扫描多签配置"
    HostPage.POLICY_REVIEW -> "核对多签钱包"
    HostPage.ACCOUNT_QR -> if (state.wallet?.accountType in setOf(AccountType.P2WSH, AccountType.P2SH_MULTISIG, AccountType.P2SH_P2WSH)) "导出多签公钥" else "导出账户"
    HostPage.ACCOUNT -> if (state.wallet == null) "选择地址类型" else "账户设置"
    HostPage.WALLET -> if (state.enrollingWallet) "确认添加钱包" else "临时钱包"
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
    viewToggle: HomeViewToggle? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).background(PaperColor).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Reserve matching sides on legacy pages so the title stays centered and never covers the exit.
        val trailingWidth = if (showEnd) 24.dp + 12.dp + (13 * endLabel.length).dp * fontScale
        else if (connectivity.offline) 32.dp else 12.dp + 39.dp * fontScale
        val exitMaxWidth = maxWidth * 0.45f
        val titleInset = maxOf(48.dp, trailingWidth).coerceAtMost(maxWidth * 0.43f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                ChromeButton(IconKind.BACK, "返回", !busy, onBack)
            } else if (home) {
                Text(
                    "我的钱包", Modifier.weight(1f).padding(start = 12.dp),
                    style = AppText.H1, color = DeepInk, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (!home) Spacer(Modifier.weight(1f))
            if (connectivity.offline) {
                if (home) {
                    StatusBadge("离线", color = OfflineGreen, backgroundColor = OfflineBg, borderColor = SuccessBorder,
                        icon = IconKind.AIRPLANE,
                        modifier = Modifier.semantics { contentDescription = "离线设置符合要求" })
                } else {
                    Box(Modifier.size(24.dp).semantics { contentDescription = "离线设置符合要求" },
                        contentAlignment = Alignment.Center) {
                        Icon(IconKind.AIRPLANE, OfflineGreen, size = 17.dp)
                    }
                }
            } else {
                Text("未断网", style = AppText.Caption, color = DangerFg, maxLines = 1)
            }
            if (home) {
                viewToggle?.let {
                    ChromeButton(if (it.showList) IconKind.LIST else IconKind.DECK,
                        if (it.showList) "列表视图" else "卡片视图", !busy, it.onClick)
                }
                ChromeButton(IconKind.SETTINGS, "应用设置", !busy, onInfo)
            }
            if (showEnd) {
                TextButton(
                    onClick = onEnd,
                    modifier = Modifier.heightIn(min = 48.dp).widthIn(max = exitMaxWidth)
                        .semantics { contentDescription = "退出本次使用" },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(endLabel, style = AppText.Quiet, color = TextSecondary, textAlign = TextAlign.Center)
                }
            }
        }
        if (title != null && !home) {
            Text(
                title, Modifier.fillMaxWidth().padding(horizontal = titleInset, vertical = 4.dp),
                style = AppText.H1, color = DeepInk, maxLines = 2,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable private fun ChromeButton(icon: IconKind, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(AppShape.Pill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(34.dp).background(PaperWhite, AppShape.Pill).border(1.dp, Hair, AppShape.Pill),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (enabled) DeepInk else DisabledText, size = 19.dp)
        }
    }
}

@Composable internal fun NetworkSegment(label: String, active: Boolean, color: Color, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(34.dp).clip(AppShape.Pill)
            .background(if (active) color else Color.Transparent)
            .clickable(enabled = enabled && !active, role = Role.Tab, onClick = onClick)
            .semantics { selected = active }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold), color = if (active) PaperWhite else TextSecondary)
    }
}

@Composable internal fun OfflineGate(
    connectivity: Connectivity,
    openSystemSettings: () -> Unit,
    @Suppress("UNUSED_PARAMETER") openSecuritySettings: () -> Unit = {},
) {
    Page(foot = {
        Primary("打开系统设置", onClick = openSystemSettings)
        Tiny("调整完成后，返回本应用将自动检测", center = true)
    }) {
        Title("离线环境检查")
        Sub("签名时手机必须保持断网，防止密钥或交易信息被远程窃取。")
        RoundIllustration("✈")
        SubtleCard {
            CheckRow("飞行模式", connectivity.airplane, if (connectivity.airplane) "已开启" else "请开启", IconKind.AIRPLANE)
            CheckRow("Wi-Fi", !connectivity.wifi, if (connectivity.wifi) "请关闭" else "已关闭", IconKind.WIFI)
            CheckRow("蓝牙", !connectivity.bluetooth, if (connectivity.bluetooth) "请关闭" else "已关闭", IconKind.BLUETOOTH)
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
                Modifier.size(45.dp).clip(AppShape.Inset).background(PaperWhite)
                    .border(1.dp, Line, AppShape.Inset),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, color = Color(0xff2a5a9c), size = 24.dp)
            }
            Text(name, style = AppText.BodyStrong, color = DeepInk, modifier = Modifier.weight(1f))
            CardStatusValue(status, if (pass) null else HintKind.WARNING)
        }
    }
}

internal fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) "飞行模式已关闭" else null,
    if (connectivity.wifi) "Wi-Fi 已开启" else null,
    if (connectivity.bluetooth) "蓝牙已开启" else null,
).joinToString("、")

@Composable internal fun EndedPage(state: HostState) {
    Page(centerBody = state.externalConnection) {
        if (state.error == HostError.INTERNAL) {
            Title("本次使用已结束")
            Sub("状态已重置，正在清理本次使用的数据。")
        } else if (state.externalConnection) {
            BigMark(Mark.ALERT)
            Title("检测到外部连接", center = true)
            Sub("${connectionSummary(state.connectivity).ifEmpty { "离线环境条件已变化" }}。正在清空本次数据并退出。", center = true)
        } else {
            Title(if (state.timedOut) "已超时退出" else "正在退出")
            Sub("正在清理本次使用的数据，重新使用时可重新打开钱包或贴卡。")
        }
    }
}

@Composable internal fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    val cardAction = cardErrorAction(error)
    val techCode = hostErrorTechnicalCode(error)
    Page(centerBody = true, foot = {
        if (state.savedProfile && error == HostError.CARD_WALLET_MISMATCH) {
            Primary("返回重试", enabled = !state.busy) { session.endSession() }
        } else if (cardAction == null) {
            Primary("返回重试", enabled = !state.busy, onClick = session::dismissError)
            Quiet("退出并返回", enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet("退出并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet("退出并返回", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title(hostErrorTitle(error), center = true)
        Sub(hostErrorMessage(error, session.selectedCardModel), center = true)
        if (techCode != null) {
            Disclosure("查看技术标识", listOf("错误标识：$techCode"), dropdown = true)
        }
    }
}
