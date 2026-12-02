package org.oms.signer.ui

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
import org.oms.signer.card.NfcReaderStatus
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
        CardFamilyContext.WALLET -> "贴卡时会自动识别具体固件版本，仅读取公开账户信息"
        CardFamilyContext.INIT -> "若同一张 Java Card 同时安装多个应用，请先选择本次要初始化的类型。"
        CardFamilyContext.RESET -> "若同一张 Java Card 同时安装多个应用，请先选择本次要重置的类型。"
    }
    Page(spacing = 12.dp) {
        CardFamilyChoice(
            "Satochip",
            "0.12 / 0.16",
            "开源比特币智能卡，支持 0.12 与 0.16 固件",
            enabled = !state.busy,
            brandResource = R.drawable.brand_satochip,
            onClick = { select(CardFamily.SATOCHIP) },
        )
        CardFamilyChoice(
            "Keycard",
            "4.0",
            "Status 团队开源智能卡，支持 Keycard 4.0 与 12 位 PUK 解锁",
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
        CardModelChoice(CardModel.SATOCHIP_V0_12, "Satochip 0.12", "", "正式版固件，支持隔离见证与多签，不支持 Taproot", R.drawable.brand_satochip),
        CardModelChoice(CardModel.SATOCHIP_V0_16, "Satochip 0.16", "", "最新预发布版本，支持 Taproot", R.drawable.brand_satochip),
        CardModelChoice(CardModel.KEYCARD4, "Keycard 4.0", "", "支持 Taproot、多签与 12 位 PUK 解锁", R.drawable.brand_keycard),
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
            "未能自动识别卡片，贴卡时仍会自动核验匹配",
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
    Row(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Large)
            .background(if (enabled) SurfaceWhite else NeutralBg)
            .border(1.dp, Hair, AppShape.Large)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = listOf(title, badge, detail).filter { it.isNotEmpty() }.joinToString("，") }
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
    @Suppress("UNUSED_PARAMETER") status: NfcReaderStatus,
) {
    val view = state.cardIdentify ?: return
    val identified = view.identified
    Page(centerBody = view.waitingForTap && identified == null, foot = {
        if (identified == null) {
            if (!view.waitingForTap) {
                Primary(
                    if (view.notice == null) "贴卡识别" else "重新贴卡",
                    enabled = !state.busy && nfc == NfcAvailability.ENABLED,
                ) { session.waitForCardIdentify() }
            }
            if (view.notice != null) {
                Quiet("手动选择卡型 / 版本", enabled = !state.busy) { session.showCardVersionFallback() }
            }
            Quiet("取消", enabled = !state.busy) { session.cancelCardIdentify() }
        } else {
            Primary("继续", enabled = !state.busy, onClick = { session.continueCardIdentify() })
            Quiet("取消", enabled = !state.busy) { session.cancelCardIdentify() }
        }
    }) {
        if (identified == null && view.waitingForTap) {
            TapWaiting(
                message = "",
                title = "贴卡识别",
                instruction = "贴在手机背面感应区，完成前请勿移开。本步无需输入 PIN。",
                animate = state.foreground && !state.endConfirmation,
            )
        } else if (identified == null) {
            Sub(cardEntryMessage(nfc, null) ?: "把卡片贴在手机背面感应区，自动识别 Satochip 或 Keycard。这一步不需要输入 PIN。", center = true)
            view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
        } else {
            Title("识别完成", center = true)
            CardIdentityStatusCard(
                name = cardProtocolLabel(identified) ?: cardSessionLabel(identified),
                subtitle = "只读识别 · 未输入 PIN",
                rows = listOf(
                    Triple(
                        "识别结果",
                        when (view.action) {
                            CardEntryAction.SIGN -> "继续读取钱包账户"
                            CardEntryAction.INIT -> "准备初始化身份、PIN 与钱包"
                            CardEntryAction.RESET -> "只读核对后执行清除"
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
    @Suppress("UNUSED_PARAMETER") wordList: List<String>,
    @Suppress("UNUSED_PARAMETER") startSession: ((SessionAction) -> Unit)?,
    @Suppress("UNUSED_PARAMETER") startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)?,
    openNfcSettings: () -> Unit = {},
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    Page(spacing = 12.dp, foot = {
        if (state.cardInitFinished) {
            HintCard("初始化已完成，本次用到的助记词和 PIN 已从内存清除。返回首页点击「添加钱包」即可保存使用。", kind = HintKind.INFO)
        }
    }) {
        SubtleCard(spacing = 0.dp) {
            CardToolRow(
                title = "我的卡片",
                subtitle = "查看、改名、修改 PIN / PUK 解锁或移除卡片",
                icon = IconKind.CARD,
                enabled = !state.busy,
                onClick = session::showKeycardRegistry,
            )
            Hairline(46.dp)
            CardToolRow(
                title = "初始化新卡",
                subtitle = "贴卡识别，设置身份、PIN 并写入钱包",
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
            CardToolRow(
                title = "重置卡片",
                subtitle = "清空卡内钱包与 PIN，恢复未设置状态",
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

@Composable private fun CardToolRow(
    title: String,
    subtitle: String,
    icon: IconKind,
    enabled: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 66.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$subtitle" }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small).background(if (danger) DangerBg else IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (danger) DangerFg else if (enabled) DeepInk else TextSecondary, size = 18.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = AppText.BodyStrong, color = if (danger) DangerFg else if (enabled) DeepInk else TextSecondary)
            Text(subtitle, style = AppText.Secondary, color = TextSecondary)
        }
        Icon(IconKind.CHEVRON, TextSecondary, size = 16.dp)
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
    Page(spacing = 6.dp, centerBody = !permission.granted || state.scanError != null, foot = {
        if (!permission.granted) {
            Primary(
                if (permission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (permission.blocked) openSettings else requestCamera,
            )
        } else if (state.scanError != null) {
            Primary("重新扫描", onClick = session::restartScanner)
        } else if (shouldShowScannerRestart(state.scanPercent, state.scanError)) {
            Ghost("重新扫描", onClick = session::restartScanner)
        }
    }) {
        val prompt = when {
            address -> "对准比特币地址二维码"
            policy -> "支持 BSMS / UR 多签配置"
            else -> "支持 UR / BBQr 交易码"
        }
        ScannerViewport(
            permissionGranted = permission.granted,
            permissionBlocked = permission.blocked,
            visible = visible,
            foreground = state.foreground,
            scanError = state.scanError,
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
