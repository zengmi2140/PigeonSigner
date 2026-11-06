package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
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
