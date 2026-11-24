package org.oms.signer.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ContentGap = 14.dp

/**
 * Standard page: warm paper background, scrolling body, primary actions pinned at the bottom.
 * Short windows (landscape) fold the actions into the scroll so nothing is clipped.
 */
@Composable internal fun Page(
    modifier: Modifier = Modifier,
    spacing: Dp = ContentGap,
    compactHeight: Dp = 460.dp,
    bodyModifier: Modifier = Modifier,
    centerBody: Boolean = false,
    head: (@Composable ColumnScope.() -> Unit)? = null,
    foot: @Composable ColumnScope.() -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = LocalPageScroll.current
    val latestFoot by rememberUpdatedState(foot)
    val movableFoot = remember {
        movableContentOf<ColumnScope> { scope ->
            with(scope) { latestFoot() }
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().background(PaperColor)) {
        val compact = maxHeight < compactHeight
        CompositionLocalProvider(LocalViewport provides maxHeight) {
            Column(Modifier.fillMaxSize()) {
                if (head != null) Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), content = head)
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    // Keep body() in one structural slot so IME height changes never dispose focused inputs.
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        CompositionLocalProvider(LocalViewport provides maxHeight) {
                            Column(
                                Modifier.fillMaxSize().verticalScroll(scroll).then(bodyModifier)
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                verticalArrangement = if (centerBody && !compact) Arrangement.Center else Arrangement.spacedBy(spacing),
                            ) {
                                body()
                                if (compact) {
                                    Spacer(Modifier.height(4.dp))
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        movableFoot(this)
                                    }
                                }
                            }
                        }
                    }
                    if (!compact) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(PaperColor)
                                .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            movableFoot(this)
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun qrSize(reservedHeight: Dp = 40.dp): Dp =
    minOf(280.dp, LocalViewport.current - reservedHeight).coerceAtLeast(120.dp)

@Composable internal fun Title(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontSize = 27.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
        color = DeepInk,
    )
}

@Composable internal fun Sub(text: String, modifier: Modifier = Modifier) {
    Text(text = text, modifier = modifier, fontSize = 14.sp, lineHeight = 21.sp, color = Mid)
}

@Composable internal fun Tiny(text: String, modifier: Modifier = Modifier, center: Boolean = false, mono: Boolean = false) {
    Text(
        text = text,
        modifier = if (center) modifier.fillMaxWidth() else modifier,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = Mid,
        textAlign = if (center) TextAlign.Center else null,
        fontFamily = if (mono) FontFamily.Monospace else null,
    )
}

@Composable internal fun Label(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(top = 6.dp),
        fontSize = 13.sp,
        fontFamily = FontFamily.SansSerif,
        letterSpacing = 0.sp,
        color = Faint,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable internal fun Mono(text: String, size: TextUnit = 13.5.sp, bold: Boolean = false, color: Color = Ink) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        fontWeight = if (bold) FontWeight.Bold else null,
        color = color,
    )
}

private val actionShape = RoundedCornerShape(12.dp)

@Composable internal fun Primary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = DeepInk,
            contentColor = Color.White,
            disabledContainerColor = Disabled,
            disabledContentColor = DisabledText,
        ),
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun Ghost(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        border = BorderStroke(1.dp, if (enabled) Color(0xffa9b0b6) else Hair),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (enabled) Ink else Line),
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun Quiet(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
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
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = RoundedCornerShape(9.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) DeepInk else Color.Transparent,
            contentColor = if (selected) Color.White else Ink,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Line,
        ),
        border = if (selected) null else BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            textAlign = TextAlign.Center,
        )
    }
}

private fun Modifier.describe(description: String?): Modifier =
    if (description == null) this else semantics { contentDescription = description }

@Composable internal fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Soft).padding(4.dp)) {
        for ((index, option) in options.withIndex()) {
            val on = index == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (on) PaperWhite else Color.Transparent)
                    .semantics { this.selected = on }
                    .clickable(enabled = enabled && !on, role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    fontSize = 14.sp,
                    color = if (on) DeepInk else Mid,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

/**
 * Address in space-separated 4-character groups counted from the start, with
 * no first/last emphasis; semantics expose the exact address without the display spaces.
 */
@Composable internal fun GroupedAddress(address: String, modifier: Modifier = Modifier, size: TextUnit = 13.5.sp, center: Boolean = false) {
    val text = remember(address) {
        buildAnnotatedString {
            address.forEachIndexed { index, char ->
                if (index > 0 && index % 4 == 0) append(' ')
                append(char)
            }
        }
    }
    Text(
        text,
        modifier.clearAndSetSemantics { this.text = AnnotatedString(address) },
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        lineHeight = size * 1.8f,
        color = Ink,
        textAlign = if (center) TextAlign.Center else null,
    )
}

@Composable internal fun KeyValue(label: String, value: String, mono: Boolean = true) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, fontSize = 14.sp, color = Mid)
            Text(
                value,
                Modifier.weight(1f),
                fontSize = 13.5.sp,
                color = DeepInk,
                textAlign = TextAlign.End,
                fontFamily = if (mono) FontFamily.Monospace else null,
            )
        }
    }
}

@Composable internal fun Divider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}

enum class Mark { OK, BAD, ALERT, PAUSE }

@Composable internal fun BigMark(mark: Mark) {
    RoundIllustration(
        when (mark) {
            Mark.OK -> "✓"
            Mark.BAD, Mark.ALERT -> "!"
            Mark.PAUSE -> "Ⅱ"
        },
        success = mark == Mark.OK,
        danger = mark == Mark.BAD || mark == Mark.ALERT,
    )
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
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (line in details) Text(line, fontSize = 12.sp, lineHeight = 18.sp, color = Mid)
        }
    }
}

@Composable internal fun ListRow(icon: IconKind, title: String, subtitle: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = title }.padding(vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Box(Modifier.size(35.dp), contentAlignment = Alignment.Center) {
            Icon(icon, if (enabled) AirmailBlue else Mid, size = 22.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) DeepInk else Mid)
            subtitle?.let { Text(it, fontSize = 13.sp, lineHeight = 20.sp, color = Mid) }
        }
        Icon(IconKind.CHEVRON, Mid, size = 18.dp)
    }
}

@Composable internal fun PhaseSteps(active: Int, total: Int = 3) {
    Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(total) { index ->
            Box(
                Modifier.size(width = 27.dp, height = 3.dp).clip(RoundedCornerShape(3.dp))
                    .background(if (index < active) Color(0xffb84e43) else Line),
            )
        }
    }
}

@Composable internal fun RoundIllustration(symbol: String, success: Boolean = false, danger: Boolean = false) {
    val color = if (success) OfflineGreen else if (danger) Color(0xff97463d) else AirmailBlue
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(80.dp).clip(RoundedCornerShape(18.dp))
                .background(if (danger) Color(0xfff9e6e0) else Soft),
            contentAlignment = Alignment.Center,
        ) {
            ModeIconSymbol(symbol, color, 34.dp)
        }
    }
}

@Composable private fun ModeIconSymbol(symbol: String, color: Color, size: Dp) {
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

@Composable internal fun ModeCard(
    title: String,
    detail: String,
    enabled: Boolean,
    badge: String? = null,
    icon: String? = null,
    appIcon: IconKind? = null,
    brandResource: Int? = null,
    accented: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (enabled) PaperWhite else Color(0xfff1efeb))
            .then(
                if (enabled) Modifier.border(
                    1.dp,
                    if (accented) Color(0xffb4c9e8) else Line,
                    RoundedCornerShape(14.dp),
                ) else Modifier.drawBehind {
                    drawRoundRect(
                        Color(0xffd9d9d9),
                        cornerRadius = CornerRadius(16.dp.toPx()),
                        style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
                    )
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$detail" }
            .heightIn(min = 104.dp)
            .padding(horizontal = 18.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        brandResource?.let {
            androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(it),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
        icon?.let { ModeIcon(it, enabled) }
        appIcon?.let {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Icon(it, AirmailBlue, size = 22.dp) }
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title,
                    Modifier.weight(1f, fill = false),
                    fontSize = 17.sp,
                    lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (enabled) DeepInk else Mid,
                )
                badge?.let {
                    Text(
                        it,
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (enabled) OfflineBg else Color(0xffe7e9eb))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) OfflineGreen else Mid,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(detail, fontSize = 13.sp, lineHeight = 20.sp, color = Mid)
        }
        if (enabled) Icon(IconKind.CHEVRON, Mid, size = 18.dp)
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
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "关闭面板",
                onClick = onDismiss,
            )
            .semantics { contentDescription = "关闭面板" },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(PaperWhite)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .heightIn(max = LocalViewport.current.coerceAtLeast(200.dp))
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(40.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(Line))
            content()
        }
    }
}

/** Card with subtle paper-white background and light line border. */
@Composable internal fun SubtleCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(PaperWhite)
            .border(1.dp, Line, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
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
    kind: HintKind = HintKind.WARNING,
    fontSize: TextUnit = 13.sp,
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
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(message, fontSize = fontSize, lineHeight = fontSize * 1.5f, color = textCol)
        if (details.isNotEmpty()) {
            TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                Text(if (expanded) "收起详情" else "查看详情", fontSize = 13.sp, color = textCol)
            }
        }
        if (expanded) for (line in details) {
            Text(line, fontSize = fontSize, lineHeight = fontSize * 1.5f, color = textCol)
        }
    }
}

/** Status pill badge (e.g. "● 离线", "● SIGNET 测试网", "已核验"). */
@Composable internal fun StatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = OfflineGreen,
    backgroundColor: Color = OfflineBg,
    borderColor: Color? = null,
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
        maxLines = 1,
    )
}
