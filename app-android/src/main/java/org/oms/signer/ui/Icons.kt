package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.oms.signer.R

enum class IconKind {
    SCAN, QR, SETTINGS, AIRPLANE, WIFI, WIFI_OFF, BLUETOOTH, LOCK, CARD, SEED, RESET,
    CHEVRON, CHEVRON_UP, CHEVRON_DOWN, BACK, CHECK, WARNING, ALERT_CIRCLE, FORBIDDEN, PAUSE,
    EDIT, TRASH, INFO, MORE, ARROW_RIGHT, SHIFT, BACKSPACE, CONTACTLESS, DECK, HOME_LIST, HOME_CARD, PIGEON,
    SHIELD_OFFLINE, SHIELD_CHECK, GLOBE, NETWORK, SETTINGS_LOCK, CLOCK, SPLIT_WINDOW, KEY,
    PLUS, MINUS, CLOSE, CARD_TOOLS, RECEIVE, TUNE, BOOK, WALLET, IDENTITY, COSIGNERS, DOCUMENT,
}

@Composable internal fun Icon(kind: IconKind, color: Color = TextPrimary, size: Dp = 20.dp) {
    if (kind == IconKind.PIGEON) {
        Image(
            painterResource(R.drawable.brand_pigeon),
            contentDescription = null,
            modifier = Modifier.size(size).clip(AppShape.Small),
        )
        return
    }
    Canvas(Modifier.size(size)) {
        val u = this.size.width / 20f
        // One weight for the whole set, whatever grid a glyph was drawn on.
        val weight = 1.6f * u
        val stroke = Stroke(weight, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            IconKind.PIGEON -> Unit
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
                        style = stroke,
                    )
                }
                drawCircle(color, 1.2f * u, Offset(10 * u, 16 * u))
            }
            IconKind.WIFI_OFF -> {
                for ((left, top, diameter) in listOf(Triple(1f, 3f, 18f), Triple(4f, 7f, 12f), Triple(7f, 11f, 6f))) {
                    drawArc(
                        color, 225f, 90f, false, Offset(left * u, top * u), Size(diameter * u, diameter * u),
                        style = stroke,
                    )
                }
                drawCircle(color, 1.2f * u, Offset(10 * u, 16 * u))
                drawLine(color, Offset(3 * u, 2.6f * u), Offset(17 * u, 17.4f * u), weight, StrokeCap.Round)
            }
            IconKind.SHIELD_OFFLINE, IconKind.SHIELD_CHECK -> {
                val shield = Path().apply {
                    moveTo(10 * u, 2 * u)
                    lineTo(17 * u, 5 * u)
                    lineTo(17 * u, 10 * u)
                    cubicTo(17 * u, 14.4f * u, 13.6f * u, 17.2f * u, 10 * u, 18.4f * u)
                    cubicTo(6.4f * u, 17.2f * u, 3 * u, 14.4f * u, 3 * u, 10 * u)
                    lineTo(3 * u, 5 * u)
                    close()
                }
                drawPath(shield, color, style = stroke)
                if (kind == IconKind.SHIELD_CHECK) {
                    drawLine(color, Offset(6.8f * u, 10 * u), Offset(9.1f * u, 12.3f * u), weight, StrokeCap.Round)
                    drawLine(color, Offset(9.1f * u, 12.3f * u), Offset(13.4f * u, 7.6f * u), weight, StrokeCap.Round)
                } else {
                    drawLine(color, Offset(10 * u, 7.6f * u), Offset(10 * u, 11.6f * u), weight, StrokeCap.Round)
                    drawCircle(color, .8f * u, Offset(10 * u, 14 * u))
                }
            }
            IconKind.GLOBE -> {
                val s = this.size.width / 24f
                drawCircle(color, 10 * s, Offset(12 * s, 12 * s), style = stroke)
                val meridians = Path().apply {
                    moveTo(12 * s, 2 * s)
                    cubicTo(6.5f * s, 7.7f * s, 6.5f * s, 16.3f * s, 12 * s, 22 * s)
                    cubicTo(17.5f * s, 16.3f * s, 17.5f * s, 7.7f * s, 12 * s, 2 * s)
                }
                drawPath(meridians, color, style = stroke)
                drawLine(color, Offset(2 * s, 12 * s), Offset(22 * s, 12 * s), weight, StrokeCap.Round)
            }
            IconKind.SETTINGS_LOCK -> {
                val s = this.size.width / 24f
                drawRoundRect(color, Offset(3 * s, 11 * s), Size(18 * s, 11 * s), CornerRadius(2 * s), style = stroke)
                val shackle = Path().apply {
                    moveTo(7 * s, 11 * s); lineTo(7 * s, 7 * s)
                    cubicTo(7 * s, 0.33f * s, 17 * s, 0.33f * s, 17 * s, 7 * s)
                    lineTo(17 * s, 11 * s)
                }
                drawPath(shackle, color, style = stroke)
            }
            IconKind.NETWORK -> {
                val s = this.size.width / 24f
                drawCircle(color, 9 * s, Offset(12 * s, 12 * s), style = stroke)
                val symbol = Path().apply {
                    moveTo(9.5f * s, 8.5f * s); lineTo(13.3f * s, 8.5f * s)
                    cubicTo(15.63f * s, 8.5f * s, 15.63f * s, 12 * s, 13.3f * s, 12 * s)
                    lineTo(9.5f * s, 12 * s); close()
                    moveTo(9.5f * s, 12 * s); lineTo(13.7f * s, 12 * s)
                    cubicTo(16.03f * s, 12 * s, 16.03f * s, 15.5f * s, 13.7f * s, 15.5f * s)
                    lineTo(9.5f * s, 15.5f * s); close()
                }
                drawPath(symbol, color, style = stroke)
                for (x in listOf(10.8f, 13f)) {
                    drawLine(color, Offset(x * s, 6.8f * s), Offset(x * s, 8.5f * s), weight, StrokeCap.Round)
                    drawLine(color, Offset(x * s, 15.5f * s), Offset(x * s, 17.2f * s), weight, StrokeCap.Round)
                }
            }
            IconKind.CLOCK -> {
                drawCircle(color, 7.5f * u, Offset(10 * u, 10 * u), style = stroke)
                drawLine(color, Offset(10 * u, 5.6f * u), Offset(10 * u, 10 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(10 * u, 10 * u), Offset(13.2f * u, 11.9f * u), weight, StrokeCap.Round)
            }
            IconKind.SPLIT_WINDOW -> {
                drawRoundRect(color, Offset(3 * u, 3.5f * u), Size(14 * u, 13 * u), CornerRadius(2 * u), style = stroke)
                drawLine(color, Offset(10 * u, 3.5f * u), Offset(10 * u, 16.5f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(3 * u, 6.6f * u), Offset(17 * u, 6.6f * u), weight, StrokeCap.Round)
            }
            IconKind.BLUETOOTH -> {
                val bluetooth = Path().apply {
                    moveTo(5 * u, 5 * u); lineTo(14 * u, 14 * u); lineTo(10 * u, 18 * u)
                    lineTo(10 * u, 2 * u); lineTo(14 * u, 6 * u); lineTo(5 * u, 15 * u)
                }
                drawPath(bluetooth, color, style = stroke)
            }
            IconKind.LOCK -> {
                drawArc(color, 180f, 180f, false, Offset(6 * u, 2.5f * u), Size(8 * u, 8 * u), style = stroke)
                drawLine(color, Offset(6 * u, 6.5f * u), Offset(6 * u, 9 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(14 * u, 6.5f * u), Offset(14 * u, 9 * u), weight, StrokeCap.Round)
                drawRoundRect(color, Offset(3.5f * u, 9 * u), Size(13 * u, 9 * u), CornerRadius(2 * u), style = stroke)
                drawCircle(color, 1.3f * u, Offset(10 * u, 13.5f * u))
            }
            IconKind.CARD -> {
                drawRoundRect(color, Offset(2 * u, 4 * u), Size(16 * u, 12 * u), CornerRadius(2 * u), style = stroke)
                drawRect(color, Offset(5 * u, 8 * u), Size(4 * u, 4 * u), style = stroke)
                drawLine(color, Offset(12 * u, 9 * u), Offset(15 * u, 9 * u), weight, StrokeCap.Round)
            }
            IconKind.CHEVRON, IconKind.BACK -> {
                val x = if (kind == IconKind.BACK) 12f else 8f
                val mid = if (kind == IconKind.BACK) 7f else 13f
                drawLine(color, Offset(x * u, 5 * u), Offset(mid * u, 10 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(mid * u, 10 * u), Offset(x * u, 15 * u), weight, StrokeCap.Round)
            }
            IconKind.CHECK -> {
                drawLine(color, Offset(4 * u, 10 * u), Offset(8 * u, 14 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(8 * u, 14 * u), Offset(16 * u, 5 * u), weight, StrokeCap.Round)
            }
            IconKind.WARNING -> {
                val path = Path().apply { moveTo(10 * u, 2 * u); lineTo(19 * u, 18 * u); lineTo(1 * u, 18 * u); close() }
                drawPath(path, color, style = stroke)
                drawLine(color, Offset(10 * u, 7 * u), Offset(10 * u, 12 * u), weight, StrokeCap.Round)
                drawCircle(color, .8f * u, Offset(10 * u, 15 * u))
            }
            IconKind.PAUSE -> for (x in listOf(7f, 13f)) drawLine(color, Offset(x * u, 4 * u), Offset(x * u, 16 * u), weight, StrokeCap.Round)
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
                drawLine(color, Offset(10 * u, 11 * u), Offset(10 * u, 19 * u), weight, StrokeCap.Round)
            }
            IconKind.RESET -> {
                drawArc(color, 215f, 300f, false, Offset(3 * u, 3 * u), Size(14 * u, 14 * u), style = stroke)
                drawLine(color, Offset(3 * u, 3 * u), Offset(3 * u, 8 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(3 * u, 8 * u), Offset(8 * u, 8 * u), weight, StrokeCap.Round)
            }
            IconKind.SCAN -> scanIcon(u, weight, color)
            IconKind.SHIFT -> {
                val arrow = Path().apply {
                    moveTo(10 * u, 3 * u); lineTo(17 * u, 10 * u); lineTo(13 * u, 10 * u)
                    lineTo(13 * u, 17 * u); lineTo(7 * u, 17 * u); lineTo(7 * u, 10 * u)
                    lineTo(3 * u, 10 * u); close()
                }
                drawPath(arrow, color, style = stroke)
            }
            IconKind.BACKSPACE -> {
                val key = Path().apply {
                    moveTo(2 * u, 10 * u); lineTo(7 * u, 4 * u); lineTo(18 * u, 4 * u)
                    lineTo(18 * u, 16 * u); lineTo(7 * u, 16 * u); close()
                }
                drawPath(key, color, style = stroke)
                drawLine(color, Offset(9 * u, 7 * u), Offset(15 * u, 13 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(15 * u, 7 * u), Offset(9 * u, 13 * u), weight, StrokeCap.Round)
            }
            IconKind.CONTACTLESS -> {
                for (radius in 3..9 step 3) {
                    val r = radius * u
                    drawArc(color, -42f, 84f, false, Offset(5 * u - r, 10 * u - r), Size(r * 2, r * 2), style = stroke)
                }
            }
            IconKind.HOME_LIST -> {
                for (y in listOf(5f, 10f, 15f)) {
                    drawLine(color, Offset(6.67f * u, y * u), Offset(17.5f * u, y * u), weight, StrokeCap.Round)
                    drawCircle(color, radius = 0.84f * u, center = Offset(2.5f * u, y * u))
                }
            }
            IconKind.HOME_CARD -> {
                drawRoundRect(
                    color, Offset(1.67f * u, 4.17f * u), Size(16.67f * u, 11.67f * u),
                    CornerRadius(1.67f * u), style = stroke,
                )
                drawLine(color, Offset(1.67f * u, 8.33f * u), Offset(18.33f * u, 8.33f * u), weight, StrokeCap.Round)
            }
            IconKind.DECK -> {
                drawRoundRect(color, Offset(4 * u, 3 * u), Size(12 * u, 6 * u), CornerRadius(2 * u), style = stroke)
                drawRoundRect(color, Offset(2 * u, 7 * u), Size(16 * u, 10 * u), CornerRadius(2 * u), style = stroke)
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
            IconKind.CHEVRON_UP -> {
                drawLine(color, Offset(5 * u, 12.5f * u), Offset(10 * u, 7.5f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(10 * u, 7.5f * u), Offset(15 * u, 12.5f * u), weight, StrokeCap.Round)
            }
            IconKind.CHEVRON_DOWN -> {
                drawLine(color, Offset(5 * u, 7.5f * u), Offset(10 * u, 12.5f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(10 * u, 12.5f * u), Offset(15 * u, 7.5f * u), weight, StrokeCap.Round)
            }
            IconKind.FORBIDDEN -> {
                drawCircle(color, 7.5f * u, Offset(10 * u, 10 * u), style = stroke)
                drawLine(color, Offset(4.7f * u, 15.3f * u), Offset(15.3f * u, 4.7f * u), weight, StrokeCap.Round)
            }
            IconKind.INFO -> {
                drawCircle(color, 7.5f * u, Offset(10 * u, 10 * u), style = stroke)
                drawCircle(color, 0.9f * u, Offset(10 * u, 6.6f * u))
                drawLine(color, Offset(10 * u, 9.4f * u), Offset(10 * u, 14.2f * u), weight, StrokeCap.Round)
            }
            IconKind.ALERT_CIRCLE -> {
                drawCircle(color, 7.5f * u, Offset(10 * u, 10 * u), style = stroke)
                drawLine(color, Offset(10 * u, 6.2f * u), Offset(10 * u, 10.8f * u), weight, StrokeCap.Round)
                drawCircle(color, 0.9f * u, Offset(10 * u, 13.8f * u))
            }
            IconKind.KEY -> {
                drawCircle(color, 3.5f * u, Offset(6.5f * u, 10 * u), style = stroke)
                drawLine(color, Offset(10 * u, 10 * u), Offset(17.5f * u, 10 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(14.5f * u, 10 * u), Offset(14.5f * u, 13 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(17.5f * u, 10 * u), Offset(17.5f * u, 13 * u), weight, StrokeCap.Round)
            }
            IconKind.EDIT -> {
                val pencil = Path().apply {
                    moveTo(3.2f * u, 16.8f * u)
                    lineTo(4.2f * u, 12.8f * u)
                    lineTo(13.8f * u, 3.2f * u)
                    lineTo(16.8f * u, 6.2f * u)
                    lineTo(7.2f * u, 15.8f * u)
                    close()
                }
                drawPath(pencil, color, style = stroke)
            }
            IconKind.TRASH -> {
                drawLine(color, Offset(3.5f * u, 5.5f * u), Offset(16.5f * u, 5.5f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(7.5f * u, 3.5f * u), Offset(12.5f * u, 3.5f * u), weight, StrokeCap.Round)
                drawRoundRect(color, Offset(5 * u, 5.5f * u), Size(10 * u, 11.5f * u), CornerRadius(1.5f * u), style = stroke)
                drawLine(color, Offset(8.3f * u, 8.8f * u), Offset(8.3f * u, 13.8f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(11.7f * u, 8.8f * u), Offset(11.7f * u, 13.8f * u), weight, StrokeCap.Round)
            }
            IconKind.MORE -> {
                for (x in listOf(5f, 10f, 15f)) {
                    drawCircle(color, 1.3f * u, Offset(x * u, 10 * u))
                }
            }
            IconKind.ARROW_RIGHT -> {
                drawLine(color, Offset(3.5f * u, 10 * u), Offset(16 * u, 10 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(11.5f * u, 5.5f * u), Offset(16 * u, 10 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(11.5f * u, 14.5f * u), Offset(16 * u, 10 * u), weight, StrokeCap.Round)
            }
            IconKind.CLOSE -> {
                drawLine(color, Offset(5 * u, 5 * u), Offset(15 * u, 15 * u), weight, StrokeCap.Round)
                drawLine(color, Offset(5 * u, 15 * u), Offset(15 * u, 5 * u), weight, StrokeCap.Round)
            }
            IconKind.PLUS, IconKind.MINUS -> {
                if (kind == IconKind.PLUS) {
                    drawLine(color, Offset(10 * u, 4.2f * u), Offset(10 * u, 15.8f * u), weight, StrokeCap.Round)
                }
                drawLine(color, Offset(4.2f * u, 10 * u), Offset(15.8f * u, 10 * u), weight, StrokeCap.Round)
            }
            IconKind.CARD_TOOLS -> {
                drawRoundRect(
                    color,
                    Offset(1.8f * u, 4.2f * u),
                    Size(16.4f * u, 11.6f * u),
                    CornerRadius(2.0f * u),
                    style = stroke,
                )
                drawLine(color, Offset(1.8f * u, 8.2f * u), Offset(18.2f * u, 8.2f * u), weight, StrokeCap.Round)
            }
            IconKind.RECEIVE -> {
                drawLine(color, Offset(10 * u, 3 * u), Offset(10 * u, 12.8f * u), weight, StrokeCap.Round)
                val head = Path().apply {
                    moveTo(5.8f * u, 8.8f * u); lineTo(10 * u, 13 * u); lineTo(14.2f * u, 8.8f * u)
                }
                drawPath(head, color, style = stroke)
                drawLine(color, Offset(4 * u, 17 * u), Offset(16 * u, 17 * u), weight, StrokeCap.Round)
            }
            IconKind.TUNE -> for ((y, knob) in listOf(6f to 12.8f, 14f to 7.2f)) {
                drawLine(color, Offset(2.8f * u, y * u), Offset((knob - 2.1f) * u, y * u), weight, StrokeCap.Round)
                drawLine(color, Offset((knob + 2.1f) * u, y * u), Offset(17.2f * u, y * u), weight, StrokeCap.Round)
                drawCircle(color, 2.1f * u, Offset(knob * u, y * u), style = stroke)
            }
            IconKind.BOOK -> {
                val pages = Path().apply {
                    moveTo(10 * u, 5.4f * u)
                    cubicTo(8.2f * u, 3.9f * u, 5.4f * u, 3.4f * u, 2.4f * u, 3.8f * u)
                    lineTo(2.4f * u, 15 * u)
                    cubicTo(5.4f * u, 14.6f * u, 8.2f * u, 15.1f * u, 10 * u, 16.6f * u)
                    cubicTo(11.8f * u, 15.1f * u, 14.6f * u, 14.6f * u, 17.6f * u, 15 * u)
                    lineTo(17.6f * u, 3.8f * u)
                    cubicTo(14.6f * u, 3.4f * u, 11.8f * u, 3.9f * u, 10 * u, 5.4f * u)
                    close()
                }
                drawPath(pages, color, style = stroke)
                drawLine(color, Offset(10 * u, 5.4f * u), Offset(10 * u, 16.6f * u), weight, StrokeCap.Round)
            }
            IconKind.WALLET -> {
                val flap = Path().apply {
                    moveTo(15 * u, 6 * u); lineTo(15 * u, 4.8f * u)
                    cubicTo(15 * u, 3.8f * u, 14.2f * u, 3.2f * u, 13.2f * u, 3.4f * u)
                    lineTo(4.4f * u, 5 * u)
                    cubicTo(3.2f * u, 5.2f * u, 2.6f * u, 6 * u, 2.6f * u, 7 * u)
                }
                drawPath(flap, color, style = stroke)
                drawRoundRect(color, Offset(2.6f * u, 6 * u), Size(14.8f * u, 11 * u), CornerRadius(2 * u), style = stroke)
                drawCircle(color, 1.1f * u, Offset(13.6f * u, 11.5f * u))
            }
            IconKind.IDENTITY -> {
                drawRoundRect(color, Offset(2 * u, 3.8f * u), Size(16 * u, 12.4f * u), CornerRadius(2 * u), style = stroke)
                drawCircle(color, 1.7f * u, Offset(6.8f * u, 8.3f * u), style = stroke)
                drawArc(color, 200f, 140f, false, Offset(4.4f * u, 11.5f * u), Size(4.8f * u, 4 * u), style = stroke)
                drawLine(color, Offset(12 * u, 8.2f * u), Offset(15 * u, 8.2f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(12 * u, 11.8f * u), Offset(15 * u, 11.8f * u), weight, StrokeCap.Round)
            }
            IconKind.COSIGNERS -> {
                drawCircle(color, 2.8f * u, Offset(7.4f * u, 6.6f * u), style = stroke)
                drawArc(color, 180f, 180f, false, Offset(2.2f * u, 11.6f * u), Size(10.4f * u, 10 * u), style = stroke)
                drawArc(color, -90f, 180f, false, Offset(10.4f * u, 3.8f * u), Size(5.6f * u, 5.6f * u), style = stroke)
                drawArc(color, -70f, 70f, false, Offset(7.4f * u, 11.6f * u), Size(10.4f * u, 10 * u), style = stroke)
            }
            IconKind.DOCUMENT -> {
                val sheet = Path().apply {
                    moveTo(11.6f * u, 2.4f * u); lineTo(5.6f * u, 2.4f * u)
                    cubicTo(4.7f * u, 2.4f * u, 4 * u, 3.1f * u, 4 * u, 4 * u)
                    lineTo(4 * u, 16 * u)
                    cubicTo(4 * u, 16.9f * u, 4.7f * u, 17.6f * u, 5.6f * u, 17.6f * u)
                    lineTo(14.4f * u, 17.6f * u)
                    cubicTo(15.3f * u, 17.6f * u, 16 * u, 16.9f * u, 16 * u, 16 * u)
                    lineTo(16 * u, 6.8f * u); close()
                    moveTo(11.6f * u, 2.4f * u); lineTo(11.6f * u, 6.8f * u); lineTo(16 * u, 6.8f * u)
                }
                drawPath(sheet, color, style = stroke)
                drawLine(color, Offset(7.2f * u, 10.6f * u), Offset(12.8f * u, 10.6f * u), weight, StrokeCap.Round)
                drawLine(color, Offset(7.2f * u, 13.8f * u), Offset(11 * u, 13.8f * u), weight, StrokeCap.Round)
            }
        }
    }
}

private fun DrawScope.scanIcon(u: Float, weight: Float, color: Color) {
    for ((x, y) in listOf(2f to 2f, 18f to 2f, 2f to 18f, 18f to 18f)) {
        val dx = if (x < 10) 4f else -4f
        val dy = if (y < 10) 4f else -4f
        drawLine(color, Offset(x * u, y * u), Offset((x + dx) * u, y * u), weight, StrokeCap.Round)
        drawLine(color, Offset(x * u, y * u), Offset(x * u, (y + dy) * u), weight, StrokeCap.Round)
    }
    drawLine(color, Offset(5 * u, 10 * u), Offset(15 * u, 10 * u), weight, StrokeCap.Round)
}
