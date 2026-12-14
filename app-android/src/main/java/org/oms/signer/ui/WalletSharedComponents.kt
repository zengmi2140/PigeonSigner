package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.res.stringResource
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
import org.oms.signer.R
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
import androidx.compose.ui.platform.testTag
import org.oms.signer.qr.hdkeyCbor
import org.oms.signer.qr.isMultisig
import org.oms.signer.session.crossNetworkScanMessage
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import org.oms.signer.session.validWalletName

@Composable
internal fun fullNetworkName(network: AppNetwork): String =
    stringResource(if (network == AppNetwork.BITCOIN) R.string.account_network_bitcoin else R.string.common_signet)

internal fun walletFaceHeight(width: androidx.compose.ui.unit.Dp, fontScale: Float): androidx.compose.ui.unit.Dp =
    maxOf(width / 1.72f, 148.dp + 64.dp * (fontScale - 1f).coerceAtLeast(0f))

/** Shared P07/P08 wallet face. Keep its visible fields identical in both views. */
@Composable internal fun WalletProfileCardFace(
    profile: WalletProfile,
    signerLabel: String,
    modifier: Modifier = Modifier,
    overlapsCardBehind: Boolean = false,
    detailShadow: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val finish = WalletCardFinishes[profile.colorSlot]
    val fingerprint = profile.account.masterFingerprint.uppercase(Locale.ROOT)
    val clickModifier = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
    CardFace(
        finish = finish,
        model = profile.signerBinding.cardModel,
        modifier = modifier.then(clickModifier),
        overlapsCardBehind = overlapsCardBehind,
        detailShadow = detailShadow,
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 18.dp),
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
                        .background(finish.badgeBackground)
                        .border(1.dp, finish.badgeBorder, AppShape.Pill)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .semantics { contentDescription = fingerprint },
                    color = finish.foreground,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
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
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = finish.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        profile.account.derivationPath,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = finish.secondary.copy(alpha = finish.secondary.alpha * 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    Modifier
                        .weight(0.62f, fill = false)
                        .clip(AppShape.Pill)
                        .background(finish.badgeBackground)
                        .border(1.dp, finish.badgeBorder, AppShape.Pill)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(IconKind.HOME_CARD, finish.foreground, size = 16.dp)
                    Text(
                        signerLabel,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = finish.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun walletProfileModeLabel(profile: WalletProfile): String {
    if (profile.kind != WalletProfileKind.MultiSig) return stringResource(R.string.account_mode_singlesig)
    val descriptor = profile.account.multisigDescriptor ?: return stringResource(R.string.account_mode_multisig_pending)
    val threshold = Regex("sortedmulti\\((\\d+),").find(descriptor)?.groupValues?.getOrNull(1)
        ?: return stringResource(R.string.account_mode_multisig)
    return stringResource(R.string.account_mode_multisig_threshold, threshold.toIntOrNull() ?: return stringResource(R.string.account_mode_multisig), descriptor.count { it == '[' })
}

@Composable
private fun walletProfileAddressType(profile: WalletProfile): String = stringResource(when (profile.scriptType) {
    org.oms.signer.bindings.AccountType.P2PKH -> R.string.account_type_legacy_p2pkh
    org.oms.signer.bindings.AccountType.P2SH_P2WPKH -> R.string.account_type_nested_segwit
    org.oms.signer.bindings.AccountType.P2WPKH -> R.string.account_type_native_segwit
    org.oms.signer.bindings.AccountType.P2TR -> R.string.account_type_taproot
    org.oms.signer.bindings.AccountType.P2WSH -> R.string.account_type_native_multisig
    org.oms.signer.bindings.AccountType.P2SH_MULTISIG -> R.string.account_type_legacy_multisig
    org.oms.signer.bindings.AccountType.P2SH_P2WSH -> R.string.account_type_nested_multisig
})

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
    Segmented(listOf(stringResource(R.string.account_address_receive_chain), stringResource(R.string.account_address_change_chain)), if (chain == AddressChain.RECEIVE) 0 else 1, enabled = enabled) {
        onChainChange(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE)
    }
    SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
        for ((offset, address) in rows.withIndex()) {
            val index = first + offset
            val qrLabel = stringResource(R.string.account_wallet_show_address_qr, index)
            val formattedIndex = index.toString().padStart(2, '0')
            if (offset > 0) Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = qrLabel) {
                        onShowQr(index)
                    }
                    .semantics { contentDescription = qrLabel }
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
            Chip(stringResource(R.string.account_wallet_previous_page), enabled = enabled && page > 0) {
                onPageChange(page - 1)
            }
        }
        Text(stringResource(R.string.account_wallet_range, first, first + pageSize - 1), style = AppText.Secondary, color = TextSecondary)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Chip(stringResource(R.string.account_wallet_next_page), enabled = enabled && page < pageCount - 1) {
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
        val isChange = chain == AddressChain.CHANGE
        Title(stringResource(if (isChange) R.string.account_address_title_change else R.string.account_address_title_receive, index), center = true)
        if (visible) {
            val frame = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
            QrFrame(if (isChange) frame.border(2.dp, WarningBorder, AppShape.Inset) else frame) {
                QrPlayer(
                    "address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = stringResource(R.string.account_wallet_qr_description), height = minOf(220.dp, qrSize()),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
        Tiny("$derivationPath/$chainNum/$index", center = true, mono = true)
        Spacer(Modifier.height(4.dp))
        Quiet(stringResource(R.string.common_close), onClick = onDismiss)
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
            Title(stringResource(R.string.account_address_verification), center = true)
            Sub(stringResource(R.string.account_address_searching), center = true)
        }
        AddressResultStatus.INVALID -> {
            HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
            Title(stringResource(R.string.account_address_invalid_title), center = true)
            Sub(stringResource(R.string.account_address_invalid_body), center = true)
        }
        AddressResultStatus.FAILED -> {
            HeroBadge(IconKind.FORBIDDEN, HintKind.DANGER)
            Title(stringResource(R.string.account_address_failed_title), center = true)
            Sub(stringResource(R.string.account_address_failed_body), center = true)
        }
        AddressResultStatus.MATCHED -> {
            val found = match ?: return
            HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
            Title(stringResource(R.string.account_address_match_title), center = true)
            Sub(
                if (found.chain == AddressChain.CHANGE) stringResource(R.string.account_address_match_change)
                else stringResource(R.string.account_address_match_receive),
                center = true,
            )
            Spacer(Modifier.height(6.dp))
            AddressMatchCard(
                match = found,
                networkLabel = networkLabel,
                networkTitle = stringResource(R.string.account_address_network_current),
            )
        }
        AddressResultStatus.NOT_FOUND -> {
            if (detectedNetworkHint != null && detectedNetworkHint != expectedNetwork) {
                HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                Title(stringResource(R.string.account_address_network_mismatch_title), center = true)
                Sub(
                    stringResource(R.string.account_address_network_mismatch_body, fullNetworkName(detectedNetworkHint), networkLabel),
                    center = true,
                )
                Spacer(Modifier.height(6.dp))
                SubtleCard(spacing = 0.dp) {
                    KeyValue(stringResource(R.string.account_address_network_current), networkLabel, mono = false)
                    Hairline()
                    KeyValue(stringResource(R.string.account_address_network_scanned), fullNetworkName(detectedNetworkHint), mono = false)
                }
                address?.let {
                    Spacer(Modifier.height(6.dp))
                    SubtleCard {
                        StackedMonoValue(stringResource(R.string.account_address_scan_value), it)
                    }
                }
            } else {
                HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                Title(stringResource(R.string.account_address_not_found_title), center = true)
                val scope = accountPath?.let { stringResource(R.string.account_address_scope_current_account, it) } ?: stringResource(R.string.account_address_scope_wallet)
                Sub(
                    stringResource(R.string.account_address_not_found_scope_wallet, scope),
                    center = true,
                )
                Spacer(Modifier.height(6.dp))
                SubtleCard {
                    KeyValue(stringResource(R.string.account_address_network_current), networkLabel, mono = false)
                    address?.let {
                        Hairline()
                        StackedMonoValue(stringResource(R.string.account_address_scan_value), it)
                    }
                }
                Spacer(Modifier.height(6.dp))
                HintCard(
                    stringResource(R.string.account_address_not_found_reasons, 1),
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
    localLabel: String = stringResource(R.string.account_local_device),
) {
    val formattedFp = cosigner.fingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")
    SubtleCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (index != null) stringResource(R.string.account_cosigner_indexed, index + 1) else stringResource(R.string.account_cosigner),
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
            stringResource(R.string.account_cosigner_fingerprint_path, formattedFp, cosigner.path),
            style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace),
            color = TextSecondary,
        )
        StackedMonoValue(stringResource(R.string.account_xpub_label), cosigner.xpub)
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
                stringResource(R.string.account_descriptor_toggle),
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
    localLabel: String = stringResource(R.string.account_local_device),
    isLocal: (PolicyCosignerView) -> Boolean = { false },
) {
    if (showNetworkRow) {
        SubtleCard(spacing = 0.dp) {
            KeyValue(stringResource(R.string.account_network_label), fullNetworkName(network), mono = false)
            Hairline()
            KeyValue(stringResource(R.string.account_multisig_threshold_label), stringResource(R.string.account_policy_summary, imported.threshold.toString(), imported.cosigners.size), mono = false)
        }
    } else {
        SubtleCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.account_multisig_threshold_label), style = AppText.Caption, color = TextTertiary)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.account_policy_threshold, imported.threshold.toString(), imported.cosigners.size), style = AppText.H2, color = DeepInk)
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
                    Text(stringResource(R.string.account_address_format_label), style = AppText.Caption, color = TextTertiary)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(stringResource(R.string.account_address_format_native_witness), style = AppText.BodyStrong, color = DeepInk)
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
        Title(stringResource(R.string.account_multisig_pending_title), center = true)
        Sub(
            stringResource(R.string.account_multisig_pending_body),
            center = true,
        )
        Primary(stringResource(R.string.account_multisig_import), tag = "account_export_import", onClick = onImportPolicy)
        Ghost(stringResource(R.string.account_multisig_continue_risk), onClick = onContinueLimitedVerification)
        Quiet(stringResource(R.string.common_cancel), onClick = onDismiss)
    }
}

internal enum class WalletManagementStage { MENU, RENAME, REMOVE }

/** Shared S03 menu and its rename/remove confirmations for the wallet list and P08. */
@Composable internal fun WalletManagementSheets(
    profile: WalletProfile,
    signerLabel: String,
    busy: Boolean,
    onRename: (java.util.UUID, String) -> Unit,
    onRemove: (java.util.UUID) -> Unit,
    onDismiss: () -> Unit,
    initialStage: WalletManagementStage = WalletManagementStage.MENU,
) {
    var stage by remember(profile.profileId, initialStage) { mutableStateOf(initialStage) }
    var renameInput by remember(profile.profileId) { mutableStateOf(profile.name) }
    when (stage) {
        WalletManagementStage.MENU -> Sheet(onDismiss = onDismiss) {
            Title(profile.name, center = true)
            val fingerprint = profile.account.masterFingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")
            Sub(stringResource(R.string.account_signer_identity, fingerprint, signerLabel), center = true)
            SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                ListRow(
                    icon = IconKind.EDIT,
                    title = stringResource(R.string.account_wallet_management_rename),
                    tag = "wallet_management_rename",
                    subtitle = stringResource(R.string.account_wallet_management_rename_help),
                    enabled = !busy,
                ) {
                    renameInput = profile.name
                    stage = WalletManagementStage.RENAME
                }
                Hairline(46.dp)
                ListRow(
                    icon = IconKind.TRASH,
                    title = stringResource(R.string.common_remove),
                    tag = "wallet_management_remove",
                    subtitle = stringResource(R.string.account_wallet_description_remove_local),
                    danger = true,
                    enabled = !busy,
                ) {
                    stage = WalletManagementStage.REMOVE
                }
            }
            Quiet(stringResource(R.string.common_cancel), onClick = onDismiss)
        }
        WalletManagementStage.RENAME -> Sheet(onDismiss = onDismiss) {
            Title(stringResource(R.string.account_wallet_management_rename_title), center = true)
            AppTextField(
                value = renameInput,
                onValueChange = { value ->
                    if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) renameInput = value
                },
                label = stringResource(R.string.account_wallet_name_label),
                maxLength = 32,
                placeholder = stringResource(R.string.account_wallet_name_placeholder),
                enabled = !busy,
            )
            Primary(stringResource(R.string.common_save), enabled = !busy && validWalletName(renameInput.trim())) {
                onRename(profile.profileId, renameInput.trim())
                onDismiss()
            }
            Quiet(stringResource(R.string.common_cancel), onClick = onDismiss)
        }
        WalletManagementStage.REMOVE -> Sheet(onDismiss = onDismiss) {
            Title(stringResource(R.string.account_wallet_management_remove_title, profile.name), center = true)
            Sub(
                stringResource(R.string.account_wallet_management_remove_help),
                center = true,
            )
            DangerPrimary(stringResource(R.string.account_wallet_management_remove_confirm), enabled = !busy) {
                onRemove(profile.profileId)
                onDismiss()
            }
            Quiet(stringResource(R.string.common_cancel), onClick = onDismiss)
        }
    }
}

@Composable internal fun AddressMatchCard(
    match: AddressMatch,
    walletName: String? = null,
    networkLabel: String? = null,
    networkTitle: String = stringResource(R.string.account_network_label),
) {
    SubtleCard(spacing = 0.dp) {
        var needsDivider = false
        walletName?.let {
            KeyValue(stringResource(R.string.account_wallet_label), it, mono = false)
            needsDivider = true
        }
        networkLabel?.let {
            if (needsDivider) Hairline()
            KeyValue(networkTitle, it, mono = false)
            needsDivider = true
        }
        if (needsDivider) Hairline()
        KeyValue(stringResource(R.string.account_address_type_label), stringResource(if (match.chain == AddressChain.RECEIVE) R.string.account_address_title_receive else R.string.account_address_title_change, match.index.toLong()), mono = false)
        Hairline()
        KeyValue(stringResource(R.string.account_derivation_path_label), match.path)
    }
    Spacer(Modifier.height(8.dp))
    SubtleCard {
        Text(stringResource(R.string.account_address_scan_value), style = AppText.Caption, color = TextTertiary)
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
            onImportPolicy != null -> Primary(stringResource(R.string.account_multisig_import), icon = IconKind.QR, tag = "account_export_import", onClick = onImportPolicy)
            onReusePolicy != null -> Primary(stringResource(R.string.account_export_reuse_key), icon = IconKind.QR, tag = "account_export_reuse", onClick = onReusePolicy)
        }
        if (hasPrimaryAction) {
            Quiet(stringResource(R.string.account_wallet_scanner_return), onClick = onDone)
        } else {
            Primary(stringResource(R.string.common_done), onClick = onDone)
        }
    }) {
        AccountExportContent(data, visible)
    }
}

@Composable internal fun AccountExportContent(data: AccountExportView, visible: Boolean) {
    val isMultisig = data.accountType.isMultisig
    var mode by remember(data) {
        mutableStateOf(defaultAccountExportMode(data.accountType))
    }
    var density by remember(data) { mutableIntStateOf(30) }
    var interval by remember(data) { mutableStateOf(200L) }
    var paused by remember(data) { mutableStateOf(false) }
    var failed by remember(data) { mutableStateOf(false) }
    var showFallbackControls by remember(data) { mutableStateOf(false) }
    var frameCurrent by remember(data, mode, density) { mutableIntStateOf(1) }
    var frameTotal by remember(data, mode, density) { mutableIntStateOf(1) }
    val cbor = remember(data, mode) { mode.cbor(data) }
    val urType = mode.urType
    val formatLabel = when (mode) {
        AccountExportMode.UR_ACCOUNT -> stringResource(R.string.account_export_mode_account)
        AccountExportMode.UR_HDKEY -> stringResource(R.string.account_export_mode_hdkey)
        AccountExportMode.TEXT -> stringResource(R.string.account_export_mode_text)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val height = minOf(204.dp, qrSize(280.dp * LocalDensity.current.fontScale))
        Sub(
            when (mode) {
                AccountExportMode.TEXT -> stringResource(R.string.account_export_hint_text)
                AccountExportMode.UR_HDKEY -> if (isMultisig) stringResource(R.string.account_export_hint_hdkey_multisig)
                    else stringResource(R.string.account_export_hint_hdkey_single)
                AccountExportMode.UR_ACCOUNT -> if (isMultisig) stringResource(R.string.account_export_hint_account_multisig)
                    else stringResource(R.string.account_export_hint_account_single)
            },
            center = true,
        )
        if (failed) {
            Sub(stringResource(R.string.account_export_failed), center = true)
        } else if (visible) {
            QrFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    description = stringResource(R.string.account_export_qr_description),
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
                    stringResource(
                        R.string.account_export_frame_progress,
                        formatLabel, frameCurrent.coerceIn(1, frameTotal), frameTotal,
                    )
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
                Text(accountTypeName(data.accountType), Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
                Text(
                    data.origin, Modifier.weight(1f),
                    style = AppText.Caption.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                    color = TextSecondary,
                )
            }
            Hairline()
            StackedMonoValue(stringResource(R.string.account_extended_public_key_label), data.xpub)
        }
        SubtleCard {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("account_export_options")
                    .clickable(role = Role.Button) { showFallbackControls = !showFallbackControls }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.account_export_formats_toggle), Modifier.weight(1f),
                    style = AppText.BodyStrong,
                    color = DeepInk,
                )
                DisclosureChevron(showFallbackControls)
            }
            if (showFallbackControls) {
                Text(stringResource(R.string.account_export_format_label), style = AppText.Caption, color = TextTertiary)
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Chip(if (isMultisig) "Crypto-Account" else stringResource(R.string.account_export_crypto_account_default), selected = mode == AccountExportMode.UR_ACCOUNT) {
                        mode = AccountExportMode.UR_ACCOUNT
                        paused = false
                        failed = false
                    }
                    Chip(if (isMultisig) stringResource(R.string.account_export_crypto_hdkey_default) else stringResource(R.string.account_export_public_hdkey), selected = mode == AccountExportMode.UR_HDKEY) {
                        mode = AccountExportMode.UR_HDKEY
                        paused = false
                        failed = false
                    }
                    Chip(stringResource(R.string.account_export_text_qr), selected = mode == AccountExportMode.TEXT) {
                        mode = AccountExportMode.TEXT
                        paused = false
                        failed = false
                    }
                }
                if (mode != AccountExportMode.TEXT) {
                    Text(stringResource(R.string.account_export_density_speed), style = AppText.Caption, color = TextTertiary)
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

internal fun inspectScannedMultisig(network: AppNetwork, result: PublicScanResult): ImportedMultisigView? {
    val text = when (result) {
        is PublicScanResult.PolicyText -> result.text
        is PublicScanResult.Address -> result.text
        else -> ""
    }
    val bytes = (result as? PublicScanResult.PolicyUrOutput)?.cbor ?: byteArrayOf()
    return runCatching { inspectMultisig(network, text, bytes) }.getOrNull()
}
