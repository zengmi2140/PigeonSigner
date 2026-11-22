package org.oms.signer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.res.painterResource
import org.oms.signer.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// 1. Core warm paper and dark navy ink palette
private val ContentGap = 14.dp

internal val PaperColor = Color(0xfff6f1e6)         // Warm beige paper background
internal val PaperWhite = Color(0xfffcfaf5)         // Clean warm paper card white
internal val DeepInk = Color(0xff0f1830)            // Official website deep navy ink
internal val Ink = Color(0xff1a2643)                // Main text ink
internal val Mid = Color(0xff5e6878)                // Secondary / muted text
internal val Faint = Color(0xff68717e)              // Light annotation / placeholder
internal val Line = Color(0xffd8d2c5)               // Subtle border and separator line
internal val Hair = Color(0xffe4dbcb)               // Very fine divider line
internal val Soft = Color(0xffece7dc)               // Soft control surface background
internal val Disabled = Color(0xffd7d5ce)           // Disabled button container
internal val DisabledText = Color(0xff686d75)       // Disabled button text

// 2. Airmail and status distinctive tones
internal val AirmailRed = Color(0xffd0473f)         // Airmail stripe red
internal val AirmailBlue = Color(0xff3a6fb5)        // Airmail stripe blue
internal val OfflineGreen = Color(0xff2c705e)       // Offline badge green
internal val OfflineBg = Color(0xffdcefe7)          // Offline badge background
internal val SignetOchre = Color(0xff78541c)        // Signet network ochre yellow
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
    compactHeight: Dp = 460.dp,
    bodyModifier: Modifier = Modifier,
    centerBody: Boolean = false,
    head: (@Composable ColumnScope.() -> Unit)? = null,
    foot: @Composable ColumnScope.() -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = LocalPageScroll.current
    BoxWithConstraints(modifier.fillMaxSize().background(PaperColor)) {
        val compact = maxHeight < compactHeight
        CompositionLocalProvider(LocalViewport provides maxHeight) {
            Column(Modifier.fillMaxSize()) {
            if (head != null) Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), content = head)
            if (compact) {
                Column(
                    Modifier
                        .weight(1f).fillMaxWidth()
                        .verticalScroll(scroll).then(bodyModifier)
                        .padding(horizontal = 24.dp, vertical = 12.dp),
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
                                Modifier.fillMaxSize().verticalScroll(scroll).then(bodyModifier)
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                verticalArrangement = if (centerBody) Arrangement.Center else Arrangement.spacedBy(spacing),
                                content = body
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PaperColor)
                            .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp),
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

@Composable internal fun Title(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontSize = 27.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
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
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = Mid,
        textAlign = if (center) TextAlign.Center else null,
        fontFamily = if (mono) FontFamily.Monospace else null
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
        fontSize = 32.sp,
        lineHeight = 42.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 1.5.sp,
        textAlign = TextAlign.Center,
        color = DeepInk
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
            disabledContentColor = DisabledText
        )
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
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (enabled) Ink else Line)
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun Quiet(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).describe(description),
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
        modifier = modifier.heightIn(min = 48.dp).describe(description),
        enabled = enabled,
        shape = RoundedCornerShape(9.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) DeepInk else Color.Transparent,
            contentColor = if (selected) Color.White else Ink,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Line
        ),
        border = if (selected) null else BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2, textAlign = TextAlign.Center)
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
                contentAlignment = Alignment.Center
            ) {
                Text(
                    option,
                    fontSize = 14.sp,
                    color = if (on) DeepInk else Mid,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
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
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = title }.padding(vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp)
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
                Text(detail, fontSize = 13.sp, lineHeight = 20.sp, color = Mid)
            }
            if (onClick != null) Icon(IconKind.CHEVRON, Mid, size = 18.dp)
        }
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

@Composable internal fun StepProgressBar(steps: List<String>, active: Int, descriptionPrefix: String) {
    val clamped = active.coerceIn(1, steps.size)
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        contentDescription = "$descriptionPrefix：第 $clamped 步，共 ${steps.size} 步：${steps.joinToString("、")}。"
    }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEachIndexed { index, name ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (index < clamped) DeepInk else Line))
                Text("${index + 1} $name", Modifier.fillMaxWidth(), fontSize = 13.sp, lineHeight = 18.sp,
                    maxLines = 2, textAlign = TextAlign.Center,
                    fontWeight = if (index == clamped - 1) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (index <= clamped - 1) Ink else Faint)
            }
        }
    }
}

@Composable internal fun CardWorkflowProgress(active: Int) {
    StepProgressBar(listOf("设置卡片", "准备备份", "写入卡片"), active, "初始化进度")
}

@Composable internal fun CardTapStepProgress(active: Int) {
    StepProgressBar(listOf("识别卡片", "选择账户", "输入 PIN"), active, "贴卡步骤")
}

@Composable internal fun KeycardSetupStepHint(active: Int) {
    StepProgressBar(listOf("写入身份", "设置 PIN／PUK", "创建钱包"), active, "新卡设置路线")
}

@Composable internal fun FingerprintBadgeCard(
    fingerprint: String,
    sourceLabel: String? = null,
    caption: String = "钱包主指纹（8 位核验码）",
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
            Text(caption, color = Color(0xffb7c2d2), fontSize = 12.sp)
            if (sourceLabel != null) {
                Text(sourceLabel, color = Color(0xffb7c2d2), fontSize = 12.sp)
            }
        }
        Text(
            fingerprint.uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" "),
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .semantics { contentDescription = fingerprint },
            fontFamily = FontFamily.Monospace,
            fontSize = 32.sp,
            lineHeight = 40.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 2.sp,
            textAlign = TextAlign.Center,
            color = PaperWhite,
        )
    }
}

@Composable internal fun RoundIllustration(symbol: String, success: Boolean = false, danger: Boolean = false) {
    val color = if (success) OfflineGreen else if (danger) Color(0xff97463d) else AirmailBlue
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(80.dp).clip(RoundedCornerShape(18.dp))
            .background(if (danger) Color(0xfff9e6e0) else Soft), contentAlignment = Alignment.Center) {
            SymbolIcon(symbol, color, 34.dp)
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
    brandResource: Int? = null,
    accented: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (enabled) PaperWhite else Color(0xfff1efeb))
            .then(if (enabled) Modifier.border(1.dp,
                if (accented) Color(0xffb4c9e8) else Line, RoundedCornerShape(14.dp)) else Modifier.drawBehind {
                drawRoundRect(Color(0xffd9d9d9), cornerRadius = CornerRadius(16.dp.toPx()),
                    style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))))
            })
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$title，$detail" }
            .heightIn(min = 104.dp)
            .padding(horizontal = 18.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        brandResource?.let {
            androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(it), contentDescription = null,
                modifier = Modifier.size(36.dp), contentScale = androidx.compose.ui.layout.ContentScale.Fit)
        }
        icon?.let { ModeIcon(it, enabled) }
        appIcon?.let {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Icon(it, AirmailBlue, size = 22.dp) }
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, Modifier.weight(1f, fill = false), fontSize = 17.sp, lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold, color = if (enabled) DeepInk else Mid)
                badge?.let {
                    Text(
                        it,
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (enabled) OfflineBg else Color(0xffe7e9eb))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) OfflineGreen else Mid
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
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClickLabel = "关闭面板", onClick = onDismiss)
            .semantics { contentDescription = "关闭面板" },
        contentAlignment = Alignment.BottomCenter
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
        verticalArrangement = Arrangement.spacedBy(6.dp)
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
        Text(text, fontSize = 12.sp, color = Color(0xff795a50))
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
        transition.animateFloat(-3f, 3f,
            infiniteRepeatable(tween(2400), RepeatMode.Reverse), label = "messenger drift")
    } else null
    Image(painterResource(R.drawable.pigeon_messenger), contentDescription = null,
        modifier = modifier.graphicsLayer { translationY = (float?.value ?: 0f) * density })
}

@Composable internal fun HomeMessenger() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("选择你的\n签名方式", Modifier.weight(1f))
        PigeonArt(Modifier.size(width = 136.dp, height = 116.dp))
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
        CardTapPlacement.APPROACH -> "贴卡示意：将卡片靠近手机背面"
        CardTapPlacement.ATTACHED -> "贴卡示意：保持卡片贴合"
        CardTapPlacement.AWAY -> "贴卡示意：请移开卡片"
        CardTapPlacement.READY -> "贴卡示意：准备贴回同一张卡"
    }
    Box(Modifier.fillMaxWidth().height(190.dp).semantics(mergeDescendants = true) {
        contentDescription = description
    }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 84.dp, height = 144.dp).border(2.dp, Line, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center) {
            Text("NFC", color = Mid, fontSize = 12.sp)
        }
        Box(Modifier.size(width = 88.dp, height = 56.dp)
            .graphicsLayer { translationX = movement.value * density; rotationZ = -12f }
            .clip(RoundedCornerShape(8.dp)).background(DeepInk).border(1.dp, AirmailBlue, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center) {
            Icon(IconKind.CARD, color = PaperWhite, size = 24.dp)
        }
    }
}

@Composable internal fun CardActionTitle(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    Text(text, modifier = if (center) modifier.fillMaxWidth() else modifier, fontSize = 22.sp, lineHeight = 29.sp,
        fontWeight = FontWeight.SemiBold, color = DeepInk, textAlign = if (center) TextAlign.Center else null)
}

@Composable internal fun CardInstruction(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    Text(text, modifier = if (center) modifier.fillMaxWidth() else modifier, fontSize = 17.sp, lineHeight = 26.sp,
        color = Ink, textAlign = if (center) TextAlign.Center else null)
}

@Composable internal fun CardNumberedList(items: List<String>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEachIndexed { index, item ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                contentDescription = "第 ${index + 1} 条：$item"
            }, verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(Soft), contentAlignment = Alignment.Center) {
                    Text((index + 1).toString(), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = DeepInk)
                }
                CardInstruction(item, Modifier.weight(1f))
            }
        }
    }
}

@Composable internal fun CardResultLine(text: String, kind: IconKind, color: Color = OfflineGreen) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(kind, color, size = 22.dp)
        CardInstruction(text)
    }
}

enum class IconKind { SCAN, LIST, QR, SETTINGS, AIRPLANE, WIFI, BLUETOOTH, LOCK, CARD, SEED, SIGN, RESET, CHEVRON, BACK, CHECK, WARNING, PAUSE, CIRCLE, MAIL, KEYBOARD }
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
            IconKind.LOCK -> {
                drawArc(color, 180f, 180f, false, Offset(6*u, 2.5f*u), Size(8*u, 8*u), style = stroke)
                drawLine(color, Offset(6*u, 6.5f*u), Offset(6*u, 9*u), 1.7f*u)
                drawLine(color, Offset(14*u, 6.5f*u), Offset(14*u, 9*u), 1.7f*u)
                drawRoundRect(color, Offset(3.5f*u, 9*u), Size(13*u, 9*u), CornerRadius(2*u), style = stroke)
                drawCircle(color, 1.3f*u, Offset(10*u, 13.5f*u))
            }
            IconKind.CARD, IconKind.MAIL, IconKind.KEYBOARD -> {
                drawRoundRect(color, Offset(2*u,4*u), Size(16*u,12*u), CornerRadius(2*u), style = stroke)
                when (kind) {
                    IconKind.CARD -> { drawRect(color, Offset(5*u,8*u), Size(4*u,4*u), style = stroke); drawLine(color, Offset(12*u,9*u), Offset(15*u,9*u), 1.7f*u) }
                    IconKind.MAIL -> { drawLine(color, Offset(2*u,5*u), Offset(10*u,11*u), 1.7f*u); drawLine(color, Offset(18*u,5*u), Offset(10*u,11*u), 1.7f*u) }
                    else -> { for (y in listOf(8f,11f)) for (x in listOf(5f,8f,11f,14f)) drawCircle(color,.7f*u,Offset(x*u,y*u)); drawLine(color,Offset(6*u,14*u),Offset(14*u,14*u),1.2f*u) }
                }
            }
            IconKind.CHEVRON, IconKind.BACK -> {
                val x = if (kind == IconKind.BACK) 12f else 8f
                val mid = if (kind == IconKind.BACK) 7f else 13f
                drawLine(color, Offset(x*u,5*u), Offset(mid*u,10*u), 1.7f*u, StrokeCap.Round)
                drawLine(color, Offset(mid*u,10*u), Offset(x*u,15*u), 1.7f*u, StrokeCap.Round)
            }
            IconKind.CHECK -> {
                drawLine(color, Offset(4*u,10*u), Offset(8*u,14*u), 1.7f*u, StrokeCap.Round)
                drawLine(color, Offset(8*u,14*u), Offset(16*u,5*u), 1.7f*u, StrokeCap.Round)
            }
            IconKind.WARNING -> {
                val path = Path().apply { moveTo(10*u,2*u); lineTo(19*u,18*u); lineTo(1*u,18*u); close() }
                drawPath(path,color,style=stroke); drawLine(color,Offset(10*u,7*u),Offset(10*u,12*u),1.7f*u); drawCircle(color,.8f*u,Offset(10*u,15*u))
            }
            IconKind.PAUSE -> for (x in listOf(7f,13f)) drawLine(color,Offset(x*u,4*u),Offset(x*u,16*u),2*u,StrokeCap.Round)
            IconKind.CIRCLE -> drawCircle(color,7*u,Offset(10*u,10*u),style=stroke)
            IconKind.SEED -> {
                val leaf = Path().apply { moveTo(10*u,15*u); cubicTo(3*u,15*u,3*u,10*u,3*u,6*u); cubicTo(9*u,6*u,10*u,10*u,10*u,15*u); moveTo(10*u,11*u); cubicTo(10*u,4*u,15*u,3*u,18*u,3*u); cubicTo(18*u,8*u,15*u,11*u,10*u,11*u) }
                drawPath(leaf,color,style=stroke); drawLine(color,Offset(10*u,11*u),Offset(10*u,19*u),1.7f*u)
            }
            IconKind.SIGN -> {
                val pen = Path().apply { moveTo(3*u,16*u); lineTo(4*u,12*u); lineTo(14*u,2*u); lineTo(18*u,6*u); lineTo(8*u,16*u); close() }
                drawPath(pen,color,style=stroke); drawLine(color,Offset(3*u,19*u),Offset(17*u,19*u),1.7f*u)
            }
            IconKind.RESET -> {
                drawArc(color,215f,300f,false,Offset(3*u,3*u),Size(14*u,14*u),style=stroke)
                drawLine(color,Offset(3*u,3*u),Offset(3*u,8*u),1.7f*u); drawLine(color,Offset(3*u,8*u),Offset(8*u,8*u),1.7f*u)
            }
            IconKind.SCAN -> scanIcon(u, color)
            IconKind.LIST -> for (y in listOf(5f, 10f, 15f)) drawLine(color, Offset(3 * u, y * u), Offset((if (y == 15f) 12f else 17f) * u, y * u), 1.7f * u)
            IconKind.QR -> {
                for ((x, y) in listOf(1.5f to 1.5f, 12f to 1.5f, 1.5f to 12f)) drawRoundRect(color, Offset(x * u, y * u), Size(6.5f * u, 6.5f * u), CornerRadius(u), style = stroke)
                drawRect(color, Offset(12f * u, 12f * u), Size(2.5f * u, 2.5f * u))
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
        val dx = if (x < 10) 4f else -4f; val dy = if (y < 10) 4f else -4f
        drawLine(color, Offset(x * u, y * u), Offset((x + dx) * u, y * u), w)
        drawLine(color, Offset(x * u, y * u), Offset(x * u, (y + dy) * u), w)
    }
    drawLine(color, Offset(5 * u, 10 * u), Offset(15 * u, 10 * u), w)
}
