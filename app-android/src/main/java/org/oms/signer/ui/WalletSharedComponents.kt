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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType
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
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import org.oms.signer.session.validWalletName

internal fun fullNetworkName(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "比特币主网" else "Signet 测试网"

/** Shared P07/P08 wallet face. Keep its default height and visible fields identical in both views. */
@Composable internal fun WalletProfileCardFace(
    profile: WalletProfile,
    signerLabel: String,
    modifier: Modifier = Modifier,
    overlapsCardBehind: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val finish = WalletCardFinishes[profile.colorSlot]
    val fingerprint = profile.account.masterFingerprint.uppercase(Locale.ROOT)
    val clickModifier = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
    CardFace(
        finish = finish,
        model = profile.signerBinding.cardModel,
        modifier = modifier.heightIn(min = 188.dp).then(clickModifier),
        overlapsCardBehind = overlapsCardBehind,
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 188.dp).padding(horizontal = 15.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.weight(1f)) {
                    CardFaceHeading(profile.name, walletProfileModeLabel(profile), profile.signerBinding.cardModel, finish)
                }
                Text(
                    fingerprint.chunked(4).joinToString(" "),
                    Modifier
                        .clip(AppShape.Pill)
                        .background(if (finish.light) Color.White.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.10f))
                        .border(1.dp, finish.edge, AppShape.Pill)
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                        .semantics { contentDescription = fingerprint },
                    color = finish.foreground,
                    style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, letterSpacing = 1.sp),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        walletProfileAddressType(profile),
                        style = AppText.Secondary,
                        color = finish.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        profile.account.derivationPath,
                        style = AppText.Caption.copy(fontFamily = FontFamily.Monospace),
                        color = finish.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    signerLabel,
                    Modifier.weight(0.62f, fill = false),
                    style = AppText.Caption,
                    color = finish.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                )
            }
        }
    }
}

private fun walletProfileModeLabel(profile: WalletProfile): String {
    if (profile.kind != WalletProfileKind.MultiSig) return "单签"
    val descriptor = profile.account.multisigDescriptor ?: return "多签 · 待导入配置"
    val threshold = Regex("sortedmulti\\((\\d+),").find(descriptor)?.groupValues?.getOrNull(1)
        ?: return "多签"
    return "$threshold-of-${descriptor.count { it == '[' }} 多签"
}

private fun walletProfileAddressType(profile: WalletProfile): String = when (profile.scriptType) {
    org.oms.signer.bindings.AccountType.P2PKH -> "传统格式 · P2PKH"
    org.oms.signer.bindings.AccountType.P2SH_P2WPKH -> "嵌套隔离见证 · P2SH-P2WPKH"
    org.oms.signer.bindings.AccountType.P2WPKH -> "原生隔离见证 · P2WPKH"
    org.oms.signer.bindings.AccountType.P2TR -> "Taproot · P2TR"
    org.oms.signer.bindings.AccountType.P2WSH -> "原生隔离见证 · P2WSH"
    org.oms.signer.bindings.AccountType.P2SH_MULTISIG -> "传统多签 · P2SH"
    org.oms.signer.bindings.AccountType.P2SH_P2WSH -> "嵌套多签 · P2SH-P2WSH"
}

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
                    color = TextTertiary,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                )
                GroupedAddress(address, Modifier.weight(1f), size = 14.sp)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SurfaceWhite)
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
        Text("$first – ${first + pageSize - 1}", style = AppText.Secondary, color = TextSecondary)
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
        Title("${if (chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 $index", center = true)
        if (chain == AddressChain.CHANGE) {
            HintCard("这是内部找零地址，日常收款请使用收款地址", kind = HintKind.WARNING)
        }
        if (visible) {
            QrFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = "地址二维码", height = minOf(220.dp, qrSize()),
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
        KeyValue("钱包指纹", cosigner.fingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" "))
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
                "查看多签钱包描述符",
                style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                color = DeepInk,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (expanded) "收起" else "展开", style = AppText.Caption, color = TextSecondary)
                DisclosureChevron(expanded)
            }
        }
        if (expanded) {
            if (checksum.isNotEmpty()) {
                KeyValue("描述符校验和", checksum)
            }
            StackedMonoValue("完整多签描述符", descriptor)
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
    }
    imported.cosigners.forEachIndexed { index, cosigner ->
        CosignerCard(cosigner = cosigner, index = index, isLocal = isLocal(cosigner))
    }
    CollapsibleRawMultisigDescriptor(imported.descriptor)
    if (sessionOnlyNote != null) {
        Tiny(sessionOnlyNote)
    }
}

/** S07 confirmation shared by saved and temporary wallets without taking ownership of routing. */
@Composable internal fun MultisigPolicyRiskSheet(
    onDismiss: () -> Unit,
    onImportPolicy: () -> Unit,
    onContinueLimitedVerification: () -> Unit,
) {
    Sheet(onDismiss = onDismiss) {
        Title("尚未导入多签配置", center = true)
        Sub(
            "本机无法确认其他共同签名者及找零归属。继续后只能有限验证，所有输出均按对外付款展示。请逐项核对。",
            center = true,
        )
        Primary("导入多签配置", onClick = onImportPolicy)
        Ghost("了解风险，继续扫描", onClick = onContinueLimitedVerification)
        Quiet("取消", onClick = onDismiss)
    }
}

private enum class WalletManagementStage { MENU, RENAME, REMOVE }

/** Shared S03 menu and its rename/remove confirmations for the wallet list and P08. */
@Composable internal fun WalletManagementSheets(
    profile: WalletProfile,
    signerLabel: String,
    busy: Boolean,
    onRename: (java.util.UUID, String) -> Unit,
    onRemove: (java.util.UUID) -> Unit,
    onDismiss: () -> Unit,
) {
    var stage by remember(profile.profileId) { mutableStateOf(WalletManagementStage.MENU) }
    var renameInput by remember(profile.profileId) { mutableStateOf(profile.name) }
    when (stage) {
        WalletManagementStage.MENU -> Sheet(onDismiss = onDismiss) {
            Title(profile.name, center = true)
            val fingerprint = profile.account.masterFingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")
            Sub("$fingerprint · $signerLabel", center = true)
            SubtleCard(spacing = 0.dp) {
                WalletManagementActionRow(
                    icon = IconKind.EDIT,
                    title = "重命名",
                    subtitle = "修改本机上的钱包名称",
                    enabled = !busy,
                ) {
                    renameInput = profile.name
                    stage = WalletManagementStage.RENAME
                }
                Divider()
                WalletManagementActionRow(
                    icon = IconKind.TRASH,
                    title = "移除",
                    subtitle = "仅从本机移除钱包记录，不影响卡内密钥",
                    danger = true,
                    enabled = !busy,
                ) {
                    stage = WalletManagementStage.REMOVE
                }
            }
            Quiet("取消", onClick = onDismiss)
        }
        WalletManagementStage.RENAME -> Sheet(onDismiss = onDismiss) {
            Title("重命名钱包", center = true)
            AppTextField(
                value = renameInput,
                onValueChange = { value ->
                    if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) renameInput = value
                },
                label = "钱包名称",
                maxLength = 32,
                placeholder = "输入钱包名称",
                enabled = !busy,
            )
            Primary("保存", enabled = !busy && validWalletName(renameInput.trim())) {
                onRename(profile.profileId, renameInput.trim())
                onDismiss()
            }
            Quiet("取消", onClick = onDismiss)
        }
        WalletManagementStage.REMOVE -> Sheet(onDismiss = onDismiss) {
            Title("移除「${profile.name}」？", center = true)
            Sub(
                "将从这台手机移除「${profile.name}」的公开资料。卡内的钱包与链上资金不会受到任何影响，随时可重新贴卡添加。",
                center = true,
            )
            DangerPrimary("移除钱包", enabled = !busy) {
                onRemove(profile.profileId)
                onDismiss()
            }
            Quiet("取消", onClick = onDismiss)
        }
    }
}

@Composable
private fun WalletManagementActionRow(
    icon: IconKind,
    title: String,
    subtitle: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val foreground = if (danger) DangerFg else DeepInk
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(35.dp).clip(AppShape.Control).background(if (danger) DangerBg else Soft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (danger) DangerFg else DeepInk, size = 18.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = AppText.BodyStrong, color = if (enabled) foreground else TextSecondary)
            Text(subtitle, style = AppText.Secondary, color = TextSecondary)
        }
        Icon(IconKind.CHEVRON, TextTertiary, size = 16.dp)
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

internal val AccountExportMode.urType: String
    get() = when (this) {
        AccountExportMode.UR_ACCOUNT -> "crypto-account"
        AccountExportMode.UR_HDKEY -> "crypto-hdkey"
        AccountExportMode.TEXT -> "crypto-account"
    }

internal fun defaultAccountExportMode(accountType: AccountType): AccountExportMode =
    if (accountType.isMultisig) AccountExportMode.UR_HDKEY else AccountExportMode.UR_ACCOUNT

internal fun AccountExportMode.cbor(data: AccountExportView): ByteArray? = when (this) {
    AccountExportMode.UR_ACCOUNT -> accountCbor(data)
    AccountExportMode.UR_HDKEY -> hdkeyCbor(data)
    AccountExportMode.TEXT -> null
}

/** Unified account export page shared by saved wallet details and temporary sessions. */
@Composable internal fun AccountExportPage(
    data: AccountExportView,
    visible: Boolean,
    onDone: () -> Unit,
    onImportPolicy: (() -> Unit)? = null,
    onReusePolicy: (() -> Unit)? = null,
) {
    Page(spacing = 6.dp, foot = {
        when {
            onImportPolicy != null -> Primary("扫码导入多签配置", onClick = onImportPolicy)
            onReusePolicy != null -> Primary("用此公钥再建一个多签钱包", onClick = onReusePolicy)
        }
        Ghost("完成", onClick = onDone)
    }) {
        AccountExportContent(data, visible)
    }
}

@Composable internal fun AccountExportContent(data: AccountExportView, visible: Boolean) {
    var mode by remember(data) {
        mutableStateOf(defaultAccountExportMode(data.accountType))
    }
    var density by remember(data) { mutableIntStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var failed by remember(data) { mutableStateOf(false) }
    var showQrControls by remember(data) { mutableStateOf(false) }
    var showFallbackControls by remember(data) { mutableStateOf(false) }
    var frameCurrent by remember(data, mode, density) { mutableIntStateOf(1) }
    var frameTotal by remember(data, mode, density) { mutableIntStateOf(1) }
    val cbor = remember(data, mode) { mode.cbor(data) }
    val urType = mode.urType
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val height = minOf(204.dp, qrSize(280.dp * LocalDensity.current.fontScale))
        Tiny(accountExportUse(mode), center = true)
        if (failed) {
            Sub("二维码生成失败，请返回钱包后重试。", center = true)
        } else if (visible) {
            QrFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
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
            Tiny(
                when (mode) {
                    AccountExportMode.UR_ACCOUNT -> "UR · crypto-account"
                    AccountExportMode.UR_HDKEY -> "UR · crypto-hdkey"
                    AccountExportMode.TEXT -> "单张文本码"
                },
                center = true,
            )
        }
        SubtleCard(spacing = 2.dp) {
            KeyValue("地址类型", accountTypeName(data.accountType), mono = false)
            KeyValue("指纹路径", data.origin)
            StackedMonoValue("扩展公钥 (xpub)", data.xpub)
        }
        if (data.accountType.isMultisig) {
            Tiny("此二维码只包含本机共同签名者公钥。", center = true)
        }
        SubtleCard {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { showFallbackControls = !showFallbackControls }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "观察钱包无法识别？切换备用格式与调节速度",
                    style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                    color = DeepInk,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (showFallbackControls) "收起" else "展开", style = AppText.Caption, color = TextSecondary)
                    DisclosureChevron(showFallbackControls)
                }
            }
            if (showFallbackControls) {
                Segmented(listOf("crypto-account", "crypto-hdkey", "单张文本码"), mode.ordinal) {
                    mode = AccountExportMode.entries[it]
                    paused = false
                    failed = false
                }
                if (mode != AccountExportMode.TEXT) {
                    TextButton(onClick = { showQrControls = !showQrControls }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                if (showQrControls) "收起二维码调节" else "调节二维码密度与速度",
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
        }
    }
}

private fun accountExportUse(mode: AccountExportMode): String = when (mode) {
    AccountExportMode.UR_ACCOUNT -> "适用于 Sparrow、BlueWallet 等主流观察钱包"
    AccountExportMode.UR_HDKEY -> "适用于支持 HDKey 的观察钱包"
    AccountExportMode.TEXT -> "单张静态码适合摄像头对焦较慢的设备"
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
