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
import androidx.compose.ui.graphics.Color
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

private fun networkName(network: AppNetwork) = if (network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"
private fun networkCode(network: AppNetwork) = if (network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"
private fun chainNumber(chain: AddressChain) = if (chain == AddressChain.RECEIVE) 0 else 1

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    val policyRequired = wallet.accountType.isMultisig && wallet.descriptor.isEmpty()
    var showRisk by remember(wallet) { mutableStateOf(false) }
    Page(foot = {
        Primary("扫描交易", enabled = !state.busy) {
            if (policyRequired) showRisk = true else session.showPsbtScanner()
        }
    }) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(DeepInk).padding(20.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("主密钥指纹", Modifier.weight(1f), color = Color(0xffb7c2d2), fontSize = 12.sp)
                Text(
                    if (state.cardMode) cardSessionLabel(session.selectedCardModel) else "本次会话 · 临时助记词",
                    Modifier.weight(1f),
                    color = Color(0xffb7c2d2),
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    softWrap = true,
                    textAlign = TextAlign.End,
                )
            }
            Text((state.fingerprint ?: "").uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
                Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics { contentDescription = state.fingerprint ?: "" },
                color = PaperWhite, fontFamily = FontFamily.Monospace, fontSize = 28.sp, letterSpacing = 2.sp)
            Text("${networkCode(wallet.network)} · ${wallet.path}", Modifier.fillMaxWidth(), color = Color(0xffc0c9d3),
                fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, softWrap = true)
            if (wallet.accountType.isMultisig) {
                Spacer(Modifier.height(12.dp))
                Text(if (policyRequired) "尚未导入描述符，无法完整验证钱包" else "钱包描述符已验证",
                    color = if (policyRequired) Color(0xffffd28a) else Color(0xffb6dec0),
                    fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        Column {
            if (wallet.accountType.isMultisig) {
                ListRow(IconKind.QR, "导出多签公钥", "在 Sparrow 组建多签钱包", enabled = !state.busy, onClick = session::showAccountQr)
                ListRow(IconKind.QR, "导入描述符", "扫描并确认多签钱包配置", enabled = !state.busy, onClick = session::showMultisigScanner)
                if (!policyRequired) ListRow(IconKind.LIST, "显示钱包地址", "查看与核验钱包地址", enabled = !state.busy, onClick = session::showAddress)
            } else {
                ListRow(IconKind.LIST, "收款地址", "查看与核验钱包地址", enabled = !state.busy, onClick = session::showAddress)
                ListRow(IconKind.QR, "导出账户", "在桌面钱包中导入", enabled = !state.busy, onClick = session::showAccountQr)
            }
            if (!wallet.accountType.isMultisig) {
                ListRow(IconKind.SETTINGS, "账户设置",
                    "账户 ${wallet.account} · ${accountTypeName(wallet.accountType)}",
                    enabled = !state.busy, onClick = session::showAccountSettings)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    if (showRisk && state.foreground && policyRequired) {
        Sheet(onDismiss = { showRisk = false }) {
            Title("无法完整验证交易")
            Sub("当前尚未导入多签钱包描述符。Pigeon Signer 可以验证本机密钥及部分交易信息，但无法确认其他共同签名者及找零地址是否属于原始钱包。继续签名可能导致资金损失。")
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
    val initialAccount = wallet?.account ?: 0u
    val initialType = wallet?.accountType ?: AccountType.P2WPKH
    var account by remember(initialAccount) { mutableStateOf(initialAccount) }
    var kind by remember(initialType) { mutableStateOf(initialType) }
    var multisig by remember(initialType) { mutableStateOf(initialType.isMultisig) }
    val legacy = kind == AccountType.P2SH_MULTISIG
    val selectedAccount = if (legacy) 0u else account
    val changed = selectedAccount != initialAccount || kind != initialType
    Page(spacing = 8.dp, foot = {
        Primary(if (firstSelection) "继续" else if (state.cardMode && changed) "应用并贴卡" else "应用",
            enabled = !state.busy) { onApply(selectedAccount, kind) }
    }) {
        Sub("账户编号需与桌面钱包保持一致。")
        if (firstSelection) Tiny(networkName(network))
        if (!firstSelection && wallet != null) {
            Spacer(Modifier.height(12.dp))
            SubtleCard {
                SummaryValue("网络", networkName(wallet.network), mono = false)
                SummaryValue("地址类型", accountTypeName(wallet.accountType), mono = false)
                SummaryValue("派生路径", wallet.path)
            }
        }
        Spacer(Modifier.height(16.dp))
        if (firstSelection) {
            Segmented(listOf("单签", "多签"), if (multisig) 1 else 0, enabled = !state.busy) { tab ->
                val selected = tab == 1
                if (selected != multisig) {
                    multisig = selected
                    kind = if (selected) AccountType.P2WSH else AccountType.P2WPKH
                }
            }
        }
        Label("地址类型")
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            types.filter { it.isMultisig == multisig }.forEach { option ->
                val selected = kind == option
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected, enabled = !state.busy, role = Role.RadioButton) { kind = option },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = !state.busy,
                        colors = RadioButtonDefaults.colors(selectedColor = Ink))
                    Column {
                        Text(accountTypeName(option), color = Ink, fontSize = 16.sp)
                        if (option == AccountType.P2WSH) {
                            val coinType = if (network == AppNetwork.BITCOIN) 0 else 1
                            Tiny("m/48h/${coinType}h/${selectedAccount}h/2h")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (legacy) Tiny("传统多签使用 m/45h。") else {
            Label("账户编号")
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                StepButton("−", "账户编号减一", !state.busy && account > 0u) { account -= 1u }
                Text(
                    account.toString(),
                    modifier = Modifier.width(120.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    color = Ink,
                )
                StepButton("+", "账户编号加一", !state.busy && account < 0x7fffffffu) { account += 1u }
            }
            Tiny("默认账户为 0，与桌面钱包使用的账户保持一致。", center = true)
        }
        if (state.cardMode && !firstSelection) {
            Spacer(Modifier.height(8.dp))
            Tiny("卡片钱包更改账户需要重新贴卡；本会话已验证过 PIN 时无需重新输入。")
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
    var mode by remember(data) { mutableStateOf(AccountExportMode.UR_ACCOUNT) }
    var density by remember(data) { mutableStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var failed by remember(data) { mutableStateOf(false) }
    val cbor = remember(data, mode) {
        when (mode) {
            AccountExportMode.UR_ACCOUNT -> accountCbor(data)
            AccountExportMode.UR_HDKEY -> hdkeyCbor(data)
            AccountExportMode.TEXT -> null
        }
    }
    val urType = if (mode == AccountExportMode.UR_HDKEY) "crypto-hdkey" else "crypto-account"
    Page(spacing = 6.dp, foot = { Ghost("完成", onClick = session::returnToWallet) }) {
        val height = qrSize(320.dp * LocalDensity.current.fontScale)
        Segmented(listOf("UR 账户", "UR 公钥", "文本"), mode.ordinal) {
            mode = AccountExportMode.entries[it]; paused = false
        }
        PigeonMessenger("信鸽正在送信")
        if (failed) Sub("二维码生成失败，请返回钱包后重试。")
        else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(urType, cbor, if (mode == AccountExportMode.TEXT) data.text else null,
                    density, paused, interval, onFrame = {}, onFailure = { failed = true }, height = height)
            }
        }
        Tiny("${accountTypeName(data.accountType)} · ${data.origin}", center = true, mono = true)
        if (data.accountType.isMultisig) {
            Tiny("此账户只代表本机共同签名者。", center = true)
        }
        if (mode != AccountExportMode.TEXT) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                QrControls(density, paused, interval, onDensity = { density = it },
                    onPause = { paused = !paused }, onInterval = { interval = if (interval == 200L) 500L else 200L })
                Tiny("扫码困难可调整密度、速度或距离。", center = true)
            }
        } else if (data.accountType.isMultisig) {
            Tiny("单帧文本二维码", center = true)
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
    val chain = chainNumber(state.addressChain)
    val first = state.addressPage * SessionController.ADDRESS_PAGE_SIZE
    Box(Modifier.fillMaxSize()) {
        Page(spacing = 6.dp, foot = {
            Primary("扫描核验地址", enabled = !state.busy, onClick = session::showAddressScanner)
        }) {
            Segmented(listOf("收款地址", "找零地址"), chain, enabled = !state.busy) {
                session.showAddressPage(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE, 0)
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for ((offset, address) in state.addressRows.withIndex()) {
                    val index = first + offset
                    val formattedIndex = index.toString().padStart(2, '0')
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            formattedIndex,
                            modifier = Modifier.width(28.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = Faint,
                            textAlign = TextAlign.End,
                        )
                        GroupedAddress(address, Modifier.weight(1f), size = 14.sp)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(PaperWhite)
                                .border(1.dp, Line, RoundedCornerShape(10.dp))
                                .clickable(enabled = !state.busy, role = Role.Button) { session.showAddressQr(index.toUInt()) }
                                .semantics { contentDescription = "显示地址 $index 二维码" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(IconKind.QR, size = 18.dp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Chip("上一页", enabled = !state.busy && state.addressPage > 0) {
                        session.showAddressPage(state.addressChain, state.addressPage - 1)
                    }
                }
                Text("$first – ${first + SessionController.ADDRESS_PAGE_SIZE - 1}", fontSize = 13.sp, color = Mid)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Chip("下一页", enabled = !state.busy && state.addressPage < SessionController.ADDRESS_PAGES - 1) {
                        session.showAddressPage(state.addressChain, state.addressPage + 1)
                    }
                }
            }
        }
        val shown = state.addressQr
        val address = shown?.let { state.addressRows.getOrNull(it.toInt() - first) }
        if (shown != null && address != null) {
            Sheet(onDismiss = session::hideAddressQr) {
                Label("${if (chain == 0) "收款" else "找零"}地址 · 索引 $shown")
                if (visible && state.foreground) {
                    AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        QrPlayer(
                            "address", null, address, 30, false, onFrame = {}, onFailure = {},
                            description = "地址二维码", height = minOf(240.dp, qrSize())
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
                Tiny("${wallet.path}/$chain/$shown", center = true, mono = true)
                Spacer(Modifier.height(8.dp))
                Ghost("关闭", onClick = session::hideAddressQr)
            }
        }
    }
}

@Composable internal fun AddressResultScreen(state: HostState, session: SessionController) {
    val lookup = state.addressLookup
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
                SubtleCard {
                    KeyValue("派生路径", match.path)
                    KeyValue("地址类型", "${if (match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${match.index}", mono = false)
                    wallet?.network?.let { KeyValue("当前网络", networkName(it), mono = false) }
                }
                Spacer(Modifier.height(12.dp))
                Label("核验地址")
                GroupedAddress(match.address, size = 15.sp)
            }
            else -> {
                BigMark(Mark.BAD)
                Text("未在已查范围内找到", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub("已检查当前账户（${wallet?.path ?: "当前账户"}）收款与找零地址索引 0–199。该地址可能属于其他账户或更高索引，但在未独立核实前请勿向此地址收款。")
                Spacer(Modifier.height(12.dp))
                Label("扫描到的地址")
                Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
            }
        }
    }
}
