package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.bind
import org.oms.signer.session.defaultCardLabel
import org.oms.signer.session.defaultCardPrefix
import org.oms.signer.session.matchProfiles
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName
import java.util.UUID

private enum class WorkbenchPage { HOME, ADD, TEMPORARY, POLICY_SCAN, POLICY_REVIEW, WALLET }

internal fun walletNetworkLabel(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "主网" else "Signet"

private fun WalletProfile.badge(): String {
    val descriptor = account.multisigDescriptor ?: return account.masterFingerprint
    val threshold = descriptor.substringAfter("sortedmulti(").substringBefore(',')
    return "$threshold-of-${descriptor.count { it == '[' }} 多签"
}

private fun WalletSignerBinding.BoundCard.record(records: List<CardIdentityRecord>?) = records?.singleOrNull {
    it.model == cardModel && it.keyHex.equals(cardIdentityPublicKeyHex, ignoreCase = true)
}

private fun WalletSignerBinding.label(records: List<CardIdentityRecord>?): String = when (this) {
    is WalletSignerBinding.BoundCard -> record(records)?.displayName ?: defaultCardPrefix(cardModel)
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
) {
    val landing = if (temporaryOnly) WorkbenchPage.TEMPORARY else WorkbenchPage.HOME
    var page by remember(landing) { mutableStateOf(landing) }
    var policy by remember { mutableStateOf<ImportedMultisigView?>(null) }
    var policyReturnPage by remember { mutableStateOf(WorkbenchPage.POLICY_SCAN) }
    var selected by remember { mutableStateOf<UUID?>(null) }
    var readerError by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0) }
    var scanRevision by remember { mutableStateOf(0L) }
    var swipedProfileId by remember { mutableStateOf<UUID?>(null) }
    var actionProfile by remember { mutableStateOf<WalletProfile?>(null) }
    var renameTarget by remember { mutableStateOf<WalletProfile?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<WalletProfile?>(null) }
    var detailChrome by remember { mutableStateOf(WorkbenchChrome("钱包详情", showBack = true)) }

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
            page = WorkbenchPage.WALLET
            onConsumeLastSavedProfile()
        }
    }

    val visibleProfiles = profiles.filter { it.account.network == homeNetwork }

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
    LaunchedEffect(page, temporaryOnly, detailChrome) {
        if (inWalletDetail) {
            onChrome(detailChrome)
        } else {
            val title = when {
                page == WorkbenchPage.HOME -> null
                page == WorkbenchPage.ADD -> "添加钱包"
                page == WorkbenchPage.TEMPORARY -> "临时使用"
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
        CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page) {
            rememberScrollState()
        }) {
            when (page) {
                    WorkbenchPage.HOME -> Page {
                        Title("我的钱包")
                        profileEditError?.let { HintCard(it, kind = HintKind.DANGER) }
                        if (visibleProfiles.isEmpty()) {
                            SubtleCard {
                                Sub(
                                    if (homeNetwork == AppNetwork.SIGNET) {
                                        "当前处于 Signet 测试网，暂无测试网钱包。（你的主网钱包已安全保留，可在右上角「设置」切回主网查看）"
                                    } else {
                                        "还没有保存的钱包。点击下方「＋ 添加钱包」连接硬件签名卡。"
                                    },
                                )
                            }
                        }
                        visibleProfiles.forEach { profile ->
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
                                        swipedProfileId = null
                                        selected = profile.profileId
                                        page = WorkbenchPage.WALLET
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
                        Ghost("＋ 添加钱包") { swipedProfileId = null; page = WorkbenchPage.ADD }
                        Label("更多工具")
                        ModeCard("卡片工具", "我的卡片、初始化、PIN 管理、重置", enabled = true, appIcon = IconKind.CARD, onClick = session::showCardTools)
                        ModeCard("临时使用", "助记词或贴卡", enabled = true, appIcon = IconKind.SEED) {
                            swipedProfileId = null
                            page = WorkbenchPage.TEMPORARY
                        }
                    }
                    WorkbenchPage.ADD -> Page {
                        ModeCard(
                            "从硬件签名卡添加",
                            "贴卡识别已有钱包或初始化空白卡",
                            enabled = nfcAvailable,
                            appIcon = IconKind.CARD,
                        ) { start(SessionAction.ADD_CARD, homeNetwork, null) }
                        ModeCard(
                            "扫码导入多签配置",
                            "扫描 BSMS、UR 或带校验和的描述符",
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
                    WorkbenchPage.TEMPORARY -> Page {
                        Sub("本次使用的钱包和交易会在离开后清空。")
                        ModeCard("导入助记词或 SeedQR", "使用内置词表或相机", enabled = true, appIcon = IconKind.SEED) {
                            start(SessionAction.IMPORT, homeNetwork, null)
                        }
                        ModeCard("贴卡临时使用", "使用卡片已有的钱包", enabled = nfcAvailable, appIcon = IconKind.CARD) {
                            start(SessionAction.TEMP_CARD, homeNetwork, null)
                        }
                    }
                    WorkbenchPage.POLICY_SCAN -> Page(foot = {
                        if (!permission.granted) Primary(
                            if (permission.blocked) "打开应用设置" else "允许使用相机",
                            onClick = if (permission.blocked) openSettings else requestCamera,
                        )
                        if (readerError != null || progress > 0) Ghost("重新扫描") {
                            readerError = null
                            progress = 0
                            scanRevision++
                        }
                    }) {
                        val network = homeNetwork
                        Sub("请扫描 BSMS 1.0、UR 配置码或带校验和的描述符。")
                        readerError?.let { HintCard(it, kind = HintKind.DANGER) }
                        if (permission.granted && visible && readerError == null) {
                            QrScanPreview(
                                modifier = Modifier.fillMaxWidth().height(220.dp).border(1.dp, Soft, RoundedCornerShape(8.dp)),
                                mode = CameraScanMode.POLICY,
                                revision = scanRevision,
                                onSeed = { it.endImport(); it.close() },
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
                        if (progress > 0) Tiny("已接收 $progress%")
                    }
                    WorkbenchPage.POLICY_REVIEW -> policy?.let { imported ->
                        val network = homeNetwork
                        val matches = imported.matchProfiles(network, visibleProfiles).filter { profile ->
                            val binding = profile.signerBinding as? WalletSignerBinding.BoundCard
                            binding == null || binding.record(records) != null
                        }
                        Page {
                            Sub("请用各共同签名者独立提供的完整公钥与路径核对。")
                            SubtleCard {
                                KeyValue("网络", walletNetworkLabel(network), mono = false)
                                KeyValue("门限", "${imported.threshold}-of-${imported.cosigners.size}", mono = false)
                                KeyValue("首个收款地址", imported.firstAddress)
                            }
                            imported.cosigners.forEach { cosigner ->
                                CosignerCard(cosigner)
                            }
                            if (matches.isEmpty()) {
                                Primary("刷硬件签名卡核对账户", enabled = nfcAvailable) {
                                    start(SessionAction.ADD_CARD, network, imported.descriptor)
                                    page = landing
                                }
                            } else {
                                Label("核对一致后选择本方硬件卡账户")
                                matches.forEach { profile ->
                                    ListRow(IconKind.CHECK, "使用「${profile.name}」建档", profile.signerBinding.label(records)) {
                                        offerEnrollment(imported.bind(profile))
                                        page = landing
                                    }
                                }
                            }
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
                Primary("确认", enabled = !profileEditBusy && validWalletName(renameInput.trim())) {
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
    val revealWidthPx = with(LocalDensity.current) { 148.dp.toPx() }
    var offsetX by remember(profile.profileId) { mutableFloatStateOf(if (swipedOpen) -revealWidthPx else 0f) }
    LaunchedEffect(swipedOpen) {
        offsetX = if (swipedOpen) -revealWidthPx else 0f
    }
    val dragState = rememberDraggableState { delta ->
        if (!enabled) return@rememberDraggableState
        val next = (offsetX + delta).coerceIn(-revealWidthPx, 0f)
        offsetX = next
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(14.dp)),
    ) {
        val actionsVisible = offsetX < -revealWidthPx * 0.2f
        Row(
            Modifier
                .matchParentSize()
                .background(Soft)
                .padding(horizontal = 6.dp)
                .then(if (!actionsVisible) Modifier.clearAndSetSemantics {} else Modifier),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .width(66.dp)
                    .fillMaxHeight(0.84f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PaperWhite)
                    .border(1.dp, Line, RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled && actionsVisible, role = Role.Button, onClick = onRename),
                contentAlignment = Alignment.Center,
            ) {
                Text("重命名", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
            }
            Box(
                Modifier
                    .width(66.dp)
                    .fillMaxHeight(0.84f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(DangerFg)
                    .clickable(enabled = enabled && actionsVisible, role = Role.Button, onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Text("移除", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        Row(
            Modifier
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PaperWhite)
                .border(1.dp, Line, RoundedCornerShape(14.dp))
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled,
                    onDragStopped = { velocity ->
                        val open = offsetX < -revealWidthPx * 0.45f || velocity < -600f
                        offsetX = if (open) -revealWidthPx else 0f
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
                horizontalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                Box(Modifier.size(35.dp), contentAlignment = Alignment.Center) {
                    Icon(IconKind.WALLET, if (enabled) AirmailBlue else TextSecondary, size = 22.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(profile.name, style = AppText.BodyStrong, color = if (enabled) DeepInk else TextSecondary)
                    Text(
                        "${profile.badge()} · ${accountTypeName(profile.scriptType)} · $signerLabel",
                        style = AppText.Secondary,
                        color = TextSecondary,
                    )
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
    saving: Boolean,
    error: String?,
    onSave: (String, String?) -> Unit,
    onCancel: () -> Unit,
    onChrome: (WorkbenchChrome) -> Unit = {},
) {
    val binding = result.binding as? WalletSignerBinding.BoundCard
    val registrationRequired = binding != null && binding.record(records) == null
    val defaultLabel = binding?.let { defaultCardLabel(it.cardModel, records.orEmpty()) }.orEmpty()
    var cardLabel by remember(result, defaultLabel) { mutableStateOf(defaultLabel) }
    val defaultName = if (result.initializedCard && binding != null && records != null)
        "${binding.record(records)?.displayName ?: defaultLabel} 钱包" else ""
    var name by remember(result, defaultName) { mutableStateOf(defaultName) }
    val currentCancel by rememberUpdatedState(onCancel)
    LaunchedEffect(saving) {
        onChrome(WorkbenchChrome(title = "保存为常用钱包", showBack = !saving, onBack = { if (!saving) currentCancel() }))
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
        if (result.initializedCard) {
            HintCard("卡片已初始化，账户读回一致。取消保存只会放弃将此钱包添加到本机。", kind = HintKind.SUCCESS)
        }
        if (registrationRequired && records == null) {
            HintCard("无法读取卡片记录，请返回后重试。", kind = HintKind.DANGER)
        }
        Sub("本机只保存已确认的公开账户与签名介质。")
        SubtleCard {
            KeyValue("网络", walletNetworkLabel(result.account.network), mono = false)
            KeyValue("脚本类型", accountTypeName(result.account.accountType), mono = false)
            if (result.initializedCard) {
                KeyValue("钱包指纹", result.account.masterFingerprint)
                KeyValue("派生路径", result.account.derivationPath)
                StackedMonoValue("账户 xpub", result.account.accountXpub)
            }
        }
        PaperTextField(
            value = name,
            onValueChange = { value ->
                if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) name = value
            },
            label = "钱包名称",
            maxLength = 32,
            placeholder = "例如：我的常用钱包",
            enabled = !saving,
        )
        if (registrationRequired) {
            CardLabelField(cardLabel, { cardLabel = it }, enabled = !saving, placeholder = defaultLabel)
            Tiny("将同时把该硬件签名卡保存到「我的卡片」并保存钱包。")
        }
        error?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
