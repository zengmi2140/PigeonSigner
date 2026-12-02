package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Whole public Unicode blocks, never a string made from an entered sequence. */
private object PublicGlyphBlocks {
    private val blocks = LinkedHashMap<Int, String>()
    @Synchronized fun block(base: Int): String = blocks.getOrPut(base) {
        if (blocks.size >= 16) blocks.remove(blocks.keys.first())
        buildString { for (offset in 0..255) appendCodePoint(base + offset) }
    }
    fun draw(canvas: android.graphics.Canvas, paint: android.graphics.Paint, point: Int, x: Float, y: Float) {
        val base = point and 0xffff00
        val text = block(base)
        val width = if (base >= 0x10000) 2 else 1
        val start = (point - base) * width
        canvas.drawText(text, start, start + width, x, y, paint)
    }
}

/** Scalars are read only during drawing; only positions/status enter accessibility. */
@Composable internal fun PassphraseDisplay(length: Int, revision: ULong, revealed: Boolean, read: (Int, ULong) -> Int) {
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())
        .clearAndSetSemantics { contentDescription = if (revealed) "密码短语已显示，请在屏幕上核对" else "密码短语已隐藏" }) {
        val cell = 27.sp
        val cellDp = with(androidx.compose.ui.platform.LocalDensity.current) { cell.toDp() }
        val columns = (maxWidth / cellDp).toInt().coerceAtLeast(1)
        val rows = ((length + columns - 1) / columns).coerceAtLeast(1)
        Canvas(Modifier.fillMaxWidth().height(cellDp * rows)) {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.rgb(0x1a, 0x26, 0x43)
                textSize = 20.sp.toPx()
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val native = drawContext.canvas.nativeCanvas
            val step = cell.toPx()
            for (position in 0 until length) {
                val point = if (revealed) read(position, revision) else 0x2022
                if (point < 0 || point > 0x10ffff || point in 0xd800..0xdfff) continue
                val x = (position % columns) * step + 2.dp.toPx()
                val y = (position / columns) * step - paint.ascent() + 2.dp.toPx()
                val type = Character.getType(point)
                when {
                    point == 0x20 -> PublicGlyphBlocks.draw(native, paint, 0x2423, x, y)
                    point == 0x2423 || Character.isISOControl(point) || type == Character.FORMAT.toInt() || type == Character.SPACE_SEPARATOR.toInt() || type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt() || type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() -> {
                        // A public marker and individually selected public hex digits expose no secret String.
                        paint.textSize = 6.sp.toPx()
                        native.drawText("U+", x, y - 8.sp.toPx(), paint)
                        val digits = if (point > 0xffff) 6 else 4
                        for (digit in 0 until digits) {
                            val nibble = (point ushr ((digits - digit - 1) * 4)) and 15
                            native.drawText("0123456789ABCDEF", nibble, nibble + 1, x + digit * ((step - 4.dp.toPx()) / digits), y, paint)
                        }
                        paint.textSize = 20.sp.toPx()
                    }
                    else -> PublicGlyphBlocks.draw(native, paint, point, x, y)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PassphraseDotsCard(length: Int) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(AppShape.Inset)
            .background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Inset)
            .heightIn(min = 56.dp, max = 128.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .clearAndSetSemantics { contentDescription = "已输入 $length 个字符" },
        contentAlignment = Alignment.Center,
    ) {
        if (length == 0) {
            Text(
                "未输入 · 0 个字符",
                style = AppText.Secondary,
                color = TextTertiary,
                textAlign = TextAlign.Center,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                repeat(length) {
                    Box(
                        Modifier
                            .size(width = 24.dp, height = 30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xfff5f7fa)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(Modifier.size(10.dp)) {
                            drawCircle(color = TextPrimary, radius = 3.5.dp.toPx())
                        }
                    }
                }
            }
        }
    }
}

/** 4-column canvas review grid: each slot reads one scalar on demand without exposing strings. */
@Composable internal fun PassphraseReviewGrid(
    length: Int,
    revision: ULong,
    revealed: Boolean,
    read: (Int, ULong) -> Int,
) {
    val rows = ((length + 3) / 4).coerceAtLeast(1)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in 0 until rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (col in 0 until 4) {
                    val position = row * 4 + col
                    if (position < length) {
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xfff5f7fa))
                                .padding(vertical = 7.dp, horizontal = 4.dp)
                                .clearAndSetSemantics {
                                    contentDescription = if (revealed) "第 ${position + 1} 位字符已显示" else "第 ${position + 1} 位字符已隐藏"
                                },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("第 ${position + 1} 位", style = AppText.Caption, color = TextSecondary)
                            Canvas(Modifier.fillMaxWidth().height(22.dp)) {
                                val point = if (revealed) read(position, revision) else 0x2022
                                if (point in 0..0x10ffff && point !in 0xd800..0xdfff) {
                                    val native = drawContext.canvas.nativeCanvas
                                    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                        color = android.graphics.Color.rgb(0x0f, 0x17, 0x2a)
                                        textSize = 15.sp.toPx()
                                        typeface = android.graphics.Typeface.MONOSPACE
                                    }
                                    val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
                                    val type = Character.getType(point)
                                    when {
                                        point == 0x2022 -> drawCircle(
                                            color = TextPrimary,
                                            radius = 3.2.dp.toPx(),
                                            center = center,
                                        )
                                        point == 0x20 -> {
                                            val w = paint.measureText("\u2423")
                                            PublicGlyphBlocks.draw(native, paint, 0x2423, ((size.width - w) / 2f).coerceAtLeast(0f), y)
                                        }
                                        point == 0x2423 || Character.isISOControl(point) ||
                                            type == Character.FORMAT.toInt() || type == Character.SPACE_SEPARATOR.toInt() ||
                                            type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                                            type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() ||
                                            type == Character.ENCLOSING_MARK.toInt() -> {
                                            paint.textSize = 9.sp.toPx()
                                            paint.textAlign = android.graphics.Paint.Align.CENTER
                                            val digits = if (point > 0xffff) 6 else 4
                                            val hexStartX = (size.width - digits * 5.5.dp.toPx()) / 2f
                                            paint.textAlign = android.graphics.Paint.Align.LEFT
                                            native.drawText("U+", (hexStartX - 11.dp.toPx()).coerceAtLeast(1.dp.toPx()), y, paint)
                                            for (digit in 0 until digits) {
                                                val nibble = (point ushr ((digits - digit - 1) * 4)) and 15
                                                native.drawText("0123456789ABCDEF", nibble, nibble + 1, hexStartX + digit * 5.5.dp.toPx(), y, paint)
                                            }
                                        }
                                        else -> {
                                            val glyphWidth = paint.measureText("M")
                                            PublicGlyphBlocks.draw(native, paint, point, ((size.width - glyphWidth) / 2f).coerceAtLeast(2.dp.toPx()), y)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
