package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.R
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.qr.isMultisig
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.SessionExitCopy
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.defaultCardLabel
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName

@Composable
internal fun accountTypeName(kind: AccountType): String = stringResource(when(kind) {
    AccountType.P2PKH -> R.string.account_choice_legacy_p2pkh
    AccountType.P2SH_P2WPKH -> R.string.account_choice_nested_segwit
    AccountType.P2WPKH -> R.string.account_address_format_native_witness
    AccountType.P2TR -> R.string.account_choice_taproot
    AccountType.P2SH_MULTISIG -> R.string.account_choice_legacy_multisig
    AccountType.P2SH_P2WSH -> R.string.account_choice_nested_multisig
    AccountType.P2WSH -> R.string.account_choice_native_multisig
})

@Composable
private fun accountTypeHint(kind: AccountType, network: AppNetwork): String = when (kind) {
    AccountType.P2WPKH -> stringResource(R.string.account_type_hint_native_single, if (network == AppNetwork.BITCOIN) "bc1q" else "tb1q")
    AccountType.P2TR -> stringResource(R.string.account_type_hint_taproot, if (network == AppNetwork.BITCOIN) "bc1p" else "tb1p")
    AccountType.P2SH_P2WPKH -> stringResource(R.string.account_type_hint_nested_single, if (network == AppNetwork.BITCOIN) "3" else "2")
    AccountType.P2PKH -> stringResource(R.string.account_type_hint_legacy_single, if (network == AppNetwork.BITCOIN) "1" else "m/n")
    AccountType.P2WSH -> stringResource(R.string.account_type_hint_native_multisig, if (network == AppNetwork.BITCOIN) "bc1q" else "tb1q")
    AccountType.P2SH_P2WSH -> stringResource(R.string.account_type_hint_nested_multisig, if (network == AppNetwork.BITCOIN) "3" else "2")
    AccountType.P2SH_MULTISIG -> stringResource(R.string.account_type_hint_legacy_multisig)
}

@Composable
private fun networkName(network: AppNetwork) = stringResource(if (network == AppNetwork.SIGNET) R.string.common_signet else R.string.account_network_bitcoin)

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    val policyRequired = wallet.accountType.isMultisig && wallet.descriptor.isEmpty()
    if (state.enrollingWallet) {
        val enrollSource = cardSessionLabel(session.selectedCardModel)
        Page(foot = {
            if (state.enrollmentAccount != null || wallet.accountType.isMultisig) {
                Primary(
                    if (policyRequired) stringResource(R.string.account_wallet_save_policy_and_continue) else stringResource(R.string.account_wallet_save),
                    enabled = !state.busy,
                    tag = "wallet_save", onClick = session::saveWalletEnrollment,
                )
            }
            Ghost(stringResource(R.string.account_wallet_temporary_use), enabled = !state.busy, tag = "wallet_temporary", onClick = session::keepWalletTemporary)
        }) {
            state.fingerprint?.takeIf { it.isNotEmpty() }?.let { fp ->
                FingerprintBadgeCard(fp, sourceLabel = enrollSource)
            } ?: Title(if (policyRequired) stringResource(R.string.account_wallet_review_policy) else stringResource(R.string.account_wallet_review_account), center = true)
            SubtleCard(spacing = 0.dp) {
                KeyValue(stringResource(R.string.account_network_label), walletNetworkLabel(wallet.network), mono = false)
                Hairline()
                KeyValue(stringResource(R.string.account_address_type_label), accountTypeName(wallet.accountType), mono = false)
                Hairline()
                KeyValue(stringResource(R.string.account_wallet_fingerprint_label), spacedFingerprint(state.fingerprint.orEmpty()))
                Hairline()
                KeyValue(stringResource(R.string.account_derivation_path_label), wallet.path)
            }
            val xpub = state.enrollmentAccount?.accountXpub ?: state.walletXpub
            val firstAddress = if (!policyRequired && state.cardSession.matchedRecord == null) state.receiveAddress else null
            if (xpub != null || firstAddress != null) {
                SubtleCard(spacing = 8.dp) {
                    xpub?.let { StackedMonoValue(stringResource(R.string.account_xpub_label), it) }
                    if (xpub != null && firstAddress != null) Hairline()
                    firstAddress?.let { StackedMonoValue(stringResource(R.string.account_receive_address_zero_label), it) }
                }
            }
            if (policyRequired) {
                Tiny(stringResource(R.string.account_multisig_receive_pending), center = true)
            }
        }
        return
    }
    var showRisk by remember(wallet) { mutableStateOf(false) }
    var showPolicyDetails by remember(wallet) { mutableStateOf(false) }
    var pendingAddressNotice by remember(wallet) { mutableStateOf(false) }
    val configuredPolicy = remember(wallet.descriptor, wallet.network) {
        if (wallet.accountType.isMultisig && !policyRequired) {
            runCatching { inspectMultisig(wallet.network, wallet.descriptor, byteArrayOf()) }.getOrNull()
        } else null
    }
    val sourceLabel = cardSessionLabel(session.selectedCardModel)
    Page(foot = {
        Primary(stringResource(R.string.common_scan_tx), enabled = !state.busy, icon = IconKind.QR) {
            if (policyRequired) showRisk = true else session.showPsbtScanner()
        }
    }) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(AppShape.Large)
                .background(WarningBg)
                .drawBehind {
                    drawRoundRect(
                        color = Color(0xffd97706),
                        cornerRadius = CornerRadius(20.dp.toPx()),
                        style = Stroke(
                            width = 1.5.dp.toPx(),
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
                    if (policyRequired) stringResource(R.string.account_wallet_temporary) else stringResource(R.string.account_wallet_temporary_cleared),
                    color = WarningAccent,
                    backgroundColor = Color(0xfffef3c7),
                    borderColor = Color(0xfffde68a),
                )
                Text(
                    sourceLabel,
                    color = TextSecondary,
                    style = AppText.Caption,
                    textAlign = TextAlign.End,
                )
            }
            Text(
                spacedFingerprint(state.fingerprint.orEmpty()),
                Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = state.fingerprint ?: "" },
                color = DeepInk, style = AppText.Display.copy(fontFamily = FontFamily.Monospace, letterSpacing = 2.sp),
            )
            Text(
                "${accountTypeName(wallet.accountType)} · ${networkName(wallet.network)}",
                Modifier.fillMaxWidth(),
                color = TextSecondary,
                style = AppText.Secondary,
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xfffde68a)))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.account_derivation_path_label), style = AppText.Secondary, color = TextSecondary)
                Text(wallet.path, fontFamily = FontFamily.Monospace, style = AppText.Secondary, color = DeepInk)
            }
        }
        SubtleCard {
            if (policyRequired && !state.savedProfile) {
                ListRow(
                    IconKind.QR,
                    stringResource(R.string.account_wallet_export_local_cosigner),
                    stringResource(R.string.account_wallet_export_local_cosigner_help),
                    enabled = !state.busy,
                    onClick = session::showAccountQr,
                )
                Hairline(46.dp)
                ListRow(
                    IconKind.SCAN,
                    stringResource(R.string.account_multisig_import),
                    stringResource(R.string.account_multisig_import_exported),
                    enabled = !state.busy,
                    onClick = session::showMultisigScanner,
                )
                Hairline(46.dp)
                ListRow(
                    IconKind.LIST,
                    stringResource(R.string.account_address_receive_chain),
                    stringResource(R.string.account_multisig_receive_after_import),
                    enabled = !state.busy,
                    onClick = { pendingAddressNotice = !pendingAddressNotice },
                )
            } else {
                ListRow(IconKind.LIST, stringResource(R.string.account_address_receive_chain), stringResource(R.string.account_wallet_addresses_help), enabled = !state.busy, onClick = session::showAddress)
                Hairline(46.dp)
                ListRow(
                    IconKind.QR,
                    stringResource(R.string.common_export_account),
                    stringResource(R.string.account_wallet_export_help),
                    tag = "wallet_export_account",
                    enabled = !state.busy,
                    onClick = session::showAccountQr,
                )
                if (wallet.accountType.isMultisig && !state.savedProfile) {
                    Hairline(46.dp)
                    ListRow(
                        IconKind.SETTINGS,
                        stringResource(R.string.account_wallet_policy),
                        stringResource(R.string.account_multisig_other_cosigners),
                        enabled = !state.busy,
                        onClick = { showPolicyDetails = !showPolicyDetails },
                    )
                    if (showPolicyDetails) {
                        Hairline()
                        if (configuredPolicy == null) {
                            HintCard(stringResource(R.string.account_multisig_policy_unavailable), kind = HintKind.DANGER)
                        } else {
                            MultisigPolicyReviewContent(
                                imported = configuredPolicy,
                                network = wallet.network,
                                showNetworkRow = false,
                                localLabel = stringResource(R.string.account_multisig_local_source, sourceLabel),
                                isLocal = { cosigner ->
                                    isLocalCosigner(
                                        cosigner = cosigner,
                                        localFingerprint = state.fingerprint,
                                        localPath = wallet.path,
                                        localXpub = state.walletXpub ?: state.accountExport?.xpub,
                                    )
                                },
                            )
                        }
                    }
                } else if (!wallet.accountType.isMultisig && !state.savedProfile) {
                    Hairline(46.dp)
                    ListRow(
                        IconKind.SETTINGS,
                        stringResource(R.string.common_account_settings),
                        stringResource(R.string.account_number_type, wallet.account.toString(), accountTypeName(wallet.accountType)),
                        enabled = !state.busy,
                        onClick = session::showAccountSettings,
                    )
                }
            }
        }
        if (policyRequired && !state.savedProfile && pendingAddressNotice) {
            HintCard(
                stringResource(R.string.account_multisig_save_required),
                kind = HintKind.WARNING,
            ) {
                Spacer(Modifier.height(6.dp))
                Ghost(stringResource(R.string.account_multisig_scan_import), enabled = !state.busy) {
                    pendingAddressNotice = false
                    session.showMultisigScanner()
                }
            }
        }
        if (!state.savedProfile && state.cardSession.identityKey != null) {
            SubtleCard {
                ListRow(
                    IconKind.CARD,
                    stringResource(R.string.account_wallet_saved_to_profiles),
                    if (policyRequired) stringResource(R.string.account_wallet_saved_policy_continue) else stringResource(R.string.account_wallet_saved_review_without_card),
                    enabled = !state.busy,
                    onClick = session::saveTemporaryCardToMyWallets,
                )
            }
        }
    }
    if (showRisk && state.foreground && policyRequired) {
        MultisigPolicyRiskSheet(
            onDismiss = { showRisk = false },
            onImportPolicy = {
                showRisk = false
                session.showMultisigScanner()
            },
            onContinueLimitedVerification = {
                showRisk = false
                session.scanAfterMultisigRiskConfirmation()
            },
        )
    }
}

private fun spacedFingerprint(value: String): String =
    value.uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" ")

@Composable internal fun AccountScreen(state: HostState, session: SessionController) {
    AccountScreen(state, if (state.accountSelection != null) session::applyAccountSelection else session::changeAccount)
}

@Composable internal fun AccountScreen(state: HostState, onApply: (UInt, AccountType) -> Unit) {
    val wallet = state.wallet
    val firstSelection = state.accountSelection != null
    val supportedTypes = state.accountSelection?.types ?: wallet?.accountTypes ?: return
    val types = if (firstSelection) supportedTypes.filter { !it.isMultisig || it == AccountType.P2WSH }
    else supportedTypes
    val network = wallet?.network ?: state.homeNetwork
    val fixed = state.accountSelection?.fixedAccount
    val initialAccount = fixed ?: wallet?.account ?: 0u
    val initialType = if (fixed != null) AccountType.P2WSH else wallet?.accountType ?: AccountType.P2WPKH
    var account by remember(initialAccount) { mutableStateOf(initialAccount) }
    var kind by remember(initialType) { mutableStateOf(initialType) }
    var multisig by remember(initialType) { mutableStateOf(initialType.isMultisig) }
    val legacy = kind == AccountType.P2SH_MULTISIG
    val selectedAccount = if (legacy) 0u else account
    val changed = selectedAccount != initialAccount || kind != initialType
    val fromCardTap = state.accountSelection?.returnPage == HostPage.CARD_FIRST_TAP
    Page(spacing = 10.dp, head = if (fromCardTap) ({ CardTapStepProgress(2) }) else null, foot = {
        Primary(if (firstSelection) stringResource(R.string.common_continue) else if (changed) stringResource(R.string.account_apply_card) else stringResource(R.string.account_apply),
            enabled = !state.busy) { onApply(selectedAccount, kind) }
    }) {
        if (firstSelection && fixed == null) {
            Segmented(listOf(stringResource(R.string.account_mode_singlesig), stringResource(R.string.account_mode_multisig)), if (multisig) 1 else 0, enabled = !state.busy) { tab ->
                val selected = tab == 1
                if (selected != multisig) {
                    multisig = selected
                    kind = if (selected) AccountType.P2WSH else AccountType.P2WPKH
                }
            }
        }
        if (fixed != null) Sub(stringResource(R.string.account_multisig_fixed_account, fixed.toLong()))
        if (!firstSelection && wallet != null) {
            SubtleCard(spacing = 0.dp) {
                SummaryValue(stringResource(R.string.account_network_label), networkName(wallet.network), mono = false)
                Hairline()
                SummaryValue(stringResource(R.string.account_address_type_label), accountTypeName(wallet.accountType), mono = false)
                Hairline()
                SummaryValue(stringResource(R.string.account_derivation_path_label), wallet.path)
            }
        }
        Text(stringResource(R.string.account_address_type_label), style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = TextTertiary)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            types.filter { it.isMultisig == multisig }.forEach { option ->
                val selected = kind == option
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 62.dp)
                        .clip(AppShape.Inset)
                        .background(SurfaceWhite)
                        .border(if (selected) 1.5.dp else 1.dp, if (selected) BrandBlue else Hair, AppShape.Inset)
                        .selectable(selected, enabled = !state.busy, role = Role.RadioButton) { kind = option }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = null,
                        enabled = !state.busy,
                        colors = RadioButtonDefaults.colors(selectedColor = BrandBlue, unselectedColor = Line),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(accountTypeName(option), color = DeepInk, style = AppText.BodyStrong)
                        Tiny(accountTypeHint(option, network))
                    }
                }
            }
        }
        if (fixed != null) KeyValue(stringResource(R.string.account_number_label), "#$fixed", mono = false)
        else if (legacy) Tiny(stringResource(R.string.account_multisig_legacy_path)) else {
            SubtleCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.account_number_label), style = AppText.BodyStrong, color = DeepInk)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StepButton("−", stringResource(R.string.account_index_subtract_description), !state.busy && account > 0u) { account -= 1u }
                        Text(
                            "#$account",
                            modifier = Modifier.widthIn(min = 36.dp),
                            fontFamily = FontFamily.Monospace,
                            style = AppText.BodyStrong,
                            textAlign = TextAlign.Center,
                            color = DeepInk,
                        )
                        StepButton("+", stringResource(R.string.account_index_add_description), !state.busy && account < 0x7fffffffu) { account += 1u }
                    }
                }
            }
        }
        if (!firstSelection && wallet != null) {
            Tiny(stringResource(R.string.account_wallet_change_account_notice))
        }
    }
}

@Composable private fun SummaryValue(label: String, value: String, mono: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = AppText.Secondary, color = TextSecondary)
        Text(
            value,
            Modifier.weight(1f),
            style = AppText.Secondary.copy(fontFamily = if (mono) FontFamily.Monospace else null),
            color = DeepInk,
            textAlign = TextAlign.End,
        )
    }
}

@Composable private fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(AppShape.Small)
            .background(if (enabled) IconWellBg else Soft)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = if (enabled) DeepInk else DisabledText)
    }
}

/** Density, pause and speed presets shared by every animated QR page. */
@Composable internal fun QrControls(density: Int, paused: Boolean, interval: Long,
    onDensity: (Int) -> Unit, onPause: () -> Unit, onInterval: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((value, label) in listOf(10 to stringResource(R.string.account_export_density_low), 30 to stringResource(R.string.account_export_density_medium), 120 to stringResource(R.string.account_export_density_high))) {
            Chip(label, Modifier.weight(1f), selected = density == value) { onDensity(value) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip(if (paused) stringResource(R.string.account_export_resume) else stringResource(R.string.account_export_pause), Modifier.weight(1f), onClick = onPause)
        Chip(if (interval == 200L) stringResource(R.string.account_export_speed_fast) else stringResource(R.string.account_export_speed_slow), Modifier.weight(1f), onClick = onInterval)
    }
}

@Composable internal fun AccountExportScreen(state: HostState, session: SessionController, visible: Boolean) {
    val data = state.accountExport ?: return
    AccountExportPage(
        data,
        visible && state.foreground,
        onDone = session::returnToWallet,
        onImportPolicy = if (state.wallet?.let { it.accountType.isMultisig && it.descriptor.isEmpty() } == true) {
            session::showMultisigScanner
        } else null,
    )
}

/** P15: name a wallet and, only for an unregistered identity, its card record. */
@Composable
internal fun SaveWalletProfile(
    result: WalletEnrollmentResult,
    records: List<CardIdentityRecord>?,
    existingProfiles: List<WalletProfile> = emptyList(),
    saving: Boolean,
    error: String?,
    onSave: (String, String?) -> Unit,
    onCancel: () -> Unit,
    onChrome: (WorkbenchChrome) -> Unit = {},
) {
    val binding = result.binding
    val registrationRequired = records?.any {
        it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
    } != true
    val defaultLabel = defaultCardLabel(binding.cardModel, records.orEmpty())
    var cardLabel by remember(result, defaultLabel) { mutableStateOf(defaultLabel) }
    val multisigPrefix = stringResource(R.string.common_multisig_wallet)
    val walletSuffix = stringResource(R.string.wallet_name_suffix)
    val defaultName = remember(result, records, existingProfiles, multisigPrefix, walletSuffix) {
        defaultWalletProfileName(result, records, existingProfiles, multisigPrefix, walletSuffix)
    }
    var name by remember(result, defaultName) { mutableStateOf(defaultName) }
    val currentCancel by rememberUpdatedState(onCancel)
    val title = stringResource(R.string.account_wallet_saved_to_profiles)
    LaunchedEffect(saving, title) {
        onChrome(WorkbenchChrome(title = title, showBack = !saving, onBack = { if (!saving) currentCancel() }))
    }
    BackHandler { if (!saving) onCancel() }
    Page(foot = {
        Primary(
            when {
                saving -> stringResource(R.string.account_wallet_session_save)
                result.account.accountType.isMultisig -> stringResource(R.string.account_wallet_export_key_after_save)
                else -> stringResource(R.string.account_wallet_save)
            },
            tag = "wallet_enrollment_save",
            enabled = !saving && validWalletName(name.trim()) &&
                (!registrationRequired || records != null && normalizeCardLabel(cardLabel) != null),
        ) {
            onSave(name, cardLabel.takeIf { registrationRequired })
        }
        Quiet(stringResource(R.string.common_cancel), enabled = !saving, onClick = onCancel)
    }) {
        SubtleCard {
            AppTextField(
                value = name,
                onValueChange = { value ->
                    if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) name = value
                },
                label = stringResource(R.string.account_wallet_name_label),
                maxLength = 32,
                placeholder = defaultName,
                enabled = !saving,
                filled = true,
            )
        }
        if (registrationRequired) {
            SubtleCard {
                CardLabelField(
                    value = cardLabel,
                    onValueChange = { cardLabel = it },
                    enabled = !saving,
                    label = stringResource(R.string.account_wallet_card_name_label),
                    placeholder = defaultLabel,
                    hint = stringResource(R.string.account_wallet_card_name_hint),
                    filled = true,
                )
            }
        }
        if (registrationRequired && records == null) {
            HintCard(stringResource(R.string.account_wallet_card_record_error), kind = HintKind.DANGER)
        }
        error?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}

/** Session exit confirmation. The host remains responsible for lifecycle gates and cleanup. */
@Composable
internal fun SessionExitSheet(
    copy: SessionExitCopy,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    detailMessage: String? = null,
) {
    Sheet(onDismiss = onDismiss) {
        Title(copy.sheetTitle, center = true)
        Sub(copy.sheetBody, center = true)
        detailMessage?.let { HintCard(it, kind = HintKind.WARNING) }
        DangerPrimary(copy.confirmLabel, onClick = onConfirm)
        Quiet(stringResource(R.string.account_wallet_temporary_use), onClick = onDismiss)
    }
}

@Composable internal fun MultisigReviewScreen(state: HostState, session: SessionController) {
    val preview = state.multisigPreview ?: return
    val wallet = state.wallet ?: return
    val imported = remember(preview.descriptor, wallet.network) {
        runCatching {
            org.oms.signer.bindings.inspectMultisig(wallet.network, preview.descriptor, byteArrayOf())
        }.getOrNull()
    }
    val localXpub = state.walletXpub ?: state.accountExport?.xpub
    val scroll = LocalPageScroll.current
    val atEnd by remember(scroll) { derivedStateOf {
        scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue - 10
    } }
    Page(foot = {
        if (!atEnd) Tiny(stringResource(R.string.account_multisig_scroll_review), center = true)
        Primary(stringResource(R.string.account_wallet_save_policy), enabled = !state.busy && atEnd, onClick = session::confirmMultisig)
        Quiet(stringResource(R.string.account_wallet_scanner_return), enabled = !state.busy, onClick = session::returnToMultisigScanner)
    }) {
        if (imported != null) {
            MultisigPolicyReviewContent(
                imported = imported,
                network = wallet.network,
                showNetworkRow = true,
                localLabel = stringResource(R.string.account_multisig_local_source, cardSessionLabel(session.selectedCardModel)),
                isLocal = { cosigner ->
                    isLocalCosigner(
                        cosigner = cosigner,
                        localFingerprint = state.fingerprint,
                        localPath = wallet.path,
                        localXpub = localXpub,
                    )
                },
            )
        } else {
            SubtleCard(spacing = 0.dp) {
                KeyValue(stringResource(R.string.account_network_label), networkName(wallet.network), mono = false)
                Hairline()
                KeyValue(stringResource(R.string.account_address_format_label), accountTypeName(wallet.accountType), mono = false)
            }
            CollapsibleRawMultisigDescriptor(preview.descriptor)
        }
    }
}

@Composable internal fun AddressListScreen(state: HostState, session: SessionController, visible: Boolean) {
    val wallet = state.wallet ?: return
    val first = state.addressBook.page * SessionController.ADDRESS_PAGE_SIZE
    Box(Modifier.fillMaxSize()) {
        Page(spacing = 6.dp, foot = {
            Primary(stringResource(R.string.account_wallet_verify_address), enabled = !state.busy, onClick = session::showAddressScanner)
        }) {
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
    val matched = lookup?.match != null
    val status = classifyAddressResult(
        loading = lookup == null && state.busy,
        invalid = lookup?.invalid == true,
        failed = false,
        match = lookup?.match,
    )
    Page(
        centerBody = status == AddressResultStatus.INVALID || status == AddressResultStatus.FAILED,
        foot = {
            if (matched) {
                Primary(stringResource(R.string.account_wallet_return_address_list), enabled = !state.busy, onClick = session::returnToAddressList)
            } else {
                Primary(stringResource(R.string.common_scan_again), enabled = !state.busy, onClick = session::showAddressScanner)
                Quiet(stringResource(R.string.account_wallet_return_address_list), enabled = !state.busy, onClick = session::returnToAddressList)
            }
        },
    ) {
        AddressVerificationResultContent(
            loading = lookup == null && state.busy,
            invalid = lookup?.invalid == true,
            failed = lookup == null && !state.busy,
            address = lookup?.address,
            match = lookup?.match,
            expectedNetwork = wallet?.network ?: state.homeNetwork,
            detectedNetworkHint = lookup?.networkHint,
            accountPath = wallet?.path,
        )
    }
}
