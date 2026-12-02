package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    label: String = "卡片名称",
    placeholder: String = "例如：Satochip #1",
    hint: String = "公开名称（1–${CARD_LABEL_MAX_LENGTH} 字符），仅用于区分实体卡，不含密钥信息。",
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
                    DangerPrimary("确认重建", enabled = !state.busy) {
                        rebuilding = false
                        session.rebuildCardRegistry()
                    }
                    Quiet("取消重建") { rebuilding = false }
                } else {
                    Primary("重试读取", enabled = !state.busy, onClick = session::showKeycardRegistry)
                    DangerGhost("清空并重建记录", enabled = !state.busy) { rebuilding = true }
                }
            } else {
                Ghost("贴卡检查是否已记住", enabled = !state.busy, onClick = verifyAction)
            }
        },
    ) {
        if (registryError != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                HeroBadge(IconKind.WARNING, if (rebuilding) HintKind.WARNING else HintKind.DANGER)
            }
            Title(if (rebuilding) "确认重建「我的卡片」？" else "无法读取「我的卡片」", center = true)
            Sub(
                if (rebuilding) "重建会清除手机上已保存的卡片记录，之后可重新核对并保存实体卡。"
                else registryError,
                center = true,
            )
        } else if (records.isEmpty()) {
            SubtleCard(spacing = 10.dp, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 22.dp)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    HeroBadge(IconKind.CARD, HintKind.NEUTRAL)
                }
                Title("还没有记住任何卡片", center = true)
                Sub("在「添加钱包」保存钱包或「初始化新卡」完成后，实体卡记录会自动保存在这里。", center = true)
            }
        } else {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val faceHeight = 188.dp + 64.dp * (scale - 1f)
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

@Composable internal fun CardRegistryDetailScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability = NfcAvailability.ENABLED,
    openNfcSettings: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") wordList: List<String> = emptyList(),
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
                            Text("本机关联钱包", style = AppText.BodyStrong, color = DeepInk)
                            Text("仅统计「我的钱包」记录，不代表卡内为空", style = AppText.Caption, color = TextSecondary)
                        }
                        Text("暂无", style = AppText.Secondary, color = TextSecondary)
                    }
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(AppShape.Control)
                            .clickable(role = Role.Button) { walletsExpanded = !showWalletsExpanded }
                            .semantics { stateDescription = if (showWalletsExpanded) "已展开" else "已收起" }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("本机关联钱包", Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
                        Text("${associated.wallets.size} 个", style = AppText.Secondary, color = TextSecondary)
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
                        ?: "无法核对本机关联钱包，请检查「我的钱包」状态。"
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("本机关联钱包", style = AppText.BodyStrong, color = DeepInk)
                            Text(reason, style = AppText.Caption, color = WarningFg)
                        }
                        CardStatusValue("无法读取", alert = HintKind.WARNING)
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
                    .semantics { stateDescription = if (identityExpanded) "已展开" else "已收起" }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("卡片身份信息", Modifier.weight(1f), style = AppText.BodyStrong, color = DeepInk)
                DisclosureChevron(identityExpanded)
            }
            if (identityExpanded) {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StackedMonoValue("卡片身份信息（与 8 位钱包指纹不同）", record.keyHex)
                    Text("保存来源：${record.sourceLabel()}", style = AppText.Secondary, color = TextSecondary)
                    when {
                        record.model == CardModel.KEYCARD4 && record.source == CardIdentityRecordSource.NFC_SETUP ->
                            Text(
                                "由本机经 NFC 明文写入自签身份，不含官方 CA 认证；证书签发类别在每次贴卡核验时实时判定。",
                                style = AppText.Caption,
                                color = TextSecondary,
                            )
                        record.source == CardIdentityRecordSource.BACKUP ->
                            Text(
                                "仅保存独立备份中的公开身份公钥；卡片所持证书的签发类别在每次贴卡核验时实时判定。",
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
            Primary("前往关联钱包", enabled = !state.busy) {
                session.openFirstAssociatedWallet()
            }
        }

        if (renaming) {
            SubtleCard {
                CardLabelField(
                    value = draftLabel,
                    onValueChange = { draftLabel = it },
                    enabled = !state.busy,
                    label = "修改卡片名称",
                    placeholder = record.displayName,
                    filled = true,
                )
            }
            Primary("保存", enabled = !state.busy && normalizeCardLabel(draftLabel) != null) {
                session.renameKeycardRecord(draftLabel)
                renaming = false
            }
            Quiet("取消修改") {
                draftLabel = record.displayName
                renaming = false
            }
        } else if (deleting) {
            HintCard("移除只影响这台手机，不会修改卡片。", kind = HintKind.WARNING)
            DangerPrimary("从本机移除", enabled = !state.busy) {
                deleting = false
                session.deleteKeycardRecord()
            }
            Quiet("取消移除") { deleting = false }
        } else {
            SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                RegistryActionRow(
                    title = "修改卡片名称",
                    icon = IconKind.EDIT,
                    enabled = !state.busy,
                    onClick = {
                        draftLabel = record.displayName
                        renaming = true
                    },
                )
                Hairline(46.dp)
                RegistryActionRow(
                    title = "修改 PIN / PUK 解锁",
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
                RegistryActionRow(
                    title = "从本机移除",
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
                RegistryActionRow(
                    title = "重置卡片",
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
        if (wallet.pendingMultisig) "多签 · 待配置" else "多签"
    } else {
        "单签"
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
                if (wallet.network == AppNetwork.SIGNET) "Signet" else "主网",
                color = if (wallet.network == AppNetwork.SIGNET) SignetOchre else NeutralFg,
                backgroundColor = if (wallet.network == AppNetwork.SIGNET) SignetBg else NeutralBg,
            )
        }
        Icon(IconKind.CHEVRON, TextSecondary, size = 16.dp)
    }
}

@Composable private fun RegistryActionRow(
    title: String,
    icon: IconKind,
    enabled: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = title }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small).background(if (danger) DangerBg else IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (danger) DangerFg else if (enabled) DeepInk else TextSecondary, size = 18.dp)
        }
        Text(
            title,
            Modifier.weight(1f),
            style = AppText.BodyStrong,
            color = if (danger) DangerFg else if (enabled) DeepInk else TextSecondary,
        )
        Icon(IconKind.CHEVRON, TextSecondary, size = 16.dp)
    }
}

internal fun CardIdentityRecord.sourceLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "历史导入记录"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机 NFC 写入" else "本机初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对保存"
}

internal fun CardIdentityRecord.sourceListLabel(): String = when (source) {
    CardIdentityRecordSource.BACKUP -> "历史导入"
    CardIdentityRecordSource.NFC_SETUP -> if (model == CardModel.KEYCARD4) "本机写入" else "本机初始化"
    CardIdentityRecordSource.FIRST_USE_CONFIRMED -> "首次核对保存"
}
