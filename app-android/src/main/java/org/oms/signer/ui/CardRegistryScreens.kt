package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import org.oms.signer.R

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.AssociatedWalletsLookup
import org.oms.signer.session.CARD_LABEL_MAX_LENGTH
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.ExpectedCardTarget
import org.oms.signer.session.HostState
import org.oms.signer.session.LinkedWalletSummary
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.normalizeCardLabel

/** Public non-secret card label input (1-24 characters). */
@Composable internal fun CardLabelField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean = true,
    label: String = CardText.get(R.string.card_manage_name),
    placeholder: String = CardText.get(R.string.card_manage_name_example),
    hint: String = CardText.get(R.string.card_manage_name_hint, CARD_LABEL_MAX_LENGTH),
    filled: Boolean = false,
) {
    AppTextField(
        value = value,
        onValueChange = { candidate ->
            val sanitized = candidate.replace("\n", "").replace("\r", "")
            if (sanitized.codePointCount(0, sanitized.length) <= CARD_LABEL_MAX_LENGTH) {
                onValueChange(sanitized)
            }
        },
        label = label,
        maxLength = CARD_LABEL_MAX_LENGTH,
        placeholder = placeholder,
        enabled = enabled,
        filled = filled,
    )
    Tiny(hint)
}

@Composable internal fun CardRegistryScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    openNfcSettings: () -> Unit = {},
    startSession: ((SessionAction) -> Unit)? = null,
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)? = null,
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    var rebuilding by remember { mutableStateOf(false) }
    val registryError = state.cardRegistry.error
    val records = state.cardRegistry.records
    val verifyAction: () -> Unit = {
        when {
            nfc != NfcAvailability.ENABLED -> nfcGuide = nfc
            startWorkbenchSession != null -> startWorkbenchSession(SessionAction.KEYCARD_OTHER, state.homeNetwork, null)
            startSession != null -> startSession(SessionAction.KEYCARD_OTHER)
            else -> session.beginKeycardVerify()
        }
    }
    Page(
        centerBody = registryError != null || records.isEmpty(),
        foot = {
            if (registryError != null) {
                if (rebuilding) {
                    DangerPrimary(CardText.get(R.string.card_manage_confirm_rebuild), enabled = !state.busy) {
                        rebuilding = false
                        session.rebuildCardRegistry()
                    }
                    Quiet(CardText.get(R.string.card_manage_cancel_rebuild)) { rebuilding = false }
                } else {
                    Primary(CardText.get(R.string.card_manage_retry_read), enabled = !state.busy, onClick = session::showKeycardRegistry)
                    DangerGhost(CardText.get(R.string.card_manage_clear_and_rebuild), enabled = !state.busy) { rebuilding = true }
                }
            } else if (records.isNotEmpty()) {
                Ghost(CardText.get(R.string.card_manage_check_written), enabled = !state.busy, onClick = verifyAction)
            }
        },
    ) {
        if (registryError != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                HeroBadge(IconKind.WARNING, if (rebuilding) HintKind.WARNING else HintKind.DANGER)
            }
            Title(if (rebuilding) CardText.get(R.string.card_manage_rebuild_warning) else CardText.get(R.string.card_manage_registry_unreadable), center = true)
            Sub(
                if (rebuilding) CardText.get(R.string.card_manage_rebuild_effect)
                else registryError,
                center = true,
            )
        } else if (records.isEmpty()) {
            EmptyHardwareCardSlot(
                pendingLabel = CardText.get(R.string.card_manage_empty_pending_badge),
                modifier = Modifier.height(registryCardFaceHeight()),
            )
            Spacer(Modifier.height(10.dp))
            Title(CardText.get(R.string.card_manage_empty), center = true)
            Sub(CardText.get(R.string.card_manage_auto_record), center = true)
        } else {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val faceHeight = registryCardFaceHeight()
            val visibleStrip = 56.dp + 39.dp * (scale - 1f)
            Column(verticalArrangement = Arrangement.spacedBy(visibleStrip - faceHeight)) {
                records.forEachIndexed { index, record ->
                    val itemScale = (1f - (records.size - 1 - index) * 0.024f).coerceAtLeast(0.88f)
                    HardwareCardFace(
                        record = record,
                        modifier = Modifier
                            .height(faceHeight)
                            .graphicsLayer {
                                scaleX = itemScale
                                scaleY = itemScale
                            }
                            .clickable(enabled = !state.busy, role = Role.Button) {
                                session.showKeycardDetail(record.key, record.model)
                            },
                        subtitle = cardSessionLabel(record.model),
                        sourceBadge = record.sourceListLabel(),
                        overlapsCardBehind = index > 0,
                    )
                }
            }
        }
    }
    nfcGuide?.let { availability ->
        NfcGuideSheet(availability, openNfcSettings) { nfcGuide = null }
    }
}

@Composable private fun registryCardFaceHeight(): Dp {
    val windowWidth = LocalWindowInfo.current.containerSize.width
    return with(LocalDensity.current) { walletFaceHeight(windowWidth.toDp() - 40.dp, fontScale) }
}

@Composable internal fun CardRegistryDetailScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability = NfcAvailability.ENABLED,
    openNfcSettings: () -> Unit = {},
    startCardTargetSession: ((SessionAction, ExpectedCardTarget) -> Unit)? = null,
) {
    val record = state.cardRegistry.selected ?: return
    var deleting by remember(record.keyHex) { mutableStateOf(false) }
    var renaming by remember(record.keyHex) { mutableStateOf(false) }
    var draftLabel by remember(record.keyHex, record.label) { mutableStateOf(record.displayName) }
    var walletsExpanded by remember(record.keyHex) { mutableStateOf(false) }
    var identityExpanded by remember(record.keyHex) { mutableStateOf(false) }
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }

    val associated = state.cardRegistry.associatedWallets
    val linkedWallets = (associated as? AssociatedWalletsLookup.Ready)?.wallets
    val showWalletsExpanded = walletsExpanded || state.cardRegistry.deleteBlockedExpandWallets

    Page(spacing = 12.dp) {
        HardwareCardFace(
            record = record,
            modifier = Modifier.height(registryCardFaceHeight()),
            subtitle = cardSessionLabel(record.model),
            sourceBadge = record.sourceListLabel(),
        )

        SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
            when (associated) {
                is AssociatedWalletsLookup.Ready -> if (associated.wallets.isEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(CardText.get(R.string.card_manage_linked), style = AppText.BodyStrong, color = DeepInk)
                            Text(CardText.get(R.string.card_manage_local_wallet_count), style = AppText.Caption, color = TextSecondary)
                        }
                        Text(CardText.get(R.string.card_manage_none), style = AppText.Secondary, color = TextSecondary)
                    }
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(AppShape.Control)
                            .clickable(role = Role.Button) { walletsExpanded = !showWalletsExpanded }
                            .semantics { stateDescription = if (showWalletsExpanded) CardText.get(R.string.card_manage_expanded) else CardText.get(R.string.card_manage_collapsed) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(CardText.get(R.string.card_manage_linked), Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
                        Text(CardText.get(R.string.card_manage_wallet_count, associated.wallets.size), style = AppText.Secondary, color = TextSecondary)
                        DisclosureChevron(showWalletsExpanded)
                    }
                    if (showWalletsExpanded) {
                        Column(
                            Modifier.padding(bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (wallet in associated.wallets) {
                                LinkedWalletRow(
                                    wallet = wallet,
                                    currentNetwork = state.homeNetwork,
                                    onClick = { session.openLinkedWallet(wallet) },
                                )
                            }
                        }
                    }
                }
                is AssociatedWalletsLookup.Unavailable, null -> {
                    val reason = associated?.reason
                        ?: CardText.get(R.string.card_manage_linked_unavailable)
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(CardText.get(R.string.card_manage_linked), style = AppText.BodyStrong, color = DeepInk)
                            Text(reason, style = AppText.Caption, color = WarningFg)
                        }
                        CardStatusValue(CardText.get(R.string.card_manage_unreadable), alert = HintKind.WARNING)
                    }
                }
            }

            Hairline()

            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(AppShape.Control)
                    .clickable(role = Role.Button) { identityExpanded = !identityExpanded }
                    .semantics { stateDescription = if (identityExpanded) CardText.get(R.string.card_manage_expanded) else CardText.get(R.string.card_manage_collapsed) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(CardText.get(R.string.card_manage_identity_info), Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
                DisclosureChevron(identityExpanded)
            }
            if (identityExpanded) {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StackedMonoValue(CardText.get(R.string.card_manage_identity_info), record.keyHex)
                    Text(CardText.get(R.string.card_manage_saved_source, record.sourceLabel()), style = AppText.Secondary, color = TextSecondary)
                    when {
                        record.model == CardModel.KEYCARD4 && record.source == CardIdentityRecordSource.NFC_SETUP ->
                            Text(
                                CardText.get(R.string.card_manage_nfc_setup),
                                style = AppText.Caption,
                                color = TextSecondary,
                            )
                        record.source == CardIdentityRecordSource.BACKUP ->
                            Text(
                                CardText.get(R.string.card_manage_identity_backup),
                                style = AppText.Caption,
                                color = TextSecondary,
                            )
                    }
                }
            }
        }

        state.cardRegistry.crossNetworkNotice?.let {
            HintCard(it, kind = HintKind.WARNING)
        }
        state.cardRegistry.error?.let {
            HintCard(it, kind = HintKind.DANGER)
        }

        val blockedByLinkedWallets = state.cardRegistry.deleteBlockedExpandWallets && !linkedWallets.isNullOrEmpty()
        if (blockedByLinkedWallets) {
            Primary(CardText.get(R.string.card_manage_linked_wallets), enabled = !state.busy) {
                session.openFirstAssociatedWallet()
            }
        }

        if (renaming) {
            SubtleCard {
                CardLabelField(
                    value = draftLabel,
                    onValueChange = { draftLabel = it },
                    enabled = !state.busy,
                    label = CardText.get(R.string.card_manage_rename),
                    placeholder = record.displayName,
                    filled = true,
                )
            }
            Primary(CardText.get(R.string.card_manage_save), enabled = !state.busy && normalizeCardLabel(draftLabel) != null) {
                session.renameKeycardRecord(draftLabel)
                renaming = false
            }
            Quiet(CardText.get(R.string.card_manage_cancel_change)) {
                draftLabel = record.displayName
                renaming = false
            }
        } else if (deleting) {
            HintCard(CardText.get(R.string.card_manage_remove_warning), kind = HintKind.WARNING)
            DangerPrimary(CardText.get(R.string.card_manage_remove_local), enabled = !state.busy) {
                deleting = false
                session.deleteKeycardRecord()
            }
            Quiet(CardText.get(R.string.card_manage_cancel_remove)) { deleting = false }
        } else {
            SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                ListRow(
                    title = CardText.get(R.string.card_manage_rename),
                    icon = IconKind.EDIT,
                    enabled = !state.busy,
                    onClick = {
                        draftLabel = record.displayName
                        renaming = true
                    },
                )
                Hairline(46.dp)
                ListRow(
                    title = CardText.get(R.string.card_manage_change_pin),
                    icon = IconKind.KEY,
                    enabled = !state.busy,
                    onClick = {
                        if (nfc != NfcAvailability.ENABLED) {
                            nfcGuide = nfc
                        } else {
                            val target = ExpectedCardTarget(record.model, record.key, record.displayName)
                            if (startCardTargetSession != null) {
                                startCardTargetSession(SessionAction.CARD_PIN_MANAGE, target)
                            } else {
                                session.beginCardPinManage(target)
                            }
                        }
                    },
                )
                Hairline(46.dp)
                ListRow(
                    title = CardText.get(R.string.card_manage_remove_local),
                    icon = IconKind.TRASH,
                    enabled = !state.busy,
                    onClick = {
                        val refreshed = session.refreshCardAssociatedWallets()
                        if (refreshed is AssociatedWalletsLookup.Ready && refreshed.wallets.isEmpty()) {
                            deleting = true
                        }
                    },
                )
            }
            SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                ListRow(
                    title = CardText.get(R.string.card_manage_reset),
                    icon = IconKind.RESET,
                    danger = true,
                    enabled = !state.busy,
                    onClick = {
                        if (nfc != NfcAvailability.ENABLED) {
                            nfcGuide = nfc
                        } else {
                            val target = ExpectedCardTarget(record.model, record.key, record.displayName)
                            if (startCardTargetSession != null) {
                                val action = if (record.model == CardModel.KEYCARD4) SessionAction.KEYCARD_RESET
                                else SessionAction.CARD_RESET
                                startCardTargetSession(action, target)
                            } else {
                                session.beginTargetedReset(target)
                            }
                        }
                    },
                )
            }
        }
    }
    nfcGuide?.let { availability ->
        NfcGuideSheet(availability, openNfcSettings) { nfcGuide = null }
    }
}

@Composable private fun LinkedWalletRow(
    wallet: LinkedWalletSummary,
    currentNetwork: AppNetwork,
    onClick: () -> Unit,
) {
    val scriptShort = when (wallet.accountType) {
        AccountType.P2PKH -> "P2PKH"
        AccountType.P2SH_P2WPKH -> "P2SH-P2WPKH"
        AccountType.P2WPKH -> "P2WPKH"
        AccountType.P2TR -> "P2TR"
        AccountType.P2WSH -> "P2WSH"
        AccountType.P2SH_MULTISIG -> "P2SH"
        AccountType.P2SH_P2WSH -> "P2SH-P2WSH"
    }
    val modeLabel = if (wallet.accountType == AccountType.P2WSH) {
        if (wallet.pendingMultisig) CardText.get(R.string.card_manage_multisig_pending) else CardText.get(R.string.card_manage_multisig)
    } else {
        CardText.get(R.string.card_manage_singlesig)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Control)
            .background(Soft)
            .border(1.dp, Hair, AppShape.Control)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(wallet.name, style = AppText.BodyStrong, color = DeepInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "$modeLabel · $scriptShort · ${wallet.derivationPath}",
                style = AppText.Caption,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (wallet.network != currentNetwork) {
            StatusBadge(
                if (wallet.network == AppNetwork.SIGNET) "Signet" else CardText.get(R.string.card_manage_mainnet),
                color = if (wallet.network == AppNetwork.SIGNET) SignetOchre else NeutralFg,
                backgroundColor = if (wallet.network == AppNetwork.SIGNET) SignetBg else NeutralBg,
            )
        }
        Icon(IconKind.CHEVRON, TextSecondary, size = 16.dp)
    }
}

internal fun CardIdentityRecord.sourceLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> CardText.get(R.string.card_manage_imported_record)
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_manage_local_nfc) else CardText.get(R.string.card_manage_local_setup)
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> CardText.get(R.string.card_manage_verified_source)
}

internal fun CardIdentityRecord.sourceListLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> CardText.get(R.string.card_manage_imported)
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_manage_local_write) else CardText.get(R.string.card_manage_local_setup)
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> CardText.get(R.string.card_manage_verified_source)
}
