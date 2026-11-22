package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.qr.QrPlayer
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import org.oms.signer.session.validWalletName
import java.util.UUID

private enum class DetailPage { WALLET, ADDRESS_SCAN, ADDRESS_RESULT, POLICY_SCAN, POLICY_REVIEW }
private enum class DetailSheet { RENAME, DELETE, ADDRESS }
private data class PublicAddressLookup(val scanned: String, val match: AddressMatch?, val invalid: Boolean, val failed: Boolean = false)

@Composable
internal fun WalletDetail(
    profile: WalletProfile,
    signerLabel: String,
    visible: Boolean,
    permission: CameraPermission,
    session: SessionController,
    editBusy: Boolean,
    editError: String?,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    onBack: () -> Unit,
    onSign: (WalletProfile) -> Unit,
    onRename: (UUID, String) -> Unit,
    onDelete: (UUID) -> Unit,
    onReplacePolicy: (UUID, String) -> Unit,
) {
    val wallet = remember(profile.account) { runCatching { PublicWallet.restore(profile.account) }.getOrNull() }
    DisposableEffect(wallet) { onDispose { wallet?.close() } }
    var page by remember(profile.profileId) { mutableStateOf(DetailPage.WALLET) }
    var tab by remember(profile.profileId) { mutableStateOf(0) }
    var chain by remember(profile.profileId) { mutableStateOf(AddressChain.RECEIVE) }
    var addressPage by remember(profile.profileId) { mutableStateOf(0) }
    var rows by remember(profile.account) { mutableStateOf<List<String>>(emptyList()) }
    var sheet by remember(profile.profileId) { mutableStateOf<DetailSheet?>(null) }
    var selectedAddress by remember(profile.profileId) { mutableStateOf<Int?>(null) }
    var name by remember(profile.profileId) { mutableStateOf(profile.name) }
    var showMenu by remember(profile.profileId) { mutableStateOf(false) }
    var scanError by remember(profile.profileId) { mutableStateOf<String?>(null) }
    var scanRevision by remember(profile.profileId) { mutableStateOf(0L) }
    var scanProgress by remember(profile.profileId) { mutableStateOf(0) }
    var lookup by remember(profile.profileId) { mutableStateOf<PublicAddressLookup?>(null) }
    var pendingAddress by remember(profile.profileId) { mutableStateOf<String?>(null) }
    var replacement by remember(profile.profileId) { mutableStateOf<ImportedMultisigView?>(null) }
    val export = remember(wallet) { runCatching { wallet?.exportAccount() }.getOrNull() }
    val policy = remember(profile.account) {
        profile.account.multisigDescriptor?.let {
            runCatching { inspectMultisig(profile.account.network, it, byteArrayOf()) }.getOrNull()
        }
    }
    fun startScan(target: DetailPage) {
        scanError = null
        scanProgress = 0
        scanRevision++
        if (target == DetailPage.ADDRESS_SCAN) {
            pendingAddress = null
            lookup = null
        }
        page = target
    }
    val back = {
        when {
            sheet != null -> sheet = null
            page == DetailPage.ADDRESS_RESULT -> page = DetailPage.WALLET
            page == DetailPage.POLICY_REVIEW -> startScan(DetailPage.POLICY_SCAN)
            page != DetailPage.WALLET -> page = DetailPage.WALLET
            else -> onBack()
        }
    }
    BackHandler(visible, onBack = back)

    LaunchedEffect(wallet, chain, addressPage) {
        rows = emptyList()
        if (wallet != null) rows = withContext(Dispatchers.Default) {
            runCatching { List(10) { wallet.address(chain, (addressPage * 10 + it).toUInt()) } }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(wallet, pendingAddress) {
        val text = pendingAddress ?: return@LaunchedEffect
        lookup = null
        if (wallet != null) lookup = withContext(Dispatchers.Default) {
            try { PublicAddressLookup(text, wallet.findAddress(text), false) }
            catch (_: SessionException.InvalidAddress) { PublicAddressLookup(text, null, true) }
            catch (_: Exception) { PublicAddressLookup(text, null, false, true) }
        }
    }

    CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page, tab) { rememberScrollState() }) {
    Box(Modifier.fillMaxSize()) {
        when (page) {
            DetailPage.WALLET -> Page(foot = {
                Primary("扫描交易签名", enabled = !editBusy && wallet != null) { onSign(profile) }
                Quiet("返回我的钱包", enabled = !editBusy, onClick = onBack)
            }) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(DeepInk).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Text(profile.name, Modifier.weight(1f), color = Color.White, fontSize = 21.sp)
                        Box {
                            TextButton(onClick = { showMenu = true }, enabled = !editBusy) {
                                Text("钱包管理 ⋮", color = Color.White, fontSize = 13.sp)
                            }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(text = { Text("重命名钱包") }, onClick = {
                                    showMenu = false; name = profile.name; sheet = DetailSheet.RENAME
                                })
                                DropdownMenuItem(text = { Text("删除此钱包档案") }, onClick = {
                                    showMenu = false; sheet = DetailSheet.DELETE
                                })
                            }
                        }
                    }
                    Text(profile.account.masterFingerprint, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 25.sp)
                    Text("${walletNetworkLabel(profile.account.network)} · ${accountTypeName(profile.scriptType)}",
                        color = Color(0xffc0c9d3), fontSize = 13.sp)
                    Text("${profile.account.derivationPath} · $signerLabel", color = Color(0xffc0c9d3), fontSize = 13.sp)
                }
                editError?.let { HintCard(it, kind = HintKind.DANGER) }
                if (wallet == null) HintCard("无法加载钱包档案，请返回后重试。", kind = HintKind.DANGER)
                Segmented(listOf("收款与找零地址", "导出与配置"), tab) { tab = it }
                if (tab == 0) {
                    Segmented(listOf("收款地址", "找零地址"), if (chain == AddressChain.RECEIVE) 0 else 1) {
                        chain = if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE
                        addressPage = 0
                    }
                    rows.forEachIndexed { offset, address ->
                        val index = addressPage * 10 + offset
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(role = Role.Button, onClickLabel = "显示地址 $index 二维码") {
                            selectedAddress = index
                            sheet = DetailSheet.ADDRESS
                        }.semantics { contentDescription = "显示地址 $index 二维码" }.padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(index.toString(), Modifier.width(28.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Mid)
                            GroupedAddress(address, Modifier.weight(1f), size = 13.sp)
                            Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) { Icon(IconKind.QR, size = 18.dp) }
                        }
                    }
                    if (rows.isEmpty()) Tiny("正在派生地址…")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("上一页", Modifier.weight(1f), enabled = addressPage > 0) { addressPage-- }
                        Text("${addressPage * 10} – ${addressPage * 10 + 9}", modifier = Modifier.padding(top = 10.dp))
                        Chip("下一页", Modifier.weight(1f), enabled = addressPage < 19) { addressPage++ }
                    }
                    Ghost("扫码核验地址") { startScan(DetailPage.ADDRESS_SCAN) }
                } else {
                    if (profile.kind == WalletProfileKind.MultiSig) {
                        if (policy == null) HintCard("无法读取多签配置。", kind = HintKind.DANGER) else {
                            Label("多签策略 · ${policy.threshold}-of-${policy.cosigners.size}")
                            policy.cosigners.forEach { cosigner ->
                                SubtleCard {
                                    val local = cosigner.xpub == profile.account.accountXpub &&
                                        cosigner.path == profile.account.derivationPath &&
                                        cosigner.fingerprint == profile.account.masterFingerprint
                                    Label(if (local) "本机共同签名者" else "共同签名者")
                                    KeyValue("钱包指纹", cosigner.fingerprint)
                                    KeyValue("派生路径", cosigner.path)
                                    KeyValue("账户 xpub", cosigner.xpub)
                                }
                            }
                            Label("完整多签描述符")
                            Text(policy.descriptor, Modifier.fillMaxWidth(), fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp, lineHeight = 18.sp, color = Ink)
                            Ghost("扫描并替换多签配置", enabled = !editBusy) { startScan(DetailPage.POLICY_SCAN) }
                        }
                    }
                    Label(if (profile.kind == WalletProfileKind.MultiSig) "导出本方账户" else "导出账户")
                    if (export != null) AccountExportContent(export, visible)
                    else Tiny("无法生成账户二维码，请返回后重试。")
                }
            }
            DetailPage.ADDRESS_SCAN, DetailPage.POLICY_SCAN -> Page(foot = {
                if (!permission.granted) Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
                    onClick = if (permission.blocked) openSettings else requestCamera)
                if (scanError != null) Ghost("重新扫描") { startScan(page) }
                Quiet("返回钱包", onClick = back)
            }) {
                Title(if (page == DetailPage.ADDRESS_SCAN) "扫描地址" else "扫描多签配置")
                Sub(if (page == DetailPage.ADDRESS_SCAN) "扫描比特币地址或 bitcoin: 链接。" else "扫描 BSMS、UR 配置码或带校验和的描述符。")
                scanError?.let { HintCard(it, kind = HintKind.DANGER) }
                if (permission.granted && visible && scanError == null) {
                    val scanPage = page
                    QrScanPreview(
                        Modifier.fillMaxWidth().height(220.dp).border(1.dp, Soft, RoundedCornerShape(8.dp)),
                        if (scanPage == DetailPage.ADDRESS_SCAN) CameraScanMode.ADDRESS else CameraScanMode.POLICY,
                        scanRevision, onSeed = { it.endImport(); it.close() }, onPublic = { result ->
                            when (result) {
                                is PublicScanResult.Progress -> scanProgress = result.percent
                                is PublicScanResult.Error -> scanError = result.message
                                else -> if (scanPage == DetailPage.ADDRESS_SCAN && result is PublicScanResult.Address) {
                                    pendingAddress = result.text
                                    page = DetailPage.ADDRESS_RESULT
                                } else if (scanPage == DetailPage.POLICY_SCAN) {
                                    val text = when (result) {
                                        is PublicScanResult.PolicyText -> result.text
                                        is PublicScanResult.Address -> result.text
                                        else -> ""
                                    }
                                    val bytes = (result as? PublicScanResult.PolicyUrOutput)?.cbor ?: byteArrayOf()
                                    val imported = runCatching { inspectMultisig(profile.account.network, text, bytes) }.getOrNull()
                                    val valid = imported != null && runCatching {
                                        PublicWallet.restore(profile.account.copy(multisigDescriptor = imported.descriptor)).use { }
                                    }.isSuccess
                                    if (valid) { replacement = imported; page = DetailPage.POLICY_REVIEW }
                                    else scanError = "配置无效，或与所选钱包账户及网络不一致。"
                                }
                            }
                        }, onFailure = { scanError = it }, onDrain = session::trackCameraDrain,
                    )
                }
                if (scanProgress > 0) Tiny("已接收 $scanProgress%")
            }
            DetailPage.ADDRESS_RESULT -> Page(foot = {
                Primary("再扫一个") { startScan(DetailPage.ADDRESS_SCAN) }
                Quiet("返回地址列表", onClick = back)
            }) {
                Title("地址核验")
                val result = lookup
                when {
                    result == null -> Sub("正在查找…")
                    result.invalid -> Sub("不是有效的比特币地址，请重新扫描。")
                    result.failed -> Sub("无法完成地址核验，请重新扫描。")
                    result.match == null -> {
                        Sub("未在当前钱包的收款与找零索引 0–199 中找到。请独立核实后再收款。")
                        KeyValue("扫描内容", result.scanned)
                    }
                    else -> {
                        Sub("属于当前钱包")
                        KeyValue("地址类型", "${if (result.match.chain == AddressChain.RECEIVE) "收款" else "找零"} · 索引 ${result.match.index}", mono = false)
                        KeyValue("派生路径", result.match.path)
                        GroupedAddress(result.match.address, Modifier.fillMaxWidth(), size = 15.sp)
                    }
                }
            }
            DetailPage.POLICY_REVIEW -> replacement?.let { imported ->
                val scroll = LocalPageScroll.current
                val atEnd by remember(scroll) { derivedStateOf { scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue } }
                Page(foot = {
                    Primary("确认并替换配置", enabled = !editBusy && atEnd) {
                        onReplacePolicy(profile.profileId, imported.descriptor)
                        page = DetailPage.WALLET
                    }
                    if (!atEnd) Tiny("向下滚动核对全部签名者。", center = true)
                    Quiet("返回扫码", onClick = back)
                }) {
                    Title("核对新的多签配置")
                    Sub("请按每位共同签名者独立提供的信息核对完整公钥、路径和门限。")
                    KeyValue("门限", "${imported.threshold}-of-${imported.cosigners.size}", mono = false)
                    KeyValue("首个收款地址", imported.firstAddress)
                    imported.cosigners.forEach { cosigner ->
                        SubtleCard {
                            Label(if (cosigner.xpub == profile.account.accountXpub) "本机共同签名者" else "共同签名者")
                            KeyValue("钱包指纹", cosigner.fingerprint)
                            KeyValue("派生路径", cosigner.path)
                            KeyValue("账户 xpub", cosigner.xpub)
                        }
                    }
                    Label("完整多签描述符")
                    Text(imported.descriptor, Modifier.fillMaxWidth(), fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp, lineHeight = 18.sp, color = Ink)
                }
            }
        }
        when (sheet) {
            DetailSheet.RENAME -> Sheet(onDismiss = { sheet = null }) {
                Label("重命名钱包")
                OutlinedTextField(name, onValueChange = { name = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), label = { Text("钱包名称") })
                Primary("确认", enabled = !editBusy && validWalletName(name)) {
                    onRename(profile.profileId, name); sheet = null
                }
                Quiet("取消") { sheet = null }
            }
            DetailSheet.DELETE -> Sheet(onDismiss = { sheet = null }) {
                Label("删除此钱包档案？")
                Sub("只删除这台手机上的公开档案，不影响卡片、助记词或资产。")
                Primary("删除档案", enabled = !editBusy) { onDelete(profile.profileId); sheet = null }
                Quiet("取消") { sheet = null }
            }
            DetailSheet.ADDRESS -> {
                val index = selectedAddress
                val address = index?.let { rows.getOrNull(it - addressPage * 10) }
                if (index != null && address != null) Sheet(onDismiss = { sheet = null }) {
                    Label("${if (chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 $index")
                    if (visible) AirmailFrame(Modifier.fillMaxWidth()) {
                        QrPlayer("address", null, address, 30, false, onFrame = {}, onFailure = {}, description = "地址二维码")
                    }
                    GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
                    Tiny("${profile.account.derivationPath}/${if (chain == AddressChain.RECEIVE) 0 else 1}/$index", center = true, mono = true)
                    Ghost("关闭") { sheet = null }
                }
            }
            null -> Unit
        }
    }
    }
}
