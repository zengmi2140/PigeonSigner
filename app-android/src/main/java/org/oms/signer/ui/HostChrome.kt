package org.oms.signer.ui

import androidx.compose.ui.platform.testTag
import org.oms.signer.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.session.CardErrorActionKind
import org.oms.signer.session.CardFamilyContext
import org.oms.signer.session.CardPinManageStage
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostError
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState
import org.oms.signer.session.cardErrorAction
import org.oms.signer.session.hostErrorMessage
import org.oms.signer.session.hostErrorTitle

@Composable
internal fun WalletProfileGate(state: WalletProfileStartupState, onAction: (WalletProfileAction) -> Unit) {
    var confirmRebuild by remember(state.stage) { mutableStateOf(false) }
    val busy = state.stage == WalletProfileStage.Checking || state.stage == WalletProfileStage.Working
    Page(
        spacing = 10.dp,
        centerBody = true,
        foot = {
            when (state.stage) {
                WalletProfileStage.Locked -> Primary(stringResource(R.string.common_verify_screen_lock)) { onAction(WalletProfileAction.Unlock) }
                WalletProfileStage.Failed -> if (confirmRebuild) {
                    DangerPrimary(stringResource(R.string.common_rebuild)) {
                        confirmRebuild = false
                        onAction(WalletProfileAction.Rebuild)
                    }
                    Quiet(stringResource(R.string.common_back)) { confirmRebuild = false }
                } else {
                    Primary(stringResource(R.string.common_unlock_retry)) { onAction(WalletProfileAction.Unlock) }
                    DangerGhost(stringResource(R.string.common_clear_wallets)) { confirmRebuild = true }
                }
                else -> Unit
            }
        },
    ) {
        when (state.stage) {
            WalletProfileStage.Checking, WalletProfileStage.Working -> {
                HeroBadge(IconKind.LOCK, HintKind.INFO)
                Title(if (state.stage == WalletProfileStage.Checking) stringResource(R.string.common_checking) else stringResource(R.string.common_verifying), center = true)
                if (!busy) Unit else LinearProgressIndicator(Modifier.fillMaxWidth(0.7f), color = DeepInk, trackColor = Soft)
            }
            WalletProfileStage.Locked -> {
                HeroBadge(IconKind.LOCK, HintKind.INFO)
                Title(stringResource(R.string.common_unlock), center = true)
                Sub(stringResource(R.string.common_unlock_reason), center = true)
            }
            WalletProfileStage.Failed -> {
                if (confirmRebuild) {
                    HeroBadge(IconKind.ALERT_CIRCLE, HintKind.DANGER)
                    Title(stringResource(R.string.common_clear_wallets_title), center = true)
                    Sub(stringResource(R.string.common_clear_wallets_detail), center = true)
                } else {
                    HeroBadge(IconKind.ALERT_CIRCLE, HintKind.WARNING)
                    Title(stringResource(R.string.common_unreadable), center = true)
                    Sub(stringResource(R.string.common_storage_error), center = true)
                }
            }
            WalletProfileStage.Open -> Unit
        }
        if (state.authenticationUnavailable) {
            Sub(stringResource(R.string.common_auth_unavailable), center = true)
        }
    }
}

internal data class WorkbenchChrome(
    val title: String? = null,
    val showBack: Boolean = false,
    val onBack: (() -> Unit)? = null,
    val walletHome: Boolean = false,
    val viewToggle: HomeViewToggle? = null,
)

internal data class HomeViewToggle(val showList: Boolean, val onClick: () -> Unit)

internal fun barTitle(state: HostState, text: (Int) -> String): String? = when (state.page) {
    HostPage.CARD_IDENTIFY -> text(R.string.common_identify)
    HostPage.CARD_FAMILY -> text(R.string.common_choose_card)
    HostPage.CARD_VERSION -> text(R.string.common_choose_model)
    HostPage.CARD_ACTIONS -> text(R.string.common_card_tools)
    HostPage.KEYCARD_REGISTRY -> text(R.string.common_my_cards)
    HostPage.KEYCARD_DETAIL -> text(R.string.common_card_detail)
    HostPage.KEYCARD_MANAGE -> text(R.string.common_keycard_setup)
    HostPage.KEYCARD_SETUP -> text(R.string.common_write_identity)
    HostPage.KEYCARD_CREDENTIALS -> text(R.string.common_set_pin)
    HostPage.CARD_PIN_MANAGE -> if (state.cardPinManage?.stage == CardPinManageStage.ENTER_PUK) text(R.string.common_unlock_puk) else text(R.string.common_manage_pin)
    HostPage.CARD_FINGERPRINT -> text(R.string.common_verify_fingerprint)
    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE ->
        if (state.page == HostPage.CARD_FIRST_TAP && !state.cardSession.pinAllowed) {
            if (state.cardSession.verifyOnly) text(R.string.common_verify_card) else text(R.string.common_identify)
        } else if (state.cardSession.wrongCardRetry || state.cardSession.waitingForTap || state.busy || state.cardSession.sessionPin) text(R.string.common_authorize_card)
        else text(R.string.common_authorize_signing)
    HostPage.PSBT_SCAN -> text(R.string.common_scan_tx)
    HostPage.ADDRESS -> text(R.string.common_addresses)
    HostPage.ADDRESS_SCAN -> text(R.string.common_scan_address)
    HostPage.ADDRESS_RESULT -> text(R.string.common_verification)
    HostPage.POLICY_SCAN -> text(R.string.common_scan_policy)
    HostPage.POLICY_REVIEW -> text(R.string.common_review_policy)
    HostPage.ACCOUNT_QR -> text(R.string.common_export_account)
    HostPage.ACCOUNT -> if (state.wallet == null) text(R.string.common_choose_type) else text(R.string.common_account_settings)
    HostPage.WALLET -> text(R.string.common_temporary_wallet)
    HostPage.REVIEW, HostPage.ADDRESS_DETAIL -> text(R.string.common_review_tx)
    HostPage.SIGNING, HostPage.INTERRUPTED -> text(R.string.common_sign_card)
    HostPage.SIGNED_QR -> text(R.string.common_signed)
    HostPage.REJECTED -> text(R.string.common_review_tx)
    HostPage.CARD_INIT -> state.cardInit?.let(::cardInitTitle)
    HostPage.CARD_RESET -> cardResetPageTitle(state.cardReset)
    else -> null
}

@Composable internal fun TopBar(
    title: String?,
    showBack: Boolean,
    connectivity: Connectivity,
    home: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    viewToggle: HomeViewToggle? = null,
) {
    val offlineDescription = stringResource(R.string.common_offline_ready)
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).background(AppBg)
            .padding(horizontal = if (home) 18.dp else 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        val trailingWidth = if (connectivity.offline) 32.dp else 12.dp + 39.dp * fontScale
        val titleInset = maxOf(48.dp, trailingWidth).coerceAtMost(maxWidth * 0.43f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                ChromeButton(IconKind.BACK, stringResource(R.string.common_back), !busy, onBack)
            } else if (home) {
                Text(
                    stringResource(R.string.common_my_wallets), Modifier.weight(1f).padding(start = 6.dp),
                    style = AppText.H1, color = DeepInk,
                )
            }
            if (!home) Spacer(Modifier.weight(1f))
            if (connectivity.offline) {
                if (home) {
                    StatusBadge(stringResource(R.string.common_offline), color = OfflineGreen, backgroundColor = OfflineBg, borderColor = SuccessOutline,
                        icon = IconKind.AIRPLANE,
                        modifier = Modifier.semantics { contentDescription = offlineDescription })
                } else {
                    Box(Modifier.size(24.dp).semantics { contentDescription = offlineDescription },
                        contentAlignment = Alignment.Center) {
                        Icon(IconKind.AIRPLANE, OfflineGreen, size = 17.dp)
                    }
                }
            } else {
                Text(stringResource(R.string.common_online), style = AppText.Caption, color = DangerFg, maxLines = 1)
            }
            if (home) {
                viewToggle?.let {
                    ChromeButton(if (it.showList) IconKind.HOME_LIST else IconKind.HOME_CARD,
                        if (it.showList) stringResource(R.string.common_list_view) else stringResource(R.string.common_card_view), !busy, it.onClick)
                }
                ChromeButton(IconKind.SETTINGS, stringResource(R.string.common_settings), !busy, onInfo)
            }
        }
        if (title != null && !home) {
            Text(
                title, Modifier.fillMaxWidth().padding(horizontal = titleInset, vertical = 4.dp),
                style = AppText.H2, color = DeepInk, textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable private fun ChromeButton(icon: IconKind, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).testTag("chrome_${icon.name}").clip(AppShape.Pill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(34.dp).background(SurfaceWhite, AppShape.Pill).border(1.dp, Hair, AppShape.Pill),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                if (enabled) DeepInk else DisabledText,
                size = when (icon) {
                    IconKind.HOME_LIST -> 15.dp
                    IconKind.HOME_CARD -> 16.dp
                    else -> 19.dp
                },
            )
        }
    }
}

@Composable internal fun NetworkSegment(
    label: String,
    active: Boolean,
    color: Color,
    enabled: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        Modifier.height(if (compact) 26.dp else 34.dp).clip(AppShape.Pill)
            .background(if (active) color else Color.Transparent)
            .clickable(enabled = enabled && !active, role = Role.Tab, onClick = onClick)
            .semantics { selected = active }
            .padding(horizontal = if (compact) 10.dp else 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold), color = if (active) SurfaceWhite else TextSecondary)
    }
}

@Composable internal fun OfflineGate(
    connectivity: Connectivity,
    openSystemSettings: () -> Unit,
) {
    Page(foot = {
        Primary(stringResource(R.string.common_system_settings), onClick = openSystemSettings)
        Text(
            stringResource(R.string.common_recheck),
            Modifier.fillMaxWidth(),
            style = AppText.Caption,
            color = TextTertiary,
            textAlign = TextAlign.Center,
        )
    }) {
        Column(
            Modifier.fillMaxWidth().padding(top = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HeroBadge(IconKind.SHIELD_OFFLINE, HintKind.WARNING)
            Title(stringResource(R.string.common_offline_check), center = true)
            Sub(stringResource(R.string.common_offline_reason), center = true)
        }
        SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(0.dp)) {
            GateRow(stringResource(R.string.common_airplane), connectivity.airplane, IconKind.AIRPLANE, stringResource(R.string.common_on), stringResource(R.string.common_enable), openSystemSettings)
            Hairline()
            GateRow(
                "Wi-Fi",
                !connectivity.wifi,
                if (connectivity.wifi) IconKind.WIFI else IconKind.WIFI_OFF,
                stringResource(R.string.common_off),
                stringResource(R.string.common_disable),
                openSystemSettings,
            )
            Hairline()
            GateRow(stringResource(R.string.common_bluetooth), !connectivity.bluetooth, IconKind.BLUETOOTH, stringResource(R.string.common_off), stringResource(R.string.common_disable), openSystemSettings)
        }
    }
}

@Composable private fun GateRow(
    name: String,
    pass: Boolean,
    icon: IconKind,
    okLabel: String,
    pendingLabel: String,
    onFix: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (pass) SurfaceWhite else Color(0xfffffdf7))
            .then(if (!pass) Modifier.clickable(role = Role.Button, onClick = onFix) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small).background(if (pass) SuccessBg else Color(0xfffef3c7)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (pass) OfflineGreen else WarningAccent, size = 18.dp)
        }
        Text(name, style = AppText.BodyStrong, color = DeepInk, modifier = Modifier.weight(1f))
        Row(
            Modifier.clip(AppShape.Pill)
                .background(if (pass) SuccessBg else WarningBg)
                .border(1.dp, if (pass) SuccessOutline else WarningOutline, AppShape.Pill)
                .padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (pass) {
                Icon(IconKind.CHECK, OfflineGreen, size = 11.dp)
                Text(okLabel, style = AppText.Caption.copy(fontWeight = FontWeight.Bold), color = SuccessFg)
            } else {
                Text(pendingLabel, style = AppText.Caption.copy(fontWeight = FontWeight.Bold), color = WarningAccent)
                Icon(IconKind.CHEVRON, WarningAccent, size = 11.dp)
            }
        }
    }
}

@Composable private fun connectionSummary(connectivity: Connectivity): String = listOfNotNull(
    if (!connectivity.airplane) stringResource(R.string.common_airplane_off) else null,
    if (connectivity.wifi) stringResource(R.string.common_wifi_on) else null,
    if (connectivity.bluetooth) stringResource(R.string.common_bluetooth_on) else null,
).joinToString(stringResource(R.string.common_list_separator))

@Composable internal fun EndedPage(state: HostState) {
    Page(spacing = 10.dp, centerBody = true) {
        when {
            state.error == HostError.INTERNAL -> {
                HeroBadge(IconKind.INFO, HintKind.INFO)
                Title(stringResource(R.string.common_ended), center = true)
                Sub(stringResource(R.string.common_cleaning), center = true)
            }
            state.externalConnection -> {
                HeroBadge(IconKind.ALERT_CIRCLE, HintKind.DANGER)
                Title(stringResource(R.string.common_connection), center = true)
                Sub(
                    stringResource(R.string.common_connection_detail, connectionSummary(state.connectivity).ifEmpty { stringResource(R.string.common_offline_changed) }),
                    center = true,
                )
            }
            state.timedOut -> {
                HeroBadge(IconKind.CLOCK, HintKind.NEUTRAL)
                Title(stringResource(R.string.common_timeout), center = true)
                Sub(stringResource(R.string.common_timeout_detail), center = true)
            }
            else -> {
                HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title(stringResource(R.string.common_ended), center = true)
                Sub(stringResource(R.string.common_ended_detail), center = true)
            }
        }
    }
}

/** Split-screen and freeform windows are blocked so nothing can cover the page. */
@Composable internal fun MultiWindowPage() {
    Page(spacing = 10.dp, centerBody = true) {
        HeroBadge(IconKind.SPLIT_WINDOW, HintKind.INFO)
        Title(stringResource(R.string.common_fullscreen), center = true)
        Sub(stringResource(R.string.common_fullscreen_detail), center = true)
    }
}

@Composable internal fun ErrorPage(state: HostState, session: SessionController) {
    val error = state.error ?: return
    val cardAction = cardErrorAction(error)
    Page(spacing = 10.dp, centerBody = true, foot = {
        if (state.savedProfile && error == HostError.CARD_WALLET_MISMATCH) {
            Primary(stringResource(R.string.common_back_retry), enabled = !state.busy) { session.endSession() }
        } else if (cardAction == null) {
            Primary(stringResource(R.string.common_retry), enabled = !state.busy, onClick = session::dismissError)
            Quiet(stringResource(R.string.common_home), enabled = !state.busy) { session.endSession() }
        } else when (cardAction.kind) {
            CardErrorActionKind.RETURN_TO_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::dismissError)
                Quiet(stringResource(R.string.common_home), enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.CLOSE_FLOW -> {
                Primary(cardAction.label, enabled = !state.busy, onClick = session::cancelCardIdentityFlow)
                Quiet(stringResource(R.string.common_home), enabled = !state.busy) { session.endSession() }
            }
            CardErrorActionKind.END_SESSION -> Primary(cardAction.label, enabled = !state.busy) { session.endSession() }
        }
    }) {
        BigMark(Mark.ALERT)
        Title(hostErrorTitle(error), center = true)
        Sub(hostErrorMessage(error, session.selectedCardModel), center = true)
    }
}
