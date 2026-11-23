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
import org.oms.signer.bindings.CardModel
import org.oms.signer.camera.CameraCheckPreview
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

@Composable internal fun GuidePage(startCameraCheck: () -> Unit) {
    Page(foot = { Primary("开始相机检查", onClick = startCameraCheck) }) {
        Title("准备专用离线手机")
        Sub("本机负责解析交易、显示收款信息并签名。")
        Column {
            KeyValue("专用手机", "未 Root · 已拔 SIM · 有安全更新", mono = false)
            KeyValue("数据交换", "只用二维码", mono = false)
            KeyValue("备份", "与手机分开保管", mono = false)
        }
    }
}

@Composable internal fun CameraCheckPage(
    state: HostState,
    visible: Boolean,
    permission: CameraPermission,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    completeGuide: () -> Unit,
) {
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Page(foot = {
        if (!permission.granted) {
            Primary(
                if (permission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (permission.blocked) openSettings else requestCamera,
            )
        } else if (failed) {
            Primary("重新开启相机", onClick = { failed = false })
        } else {
            Primary("画面正常，开始使用", enabled = running && state.connectivity.offline, onClick = completeGuide)
        }
    }) {
        Sub("确认下方能看到清晰的相机画面。")
        if (permission.granted) {
            if (visible && !failed) {
                CameraCheckPreview(
                    Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(22.dp)),
                    onRunning = { running = it },
                    onFailure = { failed = true; running = false },
                )
            }
            Tiny(if (failed) "无法启动相机。请关闭其他使用相机的应用后重试。" else if (running) "相机预览已开启" else "正在开启相机…")
        } else {
            Sub(if (permission.blocked) "相机权限已关闭。请到系统设置中允许本应用使用相机，再返回这里。" else "需要相机权限来读取二维码。相机画面不会保存。")
        }
    }
}

@Composable internal fun CardVersionPage(
    state: HostState,
    session: SessionController,
    nfc: NfcAvailability,
    wordList: List<String>,
) {
    Page {
        Spacer(Modifier.height(12.dp))
        Title("手动选择卡片型号")
        Sub(cardEntryMessage(nfc, null) ?: "自动识别没有成功。手动选择卡型后，贴卡时仍会按对应协议严格复检。")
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
                title = "将卡片贴近手机背面，保持不动",
                instruction = "自动识别 Satochip 或 Keycard 型号与状态；不发送 PIN，也不写卡。",
                animate = state.foreground && !state.endConfirmation,
            )
        } else if (identified == null) {
            Title("识别卡片")
            Sub(cardEntryMessage(nfc, null) ?: "将卡片贴近手机背面，自动识别 Satochip 或 Keycard。不会发送 PIN，也不会写卡。")
            view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
        } else {
            Title("已识别卡片")
            Sub("已识别 ${cardProtocolLabel(identified) ?: cardSessionLabel(identified)}")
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
) {
    var chooseNetwork by remember { mutableStateOf(false) }
    BackHandler(chooseNetwork) { chooseNetwork = false }
    if (chooseNetwork && startWorkbenchSession != null) {
        NetworkChoice("选择初始化钱包网络", { network ->
            chooseNetwork = false
            startWorkbenchSession(SessionAction.CARD_INIT, network, null)
        }, { chooseNetwork = false })
        return
    }
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    Page(foot = {
        if (state.cardInitFinished) {
            HintCard("初始化已完成，本次使用的助记词和 PIN 已安全清理。返回首页点击「添加钱包」即可贴卡建档。", kind = HintKind.INFO)
        }
    }) {
        cardEntryMessage(nfc, null)?.let { Sub(it) }
        ModeCard(
            "已登记卡片",
            "查看、重命名、迁移备份、恢复或删除本机所有 Satochip / Keycard 记录，或核验其他卡",
            enabled = !state.busy,
            appIcon = IconKind.CARD,
        ) {
            if (startSession == null) session.showKeycardRegistry() else startSession(SessionAction.KEYCARD_REGISTRY)
        }
        ModeCard(
            "初始化新卡",
            "贴卡自动识别 Satochip 或 Keycard，设置身份、PIN 码并创建或导入钱包",
            enabled = enabled,
            icon = "✳",
        ) {
            if (startWorkbenchSession != null) chooseNetwork = true
            else if (startSession == null) session.beginAutoCardInit(wordList)
            else startSession(SessionAction.CARD_INIT)
        }
        ModeCard(
            "修改 PIN / PUK 解锁",
            "贴卡自动识别 Satochip 或 Keycard，修改卡片 PIN 或用 PUK 解锁被锁定的 Keycard",
            enabled = enabled,
            icon = "🔑",
        ) {
            if (startSession == null) session.beginCardPinManage() else startSession(SessionAction.CARD_PIN_MANAGE)
        }
        ModeCard(
            "重置卡片",
            "贴卡自动识别卡片型号，清空卡内钱包与 PIN 码，恢复出厂设置（需已备好助记词）",
            enabled = enabled,
            icon = "↺",
        ) {
            if (startSession == null) session.beginAutoCardReset() else startSession(SessionAction.CARD_RESET)
        }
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
            if (state.seedOnDemandSigning) "助记词仅用于核对账户并签署当前交易；签完后立即从内存擦除。"
            else "助记词仅在本次使用时载入内存。切出应用或退出钱包后，将自动清空本次导入的所有数据。",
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
    val identity = state.page == HostPage.KEYCARD_SCAN
    Page(spacing = 6.dp, foot = {
        if (!permission.granted) {
            Primary(
                if (permission.blocked) "打开应用设置" else "允许使用相机",
                onClick = if (permission.blocked) openSettings else requestCamera,
            )
        }
        Primary("重新开始", onClick = session::restartScanner)
    }) {
        PigeonMessenger("信鸽正在收信")
        if (!permission.granted) {
            Sub(if (permission.blocked) "相机权限已关闭，请到应用设置中允许。" else "需要相机权限，画面不会保存。")
        } else if (state.scanError != null) {
            Sub(state.scanError)
        } else if (visible && state.foreground) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrScanPreview(
                    Modifier.fillMaxWidth().height(minOf(260.dp, LocalViewport.current - 240.dp).coerceAtLeast(180.dp))
                        .clip(RoundedCornerShape(8.dp)),
                    if (seed) CameraScanMode.SEED else if (policy) CameraScanMode.POLICY else if (address || identity) CameraScanMode.ADDRESS else CameraScanMode.PSBT,
                    state.scanRevision,
                    session::acceptScannedSeed,
                    session::publicScanResult,
                    session::scanFailed,
                    session::scanCameraRunning,
                    session::trackCameraDrain,
                    session::registerSecretCleanup,
                )
            }
        }
        Tiny(
            when {
                seed -> "将二维码放入取景框内。"
                address -> "将桌面钱包的地址放入取景框内。"
                policy -> "请扫描描述文件、BSMS 或 UR 动态配置码。"
                identity -> "扫描从独立可信渠道取得的卡片身份备份。"
                else -> "将电脑上的二维码放入取景框内。"
            },
            center = true,
        )
        if (seed) Tiny("请只展示一个种子二维码。", center = true)
        if (!seed && !address && !identity) {
            if (state.scanPercent > 0) {
                Spacer(Modifier.height(6.dp))
                Tiny("已接收 ${state.scanPercent}%", center = true)
            }
            Spacer(Modifier.height(6.dp))
            Tiny("更换交易时，请先重新开始扫描。", center = true)
            Tiny("部分格式无法检测所有混帧，请确保仅扫描同一笔交易。", center = true)
        }
    }
}
