package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
    Page {
        ModeCard(
            "Satochip",
            "协议 0.12 对应 Applet 0.5\n协议 0.16 对应 Applet 0.1",
            enabled = !state.busy,
            brandResource = R.drawable.brand_satochip,
            onClick = { select(CardFamily.SATOCHIP) },
        )
        ModeCard(
            "Keycard",
            "Applet 4.0",
            enabled = !state.busy,
            brandResource = R.drawable.brand_keycard,
            onClick = { select(CardFamily.KEYCARD) },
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
    Page {
        Sub(cardEntryMessage(nfc, null) ?: "自动识别没有成功。请手动选择卡片型号，贴卡时仍会按对应协议严格复检。")
        ModeCard(
            "Satochip 0.12",
            "Applet 0.5 · 三种 ECDSA 单签与 P2WSH 多签",
            accented = true,
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = R.drawable.brand_satochip,
            onClick = { session.chooseCardVersion(CardModel.SATOCHIP_V0_12, wordList) },
        )
        ModeCard(
            "Satochip 0.16",
            "Applet 0.1 · ECDSA、Taproot 单签与 P2WSH 多签",
            accented = true,
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = R.drawable.brand_satochip,
            onClick = { session.chooseCardVersion(CardModel.SATOCHIP_V0_16, wordList) },
        )
        ModeCard(
            "Keycard 4.0",
            "Status 生态开源智能卡 · 双向加密通道与 PUK 保护",
            enabled = !state.busy && nfc == NfcAvailability.ENABLED,
            brandResource = R.drawable.brand_keycard,
            onClick = { session.chooseCardVersion(CardModel.KEYCARD4, wordList) },
        )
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
                instruction = "把卡片贴在手机背面感应区，震动或跳转前不要移开（若无反应，可缓慢上下移动卡片寻找感应区）。这一步不需要输入 PIN。",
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

@Composable internal fun ImportPage(state: HostState, session: SessionController, wordList: List<String>) {
    Page {
        Sub("请在私密、无人旁观的环境中操作。")
        ModeCard(
            "扫描种子二维码",
            "支持 SeedQR、CompactSeedQR 或助记词文本",
            enabled = !state.busy,
            appIcon = IconKind.SCAN,
            onClick = session::showSeedScanner,
        )
        ModeCard("输入助记词", "使用应用内安全键盘逐词输入", enabled = !state.busy, appIcon = IconKind.LIST) {
            session.startWords(12, wordList)
        }
        HintCard(
            "助记词仅在本次使用时载入内存。切出应用或离开后，将自动清空本次导入的所有数据。",
            kind = HintKind.INFO,
        )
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
    val seed = state.page == HostPage.SEED_SCAN
    val address = state.page == HostPage.ADDRESS_SCAN
    val policy = state.page == HostPage.POLICY_SCAN
    Page(spacing = 6.dp, foot = {
        if (!permission.granted) {
            Primary(
                if (permission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (permission.blocked) openSettings else requestCamera,
            )
        }
        if (state.scanPercent > 0 || state.scanError != null) {
            Ghost("重新扫描", onClick = session::restartScanner)
        }
    }) {
        val prompt = when {
            seed -> "将二维码放入取景框内。"
            address -> "将桌面钱包的地址放入取景框内。"
            policy -> "请扫描描述文件、BSMS 或 UR 动态配置码。"
            else -> "将电脑上的二维码放入取景框内。"
        }
        val secondaryHints = buildList {
            if (seed) add("请只展示一个种子二维码。")
            if (!seed && !address) {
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
            showProgress = !seed && !address,
        ) {
            QrScanPreview(
                Modifier.fillMaxWidth().height(minOf(260.dp, LocalViewport.current - 240.dp).coerceAtLeast(180.dp))
                    .clip(RoundedCornerShape(8.dp)),
                if (seed) CameraScanMode.SEED else if (policy) CameraScanMode.POLICY else if (address) CameraScanMode.ADDRESS else CameraScanMode.PSBT,
                state.scanRevision,
                session::acceptScannedSeed,
                session::publicScanResult,
                session::scanFailed,
                session::scanCameraRunning,
                session::trackCameraDrain,
                session::registerSecretCleanup,
                expectedNetwork = if (seed) null else (state.wallet?.network ?: state.homeNetwork),
            )
        }
    }
}
