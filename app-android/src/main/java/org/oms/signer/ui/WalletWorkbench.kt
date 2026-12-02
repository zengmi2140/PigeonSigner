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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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

internal fun walletNetworkLabel(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "主网" else "Signet"

private fun WalletProfile.multisigSummary(): String? {
    val descriptor = account.multisigDescriptor ?: return null
    val threshold = descriptor.substringAfter("sortedmulti(").substringBefore(',')
    return "$threshold-of-${descriptor.count { it == '[' }} 多签"
}

private fun WalletProfile.badge(): String =
    multisigSummary() ?: account.masterFingerprint.uppercase(Locale.ROOT)

private fun WalletProfile.workbenchModeLabel(): String = when {
    kind == WalletProfileKind.MultiSig && account.multisigDescriptor == null -> "多签 · 待导入配置"
    else -> multisigSummary() ?: "单签"
}

private fun WalletProfile.shortAddressType(): String = accountScriptLabel(scriptType)

internal fun accountScriptLabel(scriptType: AccountType): String = when (scriptType) {
    AccountType.P2PKH -> "P2PKH"
    AccountType.P2SH_P2WPKH -> "P2SH-P2WPKH"
    AccountType.P2WPKH -> "P2WPKH"
    AccountType.P2TR -> "P2TR"
    AccountType.P2SH_MULTISIG -> "P2SH 多签"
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
): String {
    result.walletName?.trim()?.takeIf { validWalletName(it) }?.let { return it }
    val existingNames = existingProfiles.map { it.name.trim() }.toSet()
    val multisig = result.account.accountType.isMultisig
    val base = if (multisig) {
        "多签钱包"
    } else {
        val binding = result.binding
        val cardName = binding.record(records)?.displayName
            ?: defaultCardLabel(binding.cardModel, records.orEmpty())
        "$cardName 钱包"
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
    temporaryOnly: Boolean,
    nfcAvailable: Boolean,
    visible: Boolean,
    permission: CameraPermission,
    session: SessionController,
    start: (SessionAction, AppNetwork, String?) -> Unit,
    onReturnToUnlock: () -> Unit,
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
    var managementProfile by remember { mutableStateOf<WalletProfile?>(null) }
    var detailChrome by remember { mutableStateOf(WorkbenchChrome("钱包详情", showBack = true)) }
    var nfcGuideTarget by remember { mutableStateOf<NfcAvailability?>(null) }

    LaunchedEffect(homeNetwork) {
        selected = null
        managementProfile = null
        if (page == WorkbenchPage.WALLET) {
            page = landing
        }
    }

    LaunchedEffect(lastSavedProfileId, profiles) {
        val savedId = lastSavedProfileId ?: return@LaunchedEffect
        if (profiles.any { it.profileId == savedId }) {
            selected = savedId
            page = WorkbenchPage.WALLET
            onConsumeLastSavedProfile()
        }
    }

    LaunchedEffect(openProfileId, homeNetwork, profiles) {
        val profileId = openProfileId ?: return@LaunchedEffect
        if (profiles.any { it.profileId == profileId && it.account.network == homeNetwork }) {
            selected = profileId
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
            managementProfile != null -> managementProfile = null
            page != landing -> page = landing
            temporaryOnly -> onReturnToUnlock()
        }
    }
    val currentBack by rememberUpdatedState(back)
    val inWalletDetail = page == WorkbenchPage.WALLET
    LaunchedEffect(page, temporaryOnly, detailChrome, homeViewMode, visibleProfiles.isNotEmpty()) {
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
            managementProfile != null),
        onBack = currentBack,
    )

    Box(Modifier.fillMaxSize()) {
        val pageScroll = androidx.compose.runtime.key(page) { rememberScrollState() }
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
                        SubtleCard {
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                                Text("还没有钱包", style = AppText.H2, color = DeepInk)
                                Sub(
                                    if (homeNetwork == AppNetwork.SIGNET) {
                                        "当前处于 Signet 测试网，暂无测试网钱包。你的主网钱包已安全保留，可在右上角「设置」中切回查看。"
                                    } else {
                                        "连接 Satochip 或 Keycard 硬件签名卡，通过二维码离线审核与签名交易。"
                                    },
                                    center = true,
                                )
                                Primary("添加钱包", onClick = beginAddWallet)
                                Quiet("先了解怎么用") {
                                    onOpenUsageGuide()
                                }
                            }
                        }
                    } else {
                        if (homeViewMode == HomeViewMode.Deck) {
                            WalletDeck(
                                profiles = orderedVisibleProfiles,
                                records = records,
                                enabled = !profileEditBusy,
                                reorderEnabled = visible && !profileEditBusy,
                                controller = reorderController,
                                onOpen = { profile ->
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
                                    selected = profile.profileId
                                    page = WorkbenchPage.WALLET
                                },
                                onManage = { profile ->
                                    managementProfile = profile
                                },
                                onReorder = { orderedIds -> onReorder(homeNetwork, orderedIds) },
                            )
                        }
                        Ghost("添加钱包", onClick = beginAddWallet)
                    }
                    Spacer(Modifier.height(12.dp))
                    CompactToolCard(
                        title = "卡片工具",
                        detail = "管理已存卡片、初始化新卡与重置卡片",
                        icon = IconKind.CARD,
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
        managementProfile?.let { profile ->
            WalletManagementSheets(
                profile = profile,
                signerLabel = profile.signerBinding.label(records),
                busy = profileEditBusy,
                onRename = onRenameProfile,
                onRemove = onDeleteProfile,
                onDismiss = { managementProfile = null },
            )
        }
        nfcGuideTarget?.let { availability ->
            NfcGuideSheet(availability, onOpenNfcSettings) { nfcGuideTarget = null }
        }
    }
}

@Composable
private fun PasswordProtectionPrompt(onOpen: () -> Unit, onDismiss: () -> Unit) {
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
            Text("建议开启密码保护", style = AppText.BodyStrong, color = SuccessFg)
            Text("验证手机锁屏后保护本机钱包资料。", style = AppText.Caption, color = TextSecondary)
        }
        TextButton(onClick = onOpen) {
            Text("了解", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = SuccessFg)
        }
        Box(
            Modifier.size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = "关闭密码保护提示" },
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(AppShape.Large)
            .background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Large)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$detail" }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small).background(IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, DeepInk, size = 18.dp)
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
    onOpen: (WalletProfile) -> Unit,
    onReorder: (List<UUID>) -> Unit,
) {
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val faceHeight = 188.dp + 64.dp * (scale - 1f)
    val visibleStrip = 56.dp + 39.dp * (scale - 1f)
    val density = LocalDensity.current
    val fallbackCenters = profiles.indices.map { index ->
        with(density) { (faceHeight / 2 + visibleStrip * index).toPx() }
    }
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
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
                    WalletProfileCardFace(
                        profile = profile,
                        signerLabel = profile.signerBinding.label(records),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(faceHeight)
                            .onGloballyPositioned { coordinates ->
                                val center = coordinates.positionInParent().y + coordinates.size.height / 2f
                                controller.updateCenter(profile.profileId, center)
                            }
                            .offset { IntOffset(0, dragOffset.roundToInt()) }
                            .zIndex(if (isDragging) 100f else slot.toFloat())
                            .graphicsLayer {
                                scaleX = itemScale
                                scaleY = itemScale
                            }
                            .shadow(if (isDragging) 18.dp else 0.dp, AppShape.Large, clip = false)
                            .walletReorderGesture(
                                enabled = reorderEnabled && profiles.size > 1,
                                onStart = {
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
                        onClick = {
                            if (!controller.consumeSuppressedClick(profile.profileId)) {
                                onOpen(profile)
                            }
                        },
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
    onManage: (WalletProfile) -> Unit,
    onReorder: (List<UUID>) -> Unit,
) {
    val density = LocalDensity.current
    val fallbackCenters = profiles.indices.map { index ->
        with(density) { (74.dp * index + 37.dp).toPx() }
    }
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
                            onOpen = { onOpen(profile) },
                            onManage = { onManage(profile) },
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
    onOpen: () -> Unit,
    onManage: () -> Unit,
    onReorder: (List<UUID>) -> Unit,
) {
    val revealWidthPx = with(LocalDensity.current) { 152.dp.toPx() }
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val offsetX = remember(profile.profileId) { Animatable(0f) }
    val dragState = rememberDraggableState { delta ->
        if (!enabled) return@rememberDraggableState
        val next = (offsetX.value + delta).coerceIn(-revealWidthPx, 0f)
        scope.launch { offsetX.snapTo(next) }
    }
    val fpUpper = profile.account.masterFingerprint.uppercase(Locale.ROOT)
    val subtitle = listOf(profile.workbenchModeLabel(), profile.shortAddressType(), signerLabel).joinToString(" · ")
    val isReorderDragging = reorderZIndex > 50f
    val itemScale by animateFloatAsState(
        targetValue = if (isReorderDragging) 1.025f else 1f,
        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 180),
        label = "walletListReorderScale",
    )

    Box(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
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
        Row(
            Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .fillMaxWidth()
                .clip(AppShape.Large)
                .background(SurfaceWhite)
                .border(1.dp, Hair, AppShape.Large)
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled && controller.draggedProfileId == null,
                    onDragStopped = { velocity ->
                        val manage = offsetX.value < -revealWidthPx * 0.45f || velocity < -600f
                        scope.launch {
                            if (reducedMotion) offsetX.snapTo(0f)
                            else offsetX.animateTo(0f, animationSpec = tween(durationMillis = 200))
                            if (manage) {
                                controller.cancel()
                                onManage()
                            }
                        }
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .walletReorderGesture(
                        enabled = reorderEnabled && offsetX.value == 0f,
                        onStart = {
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
                        if (!controller.consumeSuppressedClick(profile.profileId)) onOpen()
                    })
                    .semantics { contentDescription = "${profile.name}，$subtitle" }
                    .padding(start = 14.dp, top = 16.dp, bottom = 16.dp),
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
                    Text(subtitle, style = AppText.Secondary, color = TextSecondary)
                }
            }
            Box(
                Modifier
                    .size(48.dp)
                    .padding(end = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled, role = Role.Button, onClick = onManage)
                    .semantics { contentDescription = "管理钱包 ${profile.name}" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(IconKind.MORE, TextSecondary, size = 20.dp)
            }
        }
    }
}
