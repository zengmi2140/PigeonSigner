package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import java.util.Locale

private enum class DetailPage {
    OVERVIEW,
    ADDRESS,
    ADDRESS_SCAN,
    ADDRESS_RESULT,
    ACCOUNT_QR,
    MULTISIG_CONFIG,
    POLICY_SCAN,
    POLICY_REVIEW,
}

private data class PublicAddressLookup(
    val scanned: String,
    val match: AddressMatch?,
    val invalid: Boolean,
    val failed: Boolean = false,
)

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
    onReplacePolicy: (java.util.UUID, String) -> Unit,
    onChrome: (WorkbenchChrome) -> Unit,
) {
    val wallet = remember(profile.account) { runCatching { PublicWallet.restore(profile.account) }.getOrNull() }
    DisposableEffect(wallet) { onDispose { wallet?.close() } }
    var page by remember(profile.profileId) { mutableStateOf(DetailPage.OVERVIEW) }
    var showAccountDetails by remember(profile.profileId) { mutableStateOf(false) }
    var chain by remember(profile.profileId) { mutableStateOf(AddressChain.RECEIVE) }
    var addressPage by remember(profile.profileId) { mutableStateOf(0) }
    var rows by remember(profile.account) { mutableStateOf<List<String>>(emptyList()) }
    var selectedAddress by remember(profile.profileId) { mutableStateOf<Int?>(null) }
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
            selectedAddress != null -> selectedAddress = null
            page == DetailPage.ADDRESS_RESULT -> page = DetailPage.ADDRESS
            page == DetailPage.ADDRESS_SCAN -> page = DetailPage.ADDRESS
            page == DetailPage.POLICY_REVIEW -> startScan(DetailPage.POLICY_SCAN)
            page == DetailPage.POLICY_SCAN -> page = DetailPage.MULTISIG_CONFIG
            page != DetailPage.OVERVIEW -> page = DetailPage.OVERVIEW
            else -> onBack()
        }
    }
    val currentBack by rememberUpdatedState(back)
    LaunchedEffect(page, profile.kind) {
        val title = when (page) {
            DetailPage.OVERVIEW -> "钱包详情"
            DetailPage.ADDRESS -> "收款地址"
            DetailPage.ADDRESS_SCAN -> "扫描地址二维码"
            DetailPage.ADDRESS_RESULT -> "核验结果"
            DetailPage.ACCOUNT_QR -> if (profile.kind == WalletProfileKind.MultiSig) "导出多签公钥" else "导出账户"
            DetailPage.MULTISIG_CONFIG -> "多签配置"
            DetailPage.POLICY_SCAN -> "扫描多签配置"
            DetailPage.POLICY_REVIEW -> "核对多签配置"
        }
        onChrome(WorkbenchChrome(title = title, showBack = true, onBack = { currentBack() }))
    }
    BackHandler(visible) { currentBack() }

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

    CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page) { rememberScrollState() }) {
        Box(Modifier.fillMaxSize()) {
            when (page) {
                DetailPage.OVERVIEW -> Page(foot = {
                    Primary("扫描交易", enabled = !editBusy && wallet != null) { onSign(profile) }
                }) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(DeepInk).padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(profile.name, Modifier.weight(1f), color = Color.White, style = AppText.H1)
                            Text(signerLabel, color = Color(0xffb7c2d2), style = AppText.Caption)
                        }
                        val fpUpper = profile.account.masterFingerprint.uppercase(Locale.ROOT)
                        Text(
                            fpUpper.chunked(4).joinToString(" "),
                            Modifier.fillMaxWidth().padding(top = 2.dp).semantics { contentDescription = fpUpper },
                            color = PaperWhite,
                            style = AppText.Display.copy(fontFamily = FontFamily.Monospace, letterSpacing = 2.sp),
                        )
                        Text(
                            "${accountTypeName(profile.scriptType)} · ${walletNetworkLabel(profile.account.network)}",
                            color = Color(0xffc0c9d3), style = AppText.Secondary,
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xff253352)))
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 36.dp)
                                .clickable { showAccountDetails = !showAccountDetails },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "账户详情",
                                    style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                                    color = PaperWhite,
                                )
                                Icon(if (showAccountDetails) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, PaperWhite, size = 14.dp)
                            }
                            Text(
                                profile.account.derivationPath,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = Color(0xffc0c9d3),
                            )
                        }
                        if (showAccountDetails) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("派生路径", color = Color(0xff9aa7bc), style = AppText.Caption)
                                Text(profile.account.derivationPath, color = PaperWhite, style = AppText.Caption.copy(fontFamily = FontFamily.Monospace))
                                Text("账户 xpub", color = Color(0xff9aa7bc), style = AppText.Caption)
                                Text(profile.account.accountXpub, color = PaperWhite, style = AppText.Caption.copy(fontFamily = FontFamily.Monospace))
                            }
                        }
                    }
                    editError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (wallet == null) HintCard("无法加载钱包，请返回后重试。", kind = HintKind.DANGER)
                    SubtleCard {
                        ListRow(
                            IconKind.LIST,
                            "收款地址",
                            "查看收款与找零地址，或扫码核验属于本钱包",
                            enabled = wallet != null,
                        ) { page = DetailPage.ADDRESS }
                        Divider()
                        ListRow(
                            IconKind.QR,
                            if (profile.kind == WalletProfileKind.MultiSig) "导出多签公钥" else "导出账户",
                            "出示二维码连接 Sparrow、BlueWallet 等观察钱包",
                            enabled = export != null,
                        ) { page = DetailPage.ACCOUNT_QR }
                        if (profile.kind == WalletProfileKind.MultiSig) {
                            Divider()
                            val summary = if (policy != null) {
                                "${policy.threshold}-of-${policy.cosigners.size} 多签策略 · 查看或替换配置"
                            } else "查看或替换多签配置"
                            ListRow(IconKind.SETTINGS, "多签配置", summary) { page = DetailPage.MULTISIG_CONFIG }
                        }
                    }
                }
                DetailPage.ADDRESS -> Page(spacing = 6.dp) {
                    Primary("扫码核验地址", enabled = wallet != null) { startScan(DetailPage.ADDRESS_SCAN) }
                    Spacer(Modifier.height(4.dp))
                    AddressListContent(
                        chain = chain,
                        page = addressPage,
                        rows = rows,
                        pageSize = SessionController.ADDRESS_PAGE_SIZE,
                        pageCount = SessionController.ADDRESS_PAGES,
                        emptyPlaceholder = "正在派生地址…",
                        onChainChange = { chain = it; addressPage = 0 },
                        onPageChange = { addressPage = it },
                        onShowQr = { selectedAddress = it },
                    )
                }
                DetailPage.ACCOUNT_QR -> Page(spacing = 6.dp) {
                    if (export != null) AccountExportContent(export, visible)
                    else Tiny("无法生成账户二维码，请返回后重试。")
                }
                DetailPage.MULTISIG_CONFIG -> Page(foot = {
                    Ghost("扫描并替换多签配置", enabled = !editBusy) { startScan(DetailPage.POLICY_SCAN) }
                }) {
                    if (policy == null) {
                        HintCard("无法读取多签配置。", kind = HintKind.DANGER)
                    } else {
                        Label("多签策略 · ${policy.threshold}-of-${policy.cosigners.size}")
                        policy.cosigners.forEach { cosigner ->
                            val local = cosigner.xpub == profile.account.accountXpub &&
                                cosigner.path == profile.account.derivationPath &&
                                cosigner.fingerprint == profile.account.masterFingerprint
                            CosignerCard(cosigner, if (local) "本机共同签名者" else "共同签名者")
                        }
                        Label("完整多签描述符")
                        Text(
                            policy.descriptor,
                            Modifier.fillMaxWidth(),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = Ink,
                        )
                    }
                }
                DetailPage.ADDRESS_SCAN, DetailPage.POLICY_SCAN -> Page(foot = {
                    if (!permission.granted) Primary(
                        if (permission.blocked) "打开应用设置" else "允许使用相机",
                        onClick = if (permission.blocked) openSettings else requestCamera,
                    )
                    if (scanError != null || scanProgress > 0) Ghost("重新扫描") { startScan(page) }
                }) {
                    Sub(if (page == DetailPage.ADDRESS_SCAN) "扫描比特币地址或 bitcoin: 链接。" else "扫描 BSMS、UR 配置码或带校验和的描述符。")
                    scanError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (permission.granted && visible && scanError == null) {
                        val scanPage = page
                        QrScanPreview(
                            Modifier.fillMaxWidth().height(220.dp).border(1.dp, Soft, RoundedCornerShape(8.dp)),
                            if (scanPage == DetailPage.ADDRESS_SCAN) CameraScanMode.ADDRESS else CameraScanMode.POLICY,
                            scanRevision,
                            onSeed = { it.endImport(); it.close() },
                            onPublic = { result ->
                                when (result) {
                                    is PublicScanResult.Progress -> scanProgress = result.percent
                                    is PublicScanResult.Error -> scanError = result.message
                                    else -> if (scanPage == DetailPage.ADDRESS_SCAN && result is PublicScanResult.Address) {
                                        pendingAddress = result.text
                                        page = DetailPage.ADDRESS_RESULT
                                    } else if (scanPage == DetailPage.POLICY_SCAN) {
                                        val imported = inspectScannedMultisig(profile.account.network, result)
                                        val valid = imported != null && runCatching {
                                            PublicWallet.restore(profile.account.copy(multisigDescriptor = imported.descriptor)).use { }
                                        }.isSuccess
                                        if (valid) { replacement = imported; page = DetailPage.POLICY_REVIEW }
                                        else {
                                            val scannedHint = when (result) {
                                                is PublicScanResult.PolicyUrOutput -> runCatching {
                                                    org.oms.signer.bindings.inspectMultisigAuto("", result.cbor).network
                                                }.getOrNull()
                                                is PublicScanResult.PolicyText -> runCatching {
                                                    org.oms.signer.bindings.detectQrTextNetworkHint(result.text)
                                                }.getOrNull()
                                                is PublicScanResult.Address -> runCatching {
                                                    org.oms.signer.bindings.detectQrTextNetworkHint(result.text)
                                                }.getOrNull()
                                                else -> null
                                            }
                                            scanError = org.oms.signer.session.crossNetworkScanMessage(
                                                profile.account.network,
                                                scannedHint,
                                            ) ?: "配置无效，或与所选钱包账户及网络不一致。"
                                        }
                                    }
                                }
                            },
                            onFailure = { scanError = it },
                            onDrain = session::trackCameraDrain,
                            expectedNetwork = profile.account.network,
                        )
                    }
                    if (scanProgress > 0) Tiny("已接收 $scanProgress%")
                }
                DetailPage.ADDRESS_RESULT -> Page(foot = {
                    Primary("再扫一个") { startScan(DetailPage.ADDRESS_SCAN) }
                    Quiet("返回地址列表", onClick = back)
                }) {
                    val result = lookup
                    when {
                        result == null -> Sub("正在查找…")
                        result.invalid -> {
                            BigMark(Mark.BAD)
                            Sub("不是有效的比特币地址，请重新扫描。")
                        }
                        result.failed -> {
                            BigMark(Mark.BAD)
                            Sub("无法完成地址核验，请重新扫描。")
                        }
                        result.match == null -> {
                            BigMark(Mark.BAD)
                            Sub("未在当前钱包的收款与找零索引 0–199 中找到。请独立核实后再收款。")
                            val detected = runCatching {
                                org.oms.signer.bindings.detectQrTextNetworkHint(result.scanned)
                            }.getOrNull()
                            org.oms.signer.session.crossNetworkScanMessage(profile.account.network, detected)?.let { message ->
                                HintCard(message, kind = HintKind.WARNING)
                            }
                            KeyValue("扫描内容", result.scanned)
                        }
                        else -> {
                            BigMark(Mark.OK)
                            Sub("属于当前钱包")
                            AddressMatchCard(result.match)
                        }
                    }
                }
                DetailPage.POLICY_REVIEW -> replacement?.let { imported ->
                    val scroll = LocalPageScroll.current
                    val atEnd by remember(scroll) { derivedStateOf { scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue } }
                    Page(foot = {
                        Primary("确认并替换配置", enabled = !editBusy && atEnd) {
                            onReplacePolicy(profile.profileId, imported.descriptor)
                            page = DetailPage.OVERVIEW
                        }
                        if (!atEnd) Tiny("向下滚动核对全部签名者。", center = true)
                    }) {
                        Sub("请按每位共同签名者独立提供的信息核对完整公钥、路径和门限。")
                        KeyValue("门限", "${imported.threshold}-of-${imported.cosigners.size}", mono = false)
                        KeyValue("首个收款地址", imported.firstAddress)
                        imported.cosigners.forEach { cosigner ->
                            CosignerCard(cosigner, if (cosigner.xpub == profile.account.accountXpub) "本机共同签名者" else "共同签名者")
                        }
                        Label("完整多签描述符")
                        Text(
                            imported.descriptor,
                            Modifier.fillMaxWidth(),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = Ink,
                        )
                    }
                }
            }
            val index = selectedAddress
            val address = index?.let { rows.getOrNull(it - addressPage * 10) }
            if (index != null && address != null) {
                AddressQrSheet(
                    chain = chain,
                    index = index,
                    address = address,
                    derivationPath = profile.account.derivationPath,
                    visible = visible,
                    onDismiss = { selectedAddress = null },
                )
            }
        }
    }
}
