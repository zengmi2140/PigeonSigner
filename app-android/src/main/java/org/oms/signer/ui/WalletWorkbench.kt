package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.HomeCardTapOutcome
import org.oms.signer.session.HomeCardTapRouter
import org.oms.signer.session.HomeQrRoute
import org.oms.signer.session.HomeQrRouter
import org.oms.signer.session.KeycardRecord
import org.oms.signer.session.KeycardRegistry
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.bind
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.cardSessionLabel
import org.oms.signer.session.defaultCardLabel
import org.oms.signer.session.defaultCardPrefix
import org.oms.signer.session.matchProfiles
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName
import java.util.UUID

private enum class WorkbenchPage { HOME, ADD, TEMPORARY, SCAN, ADDRESS_RESULT, POLICY_SCAN, POLICY_REVIEW, WALLET }

internal fun walletNetworkLabel(network: AppNetwork): String =
    if (network == AppNetwork.BITCOIN) "主网" else "Signet"

private fun WalletProfile.badge(): String {
    val descriptor = account.multisigDescriptor ?: return account.masterFingerprint
    val threshold = descriptor.substringAfter("sortedmulti(").substringBefore(',')
    return "$threshold-of-${descriptor.count { it == '[' }} 多签"
}

private fun WalletSignerBinding.BoundCard.record(records: List<KeycardRecord>?) = records?.singleOrNull {
    it.model == cardModel && it.keyHex.equals(cardIdentityPublicKeyHex, ignoreCase = true)
}

private fun WalletSignerBinding.label(records: List<KeycardRecord>?): String = when (this) {
    WalletSignerBinding.SeedOnDemand -> "助记词签名"
    is WalletSignerBinding.BoundCard -> record(records)?.displayName ?: defaultCardPrefix(cardModel)
}

@Composable
internal fun NetworkChoice(title: String, onChoose: (AppNetwork) -> Unit, onBack: () -> Unit) {
    Page(foot = { Quiet("返回", onClick = onBack) }) {
        Title(title)
        Sub("选择此钱包使用的网络。")
        Primary("Signet 测试网") { onChoose(AppNetwork.SIGNET) }
        Ghost("主网") { onChoose(AppNetwork.BITCOIN) }
    }
}

@Composable
internal fun WalletWorkbench(
    profiles: List<WalletProfile>,
    records: List<KeycardRecord>?,
    temporaryOnly: Boolean,
    nfc: NfcReaderController,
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
    keycardRegistry: KeycardRegistry? = null,
    onSignProfileWithPsbt: (WalletProfile, ByteArray) -> Unit = { _, _ -> },
    onStartTemporaryPsbt: (SessionAction, AppNetwork, ByteArray) -> Unit = { _, _, _ -> },
    onStartCardBackupRecovery: (String) -> Unit = {},
    onStartBlankCardInit: (AppNetwork) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val landing = if (temporaryOnly) WorkbenchPage.TEMPORARY else WorkbenchPage.HOME
    var page by remember(landing) { mutableStateOf(landing) }
    var networkAction by remember { mutableStateOf<SessionAction?>(null) }
    var choosePolicyNetwork by remember { mutableStateOf(false) }
    var policyNetwork by remember { mutableStateOf<AppNetwork?>(null) }
    var policy by remember { mutableStateOf<ImportedMultisigView?>(null) }
    var policyHintProfiles by remember { mutableStateOf<List<WalletProfile>>(emptyList()) }
    var policyAlreadySaved by remember { mutableStateOf<List<WalletProfile>>(emptyList()) }
    var policyReturnPage by remember { mutableStateOf(WorkbenchPage.POLICY_SCAN) }
    var selected by remember { mutableStateOf<UUID?>(null) }
    var readerError by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0) }
    var scanRevision by remember { mutableStateOf(0L) }
    var routingBusy by remember { mutableStateOf(false) }
    var psbtMultiMatch by remember { mutableStateOf<HomeQrRoute.PsbtMultipleMatches?>(null) }
    var psbtNoMatch by remember { mutableStateOf<HomeQrRoute.PsbtNoMatch?>(null) }
    var pendingPsbtForTemp by remember { mutableStateOf<ByteArray?>(null) }
    var addressRoute by remember { mutableStateOf<HomeQrRoute?>(null) }
    var tapProbing by remember { mutableStateOf(false) }
    var tapOutcome by remember { mutableStateOf<HomeCardTapOutcome?>(null) }
    var tapNotice by remember { mutableStateOf<String?>(null) }
    val back: () -> Unit = {
        when {
            tapOutcome != null -> tapOutcome = null
            psbtMultiMatch != null -> {
                psbtMultiMatch = null
                readerError = null
                progress = 0
                scanRevision++
            }
            psbtNoMatch != null -> {
                psbtNoMatch = null
                readerError = null
                progress = 0
                scanRevision++
            }
            networkAction != null -> {
                networkAction = null
                pendingPsbtForTemp = null
            }
            choosePolicyNetwork -> choosePolicyNetwork = false
            page == WorkbenchPage.ADDRESS_RESULT -> {
                addressRoute = null
                readerError = null
                progress = 0
                scanRevision++
                page = WorkbenchPage.SCAN
            }
            page == WorkbenchPage.POLICY_REVIEW -> {
                policy = null
                policyHintProfiles = emptyList()
                policyAlreadySaved = emptyList()
                readerError = null
                progress = 0
                scanRevision++
                page = policyReturnPage
            }
            page == WorkbenchPage.POLICY_SCAN -> page = WorkbenchPage.ADD
            page == WorkbenchPage.SCAN -> {
                readerError = null
                progress = 0
                page = landing
            }
            page != landing -> page = landing
            temporaryOnly -> onReturnToUnlock()
        }
    }
    BackHandler(
        visible && (page != WorkbenchPage.HOME || networkAction != null || choosePolicyNetwork ||
            tapOutcome != null || psbtMultiMatch != null || psbtNoMatch != null),
        onBack = back,
    )
    val detectTap = visible && nfcAvailable && !temporaryOnly && !tapProbing &&
        tapOutcome == null && psbtMultiMatch == null && psbtNoMatch == null && pendingPsbtForTemp == null &&
        networkAction == null && !choosePolicyNetwork &&
        page in setOf(WorkbenchPage.HOME, WorkbenchPage.ADD)
    DisposableEffect(nfc, detectTap, page, profiles, keycardRegistry) {
        if (detectTap) nfc.start { channel ->
            if (page == WorkbenchPage.ADD) {
                channel.close()
                networkAction = SessionAction.ADD_CARD
            } else {
                if (!nfc.transferChannel(channel)) {
                    channel.close()
                    return@start
                }
                tapProbing = true
                tapNotice = null
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        HomeCardTapRouter.probe(channel, profiles, keycardRegistry)
                    }
                    tapProbing = false
                    when (outcome) {
                        is HomeCardTapOutcome.SingleBoundWallet -> {
                            selected = outcome.profile.profileId
                            page = WorkbenchPage.WALLET
                        }
                        is HomeCardTapOutcome.RegistryDamaged -> {
                            tapNotice = "已登记卡片数据异常或不可信，已阻止继续识别；请前往「卡片工具 → 已登记卡片」核查或重置。"
                        }
                        is HomeCardTapOutcome.TapError -> {
                            tapNotice = outcome.message
                        }
                        else -> tapOutcome = outcome
                    }
                }
            }
        }
        onDispose { if (detectTap) nfc.stop() }
    }
    Box(Modifier.fillMaxSize()) {
    CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page, networkAction, choosePolicyNetwork) {
        rememberScrollState()
    }) {
        val action = networkAction
        when {
            action != null -> NetworkChoice("选择钱包网络", { chosen ->
                val psbt = pendingPsbtForTemp
                pendingPsbtForTemp = null
                networkAction = null
                page = landing
                when {
                    action == SessionAction.ADD_CARD_INIT -> onStartBlankCardInit(chosen)
                    psbt != null -> onStartTemporaryPsbt(action, chosen, psbt)
                    else -> start(action, chosen, null)
                }
            }, back)
            choosePolicyNetwork -> NetworkChoice("选择多签网络", { chosen ->
                policyNetwork = chosen
                choosePolicyNetwork = false
                readerError = null
                progress = 0
                scanRevision++
                page = WorkbenchPage.POLICY_SCAN
            }, back)
            else -> when (page) {
                WorkbenchPage.HOME -> Page(foot = {
                    Primary("扫一扫") {
                        readerError = null
                        progress = 0
                        routingBusy = false
                        psbtMultiMatch = null
                        psbtNoMatch = null
                        tapNotice = null
                        scanRevision++
                        page = WorkbenchPage.SCAN
                    }
                    if (nfcAvailable) {
                        Tiny(if (tapProbing) "正在只读识别卡片…" else "或直接将卡片贴到手机背面", center = true)
                    }
                }) {
                    Title("我的钱包")
                    tapNotice?.let { HintCard(it, kind = HintKind.WARNING) }
                    profileEditError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (profiles.isEmpty()) {
                        SubtleCard {
                            Sub("还没有保存的钱包。贴卡或选择「添加钱包」开始。")
                        }
                    }
                    profiles.forEach { profile ->
                        SubtleCard {
                            ListRow(IconKind.LIST, profile.name,
                                "${profile.badge()} · ${accountTypeName(profile.scriptType)} · ${walletNetworkLabel(profile.account.network)} · ${profile.signerBinding.label(records)}") {
                                selected = profile.profileId
                                page = WorkbenchPage.WALLET
                            }
                        }
                    }
                    Ghost("＋ 添加钱包") { tapNotice = null; page = WorkbenchPage.ADD }
                    Label("更多工具")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            ModeCard("卡片工具", "已登记卡片、初始化、PIN 管理、重置", enabled = true, appIcon = IconKind.CARD, onClick = session::showCardTools)
                        }
                        Box(Modifier.weight(1f)) {
                            ModeCard("临时使用", "助记词或贴卡", enabled = true, appIcon = IconKind.SEED) {
                                tapNotice = null
                                page = WorkbenchPage.TEMPORARY
                            }
                        }
                    }
                }
                WorkbenchPage.ADD -> Page(foot = { Quiet("返回", onClick = back) }) {
                    Title("添加钱包")
                    ModeCard("从硬件签名卡添加", "可直接贴卡；支持已有钱包和空白卡",
                        enabled = nfcAvailable, appIcon = IconKind.CARD) { networkAction = SessionAction.ADD_CARD }
                    ModeCard("从助记词或 SeedQR 添加", "核对公开账户后清理助记词", enabled = true, appIcon = IconKind.SEED) {
                        networkAction = SessionAction.ADD_SEED
                    }
                    ModeCard("扫码导入多签配置", "扫描 BSMS、UR 或带校验和的描述符", enabled = true, appIcon = IconKind.QR) {
                        choosePolicyNetwork = true
                    }
                }
                WorkbenchPage.TEMPORARY -> Page(foot = {
                    Quiet(if (temporaryOnly) "返回工作台解锁" else "返回", onClick = back)
                }) {
                    Title("临时使用")
                    Sub("本次使用的钱包和交易会在会话结束时清理。")
                    ModeCard("导入助记词或 SeedQR", "使用内置词表或相机", enabled = true, appIcon = IconKind.SEED) {
                        networkAction = SessionAction.IMPORT
                    }
                    ModeCard("贴卡临时使用", "使用卡片已有的钱包", enabled = nfcAvailable, appIcon = IconKind.CARD) {
                        networkAction = SessionAction.TEMP_CARD
                    }
                }
                WorkbenchPage.SCAN -> Page(foot = {
                    if (!permission.granted) Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
                        onClick = if (permission.blocked) openSettings else requestCamera)
                    Primary("重新开始", enabled = !routingBusy) {
                        readerError = null
                        progress = 0
                        psbtMultiMatch = null
                        psbtNoMatch = null
                        scanRevision++
                    }
                    Quiet("返回", onClick = back)
                }) {
                    Title("扫一扫")
                    Sub("支持交易 PSBT、收款地址、多签配置或卡片身份迁移码，不会识别助记词。")
                    readerError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (permission.granted && visible && readerError == null && !routingBusy &&
                        psbtMultiMatch == null && psbtNoMatch == null) {
                        QrScanPreview(
                            modifier = Modifier.fillMaxWidth().height(240.dp).border(1.dp, Soft, RoundedCornerShape(8.dp)),
                            mode = CameraScanMode.UNIVERSAL,
                            revision = scanRevision,
                            onSeed = { it.endImport(); it.close() },
                            onPublic = { result ->
                                when (result) {
                                    is PublicScanResult.Progress -> progress = result.percent
                                    is PublicScanResult.Error -> readerError = result.message
                                    is PublicScanResult.Psbt,
                                    is PublicScanResult.RoutedAddress,
                                    is PublicScanResult.PolicyText,
                                    is PublicScanResult.PolicyUrOutput,
                                    is PublicScanResult.CardIdentityBackup -> if (!routingBusy) {
                                        routingBusy = true
                                        scope.launch {
                                            val route = withContext(Dispatchers.Default) {
                                                when (result) {
                                                    is PublicScanResult.Psbt -> HomeQrRouter.routePsbt(result.bytes, profiles)
                                                    is PublicScanResult.RoutedAddress -> HomeQrRouter.routeAddress(result.text, result.network, profiles)
                                                    is PublicScanResult.PolicyText -> HomeQrRouter.routePolicy(result.text, byteArrayOf(), profiles)
                                                    is PublicScanResult.PolicyUrOutput -> HomeQrRouter.routePolicy("", result.cbor, profiles)
                                                    is PublicScanResult.CardIdentityBackup -> HomeQrRouter.routeCardBackup(result.text, result.model, result.identityPublicKey)
                                                }
                                            }
                                            routingBusy = false
                                            when (route) {
                                                is HomeQrRoute.PsbtSingleMatch -> {
                                                    progress = 0
                                                    readerError = null
                                                    page = landing
                                                    onSignProfileWithPsbt(route.profile, route.psbt)
                                                }
                                                is HomeQrRoute.PsbtMultipleMatches -> {
                                                    progress = 0
                                                    psbtMultiMatch = route
                                                }
                                                is HomeQrRoute.PsbtNoMatch -> {
                                                    progress = 0
                                                    psbtNoMatch = route
                                                }
                                                is HomeQrRoute.AddressFound, is HomeQrRoute.AddressNotFound -> {
                                                    progress = 0
                                                    addressRoute = route
                                                    page = WorkbenchPage.ADDRESS_RESULT
                                                }
                                                is HomeQrRoute.PolicyInspected -> {
                                                    progress = 0
                                                    policyNetwork = route.network
                                                    policy = route.policy
                                                    policyHintProfiles = route.fingerprintHintProfiles
                                                    policyAlreadySaved = route.alreadySavedProfiles
                                                    policyReturnPage = WorkbenchPage.SCAN
                                                    page = WorkbenchPage.POLICY_REVIEW
                                                }
                                                is HomeQrRoute.CardBackup -> {
                                                    progress = 0
                                                    readerError = null
                                                    page = landing
                                                    onStartCardBackupRecovery(route.text)
                                                }
                                                is HomeQrRoute.Rejected -> {
                                                    progress = 0
                                                    readerError = route.message
                                                }
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            },
                            onFailure = { readerError = it },
                            onDrain = session::trackCameraDrain,
                        )
                    }
                    if (routingBusy) Tiny("正在独立核对并匹配本地钱包…", center = true)
                    else if (progress > 0) Tiny("已接收 $progress%", center = true)
                }
                WorkbenchPage.ADDRESS_RESULT -> Page(foot = {
                    if (addressRoute is HomeQrRoute.AddressFound) {
                        val found = addressRoute as HomeQrRoute.AddressFound
                        Primary("查看「${found.profile.name}」") {
                            addressRoute = null
                            selected = found.profile.profileId
                            page = WorkbenchPage.WALLET
                        }
                    }
                    Ghost("再扫一个") {
                        addressRoute = null
                        readerError = null
                        progress = 0
                        scanRevision++
                        page = WorkbenchPage.SCAN
                    }
                    Quiet("返回首页") {
                        addressRoute = null
                        page = landing
                    }
                }) {
                    when (val route = addressRoute) {
                        is HomeQrRoute.AddressFound -> {
                            BigMark(Mark.OK)
                            Title("属于「${route.profile.name}」")
                            Sub("已独立推导并确认属于本地已保存钱包。")
                            SubtleCard {
                                KeyValue("钱包", route.profile.name, mono = false)
                                KeyValue("网络", walletNetworkLabel(route.profile.account.network), mono = false)
                                KeyValue("地址类型", "${if (route.match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${route.match.index}", mono = false)
                                KeyValue("派生路径", route.match.path)
                            }
                            Spacer(Modifier.height(8.dp))
                            Label("核验地址")
                            GroupedAddress(route.match.address, size = 15.sp)
                        }
                        is HomeQrRoute.AddressNotFound -> {
                            BigMark(Mark.BAD)
                            Title("未在已保存钱包中找到")
                            val scopeDesc = if (route.searchedWalletNames.isEmpty()) {
                                "当前本机尚未保存任何 ${walletNetworkLabel(route.network)} 钱包。"
                            } else {
                                "已检查 ${walletNetworkLabel(route.network)} 钱包（${route.searchedWalletNames.joinToString("、")}）的收款与找零地址索引 0–199，均未匹配。"
                            }
                            Sub("$scopeDesc 在未独立确认前，请勿向此地址收款。")
                            Spacer(Modifier.height(8.dp))
                            Label("扫描到的内容")
                            Text(route.scanned, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp, color = Ink)
                        }
                        else -> Unit
                    }
                }
                WorkbenchPage.POLICY_SCAN -> Page(foot = {
                    if (!permission.granted) Primary(if (permission.blocked) "打开应用设置" else "允许使用相机",
                        onClick = if (permission.blocked) openSettings else requestCamera)
                    if (readerError != null) Ghost("重新扫描") {
                        readerError = null
                        progress = 0
                        scanRevision++
                    }
                    Quiet("返回", onClick = back)
                }) {
                    val network = requireNotNull(policyNetwork)
                    Title("扫描多签配置")
                    Tiny(walletNetworkLabel(network))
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
                                        val text = when (result) {
                                            is PublicScanResult.PolicyText -> result.text
                                            is PublicScanResult.Address -> result.text
                                            else -> ""
                                        }
                                        val bytes = (result as? PublicScanResult.PolicyUrOutput)?.cbor ?: byteArrayOf()
                                        policy = runCatching { inspectMultisig(network, text, bytes) }.getOrNull()
                                        if (policy == null) readerError = "配置无效，或与所选网络不一致。"
                                        else {
                                            policyHintProfiles = emptyList()
                                            policyAlreadySaved = emptyList()
                                            policyReturnPage = WorkbenchPage.POLICY_SCAN
                                            page = WorkbenchPage.POLICY_REVIEW
                                        }
                                    }
                                    else -> Unit
                                }
                            },
                            onFailure = { readerError = it },
                            onDrain = session::trackCameraDrain,
                        )
                    }
                    if (progress > 0) Tiny("已接收 $progress%")
                }
                WorkbenchPage.POLICY_REVIEW -> policy?.let { imported ->
                    val network = requireNotNull(policyNetwork)
                    val matches = imported.matchProfiles(network, profiles).filter { profile ->
                        val binding = profile.signerBinding as? WalletSignerBinding.BoundCard
                        binding == null || binding.record(records) != null
                    }
                    Page(foot = {
                        Quiet(if (policyReturnPage == WorkbenchPage.SCAN) "返回扫一扫" else "返回扫码", onClick = back)
                    }) {
                        Title("核对多签配置")
                        Sub("请用各共同签名者独立提供的完整公钥与路径核对。")
                        if (policyAlreadySaved.isNotEmpty()) {
                            HintCard("已保存相同多签钱包：${policyAlreadySaved.joinToString("、") { it.name }}。", kind = HintKind.INFO)
                        }
                        if (matches.isEmpty() && policyHintProfiles.isNotEmpty()) {
                            HintCard(
                                "本机存在同主指纹（MFP）的已保存单签钱包：${policyHintProfiles.joinToString("、") { it.name }}。仍需由对应卡片或助记词现场派生并验证 m/48h/.../2h 多签账户后才可建档。",
                                kind = HintKind.INFO,
                            )
                        }
                        SubtleCard {
                            KeyValue("网络", walletNetworkLabel(network), mono = false)
                            KeyValue("门限", "${imported.threshold}-of-${imported.cosigners.size}", mono = false)
                            KeyValue("首个收款地址", imported.firstAddress)
                        }
                        imported.cosigners.forEach { cosigner ->
                            SubtleCard {
                                KeyValue("钱包指纹", cosigner.fingerprint)
                                KeyValue("派生路径", cosigner.path)
                                KeyValue("账户 xpub", cosigner.xpub)
                            }
                        }
                        if (matches.isEmpty()) {
                            Primary("贴卡核对本方账户", enabled = nfcAvailable) {
                                start(SessionAction.ADD_CARD, network, imported.descriptor)
                                page = landing
                            }
                            Ghost("导入助记词核对本方账户") {
                                start(SessionAction.ADD_SEED, network, imported.descriptor)
                                page = landing
                            }
                        } else {
                            Label("核对一致后选择本方账户")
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
                    val profile = profiles.singleOrNull { it.profileId == selected }
                    if (profile == null) {
                        LaunchedEffect(selected, profiles) { selected = null; page = landing }
                    } else WalletDetail(profile, profile.signerBinding.label(records), visible, permission, session,
                        profileEditBusy, profileEditError, requestCamera, openSettings, back, onSignProfile,
                        onRenameProfile, onDeleteProfile, onReplacePolicy)
                }
            }
        }
    }
    val activeTap = tapOutcome
    val multiPsbt = psbtMultiMatch
    val noPsbt = psbtNoMatch
    when {
        activeTap is HomeCardTapOutcome.MultipleBoundWallets -> Sheet(onDismiss = { tapOutcome = null }) {
            Title("选择钱包档案")
            Sub("该 ${cardProtocolLabel(activeTap.model) ?: cardSessionLabel(activeTap.model)} 卡片关联了以下本地钱包：")
            activeTap.profiles.forEach { profile ->
                ListRow(
                    IconKind.SIGN,
                    profile.name,
                    "${profile.badge()} · ${accountTypeName(profile.scriptType)} · ${walletNetworkLabel(profile.account.network)}",
                ) {
                    tapOutcome = null
                    selected = profile.profileId
                    page = WorkbenchPage.WALLET
                }
            }
            Ghost("＋ 为此卡添加新钱包账户") {
                tapOutcome = null
                networkAction = SessionAction.ADD_CARD
            }
            Quiet("取消") { tapOutcome = null }
        }
        activeTap is HomeCardTapOutcome.BlankCard -> Sheet(onDismiss = { tapOutcome = null }) {
            Title("检测到未初始化卡片")
            Sub("已识别 ${cardProtocolLabel(activeTap.model) ?: cardSessionLabel(activeTap.model)}。该卡片尚未完成钱包初始化。")
            Primary("开始初始化") {
                tapOutcome = null
                networkAction = SessionAction.ADD_CARD_INIT
            }
            Quiet("取消") { tapOutcome = null }
        }
        activeTap is HomeCardTapOutcome.UnenrolledReadyCard -> Sheet(onDismiss = { tapOutcome = null }) {
            Title("检测到已就绪卡片")
            Sub("已识别 ${cardProtocolLabel(activeTap.model) ?: cardSessionLabel(activeTap.model)}，尚未保存为本机常用钱包。")
            Primary("添加为常用钱包") {
                tapOutcome = null
                networkAction = SessionAction.ADD_CARD
            }
            Ghost("仅本次临时使用") {
                tapOutcome = null
                networkAction = SessionAction.TEMP_CARD
            }
            Quiet("取消") { tapOutcome = null }
        }
        multiPsbt != null -> Sheet(onDismiss = back) {
            Title("选择签名的钱包")
            Sub(if (multiPsbt.signable) "多个已保存钱包可签署此 PSBT，请选择其中一个：" else "此 PSBT 属于以下已保存钱包，请确认后查看核对：")
            multiPsbt.profiles.forEach { profile ->
                ListRow(
                    IconKind.SIGN,
                    profile.name,
                    "${profile.badge()} · ${accountTypeName(profile.scriptType)} · ${walletNetworkLabel(profile.account.network)}",
                ) {
                    psbtMultiMatch = null
                    readerError = null
                    progress = 0
                    page = landing
                    onSignProfileWithPsbt(profile, multiPsbt.psbt)
                }
            }
            Ghost("重新扫描", onClick = back)
            Quiet("返回首页") {
                psbtMultiMatch = null
                readerError = null
                progress = 0
                page = landing
            }
        }
        noPsbt != null -> Sheet(onDismiss = back) {
            Title("未匹配本机已保存钱包")
            Sub("此 PSBT 未能通过任何已保存钱包独立推导匹配。如使用临时钱包，请先选择签名方式与网络：")
            Primary("用临时硬件卡签名", enabled = nfcAvailable) {
                pendingPsbtForTemp = noPsbt.psbt
                psbtNoMatch = null
                networkAction = SessionAction.TEMP_CARD
            }
            Ghost("用临时助记词签名") {
                pendingPsbtForTemp = noPsbt.psbt
                psbtNoMatch = null
                networkAction = SessionAction.IMPORT
            }
            Ghost("重新扫描", onClick = back)
            Quiet("返回首页") {
                psbtNoMatch = null
                readerError = null
                progress = 0
                page = landing
            }
        }
    }
    }
}

@Composable
internal fun SaveWalletProfile(
    result: WalletEnrollmentResult,
    records: List<KeycardRecord>?,
    saving: Boolean,
    error: String?,
    onSave: (String, String?) -> Unit,
    onCancel: () -> Unit,
) {
    val binding = result.binding as? WalletSignerBinding.BoundCard
    val registrationRequired = binding != null && binding.record(records) == null
    val defaultLabel = binding?.let { defaultCardLabel(it.cardModel, records.orEmpty()) }.orEmpty()
    var cardLabel by remember(result, defaultLabel) { mutableStateOf(defaultLabel) }
    val defaultName = if (result.initializedCard && binding != null && records != null)
        "${binding.record(records)?.displayName ?: defaultLabel} 钱包" else ""
    var name by remember(result, defaultName) { mutableStateOf(defaultName) }
    BackHandler { if (!saving) onCancel() }
    Page(foot = {
        Primary(if (saving) "正在保存" else "认证并保存",
            enabled = !saving && validWalletName(name.trim()) &&
                (!registrationRequired || records != null && normalizeCardLabel(cardLabel) != null)) {
            onSave(name, cardLabel.takeIf { registrationRequired })
        }
        Quiet("取消保存", enabled = !saving, onClick = onCancel)
    }) {
        Title("保存为常用钱包")
        if (result.initializedCard) {
            HintCard("卡片已初始化，账户读回一致。取消保存只会放弃本机钱包档案。")
        }
        if (registrationRequired && records == null) {
            HintCard("无法读取卡片登记记录，请返回后重试。", kind = HintKind.DANGER)
        }
        Sub("本机只保存已确认的公开账户与签名介质。")
        SubtleCard {
            KeyValue("网络", walletNetworkLabel(result.account.network), mono = false)
            KeyValue("脚本类型", accountTypeName(result.account.accountType), mono = false)
            if (result.initializedCard) {
                KeyValue("钱包指纹", result.account.masterFingerprint)
                KeyValue("派生路径", result.account.derivationPath)
                KeyValue("账户 xpub", result.account.accountXpub)
            }
        }
        OutlinedTextField(name, { value ->
            if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) name = value
        }, Modifier.fillMaxWidth(), enabled = !saving, singleLine = true, label = { Text("钱包名称") })
        if (registrationRequired) {
            CardLabelField(cardLabel, { cardLabel = it }, enabled = !saving, placeholder = defaultLabel)
            Tiny("先认证登记卡片，再认证保存钱包档案。")
        }
        error?.let { HintCard(it, kind = HintKind.DANGER) }
    }
}
