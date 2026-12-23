package org.oms.signer.ui

import org.oms.signer.i18n.CardText
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
import org.oms.signer.R
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.cardSessionLabel

@Composable internal fun StepProgressBar(steps: List<String>, active: Int, descriptionPrefix: String) {
    val clamped = active.coerceIn(1, steps.size)
    fun stepColor(index: Int) = when {
        index == clamped - 1 -> BrandBlue
        index < clamped - 1 -> OfflineGreen
        else -> TextTertiary
    }
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = CardText.get(R.string.card_access_steps, descriptionPrefix, clamped, steps.size, steps.joinToString(CardText.get(R.string.common_list_separator)))
        },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            steps.indices.forEach { index ->
                Box(
                    Modifier.weight(1f).height(4.dp).clip(AppShape.Pill)
                        .background(if (index < clamped) stepColor(index) else Soft),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            steps.forEachIndexed { index, name ->
                Text(
                    "${index + 1}. $name",
                    Modifier.weight(1f).alignByBaseline(),
                    style = AppText.Caption.copy(
                        fontWeight = if (index == clamped - 1) FontWeight.Bold else FontWeight.Medium,
                    ),
                    textAlign = TextAlign.Center,
                    color = stepColor(index),
                )
            }
        }
    }
}

@Composable internal fun CardWorkflowProgress(active: Int) {
    StepProgressBar(listOf(CardText.get(R.string.common_identify), CardText.get(R.string.card_access_prepare), CardText.get(R.string.card_access_write)), active, CardText.get(R.string.card_access_setup_progress))
}

@Composable internal fun CardTapStepProgress(active: Int) {
    StepProgressBar(listOf(CardText.get(R.string.common_identify), CardText.get(R.string.card_access_choose_account), CardText.get(R.string.card_access_enter_pin)), active, CardText.get(R.string.card_access_tap_steps))
}

@Composable internal fun KeycardSetupStepHint(active: Int) {
    StepProgressBar(listOf(CardText.get(R.string.card_access_identity), "PIN / PUK", CardText.get(R.string.card_manage_wallet)), active, CardText.get(R.string.card_access_new_steps))
}

@Composable internal fun FingerprintBadgeCard(
    fingerprint: String,
    sourceLabel: String? = null,
    caption: String = CardText.get(R.string.card_access_fingerprint),
    light: Boolean = false,
) {
    val bgBrush = if (light) {
        Brush.linearGradient(listOf(SurfaceWhite, SurfaceWhite))
    } else {
        Brush.linearGradient(listOf(Color(0xff1e3a8a), Color(0xff0f172a)))
    }
    val fg = if (light) DeepInk else SurfaceWhite
    val capColor = if (light) TextSecondary else Color(0xffbfdbfe)
    val headerText = if (light) {
        sourceLabel ?: caption
    } else if (sourceLabel != null) {
        "$caption · $sourceLabel"
    } else {
        caption
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Large)
            .background(bgBrush)
            .then(if (light) Modifier.border(1.dp, Hair, AppShape.Large) else Modifier)
            .padding(horizontal = 20.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(headerText, Modifier.fillMaxWidth(), color = capColor, style = AppText.Caption, textAlign = TextAlign.Center)
        Text(
            fingerprint.uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .semantics { contentDescription = fingerprint },
            style = AppText.Display.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            ),
            textAlign = TextAlign.Center,
            color = fg,
        )
    }
}

internal data class CardFinish(val top: Color, val bottom: Color, val light: Boolean = false) {
    val foreground = if (light) DeepInk else Color(0xfff8fafc)
    val secondary = if (light) Color(0xff334155).copy(alpha = 0.76f) else Color(0xffe2e8f0).copy(alpha = 0.74f)
    val badgeBackground = if (light) DeepInk.copy(alpha = 0.055f) else Color.White.copy(alpha = 0.10f)
    val badgeBorder = if (light) DeepInk.copy(alpha = 0.07f) else Color.White.copy(alpha = 0.10f)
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
    detailShadow: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val shadow = if (overlapsCardBehind) {
        Modifier.dropShadow(
            AppShape.Large,
            Shadow(radius = 8.dp, color = DeepInk.copy(alpha = 0.13f), offset = DpOffset(0.dp, (-3).dp)),
        )
    } else if (detailShadow) {
        Modifier.dropShadow(
            AppShape.Large,
            Shadow(radius = 18.dp, color = DeepInk.copy(alpha = if (finish.light) 0.10f else 0.18f), offset = DpOffset(0.dp, 8.dp)),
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
        Box(
            Modifier.size(32.dp)
                .dropShadow(
                    AppShape.Small,
                    Shadow(
                        radius = if (finish.light) 2.dp else 5.dp,
                        color = DeepInk.copy(alpha = if (finish.light) 0.04f else 0.18f),
                        offset = DpOffset(0.dp, if (finish.light) 1.dp else 2.dp),
                    ),
                )
                .clip(AppShape.Small)
                .background(if (finish.light) Color.White else Color.White.copy(alpha = 0.95f))
                .border(1.dp, if (finish.light) Hair else Color.White.copy(alpha = 0.24f), AppShape.Small),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(cardBrand(model)),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().padding(4.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.15).sp, color = finish.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle, fontSize = 12.sp, lineHeight = 15.sp, color = finish.secondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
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
    val largeFont = isLargeFontScale()
    CardFace(finish, record.model, modifier.fillMaxWidth(), overlapsCardBehind = overlapsCardBehind) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 18.dp),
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
                            .widthIn(max = if (largeFont) 116.dp else Dp.Unspecified)
                            .clip(AppShape.Pill)
                            .background(finish.badgeBackground)
                            .border(1.dp, finish.badgeBorder, AppShape.Pill)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        color = finish.foreground,
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = if (largeFont) 2 else 1,
                        softWrap = largeFont,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                EmvChip(32.dp)
                Icon(IconKind.CONTACTLESS, finish.foreground.copy(alpha = if (finish.light) 0.68f else 0.76f), size = 22.dp)
            }
        }
    }
}

@Composable internal fun EmvChip(width: Dp, outlined: Boolean = false) {
    Canvas(Modifier.size(width = width, height = width * 0.72f)) {
        val corner = CornerRadius(size.height * 0.18f)
        val stroke = size.height * if (outlined) 0.046f else 0.035f
        if (outlined) {
            drawRoundRect(
                Color.White.copy(alpha = 0.65f),
                Offset(stroke / 2f, stroke / 2f),
                Size(size.width - stroke, size.height - stroke),
                cornerRadius = corner,
            )
            drawRoundRect(
                Color(0xff64748b).copy(alpha = 0.42f),
                Offset(stroke / 2f, stroke / 2f),
                Size(size.width - stroke, size.height - stroke),
                cornerRadius = corner,
                style = Stroke(stroke),
            )
            val contact = Color(0xff64748b).copy(alpha = 0.32f)
            for (y in listOf(size.height / 3f, size.height * 2f / 3f)) {
                drawLine(contact, Offset(stroke, y), Offset(size.width - stroke, y), stroke * 0.9f)
            }
            for (xFrac in listOf(0.33f, 0.67f)) {
                val x = size.width * xFrac
                drawLine(contact, Offset(x, stroke), Offset(x, size.height - stroke), stroke * 0.9f)
            }
            val x = size.width * 0.33f
            drawRoundRect(
                contact,
                Offset(x, size.height * 0.28f),
                Size(size.width - 2 * x, size.height * 0.44f),
                cornerRadius = CornerRadius(stroke * 2f),
                style = Stroke(stroke * 0.9f),
            )
        } else {
            drawRoundRect(
                Brush.linearGradient(listOf(Color(0xfff3ead8), Color(0xffcbb78e), Color(0xff988259))),
                cornerRadius = corner,
            )
            val contact = Color(0xff665737).copy(alpha = 0.52f)
            for (y in listOf(size.height / 3, size.height * 2 / 3)) {
                drawLine(contact, Offset(stroke, y), Offset(size.width - stroke, y), stroke)
            }
            val x = size.width * 0.33f
            drawRoundRect(
                contact,
                Offset(x, size.height * 0.13f),
                Size(size.width - 2 * x, size.height * 0.74f),
                cornerRadius = CornerRadius(stroke * 3),
                style = Stroke(stroke),
            )
            for (line in 1..7) {
                val y = size.height * line / 8
                drawLine(Color.White.copy(alpha = 0.10f), Offset(corner.x, y), Offset(size.width - corner.x, y), stroke / 2)
            }
        }
    }
}

internal fun Modifier.dashedCardSlot(borderColor: Color, cornerDp: Dp = 24.dp): Modifier =
    drawBehind {
        val strokePx = 1.5.dp.toPx()
        val inset = strokePx / 2f
        val radius = (cornerDp.toPx() - inset).coerceAtLeast(0f)
        drawRoundRect(
            color = borderColor,
            topLeft = Offset(inset, inset),
            size = Size(size.width - strokePx, size.height - strokePx),
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(
                width = strokePx,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
            ),
        )
    }

/** Empty placeholder slot matching the height and corner radius of saved wallet cards. */
@Composable internal fun EmptyWalletCardSlot(signet: Boolean, modifier: Modifier = Modifier) {
    val bgBrush = if (signet) {
        Brush.verticalGradient(listOf(Color(0xfffef8e8), Color(0xfffaf2de)))
    } else {
        Brush.verticalGradient(listOf(Color(0xffebf0f6), Color(0xffe5ebf3)))
    }
    val borderColor = if (signet) WarningAccent.copy(alpha = 0.30f) else Color(0xff64748b).copy(alpha = 0.34f)
    val backCardColor = if (signet) Color(0xfff1e3c2) else Color(0xffdce3ed)
    val backCardEdge = if (signet) WarningAccent.copy(alpha = 0.12f) else DeepInk.copy(alpha = 0.06f)
    val frontCardBrush = if (signet) {
        Brush.linearGradient(listOf(SurfaceWhite, Color(0xfffff7e0)))
    } else {
        Brush.linearGradient(listOf(SurfaceWhite, NeutralBg))
    }
    val frontCardEdge = if (signet) WarningAccent.copy(alpha = 0.18f) else DeepInk.copy(alpha = 0.09f)
    val primaryBar = if (signet) WarningAccent.copy(alpha = 0.16f) else DeepInk.copy(alpha = 0.10f)
    val secondaryBar = if (signet) WarningAccent.copy(alpha = 0.10f) else TextTertiary.copy(alpha = 0.16f)
    val captionColor = if (signet) WarningFg else TextTertiary
    val miniCardShape = RoundedCornerShape(15.dp)

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val slotHeight = walletFaceHeight(maxWidth, LocalDensity.current.fontScale)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(slotHeight)
                .clip(AppShape.Large)
                .background(bgBrush)
                .dashedCardSlot(borderColor)
                .padding(horizontal = 18.dp, vertical = 15.dp),
        ) {
            if (signet) {
                Text(
                    stringResource(R.string.wallet_home_empty_signet_badge),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .clip(AppShape.Pill)
                        .background(WarningTint)
                        .border(1.dp, WarningOutline, AppShape.Pill)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    color = WarningAccent,
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier.size(width = 210.dp, height = 112.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(width = 162.dp, height = 102.dp)
                                .graphicsLayer {
                                    translationX = (-18).dp.toPx()
                                    translationY = 4.dp.toPx()
                                    rotationZ = -8f
                                    alpha = 0.72f
                                }
                                .clip(miniCardShape)
                                .background(backCardColor)
                                .border(1.dp, backCardEdge, miniCardShape),
                        )
                        Box(
                            Modifier
                                .size(width = 162.dp, height = 102.dp)
                                .graphicsLayer {
                                    translationX = 12.dp.toPx()
                                    translationY = (-2).dp.toPx()
                                    rotationZ = 3f
                                }
                                .dropShadow(
                                    miniCardShape,
                                    Shadow(radius = 12.dp, color = DeepInk.copy(alpha = 0.14f), offset = DpOffset(0.dp, 6.dp)),
                                )
                                .clip(miniCardShape)
                                .background(frontCardBrush)
                                .border(1.dp, frontCardEdge, miniCardShape)
                                .padding(horizontal = 13.dp, vertical = 12.dp),
                        ) {
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    EmvChip(30.dp)
                                    Icon(IconKind.CONTACTLESS, TextTertiary.copy(alpha = 0.75f), size = 16.dp)
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Box(Modifier.fillMaxWidth(0.66f).height(7.dp).clip(AppShape.Pill).background(primaryBar))
                                    Box(Modifier.fillMaxWidth(0.42f).height(6.dp).clip(AppShape.Pill).background(secondaryBar))
                                }
                            }
                        }
                    }
                }
                Text(
                    stringResource(R.string.wallet_home_empty_supported_cards),
                    color = captionColor,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Empty placeholder card matching HardwareCardFace silhouette for My cards. */
@Composable internal fun EmptyHardwareCardSlot(pendingLabel: String, modifier: Modifier = Modifier) {
    val borderColor = Color(0xff64748b).copy(alpha = 0.34f)
    val barColor = Color(0xff94a3b8).copy(alpha = 0.32f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(AppShape.Large)
            .drawWithCache {
                val base = Brush.linearGradient(
                    listOf(Color(0xfff8fafc), Color(0xffeaeff6)),
                    end = Offset(size.width, size.height),
                )
                val glow = Brush.radialGradient(
                    listOf(Color.White.copy(alpha = 0.90f), Color.Transparent),
                    center = Offset(size.width * 0.18f, 0f),
                    radius = (size.width * 0.65f).coerceAtLeast(1f),
                )
                onDrawBehind {
                    drawRect(base)
                    drawRect(glow)
                }
            }
            .dashedCardSlot(borderColor)
            .padding(20.dp),
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .dropShadow(
                                RoundedCornerShape(10.dp),
                                Shadow(radius = 4.dp, color = DeepInk.copy(alpha = 0.05f), offset = DpOffset(0.dp, 2.dp)),
                            )
                            .clip(RoundedCornerShape(10.dp))
                            .background(SurfaceWhite)
                            .border(1.dp, DeepInk.copy(alpha = 0.08f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(IconKind.SHIELD_CHECK, TextTertiary, size = 18.dp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.width(94.dp).height(10.dp).clip(AppShape.Pill).background(barColor))
                        Box(Modifier.width(58.dp).height(7.dp).clip(AppShape.Pill).background(barColor.copy(alpha = 0.21f)))
                    }
                }
                Text(
                    pendingLabel,
                    modifier = Modifier
                        .clip(AppShape.Pill)
                        .background(Color.White.copy(alpha = 0.78f))
                        .border(1.dp, DeepInk.copy(alpha = 0.08f), AppShape.Pill)
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                    color = TextTertiary,
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                EmvChip(32.dp, outlined = true)
                Icon(IconKind.CONTACTLESS, TextTertiary.copy(alpha = 0.55f), size = 24.dp)
            }
        }
    }
}

internal enum class CardTapPlacement { APPROACH, ATTACHED, READY }

private const val CardTapTravel = 67f
private val CardTapEasing = CubicBezierEasing(0.34f, 0.08f, 0.20f, 1f)

/** The diagram is visual guidance only; NFC callbacks remain the source of actual card state. */
@Composable internal fun CardTapScene(
    placement: CardTapPlacement = CardTapPlacement.APPROACH,
    animate: Boolean = true,
) {
    val ready = placement == CardTapPlacement.READY
    val target = if (ready) CardTapTravel else 0f
    val reducedMotion = LocalReducedMotion.current || !animate
    val movement = remember {
        Animatable(if (placement == CardTapPlacement.APPROACH && !reducedMotion) CardTapTravel else target)
    }
    LaunchedEffect(target, reducedMotion) {
        if (ready || reducedMotion) {
            movement.snapTo(target)
        } else if (movement.value != target) {
            movement.animateTo(target, tween(durationMillis = 640, delayMillis = 240, easing = CardTapEasing))
        }
    }
    val description = when (placement) {
        CardTapPlacement.APPROACH -> CardText.get(R.string.card_access_listening)
        CardTapPlacement.ATTACHED -> CardText.get(R.string.card_access_keep_still)
        CardTapPlacement.READY -> CardText.get(R.string.card_access_ready)
    }
    Box(
        Modifier.fillMaxWidth().height(134.dp).semantics(mergeDescendants = true) {
            contentDescription = description
        },
        contentAlignment = Alignment.Center,
    ) {
        val cardShape = RoundedCornerShape(7.dp)
        Box(
            Modifier.size(width = 78.dp, height = 49.dp)
                .graphicsLayer {
                    val slide = if (ready || reducedMotion) target else movement.value
                    translationX = (10f + slide).dp.toPx()
                }
                .dropShadow(cardShape, Shadow(radius = 6.dp, color = DeepInk.copy(alpha = 0.18f), offset = DpOffset(0.dp, 3.dp)))
                .background(
                    Brush.linearGradient(listOf(Color(0xfffafbfd), Color(0xffe6ebf1), Color(0xffc5d0dc))),
                    cardShape,
                )
                .border(1.dp, Color(0xffaeb8c5), cardShape)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            EmvChip(16.dp)
        }
        val phoneShape = RoundedCornerShape(13.dp)
        Box(
            Modifier.size(width = 62.dp, height = 114.dp)
                .background(Brush.linearGradient(listOf(Color.White, Color(0xffeef2f7))), phoneShape)
                .border(2.dp, Color(0xff171c25), phoneShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(IconKind.CONTACTLESS, Color(0xff46566e), size = 22.dp)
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
    SubtleCard(spacing = 0.dp) {
        items.forEachIndexed { index, item ->
            if (index > 0) Hairline()
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                    contentDescription = CardText.get(R.string.card_access_item, index + 1, item)
                }.padding(vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(26.dp).clip(CircleShape).background(IconWell), contentAlignment = Alignment.Center) {
                    Text((index + 1).toString(), style = AppText.Secondary.copy(fontWeight = FontWeight.Bold), color = TextSecondary)
                }
                CardInstruction(item, Modifier.weight(1f))
            }
        }
    }
}
