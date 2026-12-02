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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.CardFamilyContext
import org.oms.signer.session.CardPinManageStage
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
import org.oms.signer.session.hostErrorTitle

@Composable
internal fun WalletProfileGate(state: WalletProfileStartupState, onAction: (WalletProfileAction) -> Unit) {
    var confirmRebuild by remember(state.stage) { mutableStateOf(false) }
    val busy = state.stage == WalletProfileStage.Checking || state.stage == WalletProfileStage.Working
    Page(spacing = 12.dp, centerBody = !busy) {
        when (state.stage) {
            WalletProfileStage.Checking, WalletProfileStage.Working -> {
                Title(if (state.stage == WalletProfileStage.Checking) "正在检查本机钱包" else "正在验证本机钱包")
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = DeepInk, trackColor = Soft)
            }
            WalletProfileStage.Locked -> {
                CenteredBadge(IconKind.LOCK, HintKind.INFO)
                Title("解锁 Pigeon Signer", center = true)
                Sub("验证手机锁屏后，即可查看钱包和卡片记录。", center = true)
                Primary("验证手机锁屏") { onAction(WalletProfileAction.Unlock) }
            }
            WalletProfileStage.Failed -> {
                if (confirmRebuild) {
                    CenteredBadge(IconKind.WARNING, HintKind.DANGER)
                    Title("清空本机钱包列表并重新开始？", center = true)
                    Sub("此操作会删除本机保存的全部钱包记录，硬件卡内的钱包不受影响。", center = true)
                    DangerPrimary("清空并重新开始") {
                        confirmRebuild = false
                        onAction(WalletProfileAction.Rebuild)
                    }
                    Quiet("返回") { confirmRebuild = false }
                } else {
                    CenteredBadge(IconKind.WARNING, HintKind.WARNING)
                    Title("无法读取本机钱包", center = true)
                    Sub("本机加密存储可能已损坏，或系统密钥不可用。", center = true)
                    Primary("重试解锁") { onAction(WalletProfileAction.Unlock) }
                    DangerGhost("清空本机钱包列表") { confirmRebuild = true }
                }
            }
            WalletProfileStage.Open -> Unit
        }
        if (state.authenticationUnavailable) {
            Sub("系统认证暂不可用，请检查安全锁屏设置后重试。", center = true)
        }
    }
}

@Composable private fun CenteredBadge(icon: IconKind, kind: HintKind) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { HeroBadge(icon, kind) }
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
    HostPage.CARD_FAMILY -> when (state.cardSession.familyContext) {
        CardFamilyContext.WALLET -> "选择硬件签名卡"
        CardFamilyContext.INIT, CardFamilyContext.RESET -> "选择卡片类型"
    }
    HostPage.CARD_VERSION -> "选择卡片型号"
    HostPage.CARD_ACTIONS -> "卡片工具"
    HostPage.KEYCARD_REGISTRY -> "我的卡片"
    HostPage.KEYCARD_DETAIL -> "卡片详情"
    HostPage.KEYCARD_MANAGE -> "Keycard 初始化"
    HostPage.KEYCARD_SETUP -> "写入卡片身份"
    HostPage.KEYCARD_CREDENTIALS -> "设置 PIN / PUK"
    HostPage.CARD_PIN_MANAGE -> if (state.cardPinManage?.stage == CardPinManageStage.ENTER_PUK) "PUK 解锁" else "修改 PIN / PUK 解锁"
    HostPage.CARD_FINGERPRINT -> if (state.cardSession.walletReference?.unknownIdentity == true) "核对钱包资料" else "核对钱包指纹"
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE ->
        if (state.page == HostPage.CARD_FIRST_TAP && !state.cardSession.pinAllowed) {
            if (state.cardSession.verifyOnly) "核验卡片" else "识别卡片"
        } else if (state.cardSession.wrongCardRetry || state.cardSession.waitingForTap || state.busy || state.cardSession.sessionPin) "卡片授权"
        else "签名授权"
    HostPage.PSBT_SCAN -> "扫描交易"
    HostPage.ADDRESS -> "收款地址"
    HostPage.ADDRESS_SCAN -> "扫描地址"
    HostPage.ADDRESS_RESULT -> "核验结果"
    HostPage.POLICY_SCAN -> "扫描多签配置"
    HostPage.POLICY_REVIEW -> "核对多签钱包"
    HostPage.ACCOUNT_QR -> if (state.wallet?.accountType in setOf(AccountType.P2WSH, AccountType.P2SH_MULTISIG, AccountType.P2SH_P2WSH)) "导出多签公钥" else "导出账户"
    HostPage.ACCOUNT -> if (state.wallet == null) "选择地址类型" else "账户设置"
    HostPage.WALLET -> if (state.enrollingWallet) "确认添加钱包" else "临时钱包"
    HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> "审核交易"
    HostPage.SIGNING, HostPage.INTERRUPTED -> "卡片签名"
    HostPage.SIGNED_QR -> "已签交易"
    HostPage.REJECTED -> "审核交易"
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
        Modifier.fillMaxWidth().heightIn(min = 52.dp).background(PaperColor)
            .padding(horizontal = if (home) 18.dp else 12.dp),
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
                    "我的钱包", Modifier.weight(1f).padding(start = 6.dp),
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

@Composable internal fun NetworkSegment(
    label: String,
    active: Boolean,
    color: Color,
    enabled: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        Modifier.height(if (compact) 26.dp else 34.dp).clip(AppShape.Pill)
            .background(if (active) color else Color.Transparent)
            .clickable(enabled = enabled && !active, role = Role.Tab, onClick = onClick)
            .semantics { selected = active }
            .padding(horizontal = if (compact) 10.dp else 12.dp),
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
        Column(
            Modifier.fillMaxWidth().padding(top = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HeroBadge(IconKind.SHIELD_OFFLINE, HintKind.WARNING)
            Title("离线环境检查", center = true)
            Sub("使用时请保持完全断网，减少交易数据被篡改或泄露的风险。", center = true)
        }
        SubtleCard(spacing = 0.dp) {
            GateRow("飞行模式", connectivity.airplane, IconKind.AIRPLANE, "已开启", "请开启")
            Hairline(46.dp)
            GateRow(
                "Wi-Fi",
                !connectivity.wifi,
                if (connectivity.wifi) IconKind.WIFI else IconKind.WIFI_OFF,
                "已关闭",
                "请关闭",
            )
            Hairline(46.dp)
            GateRow("蓝牙", !connectivity.bluetooth, IconKind.BLUETOOTH, "已关闭", "请关闭")
        }
    }
}

@Composable private fun GateRow(
    name: String,
    pass: Boolean,
    icon: IconKind,
    okLabel: String,
    pendingLabel: String,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small).background(if (pass) SuccessBg else WarningBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (pass) SuccessFg else WarningFg, size = 18.dp)
        }
        Text(name, style = AppText.BodyStrong, color = DeepInk, modifier = Modifier.weight(1f))
        Row(
            Modifier.clip(AppShape.Pill)
                .background(if (pass) SuccessBg else WarningBg)
                .border(1.dp, if (pass) SuccessBorder else WarningBorder, AppShape.Pill)
                .padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (pass) {
                Icon(IconKind.CHECK, SuccessFg, size = 11.dp)
                Text(okLabel, style = AppText.Caption.copy(fontWeight = FontWeight.Bold), color = SuccessFg)
            } else {
                Text(pendingLabel, style = AppText.Caption.copy(fontWeight = FontWeight.Bold), color = WarningFg)
                Icon(IconKind.CHEVRON, WarningFg, size = 11.dp)
            }
        }
    }
}

internal fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) "飞行模式已关闭" else null,
    if (connectivity.wifi) "Wi-Fi 已开启" else null,
    if (connectivity.bluetooth) "蓝牙已开启" else null,
).joinToString("、")

@Composable internal fun EndedPage(state: HostState) {
    Page(centerBody = true) {
        when {
            state.error == HostError.INTERNAL -> {
                CenteredBadge(IconKind.INFO, HintKind.INFO)
                Title("本次使用已结束", center = true)
                Sub("状态已重置，正在清理本次使用的数据。", center = true)
            }
            state.externalConnection -> {
                CenteredBadge(IconKind.WARNING, HintKind.DANGER)
                Title("检测到外部连接", center = true)
                Sub(
                    "${connectionSummary(state.connectivity).ifEmpty { "离线环境条件已变化" }}。为确保离线安全，已清空本次敏感数据并退出当前流程。",
                    center = true,
                )
            }
            state.timedOut -> {
                CenteredBadge(IconKind.CLOCK, HintKind.NEUTRAL)
                Title("已超时退出", center = true)
                Sub("因长时间未操作已自动退出。内存中的临时钱包与未完成交易均已清空，卡片与已保存钱包不受影响。", center = true)
            }
            else -> {
                CenteredBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title("本次使用已结束", center = true)
                Sub("内存中的临时钱包与未完成交易已清空。卡片与已保存钱包不受影响。", center = true)
            }
        }
    }
}

/** Split-screen and freeform windows are blocked so nothing can cover the page. */
@Composable internal fun MultiWindowPage() {
    Page(centerBody = true) {
        CenteredBadge(IconKind.SPLIT_WINDOW, HintKind.INFO)
        Title("请在前台单窗口使用", center = true)
        Sub("为防止屏幕内容被遮挡或其他应用窥视，请退出分屏或悬浮小窗，全屏使用本应用。", center = true)
    }
}

@Composable internal fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    val cardAction = cardErrorAction(error)
    Page(centerBody = true, foot = {
        if (state.savedProfile && error == HostError.CARD_WALLET_MISMATCH) {
            Primary("返回重试", enabled = !state.busy) { session.endSession() }
        } else if (cardAction == null) {
            Primary("重试", enabled = !state.busy, onClick = session::dismissError)
            Quiet("返回首页", enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet("返回首页", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet("返回首页", enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title(hostErrorTitle(error), center = true)
        Sub(hostErrorMessage(error, session.selectedCardModel), center = true)
    }
}
