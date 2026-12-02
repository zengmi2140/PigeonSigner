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
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val noticeItems = listOf(
    "使用带 NFC 的专用离线手机" to "私钥始终保存在硬件卡片内，仅通过二维码与观察钱包交换公开数据。",
    "离线设置不代表设备绝对可信" to "应用仅检查飞行模式、Wi-Fi 与蓝牙开关，无法确认硬件或系统未被篡改。",
    "签名前逐项核对交易细节" to "每次签名前请核对每笔付款的完整收款地址、金额和手续费。",
    "开源工具，使用风险自担" to "开发者与贡献者不提供托管、找回或赔付，也不承担资金损失责任。",
)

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
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SurfaceWhite).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Title(if (details) "使用风险与责任说明" else "用前须知", center = true)
            if (details) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(detailScroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Sub(SAFETY_INTRO)
                    safetyTopics.forEach { topic ->
                        Column(
                            Modifier.fillMaxWidth().clip(AppShape.Control).background(IconWellBg)
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(topic.title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DeepInk)
                            topic.paragraphs.forEach { paragraph ->
                                Text(paragraph, fontSize = 12.sp, lineHeight = 19.sp, color = TextSecondary)
                            }
                        }
                    }
                }
                Primary("返回用前须知") { details = false }
            } else {
                Box(Modifier.weight(1f, fill = false)) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().clip(AppShape.Inset).background(IconWellBg)
                                .padding(horizontal = 13.dp),
                        ) {
                            noticeItems.forEachIndexed { index, (title, body) ->
                                if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Box(
                                        Modifier.size(20.dp).clip(AppShape.Pill).background(Soft),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            "${index + 1}",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xff334155),
                                        )
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                                        Text(body, fontSize = 12.sp, lineHeight = 18.sp, color = TextSecondary)
                                    }
                                }
                            }
                        }
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = { details = true }) {
                                Text(
                                    "查看完整使用风险与责任说明",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xff334155),
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (!readToEnd) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(24.dp)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, SurfaceWhite))),
                        )
                    }
                }
                if (saveFailed) Text("未能保存确认记录，请重试。", color = DangerFg, style = AppText.Secondary)
                if (!readToEnd) Tiny("向下滑动阅读完整须知后即可开始。", center = true)
                Primary(
                    text = if (saving) "正在保存…" else "开始使用",
                    enabled = readToEnd && !saving,
                    onClick = onAcknowledge,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = onExit, enabled = !saving) { Text("退出", color = TextSecondary) }
                }
            }
        }
    }
}
