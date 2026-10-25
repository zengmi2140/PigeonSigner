package org.oms.signer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Ink = Color(0xff222222)
internal val Mid = Color(0xff666666)
internal val Faint = Color(0xff999999)
internal val Hair = Color(0xffe6e6e6)
internal val Soft = Color(0xfff3f3f3)
private val Disabled = Color(0xffd6d6d6)

internal val LocalPageScroll = staticCompositionLocalOf<ScrollState> { error("page scroll missing") }
/** Height available to the current page, used to keep QR codes fully on screen. */
internal val LocalViewport = compositionLocalOf { 600.dp }

/**
 * Standard page: scrolling body, primary actions pinned at the bottom. Short windows (landscape)
 * fold the actions into the scroll so nothing is clipped.
 */
@Composable internal fun Page(
    foot: @Composable ColumnScope.() -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = LocalPageScroll.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 460.dp
        CompositionLocalProvider(LocalViewport provides maxHeight) {
            if (compact) {
                Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 22.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    body()
                    Spacer(Modifier.height(4.dp))
                    foot()
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 22.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
                    Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 10.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp), content = foot)
                }
            }
        }
    }
}

@Composable internal fun qrSize(): Dp = minOf(280.dp, LocalViewport.current - 40.dp).coerceAtLeast(120.dp)

@Composable internal fun Title(text: String) {
    Text(text, Modifier.padding(top = 10.dp), fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, color = Ink)
}
@Composable internal fun Sub(text: String) { Text(text, fontSize = 15.sp, lineHeight = 22.sp, color = Mid) }
@Composable internal fun Tiny(text: String, center: Boolean = false, mono: Boolean = false) {
    Text(text, if (center) Modifier.fillMaxWidth() else Modifier, fontSize = 12.5.sp, lineHeight = 19.sp, color = Mid,
        textAlign = if (center) TextAlign.Center else null, fontFamily = if (mono) FontFamily.Monospace else null)
}
@Composable internal fun Label(text: String) {
    Text(text, Modifier.padding(top = 8.dp), fontSize = 12.sp, color = Faint, fontWeight = FontWeight.SemiBold)
}
@Composable internal fun Mono(text: String, size: TextUnit = 14.sp, bold: Boolean = false) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = size, fontWeight = if (bold) FontWeight.Bold else null, color = Ink)
}
@Composable internal fun Fingerprint(text: String) {
    Text(text, Modifier.padding(top = 6.dp), fontFamily = FontFamily.Monospace, fontSize = 38.sp, lineHeight = 44.sp,
        fontWeight = FontWeight.Bold, letterSpacing = 2.sp, color = Ink)
}

private val buttonShape = RoundedCornerShape(14.dp)

@Composable internal fun Primary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 54.dp).describe(description), enabled, shape = buttonShape,
        colors = ButtonDefaults.buttonColors(containerColor = Ink, contentColor = Color.White,
            disabledContainerColor = Disabled, disabledContentColor = Color.White)) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}
@Composable internal fun Ghost(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.fillMaxWidth().heightIn(min = 54.dp).describe(description), enabled, shape = buttonShape,
        border = BorderStroke(1.5.dp, if (enabled) Ink else Hair)) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) Ink else Line)
    }
}
@Composable internal fun Quiet(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    TextButton(onClick, Modifier.fillMaxWidth().heightIn(min = 44.dp).describe(description), enabled) {
        Text(text, fontSize = 14.5.sp, color = if (enabled) Mid else Line)
    }
}
internal val Line = Color(0xffbbbbbb)

/** Small soft button for compact control rows (QR density, keyboard functions). */
@Composable internal fun Chip(text: String, modifier: Modifier = Modifier, selected: Boolean = false, enabled: Boolean = true,
    description: String? = null, onClick: () -> Unit) {
    Button(onClick, modifier.heightIn(min = 42.dp).describe(description), enabled, shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (selected) Ink else Soft, contentColor = if (selected) Color.White else Ink,
            disabledContainerColor = Soft, disabledContentColor = Line),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
        Text(text, fontSize = 13.sp, maxLines = 1)
    }
}

private fun Modifier.describe(description: String?): Modifier =
    if (description == null) this else semantics { contentDescription = description }

@Composable internal fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Soft).padding(3.dp)) {
        for ((index, option) in options.withIndex()) {
            val on = index == selected
            Box(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(10.dp))
                .background(if (on) Color.White else Soft)
                .clickable(enabled = enabled && !on, role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center) {
                Text(option, fontSize = 14.sp, color = if (on) Ink else Mid, fontWeight = if (on) FontWeight.SemiBold else null)
            }
        }
    }
}

/**
 * Address in space-separated 4-character groups counted from the start, with exactly the first and
 * last 8 characters bold; semantics expose the exact address without the display spaces.
 */
@Composable internal fun GroupedAddress(address: String, modifier: Modifier = Modifier, size: TextUnit = 14.sp, center: Boolean = false) {
    val text = remember(address) {
        buildAnnotatedString {
            address.forEachIndexed { index, char ->
                if (index > 0 && index % 4 == 0) append(' ')
                if (index < 8 || index >= address.length - 8) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(char) }
                else append(char)
            }
        }
    }
    Text(text, modifier.clearAndSetSemantics { this.text = AnnotatedString(address) }, fontFamily = FontFamily.Monospace,
        fontSize = size, lineHeight = size * 1.6f, color = Ink, textAlign = if (center) TextAlign.Center else null)
}

@Composable internal fun KeyValue(label: String, value: String, mono: Boolean = true) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, fontSize = 14.5.sp, color = Mid)
            Text(value, Modifier.weight(1f), fontSize = 14.sp, color = Ink, textAlign = TextAlign.End,
                fontFamily = if (mono) FontFamily.Monospace else null)
        }
        Divider()
    }
}
@Composable internal fun Divider() { Box(Modifier.fillMaxWidth().height(1.dp).background(Hair)) }

enum class Mark { OK, BAD, ALERT }
@Composable internal fun BigMark(mark: Mark) {
    val ok = mark == Mark.OK
    Box(Modifier.padding(top = 24.dp).size(72.dp).clip(CircleShape).background(if (ok) Ink else Color.White)
        .then(if (ok) Modifier else Modifier.border(3.dp, Ink, CircleShape)), contentAlignment = Alignment.Center) {
        Text(when (mark) { Mark.OK -> "✓"; Mark.BAD -> "✕"; Mark.ALERT -> "!" }, fontSize = 32.sp,
            fontWeight = FontWeight.Bold, color = if (ok) Color.White else Ink)
    }
}

/** One-line notice with expandable full text; used for mandatory but secondary disclosures. */
@Composable internal fun Disclosure(summary: String, details: List<String>) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(summary, Modifier.weight(1f, fill = false), fontSize = 12.5.sp, lineHeight = 19.sp, color = Mid, textAlign = TextAlign.Center)
            TextButton(onClick = { open = !open }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (open) "收起" else "详情", fontSize = 12.5.sp, color = Ink, textDecoration = TextDecoration.Underline)
            }
        }
        if (open) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Soft).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (line in details) Text(line, fontSize = 12.5.sp, lineHeight = 20.sp, color = Mid)
        }
    }
}

@Composable internal fun ListRow(icon: IconKind, title: String, subtitle: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Column {
        // The title is the accessible name so the row is found by its label, not "title, subtitle".
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = title }.padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Soft), contentAlignment = Alignment.Center) {
                Icon(icon, if (enabled) Ink else Line)
            }
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = if (enabled) Ink else Line)
                subtitle?.let { Text(it, fontSize = 12.5.sp, color = Mid) }
            }
            Text("›", fontSize = 20.sp, color = Faint)
        }
        Divider()
    }
}

@Composable internal fun ModeCard(title: String, detail: String, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).border(1.5.dp, Hair, RoundedCornerShape(18.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = "$title，$detail" }.padding(18.dp)) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = if (enabled) Ink else Line)
        Text(detail, fontSize = 13.5.sp, color = if (enabled) Mid else Line)
    }
}

@Composable internal fun Progress(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Soft)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Ink))
    }
}

/** In-window bottom sheet; stays under the activity's FLAG_SECURE, unlike a dialog window. */
@Composable internal fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0x59000000))
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(Color.White)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .verticalScroll(rememberScrollState())
            .padding(start = 22.dp, end = 22.dp, top = 10.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(40.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(Hair))
            content()
        }
    }
}

enum class IconKind { SCAN, LIST, QR, SETTINGS }
@Composable internal fun Icon(kind: IconKind, color: Color = Ink, size: Dp = 20.dp) {
    Canvas(Modifier.size(size)) {
        val u = this.size.width / 20f
        val stroke = Stroke(width = 1.7f * u)
        when (kind) {
            IconKind.SCAN -> scanIcon(u, color)
            IconKind.LIST -> for (y in listOf(5f, 10f, 15f)) drawLine(color, Offset(3 * u, y * u), Offset((if (y == 15f) 12f else 17f) * u, y * u), 1.7f * u)
            IconKind.QR -> {
                for ((x, y) in listOf(1.5f to 1.5f, 12f to 1.5f, 1.5f to 12f)) drawRoundRect(color, Offset(x * u, y * u), Size(6.5f * u, 6.5f * u), CornerRadius(u), style = stroke)
                drawRect(color, Offset(12f * u, 12f * u), Size(2.5f * u, 2.5f * u))
                drawRect(color, Offset(15.5f * u, 15.5f * u), Size(2.5f * u, 2.5f * u))
            }
            IconKind.SETTINGS -> {
                drawCircle(color, 2.8f * u, Offset(10 * u, 10 * u), style = stroke)
                for (angle in 0 until 8) {
                    val r = Math.toRadians(angle * 45.0)
                    val c = Math.cos(r).toFloat(); val s = Math.sin(r).toFloat()
                    drawLine(color, Offset((10 + 5.5f * c) * u, (10 + 5.5f * s) * u), Offset((10 + 8f * c) * u, (10 + 8f * s) * u), 1.7f * u)
                }
            }
        }
    }
}
private fun DrawScope.scanIcon(u: Float, color: Color) {
    val w = 1.7f * u
    for ((x, y) in listOf(2f to 2f, 18f to 2f, 2f to 18f, 18f to 18f)) {
        val dx = if (x < 10) 4f else -4f; val dy = if (y < 10) 4f else -4f
        drawLine(color, Offset(x * u, y * u), Offset((x + dx) * u, y * u), w)
        drawLine(color, Offset(x * u, y * u), Offset(x * u, (y + dy) * u), w)
    }
    drawLine(color, Offset(5 * u, 10 * u), Offset(15 * u, 10 * u), w)
}
