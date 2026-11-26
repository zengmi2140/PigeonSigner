package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun StartupRiskNotice(saving: Boolean, saveFailed: Boolean, onExit: () -> Unit, onAcknowledge: () -> Unit) {
    var details by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val detailScroll = rememberScrollState()
    var readToEnd by remember { mutableStateOf(false) }
    // Int.MAX_VALUE is the unmeasured ScrollState sentinel, not a readable body.
    LaunchedEffect(scroll) {
        snapshotFlow {
            scroll.viewportSize > 0 && scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue
        }.collect { if (it) readToEnd = true }
    }
    BackHandler { if (details) details = false }
    Box(
        Modifier.fillMaxSize().background(Color(0x99000000)).clickable(
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            indication = null, onClick = {}
        ).safeDrawingPadding().padding(horizontal = 24.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(PaperWhite).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                if (details) "使用风险与责任说明" else "用前须知",
                Modifier.fillMaxWidth(), fontSize = 24.sp, lineHeight = 32.sp,
                fontWeight = FontWeight.SemiBold, color = Ink, textAlign = TextAlign.Center
            )
            if (details) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(detailScroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) { SafetyDetails() }
                Primary("返回用前须知") { details = false }
            } else {
                Box(Modifier.weight(1f, fill = false)) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Sub("Pigeon Signer 是一台纯硬件卡比特币离线签名器：私钥留在卡片里，交易用二维码安全往返。")
                        NoticeItemCard(
                            icon = IconKind.AIRPLANE,
                            title = "使用带 NFC 的专用离线手机",
                            body = "请在来源可信、支持 NFC 的专用离线手机上配合 Satochip / Keycard 硬件卡使用。与电脑或观察钱包之间，仅通过二维码传递数据。",
                        )
                        NoticeItemCard(
                            icon = IconKind.WARNING,
                            title = "离线设置不代表设备绝对可信",
                            body = "本应用只能检查飞行模式、Wi-Fi 和蓝牙开关，不能证明无线硬件已物理关闭，也无法确认系统或应用本身未遭篡改。若设备被攻破，交易信息可能显示错误。",
                        )
                        NoticeItemCard(
                            icon = IconKind.KEY,
                            title = "保管好备份，签名前核对细节",
                            body = "助记词仅在开卡或恢复写卡时短暂经手，日常签名私钥不离开硬件卡。公开钱包信息可加密保存在本机，也可在添加钱包时选择「仅本次临时使用」。请妥善保管纸质助记词备份，签名前核对每笔付款的完整地址、金额和手续费。",
                        )
                        NoticeItemCard(
                            icon = IconKind.CARD,
                            title = "自担使用风险与责任",
                            body = "使用本软件的风险请自行承担。对于因使用本软件造成的资金损失或其他损害，开发者与贡献者不承担责任。若无法接受，请勿使用。",
                        )
                        TextButton(onClick = { details = true }) { Text("查看完整使用风险与责任说明 →", color = Ink) }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (!readToEnd) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(24.dp)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, PaperWhite))),
                        )
                    }
                }
                if (saveFailed) Text("未能保存确认记录，请重试。", color = DangerFg, style = AppText.Secondary)
                Primary(
                    text = when {
                        saving -> "正在保存…"
                        readToEnd -> "我已了解，继续使用"
                        else -> "请继续向下滑动阅读 ↓"
                    },
                    enabled = readToEnd && !saving,
                    onClick = onAcknowledge,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = onExit, enabled = !saving) { Text("退出", color = Mid) }
                }
            }
        }
    }
}

@Composable private fun NoticeItemCard(icon: IconKind, title: String, body: String) {
    SubtleCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, color = DeepInk, size = 20.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = AppText.BodyStrong, color = DeepInk)
                Tiny(body)
            }
        }
    }
}
