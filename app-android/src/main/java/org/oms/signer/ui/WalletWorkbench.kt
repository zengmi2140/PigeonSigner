package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.oms.signer.HomeViewMode
import org.oms.signer.HomeViewPreference
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.bind
import org.oms.signer.session.defaultCardLabel
import org.oms.signer.session.defaultCardPrefix
import org.oms.signer.session.matchProfiles
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName

private enum class WorkbenchPage { HOME, ADD, POLICY_SCAN, POLICY_REVIEW, WALLET }

internal fun walletNetworkLabel(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "主网" else "Signet"

private fun WalletProfile.multisigSummary(): String? {
    val descriptor = account.multisigDescriptor ?: return null
    val threshold = descriptor.substringAfter("sortedmulti(").substringBefore(',')
    return "$threshold-of-${descriptor.count { it == '[' }} 多签"
}

private fun WalletProfile.badge(): String =
    multisigSummary() ?: account.masterFingerprint.uppercase(Locale.ROOT)

private fun WalletSignerBinding.record(records: List<CardIdentityRecord>?) = records?.singleOrNull {
    it.model == cardModel && it.keyHex.equals(cardIdentityPublicKeyHex, ignoreCase = true)
}

private fun WalletSignerBinding.label(records: List<CardIdentityRecord>?): String =
    record(records)?.displayName ?: defaultCardPrefix(cardModel)

/** Generates a pre-filled, non-conflicting default wallet name for every enrollment path. */
internal fun defaultWalletProfileName(
    result: WalletEnrollmentResult,
    records: List<CardIdentityRecord>?,
    existingProfiles: List<WalletProfile> = emptyList(),
): String {
    result.walletName?.trim()?.takeIf { validWalletName(it) }?.let { return it }
    val existingNames = existingProfiles.map { it.name.trim() }.toSet()
    val base = if (result.account.multisigDescriptor != null) {
        "多签钱包"
    } else {
        val binding = result.binding
        val cardName = binding.record(records)?.displayName
            ?: defaultCardLabel(binding.cardModel, records.orEmpty())
        "$cardName 钱包"
    }
    if (result.account.multisigDescriptor != null) {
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
    offerEnrollment: (WalletEnrollmentResult) -> Unit,
    profileEditBusy: Boolean,
    profileEditError: String?,
    onSignProfile: (WalletProfile) -> Unit,
    onRenameProfile: (UUID, String) -> Unit,
    onDeleteProfile: (UUID) -> Unit,
    onReplacePolicy: (UUID, String) -> Unit,
    onChrome: (WorkbenchChrome) -> Unit,
    homeNetwork: AppNetwork = AppNetwork.BITCOIN,
    lastSavedProfileId: UUID? = null,
    onConsumeLastSavedProfile: () -> Unit = {},
    onOpenUsageGuide: () -> Unit = {},
    nfcAvailability: NfcAvailability = if (nfcAvailable) NfcAvailability.ENABLED else NfcAvailability.NO_HARDWARE,
    onOpenNfcSettings: () -> Unit = {},
) {
    val landing = WorkbenchPage.HOME
    var page by remember(landing) { mutableStateOf(landing) }
    var policy by remember { mutableStateOf<ImportedMultisigView?>(null) }
    var policyReturnPage by remember { mutableStateOf(WorkbenchPage.POLICY_SCAN) }
    var selected by remember { mutableStateOf<UUID?>(null) }
    var firstTimeGuideProfileId by remember { mutableStateOf<UUID?>(null) }
    var readerError by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0) }
    var scanRevision by remember { mutableStateOf(0L) }
    var swipedProfileId by remember { mutableStateOf<UUID?>(null) }
    var actionProfile by remember { mutableStateOf<WalletProfile?>(null) }
    var renameTarget by remember { mutableStateOf<WalletProfile?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<WalletProfile?>(null) }
    var detailChrome by remember { mutableStateOf(WorkbenchChrome("钱包详情", showBack = true)) }
    var nfcGuideTarget by remember { mutableStateOf<NfcAvailability?>(null) }

    LaunchedEffect(homeNetwork) {
        selected = null
        swipedProfileId = null
        policy = null
        readerError = null
        progress = 0
        actionProfile = null
        renameTarget = null
        deleteTarget = null
        if (page == WorkbenchPage.WALLET || page == WorkbenchPage.POLICY_SCAN || page == WorkbenchPage.POLICY_REVIEW) {
            page = landing
        }
    }

    LaunchedEffect(lastSavedProfileId, profiles) {
        val savedId = lastSavedProfileId ?: return@LaunchedEffect
        if (profiles.any { it.profileId == savedId }) {
            selected = savedId
            firstTimeGuideProfileId = savedId
            page = WorkbenchPage.WALLET
            onConsumeLastSavedProfile()
        }
    }

    val visibleProfiles = profiles.filter { it.account.network == homeNetwork }
    val context = LocalContext.current
    val viewPreference = remember(context) { HomeViewPreference(context) }
    var homeViewMode by remember(viewPreference) { mutableStateOf(viewPreference.mode) }

    val back: () -> Unit = {
        when {
            deleteTarget != null -> deleteTarget = null
            renameTarget != null -> renameTarget = null
            actionProfile != null -> actionProfile = null
            page == WorkbenchPage.POLICY_REVIEW -> {
                policy = null
                readerError = null
                progress = 0
                scanRevision++
                page = policyReturnPage
            }
            page == WorkbenchPage.POLICY_SCAN -> page = WorkbenchPage.ADD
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
                page == WorkbenchPage.ADD -> "添加钱包"
                page == WorkbenchPage.POLICY_SCAN -> "扫描多签配置"
                page == WorkbenchPage.POLICY_REVIEW -> "核对多签配置"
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
                            swipedProfileId = null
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
            actionProfile != null || renameTarget != null || deleteTarget != null),
        onBack = currentBack,
    )

    Box(Modifier.fillMaxSize()) {
        val pageScroll = androidx.compose.runtime.key(page) { rememberScrollState() }
        LaunchedEffect(page, pageScroll) {
            if (page == WorkbenchPage.HOME) {
                snapshotFlow { pageScroll.isScrollInProgress }.collect { scrolling ->
                    if (scrolling && swipedProfileId != null) {
                        swipedProfileId = null
                    }
                }
            }
        }
        CompositionLocalProvider(LocalPageScroll provides pageScroll) {
            when (page) {
                WorkbenchPage.HOME -> Page {
                    profileEditError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (visibleProfiles.isEmpty()) {
                        SubtleCard {
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                PigeonArt(Modifier.size(width = 92.dp, height = 66.dp), flying = visible)
                                Sub(
                                    if (homeNetwork == AppNetwork.SIGNET) {
                                        "当前处于 Signet 测试网，暂无测试网钱包。你的主网钱包已安全保留，可在右上角「设置」中切回查看。"
                                    } else {
                                        "连接你的硬件卡片，开始安全的二维码离线签名"
                                    },
                                    center = true,
                                )
                                Spacer(Modifier.height(2.dp))
                                Primary("添加钱包") {
                                    swipedProfileId = null
                                    page = WorkbenchPage.ADD
                                }
                                Quiet("先了解怎么用") {
                                    swipedProfileId = null
                                    onOpenUsageGuide()
                                }
                            }
                        }
                    } else {
                        if (homeViewMode == HomeViewMode.Deck) {
                            WalletDeck(visibleProfiles, records, !profileEditBusy) { profile ->
                                selected = profile.profileId
                                page = WorkbenchPage.WALLET
                            }
                        } else visibleProfiles.forEach { profile ->
                            androidx.compose.runtime.key(profile.profileId) {
                                HomeWalletCard(
                                    profile = profile,
                                    signerLabel = profile.signerBinding.label(records),
                                    enabled = !profileEditBusy,
                                    swipedOpen = swipedProfileId == profile.profileId,
                                    onSwipeOpenChange = { open ->
                                        swipedProfileId = if (open) profile.profileId else null
                                    },
                                    onOpen = {
                                        if (swipedProfileId != null) {
                                            swipedProfileId = null
                                        } else {
                                            selected = profile.profileId
                                            page = WorkbenchPage.WALLET
                                        }
                                    },
                                    onMenu = {
                                        swipedProfileId = null
                                        actionProfile = profile
                                    },
                                    onRename = {
                                        swipedProfileId = null
                                        renameTarget = profile
                                        renameInput = profile.name
                                    },
                                    onRemove = {
                                        swipedProfileId = null
                                        deleteTarget = profile
                                    },
                                )
                            }
                        }
                        Ghost("添加钱包") {
                            swipedProfileId = null
                            page = WorkbenchPage.ADD
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("更多工具", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = TextSecondary)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactToolCard(
                            title = "卡片工具",
                            detail = "我的卡片、初始化、修改 PIN 与重置",
                            icon = IconKind.CARD,
                        ) {
                            swipedProfileId = null
                            session.showCardTools()
                        }
                    }
                }
                WorkbenchPage.ADD -> Page {
                    Title("选择添加方式")
                    Sub("添加到本机的钱包仅保存公开账户信息，日常扫码审单无需贴卡。")
                    ModeCard(
                        "从硬件签名卡添加",
                        "选择 Satochip 或 Keycard 后贴卡",
                        enabled = true,
                        appIcon = IconKind.CARD,
                    ) {
                        start(SessionAction.ADD_CARD, homeNetwork, null)
                    }
                    ModeCard(
                        "扫码导入多签配置",
                        "已在观察钱包组好包含本卡的多签后，扫码完成建档",
                        enabled = true,
                        appIcon = IconKind.QR,
                    ) {
                        policyReturnPage = WorkbenchPage.ADD
                        readerError = null
                        progress = 0
                        scanRevision++
                        page = WorkbenchPage.POLICY_SCAN
                    }
                }
                WorkbenchPage.POLICY_SCAN -> Page(spacing = 8.dp, foot = {
                    if (!permission.granted) Primary(
                        if (permission.blocked) "打开应用设置" else "允许使用相机",
                        onClick = if (permission.blocked) openSettings else requestCamera,
                    )
                    if (shouldShowScannerRestart(progress, readerError)) Ghost("重新扫描") {
                        readerError = null
                        progress = 0
                        scanRevision++
                    }
                }) {
                    val network = homeNetwork
                    ScannerViewport(
                        permissionGranted = permission.granted,
                        permissionBlocked = permission.blocked,
                        visible = visible,
                        foreground = visible,
                        scanError = readerError,
                        scanPercent = progress,
                        prompt = "请扫描 BSMS 1.0、UR 配置码或带校验和的多签配置。",
                        showProgress = true,
                    ) {
                        QrScanPreview(
                            modifier = Modifier.fillMaxWidth().height(minOf(250.dp, LocalViewport.current - 260.dp).coerceAtLeast(180.dp))
                                .clip(RoundedCornerShape(8.dp)),
                            mode = CameraScanMode.POLICY,
                            revision = scanRevision,
                            onPublic = { result ->
                                when (result) {
                                    is PublicScanResult.Progress -> progress = result.percent
                                    is PublicScanResult.Error -> readerError = result.message
                                    is PublicScanResult.PolicyText, is PublicScanResult.PolicyUrOutput, is PublicScanResult.Address -> {
                                        policy = inspectScannedMultisig(network, result)
                                        if (policy == null) {
                                            val scannedHint = when (result) {
                                                is PublicScanResult.PolicyUrOutput -> runCatching {
                                                    org.oms.signer.bindings.inspectMultisigAuto("", result.cbor).network
                                                }.getOrNull()
                                                is PublicScanResult.PolicyText -> runCatching {
                                                    org.oms.signer.bindings.detectQrTextNetworkHint(result.text)
                                                }.getOrNull()
                                                is PublicScanResult.Address -> runCatching {
                                                    org.oms.signer.bindings.detectQrTextNetworkHint(result.text)
                                                }.getOrNull()
                                            }
                                            readerError = org.oms.signer.session.crossNetworkScanMessage(network, scannedHint)
                                                ?: "配置无效，或与所选网络不一致。"
                                        } else {
                                            policyReturnPage = WorkbenchPage.POLICY_SCAN
                                            page = WorkbenchPage.POLICY_REVIEW
                                        }
                                    }
                                    else -> Unit
                                }
                            },
                            onFailure = { readerError = it },
                            onDrain = session::trackCameraDrain,
                            expectedNetwork = network,
                        )
                    }
                    HintCard(
                        "还没在观察钱包组好多签？请先返回选择「从硬件签名卡添加」导出本卡的多签公钥。",
                        kind = HintKind.INFO,
                    )
                }
                WorkbenchPage.POLICY_REVIEW -> policy?.let { imported ->
                    val network = homeNetwork
                    val matches = imported.matchProfiles(network, visibleProfiles).filter { profile ->
                        profile.signerBinding.record(records) != null
                    }
                    val scroll = LocalPageScroll.current
                    val atEnd by remember(scroll) {
                        derivedStateOf { scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue - 10 }
                    }
                    Page(foot = {
                        if (matches.isEmpty()) {
                            Primary("选择硬件签名卡并核对账户", enabled = atEnd) {
                                start(SessionAction.ADD_CARD, network, imported.descriptor)
                            }
                        } else if (matches.size == 1) {
                            val profile = matches.single()
                            Primary("确认并使用「${profile.name}」建档", enabled = atEnd) {
                                offerEnrollment(imported.bind(profile))
                                page = landing
                            }
                        } else {
                            matches.forEach { profile ->
                                Primary("确认并使用「${profile.name}」建档", enabled = atEnd) {
                                    offerEnrollment(imported.bind(profile))
                                    page = landing
                                }
                            }
                        }
                        if (!atEnd) Tiny("向下滚动核对全部共同签名者后确认。", center = true)
                    }) {
                        MultisigPolicyReviewContent(
                            imported = imported,
                            network = network,
                            isLocal = { cosigner ->
                                matches.any { profile ->
                                    isLocalCosigner(
                                        cosigner = cosigner,
                                        localFingerprint = profile.account.masterFingerprint,
                                        localPath = profile.account.derivationPath,
                                        localXpub = profile.account.accountXpub,
                                    )
                                }
                            },
                        )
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
                        onReplacePolicy = onReplacePolicy,
                        onChrome = { detailChrome = it },
                        showFirstTimeGuide = firstTimeGuideProfileId == profile.profileId,
                        onDismissFirstTimeGuide = { firstTimeGuideProfileId = null },
                    )
                }
            }
        }
        actionProfile?.let { profile ->
            Sheet(onDismiss = { actionProfile = null }) {
                Title(profile.name)
                Sub("${profile.badge()} · ${profile.signerBinding.label(records)}")
                ListRow(IconKind.EDIT, "重命名", "修改这台手机上的钱包名称") {
                    actionProfile = null
                    renameTarget = profile
                    renameInput = profile.name
                }
                ListRow(IconKind.TRASH, "移除", "从这台手机移除公开资料，不影响卡内钱包") {
                    actionProfile = null
                    deleteTarget = profile
                }
                Quiet("取消") { actionProfile = null }
            }
        }
        renameTarget?.let { profile ->
            Sheet(onDismiss = { renameTarget = null }) {
                Text("重命名钱包", style = AppText.H2, color = DeepInk)
                PaperTextField(
                    value = renameInput,
                    onValueChange = { value ->
                        if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) renameInput = value
                    },
                    label = "钱包名称",
                    maxLength = 32,
                    placeholder = "输入钱包名称",
                )
                Primary("保存", enabled = !profileEditBusy && validWalletName(renameInput.trim())) {
                    onRenameProfile(profile.profileId, renameInput)
                    renameTarget = null
                }
                Quiet("取消") { renameTarget = null }
            }
        }
        deleteTarget?.let { profile ->
            Sheet(onDismiss = { deleteTarget = null }) {
                Text("移除「${profile.name}」？", style = AppText.H2, color = DeepInk)
                Sub("将从这台手机移除「${profile.name}」的公开资料。卡内的钱包与链上资金不会受到任何影响，随时可重新贴卡添加。")
                DangerPrimary("移除钱包", enabled = !profileEditBusy) {
                    onDeleteProfile(profile.profileId)
                    deleteTarget = null
                }
                Quiet("取消") { deleteTarget = null }
            }
        }
        nfcGuideTarget?.let { availability ->
            NfcGuideSheet(availability, onOpenNfcSettings) { nfcGuideTarget = null }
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
            .clip(RoundedCornerShape(12.dp))
            .background(PaperWhite)
            .border(1.dp, Hair, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$detail" }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(Soft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, TextSecondary, size = 18.dp)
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
    open: (WalletProfile) -> Unit,
) {
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val faceHeight = 160.dp + 64.dp * (scale - 1f)
    val visibleStrip = 56.dp + 39.dp * (scale - 1f)
    Column(verticalArrangement = Arrangement.spacedBy(visibleStrip - faceHeight)) {
        profiles.forEachIndexed { index, profile ->
            androidx.compose.runtime.key(profile.profileId) {
                val finish = WalletCardFinishes[profile.colorSlot]
                CardFace(
                    finish, profile.signerBinding.cardModel,
                    Modifier.fillMaxWidth().height(faceHeight)
                        .clickable(enabled = enabled, role = Role.Button) { open(profile) },
                    overlapsCardBehind = index > 0,
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 15.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        CardFaceHeading(
                            profile.name, profile.multisigSummary() ?: "单签",
                            profile.signerBinding.cardModel, finish,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(accountTypeName(profile.scriptType), style = AppText.Secondary, color = finish.foreground)
                            Text(
                                "${profile.account.masterFingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")}  ·  ${profile.signerBinding.label(records)}",
                                style = AppText.Caption.copy(fontFamily = FontFamily.Monospace), color = finish.secondary,
                            )
                        }
                    }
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
    swipedOpen: Boolean,
    onSwipeOpenChange: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val revealWidthPx = with(LocalDensity.current) { 152.dp.toPx() }
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val offsetX = remember(profile.profileId) { Animatable(if (swipedOpen) -revealWidthPx else 0f) }
    LaunchedEffect(swipedOpen, reducedMotion) {
        val target = if (swipedOpen) -revealWidthPx else 0f
        if (reducedMotion) offsetX.snapTo(target)
        else offsetX.animateTo(target, animationSpec = tween(durationMillis = 200))
    }
    val dragState = rememberDraggableState { delta ->
        if (!enabled) return@rememberDraggableState
        val next = (offsetX.value + delta).coerceIn(-revealWidthPx, 0f)
        scope.launch { offsetX.snapTo(next) }
    }
    val fpUpper = profile.account.masterFingerprint.uppercase(Locale.ROOT)
    val multisigTag = profile.multisigSummary()
    val cardIcon = if (profile.kind == WalletProfileKind.MultiSig) IconKind.MULTISIG else IconKind.CARD

    Box(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(14.dp)),
    ) {
        val actionsVisible = offsetX.value < -revealWidthPx * 0.2f
        Row(
            Modifier
                .matchParentSize()
                .background(Soft)
                .padding(horizontal = 6.dp)
                .then(if (!actionsVisible) Modifier.clearAndSetSemantics {} else Modifier),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier
                    .width(68.dp)
                    .fillMaxHeight(0.84f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PaperWhite)
                    .border(1.dp, Line, RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled && actionsVisible, role = Role.Button, onClick = onRename),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            ) {
                Icon(IconKind.EDIT, DeepInk, size = 16.dp)
                Text("重命名", style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
            }
            Column(
                Modifier
                    .width(68.dp)
                    .fillMaxHeight(0.84f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(DangerFg)
                    .clickable(enabled = enabled && actionsVisible, role = Role.Button, onClick = onRemove),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            ) {
                Icon(IconKind.TRASH, Color.White, size = 16.dp)
                Text("移除", style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        Row(
            Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PaperWhite)
                .border(1.dp, Line, RoundedCornerShape(14.dp))
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled,
                    onDragStopped = { velocity ->
                        val open = offsetX.value < -revealWidthPx * 0.45f || velocity < -600f
                        val target = if (open) -revealWidthPx else 0f
                        scope.launch {
                            if (reducedMotion) offsetX.snapTo(target)
                            else offsetX.animateTo(target, animationSpec = tween(durationMillis = 200))
                        }
                        onSwipeOpenChange(open)
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
                    .semantics { contentDescription = profile.name }
                    .padding(start = 14.dp, top = 16.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(InfoBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(cardIcon, if (enabled) InfoFg else TextSecondary, size = 20.dp)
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
                                .clip(RoundedCornerShape(20.dp))
                                .background(Soft)
                                .border(1.dp, Line, RoundedCornerShape(20.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                fpUpper,
                                style = AppText.Caption.copy(fontFamily = FontFamily.Monospace),
                                color = TextPrimary,
                            )
                        }
                    }
                    val subtitle = buildString {
                        if (multisigTag != null) {
                            append(multisigTag)
                            append(" · ")
                        }
                        append(accountTypeName(profile.scriptType))
                        append(" · ")
                        append(signerLabel)
                    }
                    Text(subtitle, style = AppText.Secondary, color = TextSecondary)
                }
            }
            Box(
                Modifier
                    .size(48.dp)
                    .padding(end = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled, role = Role.Button, onClick = onMenu)
                    .semantics { contentDescription = "管理钱包 ${profile.name}" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(IconKind.MORE, TextSecondary, size = 20.dp)
            }
        }
    }
}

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
    val registrationRequired = binding.record(records) == null
    val defaultLabel = defaultCardLabel(binding.cardModel, records.orEmpty())
    var cardLabel by remember(result, defaultLabel) { mutableStateOf(defaultLabel) }
    val defaultName = remember(result, records, existingProfiles) {
        defaultWalletProfileName(result, records, existingProfiles)
    }
    var name by remember(result, defaultName) { mutableStateOf(defaultName) }
    val currentCancel by rememberUpdatedState(onCancel)
    LaunchedEffect(saving) {
        onChrome(WorkbenchChrome(title = "保存到我的钱包", showBack = !saving, onBack = { if (!saving) currentCancel() }))
    }
    BackHandler { if (!saving) onCancel() }
    Page(foot = {
        Primary(
            if (saving) "正在保存" else "保存钱包",
            enabled = !saving && validWalletName(name.trim()) &&
                (!registrationRequired || records != null && normalizeCardLabel(cardLabel) != null),
        ) {
            onSave(name, cardLabel.takeIf { registrationRequired })
        }
        Quiet("取消保存", enabled = !saving, onClick = onCancel)
    }) {
        Title("为这个钱包起个名字")
        if (result.initializedCard) {
            HintCard("卡片已初始化，账户读回一致。取消保存只会放弃将此钱包添加到本机。", kind = HintKind.SUCCESS)
        }
        if (registrationRequired && records == null) {
            HintCard("无法读取卡片记录，请返回后重试。", kind = HintKind.DANGER)
        }
        Sub("本机只保存已确认的公开账户与卡片信息，你可以直接使用默认名称一键保存。")
        PaperTextField(
            value = name,
            onValueChange = { value ->
                if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) name = value
            },
            label = "钱包名称",
            maxLength = 32,
            placeholder = defaultName,
            enabled = !saving,
        )
        if (registrationRequired) {
            CardLabelField(cardLabel, { cardLabel = it }, enabled = !saving, placeholder = defaultLabel)
            Tiny("将同时把该硬件签名卡保存到「我的卡片」并保存钱包。")
        }
        error?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
