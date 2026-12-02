package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
                        color = finish.secondary,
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
                Row(
                    Modifier
                        .weight(0.62f, fill = false)
                        .clip(AppShape.Pill)
                        .background(if (finish.light) Color.White.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.10f))
                        .border(1.dp, finish.edge, AppShape.Pill)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(IconKind.CARD, finish.foreground, size = 12.dp)
                    Text(
                        signerLabel,
                        style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = finish.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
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
    SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
        for ((offset, address) in rows.withIndex()) {
            val index = first + offset
            val formattedIndex = index.toString().padStart(2, '0')
            if (offset > 0) Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = "显示地址 $index 二维码") {
                        onShowQr(index)
                    }
                    .semantics { contentDescription = "显示地址 $index 二维码" }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(AppShape.Small)
                        .background(InfoBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        formattedIndex,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = BrandBlue,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                GroupedAddress(address, Modifier.weight(1f), size = 14.sp)
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(AppShape.Small)
                        .background(IconWellBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(IconKind.QR, DeepInk, size = 16.dp)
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
        if (visible) {
            QrFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = "地址二维码", height = minOf(220.dp, qrSize()),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
        Tiny("$derivationPath/$chainNum/$index", center = true, mono = true)
        Spacer(Modifier.height(4.dp))
        Quiet("关闭", onClick = onDismiss)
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
            HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
            Title("不是有效的比特币地址", center = true)
            Sub("请扫描有效的比特币地址或 bitcoin: 收款码。", center = true)
        }
        AddressResultStatus.FAILED -> {
            HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
            Title("无法完成地址核验", center = true)
            Sub("核验过程出错，请重新扫描。", center = true)
        }
        AddressResultStatus.MATCHED -> {
            val found = match ?: return
            HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
            Title("地址属于本钱包", center = true)
            Sub("这是本钱包的收款地址，可以放心用于收款。", center = true)
            Spacer(Modifier.height(6.dp))
            AddressMatchCard(
                match = found,
                networkLabel = networkLabel,
                networkTitle = "当前网络",
            )
        }
        AddressResultStatus.NOT_FOUND -> {
            if (detectedNetworkHint != null && detectedNetworkHint != expectedNetwork) {
                HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                Title("地址所属网络与当前不符", center = true)
                Sub("该地址属于${fullNetworkName(detectedNetworkHint)}，与当前钱包的${networkLabel}不一致。", center = true)
                Spacer(Modifier.height(6.dp))
                SubtleCard(spacing = 0.dp) {
                    KeyValue("当前网络", networkLabel, mono = false)
                    Hairline()
                    KeyValue("地址网络", fullNetworkName(detectedNetworkHint), mono = false)
                }
                address?.let {
                    Spacer(Modifier.height(6.dp))
                    SubtleCard {
                        StackedMonoValue("扫描地址", it)
                    }
                }
            } else {
                HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                Title("未找到这个地址", center = true)
                val scope = accountPath?.let { "当前账户（$it）" } ?: "本钱包"
                Sub(
                    "已核查${scope}收款与找零地址的前 200 个（索引 0–199）。确认归属前请勿用于收款。",
                    center = true,
                )
                Spacer(Modifier.height(6.dp))
                SubtleCard {
                    KeyValue("当前网络", networkLabel, mono = false)
                    address?.let {
                        Hairline()
                        StackedMonoValue("扫描地址", it)
                    }
                }
                Spacer(Modifier.height(6.dp))
                HintCard(
                    "常见原因：地址索引超过 199、属于其他账户编号（如 #1），或不是本钱包的地址。",
                    kind = HintKind.INFO,
                )
            }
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
    localLabel: String = "本机",
) {
    val formattedFp = cosigner.fingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")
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
                Text(
                    localLabel,
                    style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold),
                    color = OfflineGreen,
                )
            }
        }
        Text(
            "钱包指纹 $formattedFp · ${cosigner.path}",
            style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace),
            color = TextSecondary,
        )
        StackedMonoValue("账户 xpub", cosigner.xpub)
    }
}

@Composable internal fun CollapsibleRawMultisigDescriptor(descriptor: String) {
    var expanded by remember(descriptor) { mutableStateOf(false) }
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
                style = AppText.BodyStrong,
                color = DeepInk,
            )
            DisclosureChevron(expanded)
        }
        if (expanded) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(AppShape.Control)
                    .background(IconWellBg)
                    .padding(12.dp),
            ) {
                Text(
                    descriptor,
                    style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp),
                    color = DeepInk,
                )
            }
        }
    }
}

/** Unified structured multisig policy review shared across workbench, wallet detail, and temporary sessions. */
@Composable internal fun MultisigPolicyReviewContent(
    imported: ImportedMultisigView,
    network: AppNetwork,
    intro: String = "",
    sessionOnlyNote: String? = null,
    showNetworkRow: Boolean = true,
    localLabel: String = "本机",
    isLocal: (PolicyCosignerView) -> Boolean = { false },
) {
    if (showNetworkRow) {
        SubtleCard(spacing = 0.dp) {
            KeyValue("网络", fullNetworkName(network), mono = false)
            Hairline()
            KeyValue("签名门限", "${imported.threshold}-of-${imported.cosigners.size} 多签 · 原生隔离见证 P2WSH", mono = false)
        }
    } else {
        SubtleCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("签名门限", style = AppText.Caption, color = TextTertiary)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("${imported.threshold}-of-${imported.cosigners.size}", style = AppText.H2, color = DeepInk)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (i in 0 until imported.cosigners.size) {
                                val active = i < imported.threshold.toInt()
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(AppShape.Pill)
                                        .background(if (active) BrandBlue else Color.Transparent)
                                        .then(
                                            if (active) Modifier
                                            else Modifier.border(1.5.dp, TextTertiary, AppShape.Pill),
                                        ),
                                )
                            }
                        }
                    }
                }
                Box(
                    Modifier
                        .width(1.dp)
                        .height(42.dp)
                        .background(Hair),
                )
                Column(
                    Modifier.weight(1f).padding(start = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("地址格式", style = AppText.Caption, color = TextTertiary)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("原生隔离见证", style = AppText.BodyStrong, color = DeepInk)
                        Text("P2WSH", style = AppText.Caption, color = TextSecondary)
                    }
                }
            }
        }
    }
    imported.cosigners.forEachIndexed { index, cosigner ->
        CosignerCard(
            cosigner = cosigner,
            index = index,
            isLocal = isLocal(cosigner),
            localLabel = localLabel,
        )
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
            "当前尚未导入多签配置，本机无法确认其他共同签名者及找零归属。",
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
                Hairline(46.dp)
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
                "仅从本机移除该钱包记录，硬件卡内的密钥与链上资产不受影响。",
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
            Modifier.size(35.dp).clip(AppShape.Small).background(if (danger) DangerBg else IconWellBg),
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
    SubtleCard(spacing = 0.dp) {
        var needsDivider = false
        walletName?.let {
            KeyValue("钱包", it, mono = false)
            needsDivider = true
        }
        networkLabel?.let {
            if (needsDivider) Hairline()
            KeyValue(networkTitle, it, mono = false)
            needsDivider = true
        }
        if (needsDivider) Hairline()
        KeyValue("地址类型", "${if (match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${match.index}", mono = false)
        Hairline()
        KeyValue("派生路径", match.path)
    }
    Spacer(Modifier.height(8.dp))
    SubtleCard {
        Text("扫描地址", style = AppText.Caption, color = TextTertiary)
        GroupedAddress(match.address, Modifier.fillMaxWidth(), size = 15.sp)
    }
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
    val hasPrimaryAction = onImportPolicy != null || onReusePolicy != null
    Page(spacing = 6.dp, foot = {
        when {
            onImportPolicy != null -> Primary("导入多签配置", icon = IconKind.QR, onClick = onImportPolicy)
            onReusePolicy != null -> Primary("再用此公钥新建多签钱包", icon = IconKind.QR, onClick = onReusePolicy)
        }
        if (hasPrimaryAction) {
            Quiet("返回钱包", onClick = onDone)
        } else {
            Primary("完成", onClick = onDone)
        }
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
    val formatLabel = when (mode) {
        AccountExportMode.UR_ACCOUNT -> "UR Crypto-Account 动态码"
        AccountExportMode.UR_HDKEY -> "UR Crypto-HDKey 动态码"
        AccountExportMode.TEXT -> "静态文本码"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val height = minOf(204.dp, qrSize(280.dp * LocalDensity.current.fontScale))
        Sub(
            if (data.accountType.isMultisig) "请用观察钱包扫描二维码加入多签" else "请用观察钱包扫描二维码导入账户",
            center = true,
        )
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
                if (mode != AccountExportMode.TEXT && frameTotal > 1) {
                    "$formatLabel · ${formatQrFrameProgress(frameCurrent, frameTotal)}"
                } else {
                    formatLabel
                },
                center = true,
            )
        }
        SubtleCard(spacing = 8.dp) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(accountTypeName(data.accountType), style = AppText.BodyStrong, color = DeepInk)
                Text(
                    data.origin,
                    style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                    color = TextSecondary,
                )
            }
            Hairline()
            StackedMonoValue("扩展公钥 (xpub)", data.xpub)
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
                    "切换导出格式与速度",
                    style = AppText.BodyStrong,
                    color = DeepInk,
                )
                DisclosureChevron(showFallbackControls)
            }
            if (showFallbackControls) {
                Text("导出格式", style = AppText.Caption, color = TextTertiary)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Chip("Crypto-Account", selected = mode == AccountExportMode.UR_ACCOUNT) {
                        mode = AccountExportMode.UR_ACCOUNT
                        paused = false
                        failed = false
                    }
                    Chip("Crypto-HDKey", selected = mode == AccountExportMode.UR_HDKEY) {
                        mode = AccountExportMode.UR_HDKEY
                        paused = false
                        failed = false
                    }
                    Chip("静态文本码", selected = mode == AccountExportMode.TEXT) {
                        mode = AccountExportMode.TEXT
                        paused = false
                        failed = false
                    }
                }
                if (mode != AccountExportMode.TEXT) {
                    TextButton(onClick = { showQrControls = !showQrControls }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                if (showQrControls) "收起二维码调节" else "调节二维码密度与速度",
                                style = AppText.Secondary,
                                color = TextSecondary,
                            )
                            DisclosureChevron(showQrControls)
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
