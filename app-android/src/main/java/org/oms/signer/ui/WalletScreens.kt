package org.oms.signer.ui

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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.accountCbor
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController

private fun networkLabel(network: AppNetwork) = if (network == AppNetwork.SIGNET) "signet" else "比特币主网"
private fun chainNumber(chain: AddressChain) = if (chain == AddressChain.RECEIVE) 0 else 1

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    Page(foot = {
        Primary("扫描交易", enabled = !state.busy, onClick = session::showPsbtScanner)
    }) {
        Tiny(if (state.cardMode) "Satochip 卡片钱包" else "种子钱包")
        Fingerprint(state.fingerprint ?: "")
        Tiny("${wallet.path} · P2WPKH", mono = true)
        Spacer(Modifier.height(12.dp))
        Column {
            Divider()
            ListRow(IconKind.LIST, "收款地址", "查看与核验本钱包地址", enabled = !state.busy, onClick = session::showAddress)
            ListRow(IconKind.QR, "导出账户", "在桌面钱包注册观察钱包", enabled = !state.busy, onClick = session::showAccountQr)
            ListRow(IconKind.SETTINGS, "网络与账户", "${networkLabel(wallet.network)} · 账户 ${wallet.account}",
                enabled = !state.busy, onClick = session::showAccountSettings)
        }
        if (state.cardMode) CardWalletIdentity(state)
    }
}

@Composable internal fun AccountScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    var network by remember(wallet.network) { mutableStateOf(wallet.network) }
    var account by remember(wallet.account) { mutableStateOf(wallet.account) }
    val changed = network != wallet.network || account != wallet.account
    Page(foot = {
        Primary(if (state.cardMode && changed) "应用并贴卡" else "应用", enabled = !state.busy) { session.changeAccount(network, account) }
    }) {
        Label("网络")
        Segmented(listOf("signet 测试网", "比特币主网"), if (network == AppNetwork.SIGNET) 0 else 1, enabled = !state.busy) {
            network = if (it == 0) AppNetwork.SIGNET else AppNetwork.BITCOIN
        }
        Label("BIP84 账户")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StepButton("−", "账户编号减一", !state.busy && account > 0u) { account -= 1u }
            Text(account.toString(), Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 30.sp,
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            StepButton("+", "账户编号加一", !state.busy && account < 0x7fffffffu) { account += 1u }
        }
        Tiny("默认账户为 0，与桌面钱包使用的账户保持一致。")
        if (state.cardMode) Tiny("卡片钱包更改网络或账户需要重新贴卡；本会话已验证过 PIN 时无需重新输入。")
    }
}

@Composable private fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(52.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Hair),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
        Text(label, fontSize = 22.sp, color = if (enabled) Ink else Line)
    }
}

/** Density, pause and speed presets shared by every animated QR page. */
@Composable internal fun QrControls(density: Int, paused: Boolean, interval: Long,
    onDensity: (Int) -> Unit, onPause: () -> Unit, onInterval: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((value, label) in listOf(10 to "低密度", 30 to "中密度", 120 to "高密度")) {
            Chip(label, Modifier.weight(1f), selected = density == value) { onDensity(value) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip(if (paused) "继续播放" else "暂停播放", Modifier.weight(1f), onClick = onPause)
        Chip("$interval ms", Modifier.weight(1f), onClick = onInterval)
    }
}

@Composable internal fun AccountExportScreen(state: HostState, session: SessionController, visible: Boolean) {
    val data = state.accountExport ?: return
    var textMode by remember(data) { mutableStateOf(false) }
    var density by remember(data) { mutableStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var frame by remember(data) { mutableStateOf(0) }
    var failed by remember(data) { mutableStateOf(false) }
    val cbor = remember(data) { accountCbor(data) }
    val height = qrSize()
    Page(foot = { Ghost("完成", onClick = session::returnToWallet) }) {
        Segmented(listOf("UR 动态码", "文本"), if (textMode) 1 else 0) {
            textMode = it == 1; paused = false; frame = 0
        }
        if (failed) Sub("二维码生成失败，请返回钱包后重试。")
        else if (visible && state.foreground) QrPlayer("crypto-account", if (textMode) null else cbor, if (textMode) data.text else null,
            density, paused, interval, onFrame = { frame = it }, onFailure = { failed = true }, height = height)
        Tiny(if (textMode) "文本账户码" else "UR crypto-account · 已显示第 $frame 帧", center = true)
        Tiny("${state.fingerprint} · ${state.wallet?.path} · ${state.wallet?.network?.let(::networkLabel)}", center = true, mono = true)
        if (!textMode) QrControls(density, paused, interval, onDensity = { density = it; frame = 0 },
            onPause = { paused = !paused }, onInterval = { interval = if (interval == 200L) 500L else 200L })
    }
}

@Composable internal fun AddressListScreen(state: HostState, session: SessionController, visible: Boolean) {
    val wallet = state.wallet ?: return
    val chain = chainNumber(state.addressChain)
    val first = state.addressPage * SessionController.ADDRESS_PAGE_SIZE
    Box(Modifier.fillMaxSize()) {
        Page(foot = {
            Primary("扫描核验地址", enabled = !state.busy, onClick = session::showAddressScanner)
        }) {
            Segmented(listOf("收款地址", "找零地址"), chain, enabled = !state.busy) {
                session.showAddressPage(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE, 0)
            }
            Tiny("${wallet.path}/$chain/*", mono = true)
            Column {
                for ((offset, address) in state.addressRows.withIndex()) {
                    val index = first + offset
                    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(index.toString(), Modifier.width(30.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                            color = Faint, textAlign = TextAlign.End)
                        GroupedAddress(address, Modifier.weight(1f), size = 12.5.sp)
                        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, Hair, RoundedCornerShape(10.dp))
                            .clickable(enabled = !state.busy, role = Role.Button) { session.showAddressQr(index.toUInt()) }
                            .semantics { contentDescription = "显示地址 $index 二维码" }, contentAlignment = Alignment.Center) {
                            Icon(IconKind.QR, size = 18.dp)
                        }
                    }
                    Divider()
                }
            }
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
                Tiny("${if (chain == 0) "收款" else "找零"}地址 · 索引 $shown")
                if (visible && state.foreground) QrPlayer("address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = "地址二维码", height = minOf(240.dp, qrSize()))
                GroupedAddress(address, Modifier.fillMaxWidth(), size = 16.sp, center = true)
                Tiny("${wallet.path}/$chain/$shown", center = true, mono = true)
                Ghost("关闭", onClick = session::hideAddressQr)
            }
        }
    }
}

@Composable internal fun AddressResultScreen(state: HostState, session: SessionController) {
    val lookup = state.addressLookup
    Page(foot = {
        Primary("再扫一个", enabled = !state.busy, onClick = session::showAddressScanner)
        Quiet("返回地址列表", enabled = !state.busy, onClick = session::returnToAddressList)
    }) {
        val match = lookup?.match
        when {
            lookup == null -> Sub(if (state.busy) "正在查找…" else "未能完成查找，请重新扫描。")
            lookup.invalid -> {
                BigMark(Mark.BAD)
                Title("不是有效的地址")
                Sub("请扫描比特币地址或 bitcoin: URI。")
            }
            match != null -> {
                BigMark(Mark.OK)
                Title("属于当前钱包")
                Mono(match.path, 20.sp, bold = true)
                Tiny("${if (match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${match.index}")
                Label("地址")
                GroupedAddress(match.address, size = 17.sp)
            }
            else -> {
                BigMark(Mark.BAD)
                Title("未在本钱包中找到")
                Sub("已检查当前账户收款与找零地址索引 0–199。请勿向此地址收款。")
                Label("扫描到的地址")
                Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 26.sp)
            }
        }
    }
}
