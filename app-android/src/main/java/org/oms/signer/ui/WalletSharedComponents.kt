package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PolicyCosignerView
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.QrPlayer
import org.oms.signer.qr.accountCbor
import org.oms.signer.qr.formatQrFrameProgress
import org.oms.signer.qr.hdkeyCbor
import org.oms.signer.qr.isMultisig
import org.oms.signer.session.crossNetworkScanMessage

internal fun fullNetworkName(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "比特币主网" else "Signet 测试网"

/**
 * Shared receive/change address list with segmented chain switcher, aligned 00–199 indices,
 * full-row tap target with 48dp QR button cue, and pagination footer.
 */
@Composable internal fun AddressListContent(
    chain: AddressChain,
    page: Int,
    rows: List<String>,
    pageSize: Int,
    pageCount: Int,
    enabled: Boolean = true,
    emptyPlaceholder: String? = null,
    onChainChange: (AddressChain) -> Unit,
    onPageChange: (Int) -> Unit,
    onShowQr: (Int) -> Unit,
) {
    val first = page * pageSize
    Segmented(listOf("收款地址", "找零地址"), if (chain == AddressChain.RECEIVE) 0 else 1, enabled = enabled) {
        onChainChange(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((offset, address) in rows.withIndex()) {
            val index = first + offset
            val formattedIndex = index.toString().padStart(2, '0')
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = "显示地址 $index 二维码") {
                        onShowQr(index)
                    }
                    .semantics { contentDescription = "显示地址 $index 二维码" }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    formattedIndex,
                    modifier = Modifier.width(34.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = Faint,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                )
                GroupedAddress(address, Modifier.weight(1f), size = 14.sp)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(PaperWhite)
                        .border(1.dp, Line, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(IconKind.QR, size = 18.dp)
                }
            }
        }
    }
    if (rows.isEmpty() && emptyPlaceholder != null) Tiny(emptyPlaceholder)
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Chip("上一页", enabled = enabled && page > 0) {
                onPageChange(page - 1)
            }
        }
        Text("$first – ${first + pageSize - 1}", style = AppText.Secondary, color = Mid)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Chip("下一页", enabled = enabled && page < pageCount - 1) {
                onPageChange(page + 1)
            }
        }
    }
}

@Composable internal fun AddressQrSheet(
    chain: AddressChain,
    index: Int,
    address: String,
    derivationPath: String,
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    val chainNum = if (chain == AddressChain.RECEIVE) 0 else 1
    Sheet(onDismiss = onDismiss) {
        Label("${if (chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 $index")
        if (chain == AddressChain.CHANGE) {
            HintCard("这是内部找零地址，日常收款请使用收款地址", kind = HintKind.WARNING)
        }
        if (visible) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = "地址二维码", height = minOf(240.dp, qrSize()),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
        Tiny("$derivationPath/$chainNum/$index", center = true, mono = true)
        Spacer(Modifier.height(8.dp))
        Ghost("关闭", onClick = onDismiss)
    }
}

internal enum class AddressResultStatus { LOADING, INVALID, FAILED, NOT_FOUND, MATCHED }

internal fun classifyAddressResult(
    loading: Boolean,
    invalid: Boolean,
    failed: Boolean,
    match: AddressMatch?,
): AddressResultStatus = when {
    loading -> AddressResultStatus.LOADING
    invalid -> AddressResultStatus.INVALID
    failed -> AddressResultStatus.FAILED
    match != null -> AddressResultStatus.MATCHED
    else -> AddressResultStatus.NOT_FOUND
}

/** Unified centered address verification result shared by saved wallet details and temporary sessions. */
@Composable internal fun AddressVerificationResultContent(
    loading: Boolean,
    invalid: Boolean,
    failed: Boolean,
    address: String?,
    match: AddressMatch?,
    expectedNetwork: AppNetwork,
    detectedNetworkHint: AppNetwork?,
    accountPath: String? = null,
) {
    val status = classifyAddressResult(loading, invalid, failed, match)
    val networkLabel = fullNetworkName(expectedNetwork)
    when (status) {
        AddressResultStatus.LOADING -> {
            Title("地址核验", center = true)
            Sub("正在查找…", center = true)
        }
        AddressResultStatus.INVALID -> {
            BigMark(Mark.BAD)
            Title("不是有效的地址", center = true)
            Sub("请扫描比特币地址或 bitcoin: 链接。", center = true)
        }
        AddressResultStatus.FAILED -> {
            BigMark(Mark.BAD)
            Title("无法完成地址核验", center = true)
            Sub("核验过程出错，请重新扫描。", center = true)
        }
        AddressResultStatus.MATCHED -> {
            val found = match ?: return
            BigMark(Mark.OK)
            Title("属于当前钱包", center = true)
            Sub("已匹配当前账户派生地址，可安全用于核对。", center = true)
            Spacer(Modifier.height(6.dp))
            AddressMatchCard(
                match = found,
                networkLabel = networkLabel,
                networkTitle = "当前网络",
            )
        }
        AddressResultStatus.NOT_FOUND -> {
            BigMark(Mark.BAD)
            Title("未在已查范围内找到", center = true)
            val scope = accountPath?.let { "当前账户（$it）" } ?: "当前账户"
            Sub(
                "已检查${scope}收款与找零地址索引 0–199。该地址可能属于其他账户或更高索引，在未独立核实前请勿向此地址收款。",
                center = true,
            )
            crossNetworkScanMessage(expectedNetwork, detectedNetworkHint)?.let { message ->
                Spacer(Modifier.height(6.dp))
                HintCard(message, kind = HintKind.WARNING)
            }
            Spacer(Modifier.height(6.dp))
            SubtleCard {
                KeyValue("当前网络", networkLabel, mono = false)
            }
            address?.let { StackedMonoValue("扫描到的地址", it) }
        }
    }
}

internal fun isLocalCosigner(
    cosigner: PolicyCosignerView,
    localFingerprint: String?,
    localPath: String?,
    localXpub: String?,
): Boolean {
    if (localXpub != null) {
        val xpubMatches = cosigner.xpub == localXpub
        val pathMatches = localPath == null || cosigner.path == localPath
        val fpMatches = localFingerprint == null || cosigner.fingerprint.equals(localFingerprint, ignoreCase = true)
        return xpubMatches && pathMatches && fpMatches
    }
    if (localFingerprint != null && localPath != null) {
        return cosigner.fingerprint.equals(localFingerprint, ignoreCase = true) && cosigner.path == localPath
    }
    return false
}

@Composable internal fun CosignerCard(
    cosigner: PolicyCosignerView,
    index: Int? = null,
    isLocal: Boolean = false,
) {
    SubtleCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (index != null) "共同签名者 ${index + 1}" else "共同签名者",
                style = AppText.BodyStrong,
                color = DeepInk,
            )
            if (isLocal) {
                StatusBadge(
                    "本机",
                    color = SuccessFg,
                    backgroundColor = SuccessBg,
                    borderColor = SuccessBorder,
                    icon = IconKind.CHECK,
                )
            }
        }
        KeyValue("钱包指纹", cosigner.fingerprint.uppercase(Locale.ROOT))
        KeyValue("派生路径", cosigner.path)
        StackedMonoValue("账户 xpub", cosigner.xpub)
    }
}

@Composable internal fun CollapsibleRawMultisigDescriptor(descriptor: String) {
    var expanded by remember(descriptor) { mutableStateOf(false) }
    val checksum = descriptor.substringAfterLast('#', missingDelimiterValue = "")
    SubtleCard {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "查看原始多签配置",
                style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                color = DeepInk,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (expanded) "收起" else "展开", style = AppText.Caption, color = TextSecondary)
                Icon(if (expanded) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, TextSecondary, size = 14.dp)
            }
        }
        if (expanded) {
            Divider()
            if (checksum.isNotEmpty()) {
                KeyValue("描述符校验和", checksum)
            }
            StackedMonoValue("完整多签描述符", descriptor)
        }
    }
}

/** Differences between the saved multisig policy and a scanned replacement. */
internal data class MultisigPolicyDiff(
    val oldThreshold: UInt,
    val oldCount: Int,
    val newThreshold: UInt,
    val newCount: Int,
    val added: List<PolicyCosignerView>,
    val removed: List<PolicyCosignerView>,
) {
    val thresholdChanged: Boolean get() = oldThreshold != newThreshold || oldCount != newCount
    val identical: Boolean get() = !thresholdChanged && added.isEmpty() && removed.isEmpty()
}

internal fun multisigPolicyDiff(old: ImportedMultisigView, new: ImportedMultisigView): MultisigPolicyDiff {
    fun key(c: PolicyCosignerView) = Triple(c.fingerprint.lowercase(), c.path, c.xpub)
    val oldKeys = old.cosigners.map(::key).toSet()
    val newKeys = new.cosigners.map(::key).toSet()
    return MultisigPolicyDiff(
        oldThreshold = old.threshold,
        oldCount = old.cosigners.size,
        newThreshold = new.threshold,
        newCount = new.cosigners.size,
        added = new.cosigners.filter { key(it) !in oldKeys },
        removed = old.cosigners.filter { key(it) !in newKeys },
    )
}

/** Old-versus-new summary shown before replacing a saved multisig policy. */
@Composable internal fun MultisigPolicyDiffCard(diff: MultisigPolicyDiff) {
    SubtleCard {
        KeyValue(
            "签名门限",
            if (diff.thresholdChanged) {
                "${diff.oldThreshold}-of-${diff.oldCount} → ${diff.newThreshold}-of-${diff.newCount}（已变化）"
            } else {
                "${diff.newThreshold}-of-${diff.newCount}（未变化）"
            },
            mono = false,
        )
        if (diff.identical) {
            KeyValue("签名者", "与当前配置完全相同，无需替换", mono = false)
        } else {
            diff.removed.forEach { KeyValue("移除签名者", "${it.fingerprint} · ${it.path}") }
            diff.added.forEach { KeyValue("新增签名者", "${it.fingerprint} · ${it.path}") }
            if (diff.added.isEmpty() && diff.removed.isEmpty()) {
                KeyValue("签名者", "未变化", mono = false)
            }
        }
    }
}

/** Unified structured multisig policy review shared across workbench, wallet detail, and temporary sessions. */
@Composable internal fun MultisigPolicyReviewContent(
    imported: ImportedMultisigView,
    network: AppNetwork,
    intro: String = "请按每位共同签名者独立提供的信息核对门限、完整路径与账户 xpub。",
    sessionOnlyNote: String? = null,
    isLocal: (PolicyCosignerView) -> Boolean = { false },
) {
    Sub(intro)
    SubtleCard {
        KeyValue("网络", fullNetworkName(network), mono = false)
        KeyValue("签名门限", "${imported.threshold}-of-${imported.cosigners.size} 多签", mono = false)
        StackedMonoValue("首个收款地址", imported.firstAddress)
    }
    imported.cosigners.forEachIndexed { index, cosigner ->
        CosignerCard(cosigner = cosigner, index = index, isLocal = isLocal(cosigner))
    }
    CollapsibleRawMultisigDescriptor(imported.descriptor)
    if (sessionOnlyNote != null) {
        Tiny(sessionOnlyNote)
    }
}

@Composable internal fun AddressMatchCard(
    match: AddressMatch,
    walletName: String? = null,
    networkLabel: String? = null,
    networkTitle: String = "网络",
) {
    SubtleCard {
        walletName?.let { KeyValue("钱包", it, mono = false) }
        networkLabel?.let { KeyValue(networkTitle, it, mono = false) }
        KeyValue("地址类型", "${if (match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${match.index}", mono = false)
        KeyValue("派生路径", match.path)
    }
    Spacer(Modifier.height(8.dp))
    Label("核验地址")
    GroupedAddress(match.address, Modifier.fillMaxWidth(), size = 15.sp)
}

internal enum class AccountExportMode { UR_ACCOUNT, UR_HDKEY, TEXT }

internal val WATCH_ONLY_PAIRING_GUIDE = listOf(
    "Sparrow：文件 → 新建钱包 → 已连接硬件钱包 → 扫描",
    "BlueWallet：新建钱包 → 导入钱包 → 扫描或导入文件",
    "Nunchuk：添加密钥 → 通过二维码添加（Air-gapped）",
)

/** Unified account export page shared by saved wallet details and temporary sessions. */
@Composable internal fun AccountExportPage(
    data: AccountExportView,
    visible: Boolean,
    onDone: () -> Unit,
) {
    Page(spacing = 6.dp, foot = { Ghost("完成", onClick = onDone) }) {
        AccountExportContent(data, visible)
    }
}

@Composable internal fun AccountExportContent(data: AccountExportView, visible: Boolean) {
    var mode by remember(data) { mutableStateOf(AccountExportMode.UR_ACCOUNT) }
    var density by remember(data) { mutableIntStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var failed by remember(data) { mutableStateOf(false) }
    var showQrControls by remember(data) { mutableStateOf(false) }
    var showPairingGuide by remember(data) { mutableStateOf(false) }
    var frameCurrent by remember(data, mode, density) { mutableIntStateOf(1) }
    var frameTotal by remember(data, mode, density) { mutableIntStateOf(1) }
    val cbor = remember(data, mode) {
        when (mode) {
            AccountExportMode.UR_ACCOUNT -> accountCbor(data)
            AccountExportMode.UR_HDKEY -> hdkeyCbor(data)
            AccountExportMode.TEXT -> null
        }
    }
    val urType = if (mode == AccountExportMode.UR_HDKEY) "crypto-hdkey" else "crypto-account"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val height = qrSize(230.dp * LocalDensity.current.fontScale)
        Segmented(listOf("通用动态码", "纯公钥码", "单张文本码"), mode.ordinal) {
            mode = AccountExportMode.entries[it]
            paused = false
            failed = false
        }
        if (failed) {
            Sub("二维码生成失败，请返回钱包后重试。", center = true)
        } else if (visible) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    type = urType,
                    cbor = cbor,
                    text = if (mode == AccountExportMode.TEXT) data.text else null,
                    density = density,
                    paused = paused,
                    interval = interval,
                    onFrame = {},
                    onFailure = { failed = true },
                    height = height,
                    onFrameProgress = { current, total ->
                        frameCurrent = current
                        frameTotal = total
                    },
                )
            }
            Tiny(
                if (mode == AccountExportMode.TEXT) formatQrFrameProgress(1, 1)
                else formatQrFrameProgress(frameCurrent, frameTotal),
                center = true,
            )
        }
        Tiny(
            when (mode) {
                AccountExportMode.UR_ACCOUNT -> "适用于 Sparrow、BlueWallet 等主流观察钱包"
                AccountExportMode.UR_HDKEY -> "适用于需要纯公钥 (HDKey) 格式的观察钱包"
                AccountExportMode.TEXT -> "单张静态二维码，适合摄像头对焦较慢的设备"
            },
            center = true,
        )
        Tiny("${accountTypeName(data.accountType)} · ${data.origin}", center = true, mono = true)
        if (data.accountType.isMultisig) {
            Tiny("此二维码只包含本机共同签名者公钥。", center = true)
        }
        if (mode != AccountExportMode.TEXT) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { showQrControls = !showQrControls }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (showQrControls) "收起二维码调节" else "电脑扫不出？调节二维码密度与速度",
                            style = AppText.Secondary,
                            color = TextSecondary,
                        )
                        Icon(if (showQrControls) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, TextSecondary, size = 14.dp)
                    }
                }
                if (showQrControls) {
                    QrControls(
                        density, paused, interval,
                        onDensity = { density = it; failed = false },
                        onPause = { paused = !paused },
                        onInterval = { interval = if (interval == 200L) 500L else 200L },
                    )
                }
            }
        }
        SubtleCard {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { showPairingGuide = !showPairingGuide }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "观察钱包扫码导入路径",
                    style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                    color = DeepInk,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (showPairingGuide) "收起" else "展开", style = AppText.Caption, color = TextSecondary)
                    Icon(if (showPairingGuide) IconKind.CHEVRON_UP else IconKind.CHEVRON_DOWN, TextSecondary, size = 14.dp)
                }
            }
            if (showPairingGuide) {
                Divider()
                WATCH_ONLY_PAIRING_GUIDE.forEach { step ->
                    Text(step, style = AppText.Secondary, color = TextSecondary)
                }
            }
        }
    }
}

internal fun inspectScannedMultisig(network: AppNetwork, result: PublicScanResult): ImportedMultisigView? {
    val text = when (result) {
        is PublicScanResult.PolicyText -> result.text
        is PublicScanResult.Address -> result.text
        else -> ""
    }
    val bytes = (result as? PublicScanResult.PolicyUrOutput)?.cbor ?: byteArrayOf()
    return runCatching { inspectMultisig(network, text, bytes) }.getOrNull()
}
