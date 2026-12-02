package org.oms.signer.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.oms.signer.R
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.cardSessionLabel

@Composable internal fun StepProgressBar(steps: List<String>, active: Int, descriptionPrefix: String) {
    val clamped = active.coerceIn(1, steps.size)
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = "$descriptionPrefix：第 $clamped 步，共 ${steps.size} 步：${steps.joinToString("、")}。"
        },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        steps.forEachIndexed { index, name ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val color = when {
                    index == clamped - 1 -> BrandBlue
                    index < clamped - 1 -> SuccessFg
                    else -> TextTertiary
                }
                Box(
                    Modifier.fillMaxWidth().height(4.dp).clip(AppShape.Pill)
                        .background(if (index < clamped) color else Soft),
                )
                Text(
                    "${index + 1} $name",
                    Modifier.fillMaxWidth(),
                    style = AppText.Caption.copy(
                        fontWeight = if (index == clamped - 1) FontWeight.Bold else FontWeight.Medium,
                    ),
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                    color = color,
                )
            }
        }
    }
}

@Composable internal fun CardWorkflowProgress(active: Int) {
    StepProgressBar(listOf("识别卡片", "准备密钥", "写入卡片"), active, "初始化进度")
}

@Composable internal fun CardTapStepProgress(active: Int) {
    StepProgressBar(listOf("识别卡片", "选择账户", "输入 PIN"), active, "贴卡步骤")
}

@Composable internal fun KeycardSetupStepHint(active: Int) {
    StepProgressBar(listOf("身份", "PIN / PUK", "钱包"), active, "新卡设置路线")
}

@Composable internal fun FingerprintBadgeCard(
    fingerprint: String,
    sourceLabel: String? = null,
    caption: String = "钱包指纹（8 位核验码）",
    light: Boolean = false,
) {
    val bg = if (light) PaperWhite else DeepInk
    val fg = if (light) DeepInk else PaperWhite
    val capColor = if (light) TextSecondary else Color(0xffb7c2d2)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Inset)
            .background(bg)
            .then(if (light) Modifier.border(1.dp, Hair, AppShape.Inset) else Modifier)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(caption, color = capColor, style = AppText.Caption)
            if (sourceLabel != null) {
                Text(sourceLabel, color = capColor, style = AppText.Caption)
            }
        }
        Text(
            fingerprint.uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .semantics { contentDescription = fingerprint },
            style = AppText.Display.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                letterSpacing = 2.sp,
            ),
            textAlign = TextAlign.Center,
            color = fg,
        )
    }
}

internal data class CardFinish(val top: Color, val bottom: Color, val light: Boolean = false) {
    val foreground = if (light) DeepInk else PaperWhite
    val secondary = if (light) TextSecondary else Color(0xffe2e8f0)
    val edge = if (light) DeepInk.copy(alpha = 0.095f) else Color.White.copy(alpha = 0.11f)
    val rim = Color.White.copy(alpha = if (light) 1f else 0.20f)
}

internal val WalletCardFinishes = listOf(
    CardFinish(Color(0xff1a293d), Color(0xff0c1420)),
    CardFinish(Color(0xff433f3a), Color(0xff24221f)),
    CardFinish(Color(0xfffbfcfe), Color(0xffe7ebf2), light = true),
    CardFinish(Color(0xff1c322f), Color(0xff0e1b19)),
    CardFinish(Color(0xff322c3b), Color(0xff1a1721)),
    CardFinish(Color(0xffeef2f6), Color(0xffd5dce6), light = true),
)

private val HardwareCardFinishes = listOf(
    CardFinish(Color(0xff24262b), Color(0xff0d0f12)),
    CardFinish(Color(0xff353d4a), Color(0xff1c222c)),
    CardFinish(Color(0xfff5f6f8), Color(0xffdce1ea), light = true),
)

internal fun Modifier.cardFinish(finish: CardFinish, shape: RoundedCornerShape = AppShape.Large): Modifier =
    clip(shape)
        .drawWithCache {
            val base = Brush.linearGradient(listOf(finish.top, finish.bottom), end = Offset(size.width, size.height))
            val glow = Brush.radialGradient(
                listOf(Color.White.copy(alpha = if (finish.light) 0.58f else 0.13f), Color.Transparent),
                center = Offset(size.width * 0.16f, 0f),
                radius = (size.width * 0.72f).coerceAtLeast(1f),
            )
            val rimInset = 1.dp.toPx()
            val rimStart = 12.dp.toPx()
            onDrawBehind {
                drawRect(base)
                drawRect(glow)
                if (size.width > 2 * rimStart) {
                    drawLine(finish.rim, Offset(rimStart, rimInset), Offset(size.width - rimStart, rimInset), rimInset)
                }
            }
        }
        .border(1.dp, finish.edge, shape)

@Composable internal fun CardFace(
    finish: CardFinish,
    model: CardModel,
    modifier: Modifier = Modifier,
    overlapsCardBehind: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val shadow = if (overlapsCardBehind) {
        Modifier.dropShadow(
            AppShape.Large,
            Shadow(radius = 8.dp, color = DeepInk.copy(alpha = 0.13f), offset = DpOffset(0.dp, (-3).dp)),
        )
    } else Modifier
    Box(modifier.then(shadow).cardFinish(finish)) {
        Image(
            painterResource(cardBrand(model)),
            contentDescription = null,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 18.dp).size(86.dp).clip(AppShape.Inset),
            alpha = if (finish.light) 0.055f else 0.065f,
        )
        content()
    }
}

private fun cardBrand(model: CardModel): Int =
    if (model == CardModel.KEYCARD4) R.drawable.brand_keycard else R.drawable.brand_satochip

@Composable internal fun CardFaceHeading(title: String, subtitle: String, model: CardModel, finish: CardFinish) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(
            painterResource(cardBrand(model)),
            contentDescription = null,
            modifier = Modifier.size(32.dp).clip(AppShape.Small).background(PaperWhite)
                .border(1.dp, Hair, AppShape.Small).padding(4.dp),
        )
        Column {
            Text(title, style = AppText.H2, color = finish.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = AppText.Caption, color = finish.secondary)
        }
    }
}

@Composable internal fun HardwareCardFace(
    record: CardIdentityRecord,
    modifier: Modifier = Modifier,
    subtitle: String = cardSessionLabel(record.model),
    sourceBadge: String? = record.sourceListLabel(),
    overlapsCardBehind: Boolean = false,
) {
    val finish = HardwareCardFinishes[record.colorSlot]
    CardFace(finish, record.model, modifier.fillMaxWidth(), overlapsCardBehind = overlapsCardBehind) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 188.dp).padding(horizontal = 15.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.weight(1f)) {
                    CardFaceHeading(record.displayName, subtitle, record.model, finish)
                }
                if (!sourceBadge.isNullOrBlank()) {
                    Text(
                        sourceBadge,
                        Modifier
                            .clip(AppShape.Pill)
                            .background(if (finish.light) Color.White.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.10f))
                            .border(1.dp, finish.edge, AppShape.Pill)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        color = finish.foreground,
                        style = AppText.Caption,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                EmvChip(29.dp)
                Icon(IconKind.CONTACTLESS, finish.secondary, size = 21.dp)
            }
        }
    }
}

@Composable private fun EmvChip(width: Dp) {
    Canvas(Modifier.size(width = width, height = width * 0.72f)) {
        val corner = CornerRadius(size.height * 0.18f)
        val stroke = size.height * 0.035f
        drawRoundRect(Brush.linearGradient(listOf(Color(0xfff3ead8), Color(0xffcbb78e), Color(0xff988259))),
            cornerRadius = corner)
        val contact = Color(0xff665737).copy(alpha = 0.52f)
        for (y in listOf(size.height / 3, size.height * 2 / 3)) {
            drawLine(contact, Offset(stroke, y), Offset(size.width - stroke, y), stroke)
        }
        val x = size.width * 0.33f
        drawRoundRect(contact, Offset(x, size.height * 0.13f), Size(size.width - 2 * x, size.height * 0.74f),
            cornerRadius = CornerRadius(stroke * 3), style = Stroke(stroke))
        for (line in 1..7) {
            val y = size.height * line / 8
            drawLine(Color.White.copy(alpha = 0.10f), Offset(corner.x, y), Offset(size.width - corner.x, y), stroke / 2)
        }
    }
}

internal enum class CardTapPlacement { APPROACH, ATTACHED, AWAY, READY }

/** The diagram is visual guidance only; NFC callbacks remain the source of actual card state. */
@Composable internal fun CardTapScene(
    placement: CardTapPlacement = CardTapPlacement.APPROACH,
    animate: Boolean = true,
) {
    val target = when (placement) {
        CardTapPlacement.APPROACH, CardTapPlacement.ATTACHED -> 0f
        CardTapPlacement.READY -> 38f
        CardTapPlacement.AWAY -> 62f
    }
    val movement = remember { Animatable(if (placement == CardTapPlacement.APPROACH) 38f else target) }
    val reducedMotion = LocalReducedMotion.current || !animate
    val listening = animate && placement in setOf(CardTapPlacement.APPROACH, CardTapPlacement.ATTACHED)
    val pulseAlpha = if (listening && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "nfcPulse")
        val alpha by transition.animateFloat(
            initialValue = 0.25f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(
                animation = tween(1100, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "nfcPulseAlpha",
        )
        alpha
    } else if (listening) {
        0.7f
    } else {
        0.18f
    }
    LaunchedEffect(placement, reducedMotion) {
        if (reducedMotion) {
            movement.snapTo(target)
        } else if (placement == CardTapPlacement.APPROACH) {
            movement.animateTo(0f, tween(700, easing = FastOutSlowInEasing))
            while (true) {
                delay(1700)
                movement.animateTo(4f, tween(340, easing = FastOutSlowInEasing))
                movement.animateTo(0f, tween(440, easing = FastOutSlowInEasing))
            }
        } else {
            movement.animateTo(target, tween(420, easing = FastOutSlowInEasing))
        }
    }
    val description = when (placement) {
        CardTapPlacement.APPROACH -> "贴卡示意：正在监听 NFC，请将卡片靠近手机背面"
        CardTapPlacement.ATTACHED -> "贴卡示意：保持卡片贴合"
        CardTapPlacement.AWAY -> "贴卡示意：请移开卡片"
        CardTapPlacement.READY -> "贴卡示意：准备就绪，点击下方按钮开始贴卡"
    }
    val passiveReady = placement == CardTapPlacement.READY && !animate
    Box(
        Modifier.fillMaxWidth().height(152.dp).semantics(mergeDescendants = true) {
            contentDescription = description
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 82.dp, height = 136.dp)
                .background(PaperWhite, AppShape.Inset)
                .border(
                    width = if (listening) 2.5.dp else 1.5.dp,
                    color = if (listening) AirmailBlue.copy(alpha = pulseAlpha) else Line,
                    shape = AppShape.Inset,
                ),
        )
        Box(
            Modifier.size(width = 88.dp, height = 56.dp)
                .graphicsLayer {
                    translationX = movement.value * density
                    rotationZ = -12f
                    alpha = if (passiveReady) 0.58f else 1f
                }
                .cardFinish(HardwareCardFinishes.first(), AppShape.Small)
                .padding(7.dp),
        ) {
            EmvChip(15.dp)
            Box(Modifier.align(Alignment.BottomEnd)) {
                Icon(IconKind.CONTACTLESS, PaperWhite, size = 14.dp)
            }
        }
    }
}

@Composable internal fun CardActionTitle(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    Text(
        text,
        modifier = if (center) modifier.fillMaxWidth() else modifier,
        style = AppText.H1,
        color = DeepInk,
        textAlign = if (center) TextAlign.Center else null,
    )
}

@Composable internal fun CardInstruction(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    Text(
        text,
        modifier = if (center) modifier.fillMaxWidth() else modifier,
        style = AppText.Body,
        color = TextPrimary,
        textAlign = if (center) TextAlign.Center else null,
    )
}

@Composable internal fun CardNumberedList(items: List<String>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEachIndexed { index, item ->
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                    contentDescription = "第 ${index + 1} 条：$item"
                },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(Soft), contentAlignment = Alignment.Center) {
                    Text((index + 1).toString(), style = AppText.BodyStrong, color = DeepInk)
                }
                CardInstruction(item, Modifier.weight(1f))
            }
        }
    }
}

@Composable internal fun CardResultLine(text: String, kind: IconKind, color: Color = SuccessFg) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(kind, color, size = 22.dp)
        CardInstruction(text)
    }
}
