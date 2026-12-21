package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.oms.signer.HomeViewMode
import org.oms.signer.HomeViewPreference
import org.oms.signer.R
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.card.NfcAvailability
import org.oms.signer.qr.isMultisig
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.defaultCardLabel
import org.oms.signer.session.defaultCardPrefix
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName

private enum class WorkbenchPage { HOME, WALLET }

private data class WalletManagementRequest(val profile: WalletProfile, val stage: WalletManagementStage)

@Composable
internal fun walletNetworkLabel(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) stringResource(R.string.account_network_bitcoin) else "Signet"

@Composable
private fun WalletProfile.multisigSummary(): String? {
    val descriptor = account.multisigDescriptor ?: return null
    val threshold = descriptor.substringAfter("sortedmulti(").substringBefore(',')
    return stringResource(
        R.string.wallet_profile_multisig_badge,
        threshold,
        descriptor.count { it == '[' },
    )
}

@Composable
private fun WalletProfile.workbenchModeLabel(): String = when {
    kind == WalletProfileKind.MultiSig && account.multisigDescriptor == null ->
        stringResource(R.string.wallet_profile_pending_badge)
    else -> multisigSummary() ?: stringResource(R.string.account_mode_singlesig)
}

@Composable
private fun WalletProfile.shortAddressType(): String = accountScriptLabel(scriptType)

@Composable
internal fun accountScriptLabel(scriptType: AccountType): String = when (scriptType) {
    AccountType.P2PKH -> "P2PKH"
    AccountType.P2SH_P2WPKH -> "P2SH-P2WPKH"
    AccountType.P2WPKH -> "P2WPKH"
    AccountType.P2TR -> "P2TR"
    AccountType.P2SH_MULTISIG -> stringResource(R.string.wallet_script_p2sh_multisig)
    AccountType.P2SH_P2WSH -> "P2SH-P2WSH"
    AccountType.P2WSH -> "P2WSH"
}

private fun WalletSignerBinding.record(records: List<CardIdentityRecord>?) = records?.singleOrNull {
    it.model == cardModel && it.keyHex.equals(cardIdentityPublicKeyHex, ignoreCase = true)
}

private fun WalletSignerBinding.label(records: List<CardIdentityRecord>?): String =
    record(records)?.displayName ?: defaultCardPrefix(cardModel)

private class WalletReorderController(initialOrder: List<UUID>) {
    var order by mutableStateOf(initialOrder)
        private set
    var draggedProfileId by mutableStateOf<UUID?>(null)
        private set
    var originIndex by mutableStateOf(-1)
        private set
    var targetIndex by mutableStateOf(-1)
        private set
    var deltaY by mutableStateOf(0f)
        private set
    private var suppressedClickProfileId by mutableStateOf<UUID?>(null)

    private var measuredCenters by mutableStateOf<Map<UUID, Float>>(emptyMap())
    private var dragCenters: List<Float> = emptyList()

    fun orderedProfiles(profiles: List<WalletProfile>): List<WalletProfile> {
        val byId = profiles.associateBy(WalletProfile::profileId)
        return order.mapNotNull(byId::get)
    }

    fun syncWith(authoritativeOrder: List<UUID>) {
        if (draggedProfileId == null && order != authoritativeOrder) {
            order = authoritativeOrder
            measuredCenters = emptyMap()
        }
    }

    fun updateCenter(profileId: UUID, center: Float) {
        if (draggedProfileId != null || measuredCenters[profileId] == center || !center.isFinite()) return
        measuredCenters = measuredCenters + (profileId to center)
    }

    fun suppressClick(profileId: UUID) {
        suppressedClickProfileId = profileId
    }

    fun consumeSuppressedClick(profileId: UUID): Boolean {
        if (suppressedClickProfileId != profileId) return false
        suppressedClickProfileId = null
        return true
    }

    fun clearSuppressedClick(profileId: UUID) {
        if (suppressedClickProfileId == profileId) suppressedClickProfileId = null
    }

    fun begin(profileId: UUID, fallbackCenters: List<Float>) {
        if (order.size < 2 || draggedProfileId != null) return
        val index = order.indexOf(profileId)
        if (index < 0) return
        dragCenters = order.mapIndexed { itemIndex, id ->
            measuredCenters[id] ?: fallbackCenters.getOrNull(itemIndex) ?: itemIndex * 74f
        }
        draggedProfileId = profileId
        originIndex = index
        targetIndex = index
        deltaY = 0f
    }

    fun dragBy(amountY: Float) {
        if (draggedProfileId == null || dragCenters.isEmpty() || !amountY.isFinite()) return
        val originCenter = dragCenters[originIndex]
        val lowerBound = dragCenters.first() - originCenter
        val upperBound = dragCenters.last() - originCenter
        deltaY = (deltaY + amountY).coerceIn(lowerBound, upperBound)
        targetIndex = walletReorderTargetIndex(dragCenters, originIndex, deltaY)
    }

    fun neighborOffset(index: Int): Float = when {
        draggedProfileId == null || index == originIndex -> 0f
        targetIndex < originIndex && index in targetIndex until originIndex -> dragCenters[index + 1] - dragCenters[index]
        targetIndex > originIndex && index in (originIndex + 1)..targetIndex -> dragCenters[index - 1] - dragCenters[index]
        else -> 0f
    }

    fun previewSlot(index: Int): Int = when {
        index == originIndex -> targetIndex
        targetIndex < originIndex && index in targetIndex until originIndex -> index + 1
        targetIndex > originIndex && index in (originIndex + 1)..targetIndex -> index - 1
        else -> index
    }

    fun finish(onReorder: (List<UUID>) -> Unit) {
        if (draggedProfileId != null && targetIndex != originIndex) {
            val reordered = moveWalletItem(order, originIndex, targetIndex)
            order = reordered
            measuredCenters = emptyMap()
            onReorder(reordered)
        }
        cancel()
    }

    fun cancel() {
        draggedProfileId = null
        originIndex = -1
        targetIndex = -1
        deltaY = 0f
        dragCenters = emptyList()
    }
}

@Composable
private fun WalletReorderGestureScope(content: @Composable () -> Unit) {
    val platformConfiguration = LocalViewConfiguration.current
    val reorderConfiguration = remember(platformConfiguration) {
        object : ViewConfiguration by platformConfiguration {
            override val longPressTimeoutMillis: Long = WALLET_REORDER_LONG_PRESS_MILLIS
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides reorderConfiguration, content = content)
}

@Composable
private fun Modifier.walletReorderGesture(
    enabled: Boolean,
    onStart: () -> Unit,
    onDragBy: (Float) -> Unit,
    onEnd: () -> Unit,
    onCancel: () -> Unit,
): Modifier {
    val currentStart = rememberUpdatedState(onStart)
    val currentDrag = rememberUpdatedState(onDragBy)
    val currentEnd = rememberUpdatedState(onEnd)
    val currentCancel = rememberUpdatedState(onCancel)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        detectDragGesturesAfterLongPress(
            onDragStart = { currentStart.value() },
            onDragEnd = { currentEnd.value() },
            onDragCancel = { currentCancel.value() },
            onDrag = { change, amount ->
                change.consume()
                currentDrag.value(amount.y)
            },
        )
    }
}

/** Generates a pre-filled, non-conflicting default wallet name for every enrollment path. */
internal fun defaultWalletProfileName(
    result: WalletEnrollmentResult,
    records: List<CardIdentityRecord>?,
    existingProfiles: List<WalletProfile> = emptyList(),
    multisigPrefix: String,
    walletSuffix: String,
): String {
    result.walletName?.trim()?.takeIf { validWalletName(it) }?.let { return it }
    val existingNames = existingProfiles.map { it.name.trim() }.toSet()
    val multisig = result.account.accountType.isMultisig
    val base = if (multisig) {
        multisigPrefix
    } else {
        val binding = result.binding
        val cardName = binding.record(records)?.displayName
            ?: defaultCardLabel(binding.cardModel, records.orEmpty())
        "$cardName $walletSuffix"
    }
    if (multisig) {
        var index = 1
        while ("$base #$index" in existingNames) index++
        return "$base #$index"
    }
    if (base !in existingNames) return base
    var index = 2
    while ("$base #$index" in existingNames) index++
    return "$base #$index"
}

@Composable
internal fun WalletWorkbench(
    profiles: List<WalletProfile>,
    records: List<CardIdentityRecord>?,
    nfcAvailable: Boolean,
    visible: Boolean,
    permission: CameraPermission,
    session: SessionController,
    start: (SessionAction, AppNetwork, String?) -> Unit,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    profileEditBusy: Boolean,
    profileEditError: String?,
    onSignProfile: (WalletProfile) -> Unit,
    onRenameProfile: (UUID, String) -> Unit,
    onDeleteProfile: (UUID) -> Unit,
    onCompletePolicy: (UUID, String) -> Unit = { _, _ -> },
    onReusePolicy: (UUID, String) -> Unit = { _, _ -> },
    onClearProfileEditError: () -> Unit = {},
    onReorder: (AppNetwork, List<UUID>) -> Unit = { _, _ -> },
    onChrome: (WorkbenchChrome) -> Unit,
    homeNetwork: AppNetwork = AppNetwork.BITCOIN,
    lastSavedProfileId: UUID? = null,
    onConsumeLastSavedProfile: () -> Unit = {},
    openProfileId: UUID? = null,
    onConsumeOpenProfile: () -> Unit = {},
    showPasswordProtectionPrompt: Boolean = false,
    onOpenPasswordProtection: () -> Unit = {},
    onDismissPasswordProtectionPrompt: () -> Unit = {},
    onOpenUsageGuide: () -> Unit = {},
    nfcAvailability: NfcAvailability = if (nfcAvailable) NfcAvailability.ENABLED else NfcAvailability.NO_HARDWARE,
    onOpenNfcSettings: () -> Unit = {},
) {
    val landing = WorkbenchPage.HOME
    var page by remember(landing) { mutableStateOf(landing) }
    var selected by remember { mutableStateOf<UUID?>(null) }
    var management by remember { mutableStateOf<WalletManagementRequest?>(null) }
    var openingCardBounds by remember { mutableStateOf<Rect?>(null) }
    val homeScroll = rememberScrollState()
    val walletDetailTitle = stringResource(R.string.wallet_detail_title)
    var detailChrome by remember { mutableStateOf(WorkbenchChrome(walletDetailTitle, showBack = true)) }
    var nfcGuideTarget by remember { mutableStateOf<NfcAvailability?>(null) }

    LaunchedEffect(homeNetwork) {
        selected = null
        management = null
        if (page == WorkbenchPage.WALLET) {
            page = landing
        }
    }

    LaunchedEffect(lastSavedProfileId, profiles) {
        val savedId = lastSavedProfileId ?: return@LaunchedEffect
        if (profiles.any { it.profileId == savedId }) {
            selected = savedId
            openingCardBounds = null
            page = WorkbenchPage.WALLET
            onConsumeLastSavedProfile()
        }
    }

    LaunchedEffect(openProfileId, homeNetwork, profiles) {
        val profileId = openProfileId ?: return@LaunchedEffect
        if (profiles.any { it.profileId == profileId && it.account.network == homeNetwork }) {
            selected = profileId
            openingCardBounds = null
            page = WorkbenchPage.WALLET
            onConsumeOpenProfile()
        }
    }

    val visibleProfiles = profiles.filter { it.account.network == homeNetwork }
    val context = LocalContext.current
    val viewPreference = remember(context) { HomeViewPreference(context) }
    var homeViewMode by remember(viewPreference) { mutableStateOf(viewPreference.mode) }
    val visibleProfileIds = visibleProfiles.map { it.profileId }
    val reorderController = remember(homeNetwork) {
        WalletReorderController(visibleProfileIds)
    }
    LaunchedEffect(visibleProfileIds, profileEditBusy, profileEditError) {
        if (!profileEditBusy) reorderController.syncWith(visibleProfileIds)
    }
    LaunchedEffect(visible, homeNetwork, homeViewMode) {
        if (!visible) reorderController.cancel()
    }
    val orderedVisibleProfiles = reorderController.orderedProfiles(visibleProfiles)
    val beginAddWallet = {
        if (nfcAvailability == NfcAvailability.ENABLED) {
            start(SessionAction.ADD_CARD, homeNetwork, null)
        } else {
            nfcGuideTarget = nfcAvailability
        }
    }

    val back: () -> Unit = {
        when {
            management != null -> management = null
            page != landing -> page = landing
        }
    }
    val currentBack by rememberUpdatedState(back)
    val inWalletDetail = page == WorkbenchPage.WALLET
    LaunchedEffect(page, detailChrome, homeViewMode, visibleProfiles.isNotEmpty()) {
        if (inWalletDetail) {
            onChrome(detailChrome)
        } else {
            val title = when {
                page == WorkbenchPage.HOME -> null
                else -> null
            }
            val showBack = page != WorkbenchPage.HOME
            onChrome(
                WorkbenchChrome(
                    title = title,
                    showBack = showBack,
                    onBack = if (showBack) ({ currentBack() }) else null,
                    walletHome = page == WorkbenchPage.HOME,
                    viewToggle = if (page == WorkbenchPage.HOME && visibleProfiles.isNotEmpty()) {
                        HomeViewToggle(showList = homeViewMode == HomeViewMode.Deck) {
                            reorderController.cancel()
                            homeViewMode = if (homeViewMode == HomeViewMode.Deck) HomeViewMode.List else HomeViewMode.Deck
                            viewPreference.mode = homeViewMode
                        }
                    } else null,
                ),
            )
        }
    }
    BackHandler(
        visible && !inWalletDetail && (page != WorkbenchPage.HOME ||
            management != null),
        onBack = currentBack,
    )

    Box(Modifier.fillMaxSize()) {
        val pageScroll = if (inWalletDetail) rememberScrollState() else homeScroll
        CompositionLocalProvider(LocalPageScroll provides pageScroll) {
            when (page) {
                WorkbenchPage.HOME -> Page {
                    if (showPasswordProtectionPrompt) {
                        PasswordProtectionPrompt(
                            onOpen = onOpenPasswordProtection,
                            onDismiss = onDismissPasswordProtectionPrompt,
                        )
                    }
                    profileEditError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (visibleProfiles.isEmpty()) {
                        EmptyWalletHomeState(
                            signet = if (homeNetwork == AppNetwork.SIGNET) true else false,
                            onAddWallet = beginAddWallet,
                            onOpenUsageGuide = onOpenUsageGuide,
                        )
                    } else {
                        if (homeViewMode == HomeViewMode.Deck) {
                            WalletDeck(
                                profiles = orderedVisibleProfiles,
                                records = records,
                                enabled = !profileEditBusy,
                                reorderEnabled = visible && !profileEditBusy,
                                controller = reorderController,
                                onOpen = { profile, bounds ->
                                    openingCardBounds = bounds
                                    selected = profile.profileId
                                    page = WorkbenchPage.WALLET
                                },
                                onReorder = { orderedIds -> onReorder(homeNetwork, orderedIds) },
                            )
                        } else {
                            WalletProfileList(
                                profiles = orderedVisibleProfiles,
                                records = records,
                                enabled = !profileEditBusy,
                                reorderEnabled = visible && !profileEditBusy,
                                controller = reorderController,
                                onOpen = { profile ->
                                    openingCardBounds = null
                                    selected = profile.profileId
                                    page = WorkbenchPage.WALLET
                                },
                                onManage = { profile, stage ->
                                    management = WalletManagementRequest(profile, stage)
                                },
                                onReorder = { orderedIds -> onReorder(homeNetwork, orderedIds) },
                            )
                        }
                        Box(Modifier.testTag("wallet_home_add_wallet")) {
                            Ghost(stringResource(R.string.common_add_wallet), onClick = beginAddWallet)
                        }
                    }
                    if (visibleProfiles.isNotEmpty()) Spacer(Modifier.height(12.dp))
                    CompactToolCard(
                        title = stringResource(R.string.common_card_tools),
                        detail = stringResource(R.string.wallet_card_tools_detail),
                        icon = IconKind.CARD_TOOLS,
                    ) {
                        session.showCardTools()
                    }
                }
                WorkbenchPage.WALLET -> {
                    val profile = visibleProfiles.singleOrNull { it.profileId == selected }
                    if (profile == null) {
                        LaunchedEffect(selected, visibleProfiles) { selected = null; page = landing }
                    } else WalletDetail(
                        profile = profile,
                        signerLabel = profile.signerBinding.label(records),
                        openingCardBounds = openingCardBounds,
                        onCardOpened = { openingCardBounds = null },
                        visible = visible,
                        permission = permission,
                        session = session,
                        editBusy = profileEditBusy,
                        editError = profileEditError,
                        requestCamera = requestCamera,
                        openSettings = openSettings,
                        onBack = { currentBack() },
                        onSign = onSignProfile,
                        onRenameProfile = onRenameProfile,
                        onDeleteProfile = onDeleteProfile,
                        onCompletePolicy = onCompletePolicy,
                        onReusePolicy = onReusePolicy,
                        onClearProfileEditError = onClearProfileEditError,
                        onChrome = { detailChrome = it },
                    )
                }
            }
        }
        management?.let { request ->
            WalletManagementSheets(
                profile = request.profile,
                signerLabel = request.profile.signerBinding.label(records),
                initialStage = request.stage,
                busy = profileEditBusy,
                onRename = onRenameProfile,
                onRemove = onDeleteProfile,
                onDismiss = { management = null },
            )
        }
        nfcGuideTarget?.let { availability ->
            NfcGuideSheet(availability, onOpenNfcSettings) { nfcGuideTarget = null }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyWalletHomeState(
    signet: Boolean,
    onAddWallet: () -> Unit,
    onOpenUsageGuide: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        EmptyWalletCardSlot(signet = signet, modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(16.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                if (signet) {
                    stringResource(R.string.wallet_home_signet_empty_guide_prefix)
                } else {
                    stringResource(R.string.wallet_home_empty_guide_prefix)
                },
                style = AppText.Secondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = TextTertiary,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            Row(
                modifier = Modifier
                    .clip(AppShape.Small)
                    .clickable(role = Role.Button, onClick = onOpenUsageGuide)
                    .testTag("wallet_home_learn_how")
                    .padding(horizontal = 2.dp, vertical = 2.dp)
                    .align(Alignment.CenterVertically),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    stringResource(R.string.wallet_home_learn_how),
                    style = AppText.Secondary.copy(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold),
                    color = BrandBlue,
                )
                Icon(IconKind.CHEVRON, BrandBlue, size = 13.dp)
            }
        }
        Primary(
            stringResource(R.string.common_add_wallet),
            icon = IconKind.PLUS,
            tag = "wallet_home_empty_add_wallet",
            onClick = onAddWallet,
        )
    }
}

@Composable
private fun PasswordProtectionPrompt(onOpen: () -> Unit, onDismiss: () -> Unit) {
    val dismissDescription = stringResource(R.string.wallet_password_prompt_close)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SuccessBg.copy(alpha = 0.68f))
            .border(1.dp, SuccessBorder, RoundedCornerShape(14.dp))
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.wallet_password_prompt_title), style = AppText.BodyStrong, color = SuccessFg)
            Text(stringResource(R.string.wallet_password_prompt_body), style = AppText.Caption, color = TextSecondary)
        }
        TextButton(onClick = onOpen, modifier = Modifier.testTag("wallet_password_prompt_learn")) {
            Text(stringResource(R.string.wallet_password_prompt_learn), style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = SuccessFg)
        }
        Box(
            Modifier.size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = dismissDescription }
                .testTag("wallet_password_prompt_dismiss"),
            contentAlignment = Alignment.Center,
        ) {
            Text("×", style = AppText.H2, color = TextSecondary)
        }
    }
}

@Composable
private fun CompactToolCard(
    title: String,
    detail: String,
    icon: IconKind,
    onClick: () -> Unit,
) {
    val cardToolsDescription = stringResource(R.string.wallet_card_tools_accessibility, title, detail)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(AppShape.Large)
            .background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = cardToolsDescription }
            .testTag("wallet_home_card_tools")
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, DeepInk, size = 22.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = AppText.BodyStrong, color = TextPrimary)
            Text(detail, style = AppText.Caption, color = TextSecondary)
        }
        Icon(IconKind.CHEVRON, TextTertiary, size = 16.dp)
    }
}

@Composable
private fun WalletDeck(
    profiles: List<WalletProfile>,
    records: List<CardIdentityRecord>?,
    enabled: Boolean,
    reorderEnabled: Boolean,
    controller: WalletReorderController,
    onOpen: (WalletProfile, Rect?) -> Unit,
    onReorder: (List<UUID>) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val faceHeight = walletFaceHeight(maxWidth, scale)
    val visibleStrip = 56.dp + 39.dp * (scale - 1f)
    val density = LocalDensity.current
    val fallbackCenters = profiles.indices.map { index ->
        with(density) { (faceHeight / 2 + visibleStrip * index).toPx() }
    }
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    WalletReorderGestureScope {
        Column(verticalArrangement = Arrangement.spacedBy(visibleStrip - faceHeight)) {
            profiles.forEachIndexed { index, profile ->
                androidx.compose.runtime.key(profile.profileId, controller.order) {
                    val isDragging = controller.draggedProfileId == profile.profileId
                    val targetOffset = controller.neighborOffset(index)
                    val neighborOffset by animateFloatAsState(
                        targetValue = targetOffset,
                        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 280),
                        label = "walletDeckReorderOffset",
                    )
                    val scaleTarget = if (isDragging) {
                        1.025f
                    } else {
                        (1f - (profiles.size - 1 - index) * 0.024f).coerceAtLeast(0.88f)
                    }
                    val itemScale by animateFloatAsState(
                        targetValue = scaleTarget,
                        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 180),
                        label = "walletDeckReorderScale",
                    )
                    val dragOffset = if (isDragging) controller.deltaY else neighborOffset
                    val slot = controller.previewSlot(index)
                    var cardBounds by remember { mutableStateOf<Rect?>(null) }
                    WalletProfileCardFace(
                        profile = profile,
                        signerLabel = profile.signerBinding.label(records),
                        modifier = Modifier
                            .testTag("wallet_home_profile_card")
                            .fillMaxWidth()
                            .height(faceHeight)
                            .onGloballyPositioned { coordinates ->
                                val center = coordinates.positionInParent().y + coordinates.size.height / 2f
                                controller.updateCenter(profile.profileId, center)
                            }
                            .offset { IntOffset(0, dragOffset.roundToInt()) }
                            .onGloballyPositioned { coordinates ->
                                val origin = coordinates.positionInRoot()
                                val width = coordinates.size.width.toFloat()
                                val height = coordinates.size.height.toFloat()
                                val insetX = width * (1f - itemScale) / 2f
                                val insetY = height * (1f - itemScale) / 2f
                                cardBounds = Rect(
                                    origin.x + insetX, origin.y + insetY,
                                    origin.x + width - insetX, origin.y + height - insetY,
                                )
                            }
                            .zIndex(if (isDragging) 100f else slot.toFloat())
                            .graphicsLayer {
                                scaleX = itemScale
                                scaleY = itemScale
                            }
                            .shadow(if (isDragging) 18.dp else 0.dp, AppShape.Large, clip = false)
                            .walletReorderGesture(
                                enabled = reorderEnabled && profiles.size > 1,
                                onStart = {
                                    haptics.confirm()
                                    controller.suppressClick(profile.profileId)
                                    controller.begin(profile.profileId, fallbackCenters)
                                },
                                onDragBy = controller::dragBy,
                                onEnd = {
                                    controller.finish(onReorder)
                                    scope.launch {
                                        withFrameNanos { }
                                        controller.clearSuppressedClick(profile.profileId)
                                    }
                                },
                                onCancel = {
                                    controller.cancel()
                                    scope.launch {
                                        withFrameNanos { }
                                        controller.clearSuppressedClick(profile.profileId)
                                    }
                                },
                            ),
                        overlapsCardBehind = slot > 0,
                        onClick = if (enabled) ({
                            if (!controller.consumeSuppressedClick(profile.profileId)) {
                                onOpen(profile, if (reducedMotion) null else cardBounds)
                            }
                        }) else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun WalletProfileList(
    profiles: List<WalletProfile>,
    records: List<CardIdentityRecord>?,
    enabled: Boolean,
    reorderEnabled: Boolean,
    controller: WalletReorderController,
    onOpen: (WalletProfile) -> Unit,
    onManage: (WalletProfile, WalletManagementStage) -> Unit,
    onReorder: (List<UUID>) -> Unit,
) {
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceAtLeast(1f)
    val rowHeight = 66.dp + 36.dp * (fontScale - 1f)
    val fallbackCenters = profiles.indices.map { index ->
        with(density) { ((rowHeight + 9.dp) * index + rowHeight / 2).toPx() }
    }
    var revealedProfileId by remember { mutableStateOf<UUID?>(null) }
    val reducedMotion = LocalReducedMotion.current
    WalletReorderGestureScope {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            profiles.forEachIndexed { index, profile ->
                androidx.compose.runtime.key(profile.profileId, controller.order) {
                    val isDragging = controller.draggedProfileId == profile.profileId
                    val targetOffset = controller.neighborOffset(index)
                    val reorderOffset by animateFloatAsState(
                        targetValue = targetOffset,
                        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 280),
                        label = "walletListReorderOffset",
                    )
                    val slot = controller.previewSlot(index)
                        HomeWalletCard(
                            profile = profile,
                            signerLabel = profile.signerBinding.label(records),
                            enabled = enabled,
                            reorderEnabled = reorderEnabled && profiles.size > 1,
                            reorderOffset = if (isDragging) controller.deltaY else reorderOffset,
                            reorderZIndex = if (isDragging) 100f else slot.toFloat(),
                            fallbackCenters = fallbackCenters,
                            controller = controller,
                            rowHeight = rowHeight,
                            revealed = revealedProfileId == profile.profileId,
                            onReveal = { reveal ->
                                if (reveal) revealedProfileId = profile.profileId
                                else if (revealedProfileId == profile.profileId) revealedProfileId = null
                            },
                            onOpen = { onOpen(profile) },
                            onManage = { stage ->
                                revealedProfileId = null
                                onManage(profile, stage)
                            },
                            onReorder = onReorder,
                        )
                }
            }
        }
    }
}

@Composable
private fun HomeWalletCard(
    profile: WalletProfile,
    signerLabel: String,
    enabled: Boolean,
    reorderEnabled: Boolean,
    reorderOffset: Float,
    reorderZIndex: Float,
    fallbackCenters: List<Float>,
    controller: WalletReorderController,
    rowHeight: androidx.compose.ui.unit.Dp,
    revealed: Boolean,
    onReveal: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onManage: (WalletManagementStage) -> Unit,
    onReorder: (List<UUID>) -> Unit,
) {
    val actionWidth = 72.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    val revealWidthPx = with(LocalDensity.current) { (actionWidth * 2).toPx() }
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    var swipeOffset by remember(profile.profileId) { mutableFloatStateOf(0f) }
    var swiping by remember(profile.profileId) { mutableStateOf(false) }
    val restingOffset = remember(profile.profileId) { Animatable(0f) }
    LaunchedEffect(revealed, swiping, revealWidthPx) {
        if (!swiping) {
            restingOffset.snapTo(swipeOffset)
            val anchor = if (revealed) -revealWidthPx else 0f
            if (reducedMotion) restingOffset.snapTo(anchor)
            else restingOffset.animateTo(anchor, tween(200))
            swipeOffset = anchor
        }
    }
    val dragState = rememberDraggableState { delta ->
        swipeOffset = (swipeOffset + delta).coerceIn(-revealWidthPx, 0f)
    }
    val fpUpper = profile.account.masterFingerprint.uppercase(Locale.ROOT)
    val subtitle = listOf(profile.workbenchModeLabel(), profile.shortAddressType(), signerLabel).joinToString(" · ")
    val openDescription = stringResource(R.string.wallet_profile_open, profile.name, subtitle)
    val manageDescription = stringResource(R.string.wallet_row_manage, profile.name)
    val isReorderDragging = reorderZIndex > 50f
    val itemScale by animateFloatAsState(
        targetValue = if (isReorderDragging) 1.025f else 1f,
        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 180),
        label = "walletListReorderScale",
    )

    Box(
        Modifier
            .fillMaxWidth()
            .height(rowHeight)
            .onGloballyPositioned { coordinates ->
                val center = coordinates.positionInParent().y + coordinates.size.height / 2f
                controller.updateCenter(profile.profileId, center)
            }
            .offset { IntOffset(0, reorderOffset.roundToInt()) }
            .zIndex(reorderZIndex)
            .graphicsLayer {
                scaleX = itemScale
                scaleY = itemScale
            }
            .shadow(if (isReorderDragging) 14.dp else 0.dp, AppShape.Large, clip = false)
            .clip(AppShape.Large),
    ) {
        if (swiping || revealed || restingOffset.value < 0f) {
            Row(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((stage, title) in listOf(
                    WalletManagementStage.RENAME to stringResource(R.string.wallet_profile_manage_rename),
                    WalletManagementStage.REMOVE to stringResource(R.string.common_remove),
                )) {
                    val remove = stage == WalletManagementStage.REMOVE
                    Box(
                        Modifier.width(actionWidth).fillMaxHeight()
                            .then(
                                if (enabled && revealed && !swiping) Modifier
                                    .clickable(role = Role.Button) { onManage(stage) }
                                    .semantics { contentDescription = title }
                                    .testTag(if (remove) "wallet_home_profile_remove" else "wallet_home_profile_rename")
                                else Modifier.clearAndSetSemantics {},
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (remove) IconKind.TRASH else IconKind.EDIT, if (remove) DangerFg else TextSecondary, size = 22.dp)
                    }
                }
            }
        }
        Row(
            Modifier
                .offset { IntOffset((if (swiping) swipeOffset else restingOffset.value).roundToInt(), 0) }
                .fillMaxSize()
                .clip(AppShape.Large)
                .background(SurfaceWhite)
                .border(1.dp, Hair, AppShape.Large)
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled && controller.draggedProfileId == null,
                    onDragStarted = {
                        swipeOffset = restingOffset.value
                        swiping = true
                    },
                    onDragStopped = { velocity ->
                        onReveal(when {
                            velocity < -600f -> true
                            velocity > 600f -> false
                            else -> swipeOffset < -revealWidthPx / 2f
                        })
                        swiping = false
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .walletReorderGesture(
                        enabled = reorderEnabled && !revealed && !swiping,
                        onStart = {
                            haptics.confirm()
                            controller.suppressClick(profile.profileId)
                            controller.begin(profile.profileId, fallbackCenters)
                        },
                        onDragBy = controller::dragBy,
                        onEnd = {
                            controller.finish(onReorder)
                            scope.launch {
                                withFrameNanos { }
                                controller.clearSuppressedClick(profile.profileId)
                            }
                        },
                        onCancel = {
                            controller.cancel()
                            scope.launch {
                                withFrameNanos { }
                                controller.clearSuppressedClick(profile.profileId)
                            }
                        },
                    )
                    .clickable(enabled = enabled, role = Role.Button, onClick = {
                        if (!controller.consumeSuppressedClick(profile.profileId)) {
                            if (revealed) onReveal(false) else onOpen()
                        }
                    })
                    .semantics { contentDescription = openDescription }
                    .testTag("wallet_home_profile_row")
                    .fillMaxHeight().padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(38.dp).clip(AppShape.Control).background(SurfaceWhite).border(1.dp, Hair, AppShape.Control),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(
                            if (profile.signerBinding.cardModel == org.oms.signer.bindings.CardModel.KEYCARD4) {
                                org.oms.signer.R.drawable.brand_keycard
                            } else org.oms.signer.R.drawable.brand_satochip,
                        ),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize().padding(5.dp),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            profile.name,
                            Modifier.weight(1f, fill = false),
                            style = AppText.BodyStrong,
                            color = if (enabled) DeepInk else TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            Modifier
                                .clip(AppShape.Pill)
                                .background(IconWellBg)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                fpUpper.chunked(4).joinToString(" "),
                                Modifier.semantics { contentDescription = fpUpper },
                                style = AppText.Caption.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = DeepInk,
                            )
                        }
                    }
                    Text(subtitle, style = AppText.Caption, color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(
                Modifier
                    .size(48.dp)
                    .padding(end = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled, role = Role.Button) { onManage(WalletManagementStage.MENU) }
                    .semantics { contentDescription = manageDescription }
                    .testTag("wallet_home_profile_manage"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(IconKind.MORE, TextSecondary, size = 20.dp)
            }
        }
    }
}
