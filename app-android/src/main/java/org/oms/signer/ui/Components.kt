package org.oms.signer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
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
import androidx.compose.ui.res.painterResource
import org.oms.signer.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 1. Core warm paper and dark navy ink palette
private val ContentGap = 8.dp

internal val PaperColor = Color(0xfff6f1e6)         // Warm beige paper background
internal val PaperWhite = Color(0xfffcfaf5)         // Clean warm paper card white
internal val DeepInk = Color(0xff0f1830)            // Official website deep navy ink
internal val Ink = Color(0xff1a2643)                // Main text ink
internal val Mid = Color(0xff5e6878)                // Secondary / muted text
internal val Faint = Color(0xff8a8d91)              // Light annotation / placeholder
internal val Line = Color(0xffd8d2c5)               // Subtle border and separator line
internal val Hair = Color(0xffe4dbcb)               // Very fine divider line
internal val Soft = Color(0xffece7dc)               // Soft control surface background
internal val Disabled = Color(0xffd7d5ce)           // Disabled button container
internal val DisabledText = Color(0xff8e9297)       // Disabled button text

// 2. Airmail and status distinctive tones
internal val AirmailRed = Color(0xffd0473f)         // Airmail stripe red
internal val AirmailBlue = Color(0xff3a6fb5)        // Airmail stripe blue
internal val OfflineGreen = Color(0xff2c705e)       // Offline badge green
internal val OfflineBg = Color(0xffdcefe7)          // Offline badge background
internal val SignetOchre = Color(0xffa8721a)        // Signet network ochre yellow
internal val SignetBg = Color(0xfff7ead0)           // Signet banner background
internal val SignetBannerBorder = Color(0xffeed5a2) // Signet banner bottom border

internal val LocalPageScroll = staticCompositionLocalOf<ScrollState> { error("page scroll missing") }
/** Height available to the current page, used to keep QR codes fully on screen. */
internal val LocalViewport = compositionLocalOf { 600.dp }
/** Preference for reduced motion (respects system accessibility settings / battery). */
internal val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * Standard page: warm paper background, scrolling body, primary actions pinned at the bottom.
 * Short windows (landscape) fold the actions into the scroll so nothing is clipped.
 */
@Composable internal fun Page(
    modifier: Modifier = Modifier,
    spacing: Dp = ContentGap,
    head: (@Composable ColumnScope.() -> Unit)? = null,
    foot: @Composable ColumnScope.() -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = LocalPageScroll.current
    BoxWithConstraints(modifier.fillMaxSize().paperSurface()) {
        val compact = maxHeight < 460.dp
        CompositionLocalProvider(LocalViewport provides maxHeight) {
            Column(Modifier.fillMaxSize()) {
            if (head != null) Column(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 8.dp), content = head)
            if (compact) {
                Column(
                    Modifier
                        .weight(1f).fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(horizontal = 26.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(spacing)
                ) {
                    body()
                    Spacer(Modifier.height(4.dp))
                    foot()
                }
            } else {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        CompositionLocalProvider(LocalViewport provides maxHeight) {
                            Column(
                                Modifier.fillMaxSize().verticalScroll(scroll)
                                    .padding(horizontal = 26.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(spacing),
                                content = body
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PaperColor)
                            .padding(start = 26.dp, end = 26.dp, top = 8.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        content = foot
                    )
                }
            }
            }
        }
    }
}

@Composable internal fun qrSize(reservedHeight: Dp = 40.dp): Dp =
    minOf(280.dp, LocalViewport.current - reservedHeight).coerceAtLeast(120.dp)

/** Category / section kicker tag in uppercase monospace (e.g. CARD SETUP, YOUR WALLET). */
@Composable internal fun Kicker(text: String, modifier: Modifier = Modifier, color: Color = Color(0xffb8352e)) {
    Text(
        text = text.uppercase(),
        modifier = modifier.padding(top = 4.dp, bottom = 2.dp),
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.75.sp,
        color = color
    )
}

@Composable internal fun Title(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.Serif,
        color = DeepInk
    )
}

@Composable internal fun Sub(text: String, modifier: Modifier = Modifier) {
    Text(text = text, modifier = modifier, fontSize = 14.sp, lineHeight = 21.sp, color = Mid)
}

@Composable internal fun Tiny(text: String, modifier: Modifier = Modifier, center: Boolean = false, mono: Boolean = false) {
    Text(
        text = text,
        modifier = if (center) modifier.fillMaxWidth() else modifier,
        fontSize = 11.5.sp,
        lineHeight = 17.5.sp,
        color = Mid,
        textAlign = if (center) TextAlign.Center else null,
        fontFamily = if (mono) FontFamily.Monospace else null
    )
}

@Composable internal fun Label(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(top = 6.dp),
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 0.5.sp,
        color = Faint,
        fontWeight = FontWeight.SemiBold
    )
}

@Composable internal fun Mono(text: String, size: TextUnit = 13.5.sp, bold: Boolean = false, color: Color = Ink) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        fontWeight = if (bold) FontWeight.Bold else null,
        color = color
    )
}

@Composable internal fun Fingerprint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
        modifier = modifier.padding(vertical = 10.dp).fillMaxWidth().semantics { contentDescription = text },
        fontFamily = FontFamily.Monospace,
        fontSize = 36.sp,
        lineHeight = 44.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 3.sp,
        textAlign = TextAlign.Center,
        color = DeepInk
    )
}

private val pillShape = RoundedCornerShape(24.dp)

@Composable internal fun Primary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).describe(description),
        enabled = enabled,
        shape = pillShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = DeepInk,
            contentColor = Color.White,
            disabledContainerColor = Disabled,
            disabledContentColor = DisabledText
        )
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun Ghost(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).describe(description),
        enabled = enabled,
        shape = pillShape,
        border = BorderStroke(1.dp, if (enabled) Color(0xffa9b0b6) else Hair),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (enabled) Ink else Line)
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun Quiet(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp).describe(description),
        enabled = enabled
    ) {
        Text(text, fontSize = 13.5.sp, color = if (enabled) Mid else Line)
    }
}

/** Small control chip (e.g. QR density toggles, mode selections). */
@Composable internal fun Chip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    description: String? = null,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 38.dp).describe(description),
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) DeepInk else Color.Transparent,
            contentColor = if (selected) Color.White else Ink,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Line
        ),
        border = if (selected) null else BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
    }
}

private fun Modifier.describe(description: String?): Modifier =
    if (description == null) this else semantics { contentDescription = description }

@Composable internal fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xffe8e1d3)).padding(3.dp)) {
        for ((index, option) in options.withIndex()) {
            val on = index == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (on) PaperWhite else Color.Transparent)
                    .then(if (on) Modifier.border(0.5.dp, Line, RoundedCornerShape(8.dp)) else Modifier)
                    .clickable(enabled = enabled && !on, role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    option,
                    fontSize = 13.sp,
                    color = if (on) DeepInk else Color(0xff78828f),
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

/**
 * Address in space-separated 4-character groups counted from the start, with exactly the first and
 * last 8 characters bold; semantics expose the exact address without the display spaces.
 */
@Composable internal fun GroupedAddress(address: String, modifier: Modifier = Modifier, size: TextUnit = 13.5.sp, center: Boolean = false) {
    val text = remember(address) {
        buildAnnotatedString {
            address.forEachIndexed { index, char ->
                if (index > 0 && index % 4 == 0) append(' ')
                if (index < 8 || index >= address.length - 8) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(char) }
                else append(char)
            }
        }
    }
    Text(
        text,
        modifier.clearAndSetSemantics { this.text = AnnotatedString(address) },
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        lineHeight = size * 1.6f,
        color = Ink,
        textAlign = if (center) TextAlign.Center else null
    )
}

@Composable internal fun KeyValue(label: String, value: String, mono: Boolean = true) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, fontSize = 14.sp, color = Mid)
            Text(value, Modifier.weight(1f), fontSize = 13.5.sp, color = DeepInk, textAlign = TextAlign.End,
                fontFamily = if (mono) FontFamily.Monospace else null)
        }
        Divider()
    }
}

@Composable internal fun Divider() { Box(Modifier.fillMaxWidth().height(1.dp).background(Line)) }

enum class Mark { OK, BAD, ALERT, PAUSE }
@Composable internal fun BigMark(mark: Mark) {
    RoundIllustration(when (mark) { Mark.OK -> "✓"; Mark.BAD, Mark.ALERT -> "!"; Mark.PAUSE -> "Ⅱ" }, success = mark == Mark.OK, danger = mark == Mark.BAD || mark == Mark.ALERT)
}

/** One-line notice with expandable full text; used for mandatory but secondary disclosures. */
@Composable internal fun Disclosure(summary: String, details: List<String>, dropdown: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (dropdown) TextButton(onClick = { open = !open }) {
            Text("$summary ${if (open) "⌃" else "⌄"}", fontSize = 12.5.sp, color = Mid)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Text(summary, Modifier.weight(1f, fill = false), fontSize = 12.5.sp, lineHeight = 19.sp, color = Mid, textAlign = TextAlign.Center)
            TextButton(onClick = { open = !open }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (open) "收起" else "详情", fontSize = 12.5.sp, color = DeepInk, textDecoration = TextDecoration.Underline)
            }
        }
        if (open) Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(PaperWhite)
                .border(1.dp, Line, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (line in details) Text(line, fontSize = 12.sp, lineHeight = 18.sp, color = Mid)
        }
    }
}

@Composable internal fun ListRow(icon: IconKind, title: String, subtitle: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = title }
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(11.dp)).background(Soft).border(1.dp, Line, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, if (enabled) DeepInk else Line)
            }
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (enabled) DeepInk else Line)
                subtitle?.let { Text(it, fontSize = 12.sp, color = Mid) }
            }
            Text("›", fontSize = 20.sp, color = Faint)
        }
        Divider()
    }
}

/** Original prototype row; a missing callback makes it a numbered explanatory step. */
@Composable internal fun SymbolRow(symbol: String, title: String, detail: String,
    enabled: Boolean = true, onClick: (() -> Unit)? = null) {
    Column {
        Row(Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .semantics { contentDescription = title }.padding(vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ModeIcon(symbol, enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) Ink else Faint)
                Text(detail, fontSize = 12.sp, lineHeight = 18.sp, color = Mid)
            }
            if (onClick != null) Text("›", fontSize = 20.sp, color = Faint)
        }
        Divider()
    }
}

@Composable internal fun PhaseSteps(active: Int, total: Int = 3) {
    Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(total) { index ->
            Box(Modifier.size(width = 27.dp, height = 3.dp).clip(RoundedCornerShape(3.dp))
                .background(if (index < active) Color(0xffb84e43) else Line))
        }
    }
}

@Composable internal fun RoundIllustration(symbol: String, success: Boolean = false, danger: Boolean = false) {
    Box(Modifier.fillMaxWidth().padding(top = 30.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(148.dp).clip(CircleShape).background(Color(0xffe5ebdf)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(118.dp).clip(CircleShape)
                .background(if (success) Color(0xffe1f0e5) else if (danger) Color(0xfff7e8e2) else Color(0xfff7f8f2))
                .border(1.dp, Color(0xffaebec5), CircleShape), contentAlignment = Alignment.Center) {
                Text(symbol, fontSize = 42.sp, color = if (success) OfflineGreen else if (danger) Color(0xffb14e45) else Color(0xff426479))
            }
        }
    }
}

@Composable internal fun ModeCard(
    title: String,
    detail: String,
    enabled: Boolean,
    badge: String? = null,
    icon: String? = null,
    appIcon: IconKind? = null,
    accented: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (enabled) PaperWhite else Color(0xfff1efeb))
            .then(if (enabled) Modifier.border(if (accented) 2.dp else 1.dp,
                if (accented) Color(0xffb4c9e8) else Line, RoundedCornerShape(16.dp)) else Modifier.drawBehind {
                drawRoundRect(Color(0xffd9d9d9), cornerRadius = CornerRadius(16.dp.toPx()),
                    style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))))
            })
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$detail" }
            .padding(horizontal = 18.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        icon?.let { ModeIcon(it, enabled) }
        appIcon?.let {
            Box(Modifier.size(45.dp).clip(RoundedCornerShape(14.dp)).background(Soft)
                .border(1.dp, Line, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { Icon(it) }
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, Modifier.weight(1f, fill = false), fontSize = 17.sp, lineHeight = 23.sp,
                    fontWeight = FontWeight.Bold, color = if (enabled) DeepInk else Mid)
                badge?.let {
                    Text(
                        it,
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (enabled) OfflineBg else Color(0xffe7e9eb))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) OfflineGreen else Mid
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(detail, fontSize = 12.sp, lineHeight = 18.sp, color = Mid)
        }
        Text(
            if (enabled) "›" else "HOLD",
            fontSize = if (enabled) 20.sp else 11.sp,
            fontFamily = if (enabled) null else FontFamily.Monospace,
            fontWeight = if (enabled) FontWeight.Normal else FontWeight.Bold,
            color = if (enabled) Color(0xff84909e) else Color(0xffa3adc2)
        )
    }
}

@Composable internal fun Progress(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Soft)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(DeepInk))
    }
}

/** In-window bottom sheet; stays under the activity's FLAG_SECURE, unlike a dialog window. */
@Composable internal fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color(0x59000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(PaperWhite)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(start = 26.dp, end = 26.dp, top = 10.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(40.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(Line))
            content()
        }
    }
}

/**
 * Striped airmail pattern modifier. Draws repeating 45-degree diagonal stripes of
 * AirmailRed (7dp), PaperWhite (5dp), AirmailBlue (7dp), and PaperWhite (5dp).
 */
internal fun Modifier.airmailStripes(): Modifier = this.drawBehind {
    val redPx = 7.dp.toPx()
    val white1Px = 5.dp.toPx()
    val bluePx = 7.dp.toPx()
    val white2Px = 5.dp.toPx()

    val maxExtent = (maxOf(size.width, size.height) * 2.5f)

    rotate(-45f, center) {
        var x = -maxExtent
        while (x < maxExtent) {
            drawRect(AirmailRed, Offset(x, -maxExtent), Size(redPx, maxExtent * 2))
            x += redPx
            drawRect(PaperWhite, Offset(x, -maxExtent), Size(white1Px, maxExtent * 2))
            x += white1Px
            drawRect(AirmailBlue, Offset(x, -maxExtent), Size(bluePx, maxExtent * 2))
            x += bluePx
            drawRect(PaperWhite, Offset(x, -maxExtent), Size(white2Px, maxExtent * 2))
            x += white2Px
        }
    }
}

/**
 * Standard airmail frame for QR codes and envelopes.
 * INVARIANT: Inner padding is enforced at >= 12.dp with pure white background so stripes
 * NEVER intrude into the 4-module quiet zone of QR codes.
 */
@Composable internal fun AirmailFrame(
    modifier: Modifier = Modifier,
    innerPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .airmailStripes()
            .padding(6.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(Color.White)
            .padding(innerPadding),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

/** Card with subtle paper-white background and light line border. */
@Composable internal fun SubtleCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(PaperWhite)
            .border(1.dp, Line, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

enum class HintKind { WARNING, DANGER, INFO }

/**
 * Non-intrusive disclosure/hint card. Important summaries are always shown;
 * technical reasons or recovery actions expand on user request.
 */
@Composable internal fun HintCard(
    message: String,
    modifier: Modifier = Modifier,
    details: List<String> = emptyList(),
    kind: HintKind = HintKind.WARNING
) {
    val (bg, border, textCol) = when (kind) {
        HintKind.WARNING -> Triple(Color(0xfff4e6cc), Color(0xffead8bb), Color(0xff765833))
        HintKind.DANGER -> Triple(Color(0xfff9e6e0), Color(0xffefd0c8), Color(0xff97463d))
        HintKind.INFO -> Triple(Color(0xffe9eef3), Color(0xffd3dfe9), Color(0xff405b74))
    }
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(buildAnnotatedString {
            append(message)
            if (details.isNotEmpty()) {
                append(" ")
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline)) {
                    append(if (expanded) "收起" else "查看详情")
                }
            }
        }, modifier = if (details.isNotEmpty()) Modifier.clickable(role = Role.Button) { expanded = !expanded } else Modifier,
            fontSize = 12.sp, lineHeight = 18.sp, color = textCol)
        if (expanded && details.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            for (line in details) {
                Text(line, fontSize = 11.5.sp, lineHeight = 17.sp, color = textCol)
            }
        }
    }
}

/** Status pill badge (e.g. "● 离线", "● SIGNET 测试网", "已核验"). */
@Composable internal fun StatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = OfflineGreen,
    backgroundColor: Color = OfflineBg,
    borderColor: Color? = null
) {
    Text(
        text = text,
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(backgroundColor)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, RoundedCornerShape(20.dp)) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        color = color,
        maxLines = 1
    )
}

/** Small messenger line indicator: "信鸽正在送信" / "信鸽正在收信". */
@Composable internal fun PigeonMessenger(
    text: String,
    modifier: Modifier = Modifier,
    large: Boolean = false
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        PigeonArt(Modifier.size(width = if (large) 76.dp else 46.dp, height = if (large) 56.dp else 34.dp), flying = true)
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = 11.sp, color = Color(0xff9c7770))
    }
}

internal fun Modifier.paperSurface(): Modifier = background(PaperColor).drawWithCache {
    val dots = Path()
    val step = 5.dp.toPx()
    var y = 0f
    while (y < size.height) {
        var x = 0f
        while (x < size.width) {
            val r = 0.45.dp.toPx()
            dots.addOval(androidx.compose.ui.geometry.Rect(x - r, y - r, x + r, y + r))
            x += step
        }
        y += step
    }
    onDrawBehind { drawPath(dots, Color(0xffab9271).copy(alpha = 0.10f)) }
}

@Composable internal fun ModeIcon(symbol: String, enabled: Boolean = true) {
    Box(Modifier.size(45.dp).clip(RoundedCornerShape(14.dp)).background(PaperWhite)
        .border(1.dp, Line, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        Text(symbol, color = if (enabled) Color(0xff2a5a9c) else Faint, fontSize = if (symbol.length > 1) 18.sp else 24.sp)
    }
}

@Composable internal fun PigeonArt(modifier: Modifier = Modifier, flying: Boolean = false) {
    val float = if (flying && !LocalReducedMotion.current) {
        val transition = rememberInfiniteTransition(label = "messenger flight")
        transition.animateFloat(-3f, 3f,
            infiniteRepeatable(tween(2400), RepeatMode.Reverse), label = "messenger drift")
    } else null
    Image(painterResource(R.drawable.pigeon_messenger), contentDescription = null,
        modifier = modifier.graphicsLayer { translationY = (float?.value ?: 0f) * density })
}

@Composable internal fun HomeMessenger() {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("选择你的\n签名方式", Modifier.weight(1f))
        PigeonArt(Modifier.size(width = 136.dp, height = 116.dp))
    }
}

@Composable internal fun CardTapScene() {
    val drift = if (!LocalReducedMotion.current) {
        val transition = rememberInfiniteTransition(label = "card placement")
        transition.animateFloat(38f, 0f, infiniteRepeatable(tween(2000), RepeatMode.Reverse), label = "card approach")
    } else null
    Box(Modifier.fillMaxWidth().height(190.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 84.dp, height = 144.dp).border(2.dp, Line, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center) {
            Text("NFC", color = Mid, fontSize = 12.sp)
        }
        Box(Modifier.size(width = 88.dp, height = 56.dp)
            .graphicsLayer { translationX = (drift?.value ?: 12f) * density; rotationZ = -12f }
            .clip(RoundedCornerShape(8.dp)).background(DeepInk).border(1.dp, AirmailBlue, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center) {
            Text("▣", color = PaperWhite, fontSize = 24.sp)
        }
    }
}

enum class IconKind { SCAN, LIST, QR, SETTINGS, AIRPLANE, WIFI, BLUETOOTH }
@Composable internal fun Icon(kind: IconKind, color: Color = Ink, size: Dp = 20.dp) {
    Canvas(Modifier.size(size)) {
        val u = this.size.width / 20f
        val stroke = Stroke(width = 1.7f * u)
        when (kind) {
            IconKind.AIRPLANE -> {
                val plane = Path().apply {
                    moveTo(10*u, 1*u)
                    cubicTo(10.8f*u, 1*u, 11.3f*u, 1.6f*u, 11.3f*u, 2.5f*u)
                    lineTo(11.3f*u, 7*u); lineTo(18*u, 11*u); lineTo(18*u, 13*u)
                    lineTo(11.3f*u, 10.8f*u); lineTo(11.3f*u, 15.5f*u)
                    lineTo(14*u, 17*u); lineTo(14*u, 18.5f*u); lineTo(10*u, 17.4f*u)
                    lineTo(6*u, 18.5f*u); lineTo(6*u, 17*u); lineTo(8.7f*u, 15.5f*u)
                    lineTo(8.7f*u, 10.8f*u); lineTo(2*u, 13*u); lineTo(2*u, 11*u)
                    lineTo(8.7f*u, 7*u); lineTo(8.7f*u, 2.5f*u)
                    cubicTo(8.7f*u, 1.6f*u, 9.2f*u, 1*u, 10*u, 1*u)
                    close()
                }
                drawPath(plane, color)
            }
            IconKind.WIFI -> {
                for ((left, top, diameter) in listOf(Triple(1f,3f,18f), Triple(4f,7f,12f), Triple(7f,11f,6f))) {
                    drawArc(color, 225f, 90f, false, Offset(left*u,top*u), Size(diameter*u,diameter*u),
                        style = Stroke(1.7f*u, cap = StrokeCap.Round))
                }
                drawCircle(color, 1.2f*u, Offset(10*u,16*u))
            }
            IconKind.BLUETOOTH -> {
                val bluetooth = Path().apply {
                    moveTo(5*u,5*u); lineTo(14*u,14*u); lineTo(10*u,18*u)
                    lineTo(10*u,2*u); lineTo(14*u,6*u); lineTo(5*u,15*u)
                }
                drawPath(bluetooth, color, style = Stroke(1.7f*u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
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
