package org.oms.signer.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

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
                Box(
                    Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                        .background(if (index < clamped) DeepInk else Line),
                )
                Text(
                    "${index + 1} $name",
                    Modifier.fillMaxWidth(),
                    style = AppText.Secondary.copy(
                        fontWeight = if (index == clamped - 1) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                    color = if (index <= clamped - 1) TextPrimary else TextTertiary,
                )
            }
        }
    }
}

@Composable internal fun CardWorkflowProgress(active: Int) {
    StepProgressBar(listOf("设置卡片", "写入密钥", "写入卡片"), active, "初始化进度")
}

@Composable internal fun CardTapStepProgress(active: Int) {
    StepProgressBar(listOf("识别卡片", "选择账户", "输入 PIN"), active, "贴卡步骤")
}

@Composable internal fun KeycardSetupStepHint(active: Int) {
    StepProgressBar(listOf("写入身份", "设置 PIN／PUK", "写入密钥"), active, "新卡设置路线")
}

@Composable internal fun FingerprintBadgeCard(
    fingerprint: String,
    sourceLabel: String? = null,
    caption: String = "钱包指纹（8 位核验码）",
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(DeepInk)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(caption, color = Color(0xffb7c2d2), style = AppText.Caption)
            if (sourceLabel != null) {
                Text(sourceLabel, color = Color(0xffb7c2d2), style = AppText.Caption)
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
            color = PaperWhite,
        )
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
        Modifier.fillMaxWidth().height(190.dp).semantics(mergeDescendants = true) {
            contentDescription = description
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 84.dp, height = 144.dp)
                .border(
                    width = if (listening) 2.5.dp else 1.5.dp,
                    color = if (listening) AirmailBlue.copy(alpha = pulseAlpha) else Line,
                    shape = RoundedCornerShape(14.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (listening) "NFC 感应区" else "NFC",
                color = if (listening) AirmailBlue else TextTertiary,
                style = AppText.Caption,
            )
        }
        Box(
            Modifier.size(width = 88.dp, height = 56.dp)
                .graphicsLayer {
                    translationX = movement.value * density
                    rotationZ = -12f
                    alpha = if (passiveReady) 0.58f else 1f
                }
                .clip(RoundedCornerShape(8.dp))
                .background(if (passiveReady) DeepInk.copy(alpha = 0.72f) else DeepInk)
                .border(1.dp, if (listening) AirmailBlue else Line, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(IconKind.CARD, color = PaperWhite, size = 24.dp)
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
