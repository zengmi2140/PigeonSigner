package org.oms.signer.ui

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.qr.isMultisig
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.hdkeyCbor
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardSessionLabel

internal fun accountTypeName(kind: AccountType) = when(kind) {
    AccountType.P2PKH -> "传统 P2PKH"
    AccountType.P2SH_P2WPKH -> "嵌套隔离见证"
    AccountType.P2WPKH -> "原生隔离见证"
    AccountType.P2TR -> "Taproot"
    AccountType.P2SH_MULTISIG -> "传统多签 P2SH"
    AccountType.P2SH_P2WSH -> "嵌套多签 P2SH-P2WSH"
    AccountType.P2WSH -> "原生隔离见证 P2WSH"
}

private fun accountTypeHint(kind: AccountType, network: AppNetwork): String = when (kind) {
    AccountType.P2WPKH -> "${if (network == AppNetwork.BITCOIN) "bc1q..." else "tb1q..."} 开头 · 手续费低，主流钱包默认（推荐）"
    AccountType.P2TR -> "${if (network == AppNetwork.BITCOIN) "bc1p..." else "tb1p..."} 开头 · 新一代格式，多输入验证更强"
    AccountType.P2SH_P2WPKH -> "${if (network == AppNetwork.BITCOIN) "3..." else "2..."} 开头 · 兼容较早期的钱包软件"
    AccountType.P2PKH -> "${if (network == AppNetwork.BITCOIN) "1..." else "m/n..."} 开头 · 早期格式，仅在旧钱包要求时使用"
    AccountType.P2WSH -> {
        val coinType = if (network == AppNetwork.BITCOIN) 0 else 1
        "${if (network == AppNetwork.BITCOIN) "bc1q..." else "tb1q..."} 开头 · 主流多签格式（m/48h/${coinType}h）"
    }
    AccountType.P2SH_P2WSH -> "3.../2... 开头 · 兼容嵌套隔离见证多签"
    AccountType.P2SH_MULTISIG -> "早期传统多签格式（m/45h）"
}

private fun networkName(network: AppNetwork) = if (network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    val policyRequired = wallet.accountType.isMultisig && wallet.descriptor.isEmpty()
    if (state.enrollingWallet) {
        Page(foot = {
            if (state.enrollmentAccount != null) {
                Primary("保存为常用钱包", enabled = !state.busy, onClick = session::saveWalletEnrollment)
            }
            Ghost("仅本次临时使用（不保存）", enabled = !state.busy, onClick = session::keepWalletTemporary)
        }) {
            Title(if (policyRequired) "建立多签钱包" else "核对钱包账户")
            SubtleCard {
                KeyValue("网络", walletNetworkLabel(wallet.network), mono = false)
                KeyValue("地址类型", accountTypeName(wallet.accountType), mono = false)
                KeyValue("钱包指纹", state.fingerprint.orEmpty().uppercase(java.util.Locale.ROOT))
                KeyValue("派生路径", wallet.path)
                state.enrollmentAccount?.let { StackedMonoValue("账户 xpub", it.accountXpub) }
                state.receiveAddress?.let { StackedMonoValue("收款地址 0", it) }
            }
            if (policyRequired) {
                ListRow(IconKind.QR, "显示本方公钥二维码", onClick = session::showAccountQr)
                ListRow(IconKind.SCAN, "扫码导入多签配置", onClick = session::showMultisigScanner)
            }
        }
        return
    }
    var showRisk by remember(wallet) { mutableStateOf(false) }
    var showAccountDetails by remember(wallet) { mutableStateOf(false) }
    val sourceLabel = if (state.cardSession.cardMode) cardSessionLabel(session.selectedCardModel) else "助记词（内存）"
    Page(foot = {
        Primary("扫描交易", enabled = !state.busy) {
            if (policyRequired) showRisk = true else session.showPsbtScanner()
        }
        Ghost("清空并离开", enabled = !state.busy, onClick = session::requestEnd)
    }) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xfffaf3e3))
                .drawBehind {
                    drawRoundRect(
                        color = Color(0xffc49348),
                        cornerRadius = CornerRadius(16.dp.toPx()),
                        style = Stroke(
                            width = 1.3.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                        ),
                    )
                }
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                StatusBadge(
                    "临时钱包 · 仅本次使用 · 离开即清空",
                    color = SignetOchre,
                    backgroundColor = SignetBg,
                    borderColor = Color(0xffe5c896),
                )
                Text(
                    sourceLabel,
                    color = Mid,
                    fontSize = 12.sp,
                    textAlign = TextAlign.End,
                )
            }
            Text(
                (state.fingerprint ?: "").uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
                Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = state.fingerprint ?: "" },
                color = DeepInk, fontFamily = FontFamily.Monospace, fontSize = 26.sp, letterSpacing = 2.sp,
            )
            Text(
                "${accountTypeName(wallet.accountType)} · ${networkName(wallet.network)}",
                Modifier.fillMaxWidth(),
                color = Mid,
                fontSize = 13.sp,
            )
            if (wallet.accountType.isMultisig) {
                Text(
                    if (policyRequired) "尚未导入多签配置，暂无法完整验证找零与归属" else "多签钱包配置已验证",
                    color = if (policyRequired) SignetOchre else OfflineGreen,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }
            Divider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 36.dp)
                    .clickable { showAccountDetails = !showAccountDetails },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("账户详情", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
                    Icon(if (showAccountDetails) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, DeepInk, size = 14.dp)
                }
                Text(wallet.path, fontFamily = FontFamily.Monospace, style = AppText.Caption, color = TextSecondary)
            }
            if (showAccountDetails) {
                KeyValue("派生路径", wallet.path)
                val xpub = state.walletXpub ?: state.accountExport?.xpub
                if (xpub != null) StackedMonoValue("账户 xpub", xpub)
            }
        }
        SubtleCard {
            if (!policyRequired) {
                ListRow(IconKind.LIST, "收款地址", "查看收款与找零地址，或扫码核验属于本钱包", enabled = !state.busy, onClick = session::showAddress)
                Divider()
            }
            ListRow(
                IconKind.QR,
                if (wallet.accountType.isMultisig) "导出多签公钥" else "导出账户",
                if (wallet.accountType.isMultisig) "出示二维码，在观察钱包组建多签钱包" else "出示二维码，连接到 Sparrow、BlueWallet 等观察钱包",
                enabled = !state.busy,
                onClick = session::showAccountQr,
            )
            if (wallet.accountType.isMultisig && !state.savedProfile) {
                Divider()
                ListRow(
                    IconKind.SETTINGS,
                    if (policyRequired) "导入多签配置" else "多签配置",
                    if (policyRequired) "扫描并确认多签钱包完整配置" else "已确认多签配置 · 重新扫描替换",
                    enabled = !state.busy,
                    onClick = session::showMultisigScanner,
                )
            } else if (!wallet.accountType.isMultisig && !state.savedProfile) {
                Divider()
                ListRow(
                    IconKind.SETTINGS,
                    "账户设置",
                    "账户 #${wallet.account} · ${accountTypeName(wallet.accountType)}",
                    enabled = !state.busy,
                    onClick = session::showAccountSettings,
                )
            }
        }
        if (state.cardSession.cardMode && !state.savedProfile && !policyRequired && state.cardSession.identityKey != null) {
            SubtleCard {
                ListRow(
                    IconKind.CARD,
                    "＋ 保存到我的钱包",
                    "将此硬件卡公开账户保存到本机，下次免贴卡查看地址并直接扫码审单",
                    enabled = !state.busy,
                    onClick = session::saveTemporaryCardToMyWallets,
                )
            }
        }
    }
    if (showRisk && state.foreground && policyRequired) {
        Sheet(onDismiss = { showRisk = false }) {
            Title("尚未导入多签配置")
            Sub("当前尚未导入多签钱包配置文件。本机可以验证你的密钥签名，但无法确认其他共同签名者及找零地址是否属于原始钱包。直接签名可能存在资金风险。")
            Primary("导入描述符") {
                showRisk = false
                session.showMultisigScanner()
            }
            Quiet("了解风险，继续扫描") {
                showRisk = false
                session.scanAfterMultisigRiskConfirmation()
            }
            Quiet("取消", onClick = { showRisk = false })
        }
    }
}

@Composable internal fun AccountScreen(state: HostState, session: SessionController) {
    AccountScreen(state, if (state.accountSelection != null) session::applyAccountSelection else session::changeAccount)
}

@Composable internal fun AccountScreen(state: HostState, onApply: (UInt, AccountType) -> Unit) {
    val wallet = state.wallet
    val firstSelection = state.accountSelection != null
    val types = state.accountSelection?.types ?: wallet?.accountTypes ?: return
    val network = wallet?.network ?: state.homeNetwork
    val fixed = state.accountSelection?.fixedAccount
    val initialAccount = fixed ?: wallet?.account ?: 0u
    val initialType = if (fixed != null) AccountType.P2WSH else wallet?.accountType ?: AccountType.P2WPKH
    var account by remember(initialAccount) { mutableStateOf(initialAccount) }
    var kind by remember(initialType) { mutableStateOf(initialType) }
    var multisig by remember(initialType) { mutableStateOf(initialType.isMultisig) }
    var showAccountIndex by remember(initialAccount) { mutableStateOf(initialAccount != 0u) }
    val legacy = kind == AccountType.P2SH_MULTISIG
    val selectedAccount = if (legacy) 0u else account
    val changed = selectedAccount != initialAccount || kind != initialType
    val fromCardTap = state.accountSelection?.returnPage == HostPage.CARD_FIRST_TAP
    val matchedCard = state.cardSession.matchedRecord
    Page(spacing = 8.dp, head = if (fromCardTap) ({ CardTapStepProgress(2) }) else null, foot = {
        Primary(if (firstSelection) "继续" else if (state.cardSession.cardMode && changed) "应用并贴卡" else "应用",
            enabled = !state.busy) { onApply(selectedAccount, kind) }
    }) {
        if (fromCardTap && matchedCard != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(OfflineBg)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(IconKind.CHECK, SuccessFg, size = 14.dp)
                Text("已认出「${matchedCard.displayName}」· 可先移开卡片",
                    style = AppText.Caption.copy(fontWeight = FontWeight.Medium), color = SuccessFg)
            }
        }
        if (firstSelection && fixed == null) {
            Segmented(listOf("单签", "多签"), if (multisig) 1 else 0, enabled = !state.busy) { tab ->
                val selected = tab == 1
                if (selected != multisig) {
                    multisig = selected
                    kind = if (selected) AccountType.P2WSH else AccountType.P2WPKH
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (fixed != null) Sub("按已扫描的多签配置读取账户 #$fixed。")
        else Sub("大多数用户保持默认即可，如有需要可在此核对地址格式与账户编号。")
        if (!firstSelection && wallet != null) {
            Spacer(Modifier.height(8.dp))
            SubtleCard {
                SummaryValue("网络", networkName(wallet.network), mono = false)
                SummaryValue("地址类型", accountTypeName(wallet.accountType), mono = false)
                SummaryValue("派生路径", wallet.path)
            }
        }
        Spacer(Modifier.height(8.dp))
        Label("地址类型")
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            types.filter { it.isMultisig == multisig }.forEach { option ->
                val selected = kind == option
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) PaperWhite else Color.Transparent)
                        .then(if (selected) Modifier.border(1.dp, Color(0xffb4c9e8), RoundedCornerShape(12.dp)) else Modifier)
                        .selectable(selected, enabled = !state.busy, role = Role.RadioButton) { kind = option }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = !state.busy,
                        colors = RadioButtonDefaults.colors(selectedColor = Ink))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(accountTypeName(option), color = TextPrimary, style = if (selected) AppText.BodyStrong else AppText.Body)
                        Tiny(accountTypeHint(option, network))
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        if (fixed != null) KeyValue("账户编号", "#$fixed", mono = false)
        else if (legacy) Tiny("传统多签固定使用 m/45h。") else {
            SubtleCard {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = !state.busy) { showAccountIndex = !showAccountIndex }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("账户编号：#$account", style = AppText.BodyStrong, color = DeepInk)
                        Tiny(if (account == 0u) "默认账户 #0（绝大多数钱包使用此项）" else "需与电脑观察钱包中的账户编号一致")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (showAccountIndex) "收起" else "修改", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = AirmailBlue)
                        Icon(if (showAccountIndex) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, AirmailBlue, size = 14.dp)
                    }
                }
                if (showAccountIndex) {
                    Divider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        StepButton("−", "账户编号减一", !state.busy && account > 0u) { account -= 1u }
                        Text(
                            account.toString(),
                            modifier = Modifier.width(120.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            color = Ink,
                        )
                        StepButton("+", "账户编号加一", !state.busy && account < 0x7fffffffu) { account += 1u }
                    }
                    Tiny("一般保持 0 即可；仅当你在电脑钱包建立了多个子账户时调整。", center = true)
                }
            }
        }
        if (state.cardSession.cardMode && !firstSelection) {
            Spacer(Modifier.height(6.dp))
            Tiny("卡片钱包更改账户需要重新贴卡；本次已验证过 PIN 码时无需重输。")
        }
    }
}

@Composable private fun SummaryValue(label: String, value: String, mono: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 14.sp, color = Mid)
        Text(
            value,
            Modifier.weight(1f),
            fontSize = 13.5.sp,
            color = DeepInk,
            textAlign = TextAlign.End,
            fontFamily = if (mono) FontFamily.Monospace else null,
        )
    }
}

@Composable private fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) PaperWhite else Soft)
            .border(1.dp, if (enabled) Line else Hair, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = if (enabled) DeepInk else Line)
    }
}

/** Density, pause and speed presets shared by every animated QR page. */
@Composable internal fun QrControls(density: Int, paused: Boolean, interval: Long,
    onDensity: (Int) -> Unit, onPause: () -> Unit, onInterval: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((value, label) in listOf(10 to "低", 30 to "中", 120 to "高")) {
            Chip(label, Modifier.weight(1f), selected = density == value) { onDensity(value) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip(if (paused) "继续播放" else "暂停播放", Modifier.weight(1f), onClick = onPause)
        Chip(if (interval == 200L) "快 · 200 ms" else "慢 · 500 ms", Modifier.weight(1f), onClick = onInterval)
    }
}

private enum class AccountExportMode { UR_ACCOUNT, UR_HDKEY, TEXT }

@Composable internal fun AccountExportScreen(state: HostState, session: SessionController, visible: Boolean) {
    val data = state.accountExport ?: return
    Page(spacing = 6.dp, foot = { Ghost("完成", onClick = session::returnToWallet) }) {
        AccountExportContent(data, visible && state.foreground)
    }
}

@Composable internal fun AccountExportContent(data: org.oms.signer.bindings.AccountExportView, visible: Boolean) {
    var mode by remember(data) { mutableStateOf(AccountExportMode.UR_ACCOUNT) }
    var density by remember(data) { mutableStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var failed by remember(data) { mutableStateOf(false) }
    var showQrControls by remember(data) { mutableStateOf(false) }
    val cbor = remember(data, mode) {
        when (mode) {
            AccountExportMode.UR_ACCOUNT -> accountCbor(data)
            AccountExportMode.UR_HDKEY -> hdkeyCbor(data)
            AccountExportMode.TEXT -> null
        }
    }
    val urType = if (mode == AccountExportMode.UR_HDKEY) "crypto-hdkey" else "crypto-account"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val height = qrSize(320.dp * LocalDensity.current.fontScale)
        Segmented(listOf("通用动态码", "纯公钥码", "单张文本码"), mode.ordinal) {
            mode = AccountExportMode.entries[it]; paused = false
        }
        PigeonMessenger("信鸽正在送信")
        if (failed) Sub("二维码生成失败，请返回钱包后重试。")
        else if (visible) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(urType, cbor, if (mode == AccountExportMode.TEXT) data.text else null,
                    density, paused, interval, onFrame = {}, onFailure = { failed = true }, height = height)
            }
        }
        Tiny(when (mode) {
            AccountExportMode.UR_ACCOUNT -> "适用于 Sparrow、BlueWallet 等主流观察钱包"
            AccountExportMode.UR_HDKEY -> "适用于需要纯公钥 (HDKey) 格式的观察钱包"
            AccountExportMode.TEXT -> "单张静态二维码，适合摄像头对焦较慢的设备"
        }, center = true)
        Tiny("${accountTypeName(data.accountType)} · ${data.origin}", center = true, mono = true)
        if (data.accountType.isMultisig) {
            Tiny("此二维码只包含本机共同签名者公钥。", center = true)
        }
        if (mode != AccountExportMode.TEXT) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                androidx.compose.material3.TextButton(onClick = { showQrControls = !showQrControls }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (showQrControls) "收起二维码调节" else "电脑扫不出？调节二维码密度与速度", style = AppText.Secondary, color = TextSecondary)
                        Icon(if (showQrControls) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, TextSecondary, size = 14.dp)
                    }
                }
                if (showQrControls) {
                    QrControls(density, paused, interval, onDensity = { density = it },
                        onPause = { paused = !paused }, onInterval = { interval = if (interval == 200L) 500L else 200L })
                }
            }
        }
    }
}

@Composable internal fun MultisigReviewScreen(state: HostState, session: SessionController) {
    val preview = state.multisigPreview ?: return
    val wallet = state.wallet ?: return
    val scroll = LocalPageScroll.current
    val atEnd by remember(scroll) { derivedStateOf {
        scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue
    } }
    Page(foot = {
        Primary("确认多签钱包", enabled = !state.busy && atEnd, onClick = session::confirmMultisig)
        if (!atEnd) Tiny("向下滚动核对全部签名者。", center = true)
        Ghost("返回钱包", onClick = session::returnToWallet)
    }) {
        Sub("请按每位共同签名者独立提供的信息核对门限、完整 origin 与 xpub。")
        KeyValue("网络", networkName(wallet.network), mono = false)
        KeyValue("脚本", accountTypeName(wallet.accountType), mono = false)
        KeyValue("描述符校验和", preview.descriptor.substringAfterLast('#'))
        Text(preview.descriptor.replace(",", ",\n"), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Tiny("校验和用于检错。确认后的配置仅用于当前会话。")
    }
}

@Composable internal fun AddressListScreen(state: HostState, session: SessionController, visible: Boolean) {
    val wallet = state.wallet ?: return
    val first = state.addressBook.page * SessionController.ADDRESS_PAGE_SIZE
    Box(Modifier.fillMaxSize()) {
        Page(spacing = 6.dp) {
            Primary("扫码核验地址", enabled = !state.busy, onClick = session::showAddressScanner)
            Spacer(Modifier.height(4.dp))
            AddressListContent(
                chain = state.addressBook.chain,
                page = state.addressBook.page,
                rows = state.addressBook.rows,
                pageSize = SessionController.ADDRESS_PAGE_SIZE,
                pageCount = SessionController.ADDRESS_PAGES,
                enabled = !state.busy,
                onChainChange = { session.showAddressPage(it, 0) },
                onPageChange = { session.showAddressPage(state.addressBook.chain, it) },
                onShowQr = { session.showAddressQr(it.toUInt()) },
            )
        }
        val shown = state.addressBook.qrIndex
        val address = shown?.let { state.addressBook.rows.getOrNull(it.toInt() - first) }
        if (shown != null && address != null) {
            AddressQrSheet(
                chain = state.addressBook.chain,
                index = shown.toInt(),
                address = address,
                derivationPath = wallet.path,
                visible = visible && state.foreground,
                onDismiss = session::hideAddressQr,
            )
        }
    }
}

@Composable internal fun AddressResultScreen(state: HostState, session: SessionController) {
    val lookup = state.addressBook.lookup
    val wallet = state.wallet
    Page(foot = {
        Primary("再扫一个", enabled = !state.busy, onClick = session::showAddressScanner)
        Quiet("返回地址列表", enabled = !state.busy, onClick = session::returnToAddressList)
    }) {
        val match = lookup?.match
        when {
            lookup == null -> {
                Text("地址核验", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub(if (state.busy) "正在查找…" else "未能完成查找，请重新扫描。")
            }
            lookup.invalid -> {
                BigMark(Mark.BAD)
                Text("不是有效的地址", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub("请扫描比特币地址或 bitcoin: URI。")
                if (lookup.scanned.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Label("扫描到的内容")
                    Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
                }
            }
            match != null -> {
                BigMark(Mark.OK)
                Text("属于当前钱包", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub("已匹配当前账户派生地址。")
                Spacer(Modifier.height(8.dp))
                AddressMatchCard(
                    match = match,
                    networkLabel = wallet?.network?.let(::networkName),
                    networkTitle = "当前网络",
                )
            }
            else -> {
                BigMark(Mark.BAD)
                Text("未在已查范围内找到", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub("已检查当前账户（${wallet?.path ?: "当前账户"}）收款与找零地址索引 0–199。该地址可能属于其他账户或更高索引，但在未独立核实前请勿向此地址收款。")
                org.oms.signer.session.crossNetworkScanMessage(
                    wallet?.network ?: state.homeNetwork,
                    lookup.networkHint,
                )?.let { message ->
                    Spacer(Modifier.height(10.dp))
                    HintCard(message, kind = HintKind.WARNING)
                }
                Spacer(Modifier.height(12.dp))
                Label("扫描到的地址")
                Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
            }
        }
    }
}
