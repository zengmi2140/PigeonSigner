package org.oms.signer.ui

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.oms.signer.R
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardModel
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.CardFamilyContext
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.cardSessionLabel

@Composable internal fun EnrollmentCardFamilyPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    openNfcSettings: () -> Unit,
    wordList: List<String> = emptyList(),
    startSession: ((SessionAction) -> Unit)? = null,
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)? = null,
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    val ctx = state.cardSession.familyContext
    fun select(family: CardFamily) {
        if (nfc != NfcAvailability.ENABLED) {
            nfcGuide = nfc
            return
        }
        when (ctx) {
            CardFamilyContext.WALLET -> session.selectEnrollmentCardFamily(family)
            CardFamilyContext.INIT -> {
                val action = if (family == CardFamily.KEYCARD) SessionAction.KEYCARD_MANAGE else SessionAction.SATOCHIP_INIT
                when {
                    startWorkbenchSession != null -> startWorkbenchSession(action, state.homeNetwork, null)
                    startSession != null -> startSession(action)
                    else -> session.selectManagementCardFamily(family, wordList)
                }
            }
            CardFamilyContext.RESET -> {
                val action = if (family == CardFamily.KEYCARD) SessionAction.KEYCARD_RESET else SessionAction.SATOCHIP_RESET
                when {
                    startWorkbenchSession != null -> startWorkbenchSession(action, state.homeNetwork, null)
                    startSession != null -> startSession(action)
                    else -> session.selectManagementCardFamily(family, wordList)
                }
            }
        }
    }
    val footerHint = when (ctx) {
        CardFamilyContext.WALLET -> stringResource(R.string.common_family_wallet)
        CardFamilyContext.INIT -> stringResource(R.string.common_family_init)
        CardFamilyContext.RESET -> stringResource(R.string.common_family_reset)
    }
    Page(spacing = 12.dp) {
        CardFamilyChoice(
            "Satochip",
            "0.12 / 0.16",
            stringResource(R.string.common_satochip),
            enabled = !state.busy,
            brandResource = R.drawable.brand_satochip,
            onClick = { select(CardFamily.SATOCHIP) },
        )
        CardFamilyChoice(
            "Keycard",
            "4.0",
            stringResource(R.string.common_keycard),
            enabled = !state.busy,
            brandResource = R.drawable.brand_keycard,
            onClick = { select(CardFamily.KEYCARD) },
        )
        Text(
            footerHint,
            Modifier.fillMaxWidth().padding(top = 4.dp),
            style = AppText.Caption,
            color = TextSecondary,
            textAlign = TextAlign.Center,
        )
    }
    nfcGuide?.let { NfcGuideSheet(it, openNfcSettings) { nfcGuide = null } }
}

@Composable internal fun CardVersionPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    wordList: List<String>,
) {
    val selectedFamily = state.cardSession.selectedFamily
    val versions = listOf(
        CardModelChoice(CardModel.SATOCHIP_V0_12, "Satochip 0.12", "", stringResource(R.string.common_satochip_old), R.drawable.brand_satochip),
        CardModelChoice(CardModel.SATOCHIP_V0_16, "Satochip 0.16", "", stringResource(R.string.common_satochip_new), R.drawable.brand_satochip),
        CardModelChoice(CardModel.KEYCARD4, "Keycard 4.0", "", stringResource(R.string.common_keycard_version), R.drawable.brand_keycard),
    ).filter { choice ->
        !state.enrollingWallet || selectedFamily == null || when (selectedFamily) {
            CardFamily.SATOCHIP -> choice.model != CardModel.KEYCARD4
            CardFamily.KEYCARD -> choice.model == CardModel.KEYCARD4
        }
    }
    Page(spacing = 12.dp) {
        cardEntryMessage(nfc, null)?.let { HintCard(it, kind = HintKind.WARNING) }
        versions.forEach { choice ->
            CardFamilyChoice(
                choice.title,
                choice.badge,
                choice.detail,
                enabled = !state.busy && nfc == NfcAvailability.ENABLED,
                brandResource = choice.brandResource,
                onClick = { session.chooseCardVersion(choice.model, wordList) },
            )
        }
        Text(
            stringResource(R.string.common_manual_model),
            Modifier.fillMaxWidth().padding(top = 4.dp),
            style = AppText.Caption,
            color = TextSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

private data class CardModelChoice(
    val model: CardModel,
    val title: String,
    val badge: String,
    val detail: String,
    val brandResource: Int,
)

@Composable
private fun CardFamilyChoice(
    title: String,
    badge: String,
    detail: String,
    enabled: Boolean,
    brandResource: Int,
    onClick: () -> Unit,
) {
    val separator = stringResource(R.string.common_separator)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Large)
            .background(if (enabled) SurfaceWhite else NeutralBg)
            .border(1.dp, Hair, AppShape.Large)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(if (brandResource == R.drawable.brand_satochip) "entry_satochip" else "entry_keycard")
            .semantics { contentDescription = listOf(title, badge, detail).filter { it.isNotEmpty() }.joinToString(separator) }
            .heightIn(min = 76.dp)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(AppShape.Control).background(SurfaceWhite).border(1.dp, Hair, AppShape.Control),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(brandResource),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                contentScale = ContentScale.Fit,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = AppText.H2, color = if (enabled) DeepInk else TextSecondary)
                if (badge.isNotEmpty()) {
                    Text(badge, style = AppText.Caption.copy(fontFamily = FontFamily.Monospace), color = TextSecondary)
                }
            }
            Text(detail, style = AppText.Secondary, color = TextSecondary)
        }
        Icon(IconKind.CHEVRON, TextTertiary, size = 18.dp)
    }
}

@Composable internal fun CardIdentifyPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
) {
    val view = state.cardIdentify ?: return
    val identified = view.identified
    Page(centerBody = view.waitingForTap && identified == null, foot = {
        if (identified == null) {
            if (!view.waitingForTap) {
                Primary(
                    if (view.notice == null) stringResource(R.string.common_tap) else stringResource(R.string.common_tap_again),
                    enabled = !state.busy && nfc == NfcAvailability.ENABLED,
                ) { session.waitForCardIdentify() }
            }
            if (view.notice != null) {
                Quiet(stringResource(R.string.common_manual_select), enabled = !state.busy) { session.showCardVersionFallback() }
            }
            Quiet(stringResource(R.string.common_cancel), enabled = !state.busy) { session.cancelCardIdentify() }
        } else {
            Primary(stringResource(R.string.common_continue), enabled = !state.busy, onClick = { session.continueCardIdentify() })
            Quiet(stringResource(R.string.common_cancel), enabled = !state.busy) { session.cancelCardIdentify() }
        }
    }) {
        if (identified == null && view.waitingForTap) {
            TapWaiting(
                message = "",
                title = stringResource(R.string.common_tap),
                instruction = stringResource(R.string.common_hold_card),
                animate = state.foreground && !state.endConfirmation,
            )
        } else if (identified == null) {
            Sub(cardEntryMessage(nfc, null) ?: stringResource(R.string.common_identify_hint), center = true)
            view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
        } else {
            Title(stringResource(R.string.common_identified), center = true)
            CardIdentityStatusCard(
                name = cardProtocolLabel(identified) ?: cardSessionLabel(identified),
                subtitle = stringResource(R.string.common_read_only),
                rows = listOf(
                    Triple(
                        stringResource(R.string.common_identity_result),
                        when (view.action) {
                            CardEntryAction.SIGN -> stringResource(R.string.common_read_account)
                            CardEntryAction.INIT -> stringResource(R.string.common_prepare_init)
                            CardEntryAction.RESET -> stringResource(R.string.common_prepare_reset)
                        },
                        HintKind.NEUTRAL,
                    ),
                ),
            )
        }
    }
}

@Composable internal fun CardActionsPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    openNfcSettings: () -> Unit = {},
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    Page(spacing = 12.dp) {
        SubtleCard(spacing = 0.dp) {
            ListRow(
                tag = "entry_my_cards",
                title = stringResource(R.string.common_my_cards),
                subtitle = stringResource(R.string.common_cards_hint),
                icon = IconKind.CARD,
                enabled = !state.busy,
                onClick = session::showKeycardRegistry,
            )
            Hairline(46.dp)
            ListRow(
                tag = "entry_init_card",
                title = stringResource(R.string.common_init_card),
                subtitle = stringResource(R.string.common_init_hint),
                icon = IconKind.SEED,
                enabled = !state.busy,
                onClick = {
                    if (nfc != NfcAvailability.ENABLED) {
                        nfcGuide = nfc
                    } else {
                        session.showCardFamilyFor(CardFamilyContext.INIT)
                    }
                },
            )
        }
        SubtleCard(spacing = 0.dp) {
            ListRow(
                tag = "entry_reset_card",
                title = stringResource(R.string.common_reset_card),
                subtitle = stringResource(R.string.common_reset_hint),
                icon = IconKind.RESET,
                danger = true,
                enabled = !state.busy,
                onClick = {
                    if (nfc != NfcAvailability.ENABLED) {
                        nfcGuide = nfc
                    } else {
                        session.showCardFamilyFor(CardFamilyContext.RESET)
                    }
                },
            )
        }
    }
    nfcGuide?.let { availability ->
        NfcGuideSheet(availability, openNfcSettings) { nfcGuide = null }
    }
}

@Composable internal fun ScanPage(
    state: HostState,
    session: SessionController,
    visible: Boolean,
    permission: CameraPermission,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
) {
    val address = state.page == HostPage.ADDRESS_SCAN
    val policy = state.page == HostPage.POLICY_SCAN
    val scanError = state.scanError?.resolve(LocalContext.current::getString)
    Page(spacing = 6.dp, centerBody = !permission.granted || state.scanError != null, foot = {
        if (!permission.granted) {
            Primary(
                if (permission.blocked) stringResource(R.string.common_app_settings) else stringResource(R.string.common_allow_camera),
                onClick = if (permission.blocked) openSettings else requestCamera,
            )
        } else if (state.scanError != null) {
            Primary(stringResource(R.string.common_scan_again), onClick = session::restartScanner)
        } else if (shouldShowScannerRestart(state.scanPercent, scanError)) {
            Ghost(stringResource(R.string.common_scan_again), onClick = session::restartScanner)
        }
    }) {
        val prompt = when {
            address -> stringResource(R.string.common_address_hint)
            policy -> stringResource(R.string.common_policy_hint)
            else -> stringResource(R.string.common_transaction_hint)
        }
        ScannerViewport(
            permissionGranted = permission.granted,
            permissionBlocked = permission.blocked,
            visible = visible,
            foreground = state.foreground,
            scanError = scanError,
            scanPercent = state.scanPercent,
            prompt = prompt,
            showProgress = !address,
        ) {
            QrScanPreview(
                Modifier.fillMaxWidth().height(minOf(244.dp, LocalViewport.current - 120.dp).coerceAtLeast(160.dp)),
                if (policy) CameraScanMode.POLICY else if (address) CameraScanMode.ADDRESS else CameraScanMode.PSBT,
                state.scanRevision,
                session::publicScanResult,
                session::scanFailed,
                session::scanCameraRunning,
                session::trackCameraDrain,
                expectedNetwork = state.wallet?.network ?: state.homeNetwork,
            )
        }
    }
}
