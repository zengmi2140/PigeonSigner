package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.oms.signer.SessionAction
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderController
import org.oms.signer.session.KeycardRecord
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

private enum class WorkbenchPage { HOME, ADD, TEMPORARY, SCAN, POLICY_SCAN, POLICY_REVIEW, WALLET }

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
) {
    val landing = if (temporaryOnly) WorkbenchPage.TEMPORARY else WorkbenchPage.HOME
    var page by remember(landing) { mutableStateOf(landing) }
    var networkAction by remember { mutableStateOf<SessionAction?>(null) }
    var choosePolicyNetwork by remember { mutableStateOf(false) }
    var policyNetwork by remember { mutableStateOf<AppNetwork?>(null) }
    var policy by remember { mutableStateOf<ImportedMultisigView?>(null) }
    var selected by remember { mutableStateOf<UUID?>(null) }
    var readerError by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0) }
    var scanRevision by remember { mutableStateOf(0L) }
    val back: () -> Unit = {
        when {
            networkAction != null -> networkAction = null
            choosePolicyNetwork -> choosePolicyNetwork = false
            page == WorkbenchPage.POLICY_REVIEW -> {
                policy = null
                scanRevision++
                page = WorkbenchPage.POLICY_SCAN
            }
            page == WorkbenchPage.POLICY_SCAN -> page = WorkbenchPage.ADD
            page != landing -> page = landing
            temporaryOnly -> onReturnToUnlock()
        }
    }
    BackHandler(visible && (page != WorkbenchPage.HOME || networkAction != null || choosePolicyNetwork), onBack = back)
    val detectTap = visible && nfcAvailable && !temporaryOnly && networkAction == null && !choosePolicyNetwork &&
        page in setOf(WorkbenchPage.HOME, WorkbenchPage.ADD)
    DisposableEffect(nfc, detectTap) {
        if (detectTap) nfc.start { channel ->
            channel.close()
            networkAction = SessionAction.ADD_CARD
        }
        onDispose { if (detectTap) nfc.stop() }
    }
    CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page, networkAction, choosePolicyNetwork) {
        rememberScrollState()
    }) {
        val action = networkAction
        when {
            action != null -> NetworkChoice("选择钱包网络", { chosen ->
                networkAction = null
                page = landing
                start(action, chosen, null)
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
                    Primary("扫一扫") { page = WorkbenchPage.SCAN }
                    if (nfcAvailable) Tiny("或直接将卡片贴到手机背面", center = true)
                }) {
                    Title("我的钱包")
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
                    Ghost("＋ 添加钱包") { page = WorkbenchPage.ADD }
                    Label("更多工具")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            ModeCard("卡片工具", "已登记卡片、初始化、重置", enabled = true, appIcon = IconKind.CARD, onClick = session::showCardTools)
                        }
                        Box(Modifier.weight(1f)) {
                            ModeCard("临时使用", "助记词或贴卡", enabled = true, appIcon = IconKind.SEED) { page = WorkbenchPage.TEMPORARY }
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
                WorkbenchPage.SCAN -> Page(foot = { Quiet("返回", onClick = back) }) {
                    Title("扫一扫")
                    ListRow(IconKind.QR, "导入多签配置") { choosePolicyNetwork = true }
                    ListRow(IconKind.SIGN, "用临时钱包扫描交易", "先选择网络、助记词或卡片") {
                        page = WorkbenchPage.TEMPORARY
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
                                        else page = WorkbenchPage.POLICY_REVIEW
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
                    Page(foot = { Quiet("返回扫码", onClick = back) }) {
                        Title("核对多签配置")
                        Sub("请用各共同签名者独立提供的完整公钥与路径核对。")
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
