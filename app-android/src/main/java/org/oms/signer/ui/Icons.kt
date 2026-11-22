package org.oms.signer.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.R

@Composable internal fun ModeIcon(symbol: String, enabled: Boolean = true) {
    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
        SymbolIcon(symbol, if (enabled) AirmailBlue else Mid, 22.dp)
    }
}

@Composable private fun SymbolIcon(symbol: String, color: Color, size: Dp) {
    val kind = when (symbol) {
        "▣" -> IconKind.CARD
        "✳", "✦", "✧" -> IconKind.SEED
        "↗" -> IconKind.SIGN
        "↺" -> IconKind.RESET
        "✈" -> IconKind.AIRPLANE
        "✓" -> IconKind.CHECK
        "!" -> IconKind.WARNING
        "Ⅱ" -> IconKind.PAUSE
        "○" -> IconKind.CIRCLE
        "✉" -> IconKind.MAIL
        "⌨" -> IconKind.KEYBOARD
        else -> null
    }
    if (kind != null) Icon(kind, color, size)
    else Text(symbol, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = color)
}

@Composable internal fun PigeonArt(modifier: Modifier = Modifier, flying: Boolean = false) {
    val float = if (flying && !LocalReducedMotion.current) {
        val transition = rememberInfiniteTransition(label = "messenger flight")
        transition.animateFloat(
            -3f, 3f,
            infiniteRepeatable(tween(2400), RepeatMode.Reverse),
            label = "messenger drift",
        )
    } else null
    Image(
        painterResource(R.drawable.pigeon_messenger),
        contentDescription = null,
        modifier = modifier.graphicsLayer { translationY = (float?.value ?: 0f) * density },
    )
}

/** Small messenger line indicator: "信鸽正在送信" / "信鸽正在收信". */
@Composable internal fun PigeonMessenger(
    text: String,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PigeonArt(Modifier.size(width = if (large) 76.dp else 46.dp, height = if (large) 56.dp else 34.dp), flying = true)
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = 12.sp, color = Color(0xff795a50))
    }
}

enum class IconKind {
    SCAN, LIST, QR, SETTINGS, AIRPLANE, WIFI, BLUETOOTH, LOCK, CARD, SEED, SIGN, RESET,
    CHEVRON, BACK, CHECK, WARNING, PAUSE, CIRCLE, MAIL, KEYBOARD,
}

@Composable internal fun Icon(kind: IconKind, color: Color = Ink, size: Dp = 20.dp) {
    Canvas(Modifier.size(size)) {
        val u = this.size.width / 20f
        val stroke = Stroke(width = 1.7f * u)
        when (kind) {
            IconKind.AIRPLANE -> {
                val plane = Path().apply {
                    moveTo(10 * u, 1 * u)
                    cubicTo(10.8f * u, 1 * u, 11.3f * u, 1.6f * u, 11.3f * u, 2.5f * u)
                    lineTo(11.3f * u, 7 * u); lineTo(18 * u, 11 * u); lineTo(18 * u, 13 * u)
                    lineTo(11.3f * u, 10.8f * u); lineTo(11.3f * u, 15.5f * u)
                    lineTo(14 * u, 17 * u); lineTo(14 * u, 18.5f * u); lineTo(10 * u, 17.4f * u)
                    lineTo(6 * u, 18.5f * u); lineTo(6 * u, 17 * u); lineTo(8.7f * u, 15.5f * u)
                    lineTo(8.7f * u, 10.8f * u); lineTo(2 * u, 13 * u); lineTo(2 * u, 11 * u)
                    lineTo(8.7f * u, 7 * u); lineTo(8.7f * u, 2.5f * u)
                    cubicTo(8.7f * u, 1.6f * u, 9.2f * u, 1 * u, 10 * u, 1 * u)
                    close()
                }
                drawPath(plane, color)
            }
            IconKind.WIFI -> {
                for ((left, top, diameter) in listOf(Triple(1f, 3f, 18f), Triple(4f, 7f, 12f), Triple(7f, 11f, 6f))) {
                    drawArc(
                        color, 225f, 90f, false, Offset(left * u, top * u), Size(diameter * u, diameter * u),
                        style = Stroke(1.7f * u, cap = StrokeCap.Round),
                    )
                }
                drawCircle(color, 1.2f * u, Offset(10 * u, 16 * u))
            }
            IconKind.BLUETOOTH -> {
                val bluetooth = Path().apply {
                    moveTo(5 * u, 5 * u); lineTo(14 * u, 14 * u); lineTo(10 * u, 18 * u)
                    lineTo(10 * u, 2 * u); lineTo(14 * u, 6 * u); lineTo(5 * u, 15 * u)
                }
                drawPath(bluetooth, color, style = Stroke(1.7f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            IconKind.LOCK -> {
                drawArc(color, 180f, 180f, false, Offset(6 * u, 2.5f * u), Size(8 * u, 8 * u), style = stroke)
                drawLine(color, Offset(6 * u, 6.5f * u), Offset(6 * u, 9 * u), 1.7f * u)
                drawLine(color, Offset(14 * u, 6.5f * u), Offset(14 * u, 9 * u), 1.7f * u)
                drawRoundRect(color, Offset(3.5f * u, 9 * u), Size(13 * u, 9 * u), CornerRadius(2 * u), style = stroke)
                drawCircle(color, 1.3f * u, Offset(10 * u, 13.5f * u))
            }
            IconKind.CARD, IconKind.MAIL, IconKind.KEYBOARD -> {
                drawRoundRect(color, Offset(2 * u, 4 * u), Size(16 * u, 12 * u), CornerRadius(2 * u), style = stroke)
                when (kind) {
                    IconKind.CARD -> {
                        drawRect(color, Offset(5 * u, 8 * u), Size(4 * u, 4 * u), style = stroke)
                        drawLine(color, Offset(12 * u, 9 * u), Offset(15 * u, 9 * u), 1.7f * u)
                    }
                    IconKind.MAIL -> {
                        drawLine(color, Offset(2 * u, 5 * u), Offset(10 * u, 11 * u), 1.7f * u)
                        drawLine(color, Offset(18 * u, 5 * u), Offset(10 * u, 11 * u), 1.7f * u)
                    }
                    else -> {
                        for (y in listOf(8f, 11f)) for (x in listOf(5f, 8f, 11f, 14f)) drawCircle(color, .7f * u, Offset(x * u, y * u))
                        drawLine(color, Offset(6 * u, 14 * u), Offset(14 * u, 14 * u), 1.2f * u)
                    }
                }
            }
            IconKind.CHEVRON, IconKind.BACK -> {
                val x = if (kind == IconKind.BACK) 12f else 8f
                val mid = if (kind == IconKind.BACK) 7f else 13f
                drawLine(color, Offset(x * u, 5 * u), Offset(mid * u, 10 * u), 1.7f * u, StrokeCap.Round)
                drawLine(color, Offset(mid * u, 10 * u), Offset(x * u, 15 * u), 1.7f * u, StrokeCap.Round)
            }
            IconKind.CHECK -> {
                drawLine(color, Offset(4 * u, 10 * u), Offset(8 * u, 14 * u), 1.7f * u, StrokeCap.Round)
                drawLine(color, Offset(8 * u, 14 * u), Offset(16 * u, 5 * u), 1.7f * u, StrokeCap.Round)
            }
            IconKind.WARNING -> {
                val path = Path().apply { moveTo(10 * u, 2 * u); lineTo(19 * u, 18 * u); lineTo(1 * u, 18 * u); close() }
                drawPath(path, color, style = stroke)
                drawLine(color, Offset(10 * u, 7 * u), Offset(10 * u, 12 * u), 1.7f * u)
                drawCircle(color, .8f * u, Offset(10 * u, 15 * u))
            }
            IconKind.PAUSE -> for (x in listOf(7f, 13f)) drawLine(color, Offset(x * u, 4 * u), Offset(x * u, 16 * u), 2 * u, StrokeCap.Round)
            IconKind.CIRCLE -> drawCircle(color, 7 * u, Offset(10 * u, 10 * u), style = stroke)
            IconKind.SEED -> {
                val leaf = Path().apply {
                    moveTo(10 * u, 15 * u)
                    cubicTo(3 * u, 15 * u, 3 * u, 10 * u, 3 * u, 6 * u)
                    cubicTo(9 * u, 6 * u, 10 * u, 10 * u, 10 * u, 15 * u)
                    moveTo(10 * u, 11 * u)
                    cubicTo(10 * u, 4 * u, 15 * u, 3 * u, 18 * u, 3 * u)
                    cubicTo(18 * u, 8 * u, 15 * u, 11 * u, 10 * u, 11 * u)
                }
                drawPath(leaf, color, style = stroke)
                drawLine(color, Offset(10 * u, 11 * u), Offset(10 * u, 19 * u), 1.7f * u)
            }
            IconKind.SIGN -> {
                val pen = Path().apply {
                    moveTo(3 * u, 16 * u); lineTo(4 * u, 12 * u); lineTo(14 * u, 2 * u)
                    lineTo(18 * u, 6 * u); lineTo(8 * u, 16 * u); close()
                }
                drawPath(pen, color, style = stroke)
                drawLine(color, Offset(3 * u, 19 * u), Offset(17 * u, 19 * u), 1.7f * u)
            }
            IconKind.RESET -> {
                drawArc(color, 215f, 300f, false, Offset(3 * u, 3 * u), Size(14 * u, 14 * u), style = stroke)
                drawLine(color, Offset(3 * u, 3 * u), Offset(3 * u, 8 * u), 1.7f * u)
                drawLine(color, Offset(3 * u, 8 * u), Offset(8 * u, 8 * u), 1.7f * u)
            }
            IconKind.SCAN -> scanIcon(u, color)
            IconKind.LIST -> for (y in listOf(5f, 10f, 15f)) {
                drawLine(color, Offset(3 * u, y * u), Offset((if (y == 15f) 12f else 17f) * u, y * u), 1.7f * u)
            }
            IconKind.QR -> {
                for ((x, y) in listOf(1.5f to 1.5f, 12f to 1.5f, 1.5f to 12f)) {
                    drawRoundRect(color, Offset(x * u, y * u), Size(6.5f * u, 6.5f * u), CornerRadius(u), style = stroke)
                }
                drawRect(color, Offset(12 * u, 12 * u), Size(2.5f * u, 2.5f * u))
                drawRect(color, Offset(15.5f * u, 15.5f * u), Size(2.5f * u, 2.5f * u))
            }
            IconKind.SETTINGS -> {
                val gear = Path()
                for (i in 0 until 32) {
                    val radius = if (i % 4 in 1..2) 8.5f else 6.6f
                    val angle = Math.toRadians(i * 360.0 / 32 - 90)
                    val x = (10 + radius * Math.cos(angle).toFloat()) * u
                    val y = (10 + radius * Math.sin(angle).toFloat()) * u
                    if (i == 0) gear.moveTo(x, y) else gear.lineTo(x, y)
                }
                gear.close()
                drawPath(gear, color, style = stroke)
                drawCircle(color, 2.8f * u, Offset(10 * u, 10 * u), style = stroke)
            }
        }
    }
}

private fun DrawScope.scanIcon(u: Float, color: Color) {
    val w = 1.7f * u
    for ((x, y) in listOf(2f to 2f, 18f to 2f, 2f to 18f, 18f to 18f)) {
        val dx = if (x < 10) 4f else -4f
        val dy = if (y < 10) 4f else -4f
        drawLine(color, Offset(x * u, y * u), Offset((x + dx) * u, y * u), w)
        drawLine(color, Offset(x * u, y * u), Offset(x * u, (y + dy) * u), w)
    }
    drawLine(color, Offset(5 * u, 10 * u), Offset(15 * u, 10 * u), w)
}
