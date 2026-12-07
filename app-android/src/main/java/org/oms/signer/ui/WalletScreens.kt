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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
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

internal fun accountTypeName(kind: AccountType) = when(kind) {
    AccountType.P2PKH -> "传统 P2PKH"
    AccountType.P2SH_P2WPKH -> "嵌套隔离见证"
    AccountType.P2WPKH -> "原生隔离见证"
    AccountType.P2TR -> "Taproot"
    AccountType.P2SH_MULTISIG -> "传统多签 P2SH"
    AccountType.P2SH_P2WSH -> "嵌套多签 P2SH-P2WSH"
    AccountType.P2WSH -> "原生隔离见证 P2WSH"
}

private fun accountTypeHint(kind: AccountType, network: AppNetwork): String = when (kind) {
    AccountType.P2WPKH -> "${if (network == AppNetwork.BITCOIN) "bc1q" else "tb1q"} 开头，手续费低，主流默认格式"
    AccountType.P2TR -> "${if (network == AppNetwork.BITCOIN) "bc1p" else "tb1p"} 开头，新一代格式，多输入核验更强"
    AccountType.P2SH_P2WPKH -> "${if (network == AppNetwork.BITCOIN) "3" else "2"} 开头，兼容早期观察钱包"
    AccountType.P2PKH -> "${if (network == AppNetwork.BITCOIN) "1" else "m/n"} 开头，仅在旧钱包要求时使用"
    AccountType.P2WSH -> "${if (network == AppNetwork.BITCOIN) "bc1q" else "tb1q"} 开头，主流多签格式"
    AccountType.P2SH_P2WSH -> "${if (network == AppNetwork.BITCOIN) "3" else "2"} 开头，兼容嵌套隔离见证多签"
    AccountType.P2SH_MULTISIG -> "早期传统多签格式（m/45h）"
}

private fun networkName(network: AppNetwork) = if (network == AppNetwork.SIGNET) "Signet 测试网" else "比特币主网"

@Composable internal fun WalletScreen(state: HostState, session: SessionController) {
    val wallet = state.wallet ?: return
    val policyRequired = wallet.accountType.isMultisig && wallet.descriptor.isEmpty()
    if (state.enrollingWallet) {
        val enrollSource = cardSessionLabel(session.selectedCardModel)
        Page(foot = {
            if (state.enrollmentAccount != null || wallet.accountType.isMultisig) {
                Primary(
                    if (policyRequired) "保存钱包并继续" else "保存钱包",
                    enabled = !state.busy,
                    onClick = session::saveWalletEnrollment,
                )
            }
            Ghost("仅本次临时使用", enabled = !state.busy, onClick = session::keepWalletTemporary)
        }) {
            state.fingerprint?.takeIf { it.isNotEmpty() }?.let { fp ->
                FingerprintBadgeCard(fp, sourceLabel = enrollSource)
            } ?: Title(if (policyRequired) "核对多签账户" else "核对钱包账户", center = true)
            SubtleCard(spacing = 0.dp) {
                KeyValue("网络", walletNetworkLabel(wallet.network), mono = false)
                Hairline()
                KeyValue("地址类型", accountTypeName(wallet.accountType), mono = false)
                Hairline()
                KeyValue("钱包指纹", spacedFingerprint(state.fingerprint.orEmpty()))
                Hairline()
                KeyValue("派生路径", wallet.path)
            }
            val xpub = state.enrollmentAccount?.accountXpub ?: state.walletXpub
            val firstAddress = if (!policyRequired && state.cardSession.matchedRecord == null) state.receiveAddress else null
            if (xpub != null || firstAddress != null) {
                SubtleCard(spacing = 8.dp) {
                    xpub?.let { StackedMonoValue("账户 xpub", it) }
                    if (xpub != null && firstAddress != null) Hairline()
                    firstAddress?.let { StackedMonoValue("收款地址 0", it) }
                }
            }
            if (policyRequired) {
                Tiny("多签收款地址需在保存并导入共同签名者配置后生成。", center = true)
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
        Primary("扫描交易", enabled = !state.busy, icon = IconKind.QR) {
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
                    if (policyRequired) "临时 · 待导入配置" else "临时 · 离开即清空",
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
                Text("派生路径", style = AppText.Secondary, color = TextSecondary)
                Text(wallet.path, fontFamily = FontFamily.Monospace, style = AppText.Secondary, color = DeepInk)
            }
        }
        SubtleCard {
            if (policyRequired && !state.savedProfile) {
                ListRow(
                    IconKind.QR,
                    "导出本方多签公钥",
                    "出示公钥二维码，在观察钱包创建多签",
                    enabled = !state.busy,
                    onClick = session::showAccountQr,
                )
                Hairline(46.dp)
                ListRow(
                    IconKind.SCAN,
                    "导入多签配置",
                    "扫描观察钱包导出的 BSMS / 描述符",
                    enabled = !state.busy,
                    onClick = session::showMultisigScanner,
                )
                Hairline(46.dp)
                ListRow(
                    IconKind.LIST,
                    "收款地址",
                    "导入多签配置后可查看与核验",
                    enabled = !state.busy,
                    onClick = { pendingAddressNotice = !pendingAddressNotice },
                )
            } else {
                ListRow(IconKind.LIST, "收款地址", "查看收款与找零地址，或扫码核验属于本钱包", enabled = !state.busy, onClick = session::showAddress)
                Hairline(46.dp)
                ListRow(
                    IconKind.QR,
                    "导出账户",
                    "出示二维码连接观察钱包",
                    enabled = !state.busy,
                    onClick = session::showAccountQr,
                )
                if (wallet.accountType.isMultisig && !state.savedProfile) {
                    Hairline(46.dp)
                    ListRow(
                        IconKind.SETTINGS,
                        "多签配置",
                        "查看共同签名者、完整路径与账户 xpub",
                        enabled = !state.busy,
                        onClick = { showPolicyDetails = !showPolicyDetails },
                    )
                    if (showPolicyDetails) {
                        Hairline()
                        if (configuredPolicy == null) {
                            HintCard("无法读取已确认的多签配置。", kind = HintKind.DANGER)
                        } else {
                            MultisigPolicyReviewContent(
                                imported = configuredPolicy,
                                network = wallet.network,
                                showNetworkRow = false,
                                localLabel = "本机 · $sourceLabel",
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
                        "账户设置",
                        "账户 #${wallet.account} · ${accountTypeName(wallet.accountType)}",
                        enabled = !state.busy,
                        onClick = session::showAccountSettings,
                    )
                }
            }
        }
        if (policyRequired && !state.savedProfile && pendingAddressNotice) {
            HintCard(
                "需先导入多签配置：在收齐其他共同签名者之前，无法单独派生多签收款地址。",
                kind = HintKind.WARNING,
            ) {
                Spacer(Modifier.height(6.dp))
                Ghost("扫码导入多签配置", enabled = !state.busy) {
                    pendingAddressNotice = false
                    session.showMultisigScanner()
                }
            }
        }
        if (!state.savedProfile && state.cardSession.identityKey != null) {
            SubtleCard {
                ListRow(
                    IconKind.CARD,
                    "保存到我的钱包",
                    if (policyRequired) "先保存待配置钱包，下次免贴卡继续" else "保存后，下次无需贴卡即可审核交易",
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
        Primary(if (firstSelection) "继续" else if (changed) "应用并贴卡" else "应用",
            enabled = !state.busy) { onApply(selectedAccount, kind) }
    }) {
        if (firstSelection && fixed == null) {
            Segmented(listOf("单签", "多签"), if (multisig) 1 else 0, enabled = !state.busy) { tab ->
                val selected = tab == 1
                if (selected != multisig) {
                    multisig = selected
                    kind = if (selected) AccountType.P2WSH else AccountType.P2WPKH
                }
            }
        }
        if (fixed != null) Sub("按已扫描的多签配置读取账户 #$fixed。")
        if (!firstSelection && wallet != null) {
            SubtleCard(spacing = 0.dp) {
                SummaryValue("网络", networkName(wallet.network), mono = false)
                Hairline()
                SummaryValue("地址类型", accountTypeName(wallet.accountType), mono = false)
                Hairline()
                SummaryValue("派生路径", wallet.path)
            }
        }
        Text("地址类型", style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = TextTertiary)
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
        if (fixed != null) KeyValue("账户编号", "#$fixed", mono = false)
        else if (legacy) Tiny("传统多签固定使用 m/45h。") else {
            SubtleCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("账户编号", style = AppText.BodyStrong, color = DeepInk)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StepButton("−", "账户编号减一", !state.busy && account > 0u) { account -= 1u }
                        Text(
                            "#$account",
                            modifier = Modifier.widthIn(min = 36.dp),
                            fontFamily = FontFamily.Monospace,
                            style = AppText.BodyStrong,
                            textAlign = TextAlign.Center,
                            color = DeepInk,
                        )
                        StepButton("+", "账户编号加一", !state.busy && account < 0x7fffffffu) { account += 1u }
                    }
                }
            }
        }
        if (!firstSelection && wallet != null) {
            Tiny("卡片钱包更改账户需要重新贴卡；本次已验证过 PIN 时无需重输。")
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
        for ((value, label) in listOf(10 to "低", 30 to "中", 120 to "高")) {
            Chip(label, Modifier.weight(1f), selected = density == value) { onDensity(value) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip(if (paused) "继续播放" else "暂停播放", Modifier.weight(1f), onClick = onPause)
        Chip(if (interval == 200L) "快 · 200 ms" else "慢 · 500 ms", Modifier.weight(1f), onClick = onInterval)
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
            when {
                saving -> "正在保存"
                result.account.accountType.isMultisig -> "保存并导出公钥"
                else -> "保存钱包"
            },
            enabled = !saving && validWalletName(name.trim()) &&
                (!registrationRequired || records != null && normalizeCardLabel(cardLabel) != null),
        ) {
            onSave(name, cardLabel.takeIf { registrationRequired })
        }
        Quiet("取消", enabled = !saving, onClick = onCancel)
    }) {
        SubtleCard {
            AppTextField(
                value = name,
                onValueChange = { value ->
                    if (value.codePointCount(0, value.length) <= 32 && value.none { it.isISOControl() }) name = value
                },
                label = "钱包名称",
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
                    label = "卡片名称（首次保存实体卡）",
                    placeholder = defaultLabel,
                    hint = "用于在手机上区分不同实体卡，不修改卡片内部数据。",
                    filled = true,
                )
            }
        }
        if (registrationRequired && records == null) {
            HintCard("无法读取卡片记录，请返回后重试。", kind = HintKind.DANGER)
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
        Quiet("继续使用", onClick = onDismiss)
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
        if (!atEnd) Tiny("向下滚动核对全部签名者后解锁", center = true)
        Primary("保存多签配置", enabled = !state.busy && atEnd, onClick = session::confirmMultisig)
        Quiet("返回钱包", enabled = !state.busy, onClick = session::returnToMultisigScanner)
    }) {
        if (imported != null) {
            MultisigPolicyReviewContent(
                imported = imported,
                network = wallet.network,
                showNetworkRow = true,
                localLabel = "本机 · ${cardSessionLabel(session.selectedCardModel)}",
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
                KeyValue("网络", networkName(wallet.network), mono = false)
                Hairline()
                KeyValue("地址格式", accountTypeName(wallet.accountType), mono = false)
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
            Primary("扫码核验地址", enabled = !state.busy, onClick = session::showAddressScanner)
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
                Primary("返回地址列表", enabled = !state.busy, onClick = session::returnToAddressList)
            } else {
                Primary("重新扫描", enabled = !state.busy, onClick = session::showAddressScanner)
                Quiet("返回地址列表", enabled = !state.busy, onClick = session::returnToAddressList)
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
