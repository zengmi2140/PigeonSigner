package org.oms.signer.ui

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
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
private fun networkName(network: AppNetwork) = if (network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"
private fun networkCode(network: AppNetwork) = if (network == AppNetwork.SIGNET) "SIGNET" else "MAINNET"
private fun chainNumber(chain: AddressChain) = if (chain == AddressChain.RECEIVE) 0 else 1

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    Page(foot = {
        Primary("扫描交易", enabled = !state.busy, onClick = session::showPsbtScanner)
    }) {
        Kicker("YOUR WALLET")
        Title("当前钱包")
        Sub(if (state.cardMode) "本次会话 · Satochip 卡片" else "本次会话 · 临时助记词")
        Spacer(Modifier.height(12.dp))
        SubtleCard {
            Tiny("主密钥指纹", center = true)
            Spacer(Modifier.height(4.dp))
            Fingerprint(state.fingerprint ?: "")
            Spacer(Modifier.height(4.dp))
            Tiny("${networkCode(wallet.network)} · ${wallet.path} · P2WPKH", mono = true, center = true)
        }
        Spacer(Modifier.height(12.dp))
        Column {
            Divider()
            ListRow(IconKind.LIST, "收款地址", "查看与核验钱包地址", enabled = !state.busy, onClick = session::showAddress)
            ListRow(IconKind.QR, "导出账户", "在桌面钱包中导入", enabled = !state.busy, onClick = session::showAccountQr)
            ListRow(IconKind.SETTINGS, "账户设置", "账户 ${wallet.account} · P2WPKH",
                enabled = !state.busy, onClick = session::showAccountSettings)
        }
        if (state.cardMode) {
            Spacer(Modifier.height(8.dp))
            CardWalletIdentity(state)
        }
        Spacer(Modifier.height(12.dp))
        Quiet("结束会话", enabled = !state.busy, onClick = session::requestEnd)
    }
}

@Composable internal fun AccountScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    var account by remember(wallet.account) { mutableStateOf(wallet.account) }
    val changed = account != wallet.account
    Page(foot = {
        Primary(if (state.cardMode && changed) "应用并贴卡" else "应用", enabled = !state.busy) { session.changeAccount(account) }
    }) {
        Kicker("ACCOUNT")
        Title("账户设置")
        Sub("账户编号需与桌面钱包保持一致。")
        Spacer(Modifier.height(12.dp))
        SubtleCard {
            KeyValue("当前网络", networkName(wallet.network), mono = false)
            KeyValue("派生路径", wallet.path)
            KeyValue("地址类型", "P2WPKH", mono = false)
        }
        Spacer(Modifier.height(16.dp))
        Label("BIP84 账户编号")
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
        if (state.cardMode) {
            Spacer(Modifier.height(8.dp))
            Tiny("卡片钱包更改账户需要重新贴卡；本会话已验证过 PIN 时无需重新输入。")
        }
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
        Kicker("ACCOUNT EXPORT")
        Title("导出账户")
        Sub("用电脑扫描二维码，导入观察钱包。")
        Spacer(Modifier.height(8.dp))
        Segmented(listOf("UR 动态码", "文本"), if (textMode) 1 else 0) {
            textMode = it == 1; paused = false; frame = 0
        }
        Spacer(Modifier.height(6.dp))
        if (!textMode) {
            PigeonMessenger("信鸽正在送信")
            Spacer(Modifier.height(6.dp))
        }
        if (failed) Sub("二维码生成失败，请返回钱包后重试。")
        else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer("crypto-account", if (textMode) null else cbor, if (textMode) data.text else null,
                    density, paused, interval, onFrame = { frame = it }, onFailure = { failed = true }, height = height)
                Spacer(Modifier.height(6.dp))
                Tiny("请用电脑扫描二维码", center = true)
            }
        }
        Spacer(Modifier.height(4.dp))
        Tiny(if (textMode) "文本账户码" else "UR crypto-account · 已显示第 $frame 帧", center = true)
        Tiny("${state.fingerprint} · ${state.wallet?.path} · ${state.wallet?.network?.let(::networkLabel)}", center = true, mono = true)
        if (!textMode) {
            Spacer(Modifier.height(6.dp))
            QrControls(density, paused, interval, onDensity = { density = it; frame = 0 },
                onPause = { paused = !paused }, onInterval = { interval = if (interval == 200L) 500L else 200L })
            Spacer(Modifier.height(4.dp))
            Tiny("扫不出？试试调整密度、速度或距离。", center = true)
        }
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
            Kicker("ADDRESS BOOK")
            Title("钱包地址")
            Sub("查看或核验当前账户的地址。")
            Spacer(Modifier.height(8.dp))
            Segmented(listOf("收款地址", "找零地址"), chain, enabled = !state.busy) {
                session.showAddressPage(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE, 0)
            }
            Spacer(Modifier.height(8.dp))
            Tiny("${wallet.path}/$chain/*", mono = true, center = true)
            Spacer(Modifier.height(8.dp))
            Column {
                Divider()
                for ((offset, address) in state.addressRows.withIndex()) {
                    val index = first + offset
                    val formattedIndex = index.toString().padStart(2, '0')
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            formattedIndex,
                            modifier = Modifier.width(28.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = Faint,
                            textAlign = TextAlign.End,
                        )
                        GroupedAddress(address, Modifier.weight(1f), size = 12.5.sp)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(PaperWhite)
                                .border(1.dp, Line, RoundedCornerShape(8.dp))
                                .clickable(enabled = !state.busy, role = Role.Button) { session.showAddressQr(index.toUInt()) }
                                .semantics { contentDescription = "显示地址 $index 二维码" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(IconKind.QR, size = 18.dp)
                        }
                    }
                    Divider()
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
                Kicker(if (chain == 0) "RECEIVE ADDRESS" else "CHANGE ADDRESS")
                Title("${if (chain == 0) "收款" else "找零"}地址")
                Sub("扫描二维码，或核对完整地址。")
                Spacer(Modifier.height(8.dp))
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
        Kicker("ADDRESS CHECK")
        val match = lookup?.match
        when {
            lookup == null -> {
                Title("地址核验")
                Sub(if (state.busy) "正在查找…" else "未能完成查找，请重新扫描。")
            }
            lookup.invalid -> {
                BigMark(Mark.BAD)
                Title("不是有效的地址")
                Sub("请扫描比特币地址或 bitcoin: URI。")
                if (lookup.scanned.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Label("扫描到的内容")
                    Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
                }
            }
            match != null -> {
                BigMark(Mark.OK)
                Title("属于当前钱包")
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
                Title("未在已查范围内找到")
                Sub("已检查当前账户（${wallet?.path ?: "当前账户"}）收款与找零地址索引 0–199。该地址可能属于其他账户或更高索引，但在未独立核实前请勿向此地址收款。")
                Spacer(Modifier.height(12.dp))
                Label("扫描到的地址")
                Text(lookup.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
            }
        }
    }
}
