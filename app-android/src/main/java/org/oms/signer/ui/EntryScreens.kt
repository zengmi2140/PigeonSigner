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
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardEntryMessage
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.cardSessionLabel

@Composable internal fun EnrollmentCardFamilyPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    openNfcSettings: () -> Unit,
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    fun select(family: CardFamily) {
        if (nfc == NfcAvailability.ENABLED) session.selectEnrollmentCardFamily(family)
        else nfcGuide = nfc
    }
    Page(spacing = 12.dp) {
        CardFamilyChoice(
            "Satochip",
            "0.12 / 0.16",
            "协议 0.12 对应 Applet 0.5 · 协议 0.16 对应 Applet 0.1",
            enabled = !state.busy,
            brandResource = R.drawable.brand_satochip,
            onClick = { select(CardFamily.SATOCHIP) },
        )
        CardFamilyChoice(
            "Keycard",
            "4.0",
            "Keycard 4.0 · Status 团队开源智能卡，支持 12 位 PUK 解锁",
            enabled = !state.busy,
            brandResource = R.drawable.brand_keycard,
            onClick = { select(CardFamily.KEYCARD) },
        )
        Sub("贴卡后会自动识别具体版本，只读取公开账户信息。", center = true)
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
        CardModelChoice(CardModel.SATOCHIP_V0_12, "Satochip 0.12", "Applet 0.5", "支持 ECDSA 单签与 P2WSH 多签", R.drawable.brand_satochip),
        CardModelChoice(CardModel.SATOCHIP_V0_16, "Satochip 0.16", "Applet 0.1", "支持 ECDSA、Taproot 单签与 P2WSH 多签", R.drawable.brand_satochip),
        CardModelChoice(CardModel.KEYCARD4, "Keycard 4.0", "Applet 4.0", "支持 Taproot、多签与 12 位 PUK 解锁", R.drawable.brand_keycard),
    ).filter { choice ->
        !state.enrollingWallet || selectedFamily == null || when (selectedFamily) {
            CardFamily.SATOCHIP -> choice.model != CardModel.KEYCARD4
            CardFamily.KEYCARD -> choice.model == CardModel.KEYCARD4
        }
    }
    Page {
        Sub(cardEntryMessage(nfc, null) ?: "无法自动识别卡片。请选择型号，贴卡后仍会再次核对。", center = true)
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
            .clip(AppShape.Inset)
            .background(if (enabled) PaperWhite else Color(0xfff1efeb))
            .border(1.dp, if (enabled) Line else Hair, AppShape.Inset)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$badge，$detail" }
            .heightIn(min = 92.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(AppShape.Control).background(PaperWhite).border(1.dp, Hair, AppShape.Control),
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
                Text(badge, style = AppText.Caption, color = TextSecondary)
            }
            Text(detail, style = AppText.Secondary, color = TextSecondary)
        }
        Icon(IconKind.CHEVRON, if (enabled) Mid else TextSecondary, size = 18.dp)
    }
}

@Composable internal fun CardIdentifyPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    status: NfcReaderStatus,
) {
    val view = state.cardIdentify ?: return
    val identified = view.identified
    Page(centerBody = view.waitingForTap && identified == null, foot = {
        if (identified == null) {
            if (view.waitingForTap) {
                Primary("正在等待贴卡…", enabled = false, onClick = {})
            } else {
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
                message = cardNfcMessage(status),
                title = "贴卡识别",
                instruction = "把卡片贴在手机背面感应区，完成前请勿移开（若无反应，可缓慢上下移动卡片寻找感应区）。这一步不需要输入 PIN。",
                animate = state.foreground && !state.endConfirmation,
            )
        } else if (identified == null) {
            Sub(cardEntryMessage(nfc, null) ?: "把卡片贴在手机背面感应区，自动识别 Satochip 或 Keycard。这一步不需要输入 PIN。")
            view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
        } else {
            Title(cardProtocolLabel(identified) ?: cardSessionLabel(identified))
            HintCard(
                when (view.action) {
                    CardEntryAction.SIGN -> "只读识别完成，没有发送 PIN。继续进入签名流程。"
                    CardEntryAction.INIT -> "只读识别完成，没有发送 PIN。继续进入初始化流程，为这张卡设置身份、PIN 与钱包。"
                    CardEntryAction.RESET -> "只读识别完成，没有发送 PIN。继续进入恢复出厂，会先只读核对再执行重置。"
                },
                kind = HintKind.INFO,
            )
        }
    }
}

@Composable internal fun CardActionsPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    wordList: List<String>,
    startSession: ((SessionAction) -> Unit)?,
    startWorkbenchSession: ((SessionAction, AppNetwork, String?) -> Unit)?,
    openNfcSettings: () -> Unit = {},
) {
    var nfcGuide by remember { mutableStateOf<NfcAvailability?>(null) }
    Page(foot = {
        if (state.cardInitFinished) {
            HintCard("初始化已完成，本次使用的助记词和 PIN 已安全清理。返回首页点击「添加钱包」即可贴卡建档。", kind = HintKind.INFO)
        }
    }) {
        cardEntryMessage(nfc, null)?.let { Sub(it) }
        ModeCard(
            "我的卡片",
            "查看、修改名称或移除本机保存的 Satochip / Keycard 记录",
            enabled = !state.busy,
            appIcon = IconKind.CARD,
        ) {
            if (startSession == null) session.showKeycardRegistry() else startSession(SessionAction.KEYCARD_REGISTRY)
        }
        ModeCard(
            "初始化新卡",
            "贴卡自动识别 Satochip 或 Keycard，设置身份、PIN 并创建或导入钱包",
            enabled = !state.busy,
            appIcon = IconKind.SEED,
        ) {
            if (nfc != NfcAvailability.ENABLED) {
                nfcGuide = nfc
            } else if (startWorkbenchSession != null) {
                startWorkbenchSession(SessionAction.CARD_INIT, state.homeNetwork, null)
            } else if (startSession == null) {
                session.beginAutoCardInit(wordList)
            } else {
                startSession(SessionAction.CARD_INIT)
            }
        }
        ModeCard(
            "修改 PIN / PUK 解锁",
            "贴卡自动识别 Satochip 或 Keycard，修改卡片 PIN 或用 PUK 解锁被锁定的 Keycard",
            enabled = !state.busy,
            appIcon = IconKind.KEY,
        ) {
            if (nfc != NfcAvailability.ENABLED) {
                nfcGuide = nfc
            } else if (startSession == null) {
                session.beginCardPinManage()
            } else {
                startSession(SessionAction.CARD_PIN_MANAGE)
            }
        }
        ModeCard(
            "重置卡片",
            "贴卡自动识别卡片型号，清空卡内钱包与 PIN，恢复出厂设置（需已备好助记词）",
            enabled = !state.busy,
            appIcon = IconKind.RESET,
        ) {
            if (nfc != NfcAvailability.ENABLED) {
                nfcGuide = nfc
            } else if (startSession == null) {
                session.beginAutoCardReset()
            } else {
                startSession(SessionAction.CARD_RESET)
            }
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
            address -> "对准比特币地址二维码。"
            policy -> "扫描 BSMS、UR 配置码或带校验和的多签配置。"
            else -> "对准观察钱包的交易二维码，支持 UR 和 BBQr。"
        }
        val secondaryHints = buildList {
            if (!address && !policy) {
                add("更换交易时，请先重新开始扫描。")
                add("部分格式无法检测所有混帧，请确保仅扫描同一笔交易。")
            }
        }
        ScannerViewport(
            permissionGranted = permission.granted,
            permissionBlocked = permission.blocked,
            visible = visible,
            foreground = state.foreground,
            scanError = state.scanError,
            scanPercent = state.scanPercent,
            prompt = prompt,
            secondaryHints = secondaryHints,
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
