package org.oms.signer.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ContentGap = 14.dp
private val LocalSheet = staticCompositionLocalOf { false }

/**
 * Standard page: cool background, scrolling body, primary actions pinned at the bottom.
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

@Composable internal fun Title(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    val centered = center || LocalSheet.current
    Text(
        text = text,
        modifier = if (centered) modifier.fillMaxWidth() else modifier,
        style = AppText.H1,
        color = DeepInk,
        textAlign = if (centered) TextAlign.Center else null,
    )
}

@Composable internal fun Sub(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    val centered = center || LocalSheet.current
    Text(
        text = text,
        modifier = if (centered) modifier.fillMaxWidth() else modifier,
        style = AppText.Body,
        color = TextSecondary,
        textAlign = if (centered) TextAlign.Center else null,
    )
}

@Composable internal fun Tiny(text: String, modifier: Modifier = Modifier, center: Boolean = false, mono: Boolean = false) {
    Text(
        text = text,
        modifier = if (center) modifier.fillMaxWidth() else modifier,
        style = if (mono) AppText.Secondary.copy(fontFamily = FontFamily.Monospace) else AppText.Secondary,
        color = TextSecondary,
        textAlign = if (center) TextAlign.Center else null,
    )
}

@Composable internal fun Label(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(top = 6.dp),
        style = AppText.H2,
        color = DeepInk,
    )
}

@Composable internal fun Mono(text: String, size: TextUnit = 13.sp, bold: Boolean = false, color: Color = TextPrimary) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        lineHeight = size * 1.5f,
        fontWeight = if (bold) FontWeight.Bold else null,
        color = color,
    )
}

@Composable private fun actionModifier(): Modifier =
    if (LocalSheet.current) Modifier.widthIn(min = 152.dp) else Modifier.fillMaxWidth()

private val actionShape = AppShape.Pill
private const val ACTION_COOLDOWN_NS = 300_000_000L

@Composable
private fun rememberThrottledAction(onClick: () -> Unit): () -> Unit {
    val latestOnClick by rememberUpdatedState(onClick)
    val mountedAtNs = remember { System.nanoTime() }
    val lastClickNs = remember { longArrayOf(0L) }
    return remember {
        {
            val now = System.nanoTime()
            if (now - mountedAtNs >= ACTION_COOLDOWN_NS && now - lastClickNs[0] >= ACTION_COOLDOWN_NS) {
                lastClickNs[0] = now
                latestOnClick()
            }
        }
    }
}

@Composable internal fun Primary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val guardedClick = rememberThrottledAction(onClick)
    Button(
        onClick = guardedClick,
        modifier = actionModifier().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = DeepInk,
            contentColor = Color.White,
            disabledContainerColor = Disabled,
            disabledContentColor = DisabledText,
        ),
    ) {
        Text(text, style = AppText.BodyStrong)
    }
}

@Composable internal fun DangerPrimary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val guardedClick = rememberThrottledAction(onClick)
    Button(
        onClick = guardedClick,
        modifier = actionModifier().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = DangerFg,
            contentColor = Color.White,
            disabledContainerColor = Disabled,
            disabledContentColor = DisabledText,
        ),
    ) {
        Text(text, style = AppText.BodyStrong)
    }
}

@Composable internal fun Ghost(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = actionModifier().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        border = BorderStroke(1.dp, if (enabled) Color(0xffa9b0b6) else Hair),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (enabled) TextPrimary else Line),
    ) {
        Text(text, style = AppText.BodyStrong)
    }
}

@Composable internal fun DangerGhost(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = actionModifier().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = actionShape,
        border = BorderStroke(1.dp, if (enabled) DangerFg.copy(alpha = 0.5f) else Hair),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = DangerFg, disabledContentColor = DisabledText),
    ) {
        Text(text, style = AppText.BodyStrong)
    }
}

@Composable internal fun Quiet(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = actionModifier().heightIn(min = 48.dp).describe(description),
        enabled = enabled,
    ) {
        Text(text, style = AppText.Quiet, color = if (enabled) TextSecondary else DisabledText)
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
        shape = AppShape.Pill,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) DeepInk else Color.Transparent,
            contentColor = if (selected) Color.White else TextPrimary,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Line,
        ),
        border = if (selected) null else BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            style = if (selected) AppText.Caption.copy(fontWeight = FontWeight.SemiBold) else AppText.Caption,
            maxLines = 2,
            textAlign = TextAlign.Center,
        )
    }
}

private fun Modifier.describe(description: String?): Modifier =
    if (description == null) this else semantics { contentDescription = description }

@Composable internal fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(AppShape.Pill).background(Soft).padding(horizontal = 4.dp)) {
        for ((index, option) in options.withIndex()) {
            val on = index == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(AppShape.Pill)
                    .background(if (on) PaperWhite else Color.Transparent)
                    .semantics { this.selected = on }
                    .clickable(enabled = enabled && !on, role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    style = AppText.Secondary.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (on) DeepInk else Mid,
                )
            }
        }
    }
}

internal fun formatGroupedAddress(address: String): AnnotatedString = buildAnnotatedString {
    var groupIndex = 0
    var pos = 0
    while (pos < address.length) {
        if (pos > 0) append(' ')
        val end = minOf(pos + 4, address.length)
        val groupColor = if (groupIndex % 2 == 0) TextPrimary else TextSecondary
        withStyle(SpanStyle(color = groupColor)) {
            append(address.substring(pos, end))
        }
        groupIndex++
        pos = end
    }
}

internal fun shouldShowScannerRestart(scanPercent: Int, scanError: String?): Boolean =
    scanPercent > 0 || scanError != null

/**
 * Address in space-separated 4-character groups counted from the start, with
 * subtle odd/even color alternation (no bolding on first/last characters);
 * semantics expose the exact address without the display spaces.
 */
@Composable internal fun GroupedAddress(address: String, modifier: Modifier = Modifier, size: TextUnit = 13.sp, center: Boolean = false) {
    val text = remember(address) { formatGroupedAddress(address) }
    Text(
        text,
        modifier.clearAndSetSemantics { this.text = AnnotatedString(address) },
        fontFamily = FontFamily.Monospace,
        fontSize = size,
        lineHeight = size * 1.8f,
        textAlign = if (center) TextAlign.Center else null,
    )
}

@Composable internal fun KeyValue(label: String, value: String, mono: Boolean = true) {
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, style = AppText.Body, color = TextSecondary)
            Text(
                value,
                Modifier.weight(1f),
                style = if (mono) AppText.Secondary.copy(fontFamily = FontFamily.Monospace) else AppText.Secondary,
                color = DeepInk,
                textAlign = TextAlign.End,
            )
        }
    }
}

@Composable internal fun StackedMonoValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = AppText.Secondary, color = TextSecondary)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(AppShape.Control)
                .background(Soft)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                value,
                style = AppText.Secondary.copy(fontFamily = FontFamily.Monospace),
                color = TextPrimary,
            )
        }
    }
}

@Composable internal fun PaperTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    maxLength: Int = 24,
    placeholder: String = "",
    enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    val clamped = if (value.length > maxLength) value.take(maxLength) else value
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = AppText.Secondary, color = TextSecondary)
            Text("${clamped.length}/$maxLength", style = AppText.Caption, color = TextTertiary)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(AppShape.Control)
                .background(PaperWhite)
                .border(if (focused) 1.5.dp else 1.dp, if (focused) DeepInk else Line, AppShape.Control)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (clamped.isEmpty() && placeholder.isNotEmpty()) {
                    Text(placeholder, style = AppText.Body, color = TextTertiary)
                }
                BasicTextField(
                    value = clamped,
                    onValueChange = { next -> onValueChange(next.take(maxLength)) },
                    enabled = enabled,
                    singleLine = true,
                    textStyle = AppText.BodyStrong.copy(color = TextPrimary),
                    cursorBrush = SolidColor(DeepInk),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                )
            }
            if (clamped.isNotEmpty() && enabled) {
                Text(
                    "清空",
                    Modifier
                        .clip(AppShape.Small)
                        .clickable(role = Role.Button) { onValueChange("") }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    style = AppText.Caption,
                    color = TextSecondary,
                )
            }
        }
    }
}

@Composable internal fun Divider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}

/** 1dp separator that can start after a leading icon inside an inset grouped card. */
@Composable internal fun Hairline(indent: Dp = 0.dp) {
    Row(Modifier.fillMaxWidth()) {
        if (indent > 0.dp) Spacer(Modifier.width(indent))
        Box(Modifier.weight(1f).height(1.dp).background(Hair))
    }
}

enum class Mark { OK, BAD, ALERT, PAUSE }

@Composable internal fun BigMark(mark: Mark) {
    val (icon, kind) = when (mark) {
        Mark.OK -> IconKind.CHECK to HintKind.SUCCESS
        Mark.BAD -> IconKind.FORBIDDEN to HintKind.DANGER
        Mark.ALERT -> IconKind.WARNING to HintKind.DANGER
        Mark.PAUSE -> IconKind.PAUSE to HintKind.INFO
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        HeroBadge(icon, kind)
    }
}

@Composable internal fun DisclosureChevron(expanded: Boolean, color: Color = TextSecondary) {
    Box(Modifier.rotate(if (expanded) 90f else 0f)) {
        Icon(IconKind.CHEVRON, color, size = 16.dp)
    }
}

/** Important summaries stay visible when their secondary details are collapsed. */
@Composable internal fun Disclosure(
    summary: String,
    details: List<String>,
    @Suppress("UNUSED_PARAMETER") dropdown: Boolean = false,
    initiallyOpen: Boolean = false,
    strongTitle: Boolean = false,
) {
    var open by remember(summary, details) { mutableStateOf(initiallyOpen) }
    SubtleCard(
        spacing = 6.dp,
        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clip(AppShape.Control).clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = if (open) "已展开" else "已收起" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                summary, Modifier.weight(1f), style = AppText.Quiet,
                color = if (strongTitle) DeepInk else Color(0xff334155),
            )
            DisclosureChevron(open)
        }
        if (open) {
            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (line in details) Text(line, style = AppText.Secondary, color = TextSecondary)
            }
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
            Icon(icon, if (enabled) AirmailBlue else TextSecondary, size = if (icon == IconKind.PIGEON) 34.dp else 22.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = AppText.BodyStrong, color = if (enabled) DeepInk else TextSecondary)
            subtitle?.let { Text(it, style = AppText.Secondary, color = TextSecondary) }
        }
        Icon(IconKind.CHEVRON, TextSecondary, size = 18.dp)
    }
}

@Composable internal fun PhaseSteps(active: Int, total: Int = 3) {
    Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(total) { index ->
            Box(
                Modifier.size(width = 27.dp, height = 3.dp).clip(AppShape.Pill)
                    .background(if (index < active) SuccessFg else Line),
            )
        }
    }
}

@Composable internal fun RoundIllustration(symbol: String, success: Boolean = false, danger: Boolean = false) {
    val color = if (success) SuccessFg else if (danger) DangerFg else AirmailBlue
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(80.dp).clip(AppShape.Inset)
                .background(if (danger) DangerBg else Soft),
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
        "🔑" -> IconKind.KEY
        "▦" -> IconKind.QR
        else -> null
    }
    if (kind != null) Icon(kind, color, size)
    else Text(symbol, style = AppText.Body.copy(fontWeight = FontWeight.Medium), color = color)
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
            .clip(AppShape.Inset)
            .background(if (enabled) PaperWhite else Color(0xfff1efeb))
            .then(
                if (enabled) Modifier.border(
                    1.dp,
                    if (accented) Color(0xffb4c9e8) else Line,
                    AppShape.Inset,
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
                    style = AppText.H2,
                    color = if (enabled) DeepInk else TextSecondary,
                )
                badge?.let {
                    Text(
                        it,
                        Modifier
                            .clip(AppShape.Small)
                            .background(if (enabled) SuccessBg else Color(0xffe7e9eb))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        style = AppText.Caption,
                        color = if (enabled) SuccessFg else TextSecondary,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(detail, style = AppText.Secondary, color = TextSecondary)
        }
        if (enabled) Icon(IconKind.CHEVRON, Mid, size = 18.dp)
    }
}

@Composable internal fun Progress(fraction: Float, color: Color = DeepInk) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(AppShape.Pill).background(Soft)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(6.dp).clip(AppShape.Pill).background(color))
    }
}

/** The activity window also owns the scrim and sheet, including its FLAG_SECURE. */
@Composable internal fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onDismiss)
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val sheetHeight = maxHeight
        Box(
            Modifier.matchParentSize().background(Color(0x590f172a))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "关闭面板",
                    onClick = onDismiss,
                )
                .semantics { contentDescription = "关闭面板" },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = sheetHeight)
                .clip(AppShape.Sheet)
                .background(PaperWhite)
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.width(38.dp).height(5.dp).clip(AppShape.Pill).background(Line))
            CompositionLocalProvider(LocalSheet provides true) { content() }
        }
    }
}

@Composable internal fun SubtleCard(
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(AppShape.Large)
            .background(PaperWhite)
            .border(1.dp, Hair, AppShape.Large)
            .padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

enum class HintKind { INFO, SUCCESS, WARNING, DANGER, NEUTRAL }

private data class HintTone(val foreground: Color, val surface: Color, val border: Color)

private fun HintKind.tone(): HintTone = when (this) {
    HintKind.INFO -> HintTone(InfoFg, InfoBg, InfoBorder)
    HintKind.SUCCESS -> HintTone(SuccessFg, SuccessBg, SuccessBorder)
    HintKind.WARNING -> HintTone(WarningFg, WarningBg, WarningBorder)
    HintKind.DANGER -> HintTone(DangerFg, DangerBg, DangerBorder)
    HintKind.NEUTRAL -> HintTone(NeutralFg, NeutralBg, NeutralBorder)
}

@Composable internal fun HeroBadge(icon: IconKind, kind: HintKind) {
    val (fg, bg, border) = kind.tone()
    Box(
        Modifier.size(48.dp).clip(AppShape.Control).background(bg).border(1.dp, border, AppShape.Control),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, fg, size = 22.dp)
    }
}

@Composable internal fun HintCard(
    message: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    details: List<String> = emptyList(),
    kind: HintKind = HintKind.INFO,
) {
    val (fg, bg, border) = kind.tone()
    var expanded by remember(message, details) { mutableStateOf(false) }
    Column(
        modifier = modifier.fillMaxWidth().clip(AppShape.Inset).background(bg)
            .border(1.dp, border, AppShape.Inset).padding(horizontal = 13.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!title.isNullOrBlank()) {
            Text(title, style = AppText.Secondary.copy(fontWeight = FontWeight.Bold), color = fg)
        }
        Text(message, style = AppText.Secondary, color = fg)
        if (details.isNotEmpty()) {
            TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (expanded) "收起详情" else "了解详情", style = AppText.Quiet, color = Color(0xff334155))
                    DisclosureChevron(expanded)
                }
            }
        }
        if (expanded) for (line in details) {
            Text(line, style = AppText.Secondary, color = fg)
        }
    }
}

@Composable internal fun CardStatusValue(value: String, alert: HintKind? = null) {
    if (alert == HintKind.WARNING || alert == HintKind.DANGER) {
        val (fg, bg) = alert.tone()
        StatusBadge(value, color = fg, backgroundColor = bg)
    } else {
        Text(value, style = AppText.Secondary, color = TextPrimary, textAlign = TextAlign.End)
    }
}

/** Status pill badge (e.g. "● 离线", "● SIGNET 测试网", "已核验"). */
@Composable internal fun StatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = SuccessFg,
    backgroundColor: Color = SuccessBg,
    borderColor: Color? = null,
    icon: IconKind? = null,
) {
    Row(
        modifier = modifier
            .clip(AppShape.Pill)
            .background(backgroundColor)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, AppShape.Pill) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) Icon(icon, color, size = 12.dp)
        Text(
            text = text,
            style = AppText.Caption,
            color = color,
            maxLines = 1,
        )
    }
}

/** Viewfinder for public QR flows. Camera lifecycle stays with the preview. */
@Composable internal fun ScannerViewport(
    permissionGranted: Boolean,
    permissionBlocked: Boolean,
    visible: Boolean,
    foreground: Boolean,
    scanError: String?,
    scanPercent: Int,
    prompt: String,
    secondaryHints: List<String> = emptyList(),
    showProgress: Boolean = false,
    preview: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            !permissionGranted -> {
                HeroBadge(IconKind.QR, HintKind.WARNING)
                Title("需要相机权限", center = true)
                Sub(
                    if (permissionBlocked) "请在应用设置中开启相机权限。"
                    else "相机只扫描公开二维码，画面不会保存。",
                    center = true,
                )
            }
            scanError != null -> {
                HeroBadge(IconKind.QR, HintKind.DANGER)
                Title("二维码无法导入", center = true)
                HintCard(scanError, kind = HintKind.DANGER)
            }
            visible && foreground -> {
                Box(
                    Modifier.fillMaxWidth().clip(AppShape.Large).background(DeepInk),
                    contentAlignment = Alignment.Center,
                ) {
                    preview()
                    Canvas(Modifier.matchParentSize()) {
                        val inset = 20.dp.toPx()
                        val length = 18.dp.toPx()
                        val stroke = 2.dp.toPx()
                        val color = Color(0xFF93C5FD)
                        for (x in listOf(inset, size.width - inset)) {
                            for (y in listOf(inset, size.height - inset)) {
                                val corner = Offset(x, y)
                                drawLine(color, corner, corner + Offset(if (x == inset) length else -length, 0f), stroke)
                                drawLine(color, corner, corner + Offset(0f, if (y == inset) length else -length), stroke)
                            }
                        }
                    }
                }
                Sub(prompt, center = true)
                if (showProgress && scanPercent > 0) {
                    Progress(scanPercent / 100f)
                    Tiny("已接收 $scanPercent%", center = true)
                }
                for (hint in secondaryHints) Tiny(hint, center = true)
            }
        }
    }
}

/** Standard ≥48dp touch-target checkbox row for high-stakes confirmation gates. */
@Composable internal fun CheckRow(
    checked: Boolean,
    label: String,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(AppShape.Control)
            .background(if (checked) WarningBg else PaperWhite)
            .border(1.dp, if (checked) WarningFg else Line, AppShape.Control)
            .clickable(enabled = enabled, role = Role.Checkbox) { onCheckedChange(!checked) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        androidx.compose.material3.Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = androidx.compose.material3.CheckboxDefaults.colors(
                checkedColor = DangerFg,
                uncheckedColor = TextSecondary,
                checkmarkColor = Color.White,
            ),
        )
        Text(
            text = label,
            style = AppText.BodyStrong,
            color = if (enabled) TextPrimary else TextSecondary,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Bottom guidance sheet when a hardware-card entry is tapped while NFC is off or missing. */
@Composable internal fun NfcGuideSheet(
    availability: org.oms.signer.card.NfcAvailability,
    onOpenNfcSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    Sheet(onDismiss = onDismiss) {
        if (availability == org.oms.signer.card.NfcAvailability.DISABLED) {
            Title("请先开启手机 NFC", center = true)
            Sub("需要通过 NFC 感应读写硬件签名卡，开启后返回本应用即可继续。", center = true)
            Primary("打开 NFC 设置") {
                onDismiss()
                onOpenNfcSettings()
            }
            Quiet("关闭", onClick = onDismiss)
        } else {
            Title("此手机不支持 NFC", center = true)
            Sub("当前设备没有内置 NFC 硬件，无法读取或使用硬件签名卡。Pigeon Signer 仅支持配合 Satochip / Keycard 硬件卡离线签名，请更换支持 NFC 的专用离线手机。", center = true)
            Primary("我知道了", onClick = onDismiss)
        }
    }
}
