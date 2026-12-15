package org.oms.signer.ui

import org.oms.signer.R
import org.oms.signer.i18n.CardText

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val qwerty = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")

/** Word-entry controls for card initialization backup entry and verification; the prefix stays in its owner. */
internal class WordKeys(
    val position: Int,
    val prefixLength: Int,
    val inputRevision: Long,
    val enabled: Boolean,
    val undoEnabled: Boolean,
    val canType: (Char) -> Boolean,
    val matches: (String) -> Boolean,
    val type: (Char) -> Unit,
    val delete: () -> Unit,
    val select: (Int, Long) -> Unit,
    val undo: () -> Unit,
)

/** Public entry progress for the word grid; word indices are only read through [read] while drawing. */
internal class WordGridState(
    val target: Int,
    val entered: Int,
    val editing: Int?,
    val enabled: Boolean,
    val read: (Int) -> Int,
    val edit: (Int) -> Unit,
)

/**
 * Numbered grid of the entered words, drawn on canvases so no word reaches the semantics tree,
 * saved state or a Kotlin String field. Each cell's description is public: number and status only.
 */
@Composable internal fun EnteredWordGrid(grid: WordGridState, words: List<String>) {
    val current = grid.editing ?: grid.entered
    val dashedStroke = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in 0 until grid.target / 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (column in 0 until 2) {
                    val position = row * 2 + column
                    val entered = position < grid.entered
                    val highlighted = position == current && grid.entered <= grid.target
                    val status = when {
                        position == grid.editing -> CardText.get(R.string.card_init_editing)
                        entered -> CardText.get(R.string.card_init_filled)
                        highlighted -> CardText.get(R.string.card_init_active)
                        else -> CardText.get(R.string.card_init_empty)
                    }
                    val bgColor = when {
                        highlighted -> Color(0xfffffbeb)
                        entered -> SurfaceWhite
                        else -> Color(0xfff8fafc)
                    }
                    val shape = RoundedCornerShape(8.dp)
                    val borderModifier = when {
                        highlighted -> Modifier.border(1.5.dp, Color(0xffd97706), shape)
                        entered -> Modifier.border(1.dp, Line, shape)
                        else -> Modifier.drawBehind {
                            drawRoundRect(
                                color = Color(0xffcbd5e1),
                                cornerRadius = CornerRadius(8.dp.toPx()),
                                style = Stroke(width = 1.dp.toPx(), pathEffect = dashedStroke),
                            )
                        }
                    }
                    Box(Modifier.weight(1f).height(36.dp)
                        .clip(shape)
                        .background(bgColor)
                        .then(borderModifier)
                        .clickable(enabled = grid.enabled && entered) { grid.edit(position) }
                        .clearAndSetSemantics { contentDescription = CardText.get(R.string.card_init_word_status, position + 1, status) }) {
                        Canvas(Modifier.fillMaxSize()) {
                            val numPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                color = android.graphics.Color.rgb(0x64, 0x74, 0x8b)
                                textSize = 11.sp.toPx()
                                typeface = android.graphics.Typeface.MONOSPACE
                            }
                            val wordPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                color = if (highlighted) android.graphics.Color.rgb(0xb4, 0x53, 0x09)
                                    else android.graphics.Color.rgb(0x0f, 0x17, 0x2a)
                                textSize = 12.sp.toPx()
                                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                            }
                            val canvas = drawContext.canvas.nativeCanvas
                            val numY = size.height / 2 - (numPaint.ascent() + numPaint.descent()) / 2
                            canvas.drawText((position + 1).toString().padStart(2, '0'), 9.dp.toPx(), numY, numPaint)
                            val index = if (entered) grid.read(position) else -1
                            val wordY = size.height / 2 - (wordPaint.ascent() + wordPaint.descent()) / 2
                            val x = 32.dp.toPx()
                            if (index in words.indices) {
                                val available = size.width - x - 6.dp.toPx()
                                val width = wordPaint.measureText(words[index])
                                if (width > available && available > 0) wordPaint.textScaleX = available / width
                                canvas.drawText(words[index], x, wordY, wordPaint)
                            } else if (highlighted) {
                                canvas.drawText("_", x, wordY, wordPaint)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Public controls around the word grid for card initialization backup entry and reentry verification. */
internal class WordEntryControls(
    val target: Int,
    val entered: Int,
    val editing: Int?,
    val pendingTarget: Int?,
    val enabled: Boolean,
    val requestTarget: (Int) -> Unit,
    val confirmTarget: () -> Unit,
    val cancelTarget: () -> Unit,
    val cancelEdit: () -> Unit,
) {
    val complete: Boolean get() = entered == target && editing == null
}

/** Keep the keyboard pinned when the window has room for a usable word grid. */
@Composable internal fun WordEntryLayout(
    controls: WordEntryControls,
    grid: WordGridState,
    keys: WordKeys,
    words: List<String>,
    notice: String?,
    showWordCountSelector: Boolean = true,
    instruction: String? = null,
    noticeKind: HintKind = HintKind.DANGER,
    hideKeypadOnComplete: Boolean = true,
    header: @Composable ColumnScope.() -> Unit = {},
    foot: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val rowHeight = with(LocalDensity.current) { 42.dp.toPx() }
    LaunchedEffect(keys.position, controls.target, scroll.maxValue) {
        scroll.animateScrollTo((keys.position / 2 * rowHeight).toInt().coerceAtMost(scroll.maxValue))
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(AppBg)) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val extraHeight = if (controls.editing != null || notice != null) 48.dp * scale else 0.dp
        val compact = maxHeight < 454.dp + 52.dp * (scale - 1f) + extraHeight
        val layout = if (compact) Modifier.fillMaxWidth().verticalScroll(rememberScrollState()) else Modifier.fillMaxSize()
        Column(
            layout.padding(horizontal = 24.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            header()
            if (showWordCountSelector) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(CardText.get(R.string.card_init_phrase_length), style = AppText.BodyStrong, color = DeepInk)
                    Box(Modifier.width(148.dp)) {
                        Segmented(
                            listOf(CardText.get(R.string.card_init_words_12), CardText.get(R.string.card_init_words_24)),
                            if (controls.target == 24) 1 else 0,
                            enabled = controls.enabled && controls.pendingTarget == null,
                        ) { controls.requestTarget(if (it == 1) 24 else 12) }
                    }
                }
            } else if (!instruction.isNullOrEmpty()) {
                Text(instruction, style = AppText.Secondary, color = TextSecondary)
            }
            notice?.let { HintCard(it, kind = noticeKind) }
            if (controls.pendingTarget != null) {
                Sub(CardText.get(R.string.card_init_switch_length, controls.pendingTarget))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip(CardText.get(R.string.card_init_clear_and_switch), Modifier.weight(1f), selected = true, enabled = controls.enabled, onClick = controls.confirmTarget)
                    Chip(CardText.get(R.string.card_init_keep_entries), Modifier.weight(1f), enabled = controls.enabled, onClick = controls.cancelTarget)
                }
                if (!compact) Spacer(Modifier.weight(1f))
            } else {
                val gridHeight = if (compact) Modifier.height(110.dp) else Modifier.weight(1f)
                Box(gridHeight.fillMaxWidth().verticalScroll(scroll)) { EnteredWordGrid(grid, words) }
                if (controls.editing != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tiny(CardText.get(R.string.card_init_editing_index, controls.editing + 1), Modifier.weight(1f))
                        Chip(CardText.get(R.string.card_init_cancel_edit), enabled = controls.enabled, onClick = controls.cancelEdit)
                    }
                }
                if (controls.complete && hideKeypadOnComplete) {
                    Text(
                        CardText.get(R.string.card_init_all_filled, controls.target),
                        Modifier.fillMaxWidth(),
                        style = AppText.Caption,
                        color = TextSecondary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { WordKeypad(keys, words) }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = foot)
        }
    }
}

@Composable internal fun ColumnScope.WordKeypad(keys: WordKeys, words: List<String>) {
    // Only the length of the private prefix is shown, never its letters.
    Canvas(Modifier.fillMaxWidth().height(10.dp).clearAndSetSemantics {}) {
        repeat(keys.prefixLength) { index ->
            drawCircle(TextPrimary, 3.5.dp.toPx(), center.copy(x = (6 + 12 * index).dp.toPx()))
        }
    }
    // Prefix bytes are private mutable state; scope all dependent controls to their public revision.
    key(keys.inputRevision) {
        Column(Modifier.fillMaxWidth().height(100.dp), verticalArrangement = Arrangement.Center) {
            when (keys.prefixLength) {
                0, 1 -> Unit
                else -> {
                    val candidates = words.filter { keys.matches(it) }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (row in candidates.take(6).withIndex().chunked(3)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((ordinal, word) in row) Candidate(word, Modifier.weight(1f),
                                    CardText.quantity(R.plurals.card_init_candidate, keys.prefixLength, ordinal + 1, keys.position + 1, keys.prefixLength), keys.enabled) {
                                    keys.select(words.indexOf(word), keys.inputRevision)
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
        AlphaKeys(
            rowKeys = qwerty,
            leading = { KeyboardKey(it, CardText.get(R.string.card_init_undo), CardText.get(R.string.card_init_undo_word), keys.enabled && keys.undoEnabled, function = true, onClick = keys.undo) },
            trailing = { KeyboardKey(it, "⌫", CardText.get(R.string.card_init_delete_letter), keys.enabled && keys.prefixLength > 0, function = true, onClick = keys.delete) },
        ) { modifier, letter ->
            KeyboardKey(modifier, letter.toString(), CardText.get(R.string.card_init_letter, letter.toString()), keys.enabled && keys.canType(letter)) {
                keys.type(letter)
            }
        }
    }
}

@Composable internal fun Candidate(word: String, modifier: Modifier, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 42.dp).semantics { contentDescription = description },
        shape = AppShape.Pill,
        border = null,
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            containerColor = InfoBg,
            contentColor = BrandBlue,
            disabledContainerColor = Soft,
            disabledContentColor = DisabledText,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        // Draw a public dictionary label without putting the narrowed candidate in semantics.
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.rgb(0x1d, 0x4e, 0xd8)
                textSize = 15.sp.toPx()
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                textAlign = android.graphics.Paint.Align.CENTER
            }
            drawContext.canvas.nativeCanvas.drawText(word, size.width / 2,
                size.height / 2 - (paint.ascent() + paint.descent()) / 2, paint)
        }
    }
}

/** Passphrase controls for card initialization. */
internal class PassphraseKeys(
    val length: Int,
    val unicodeDigits: Int,
    val enabled: Boolean,
    val typeScalar: (Int) -> Unit,
    val deleteScalar: () -> Unit,
    val typeUnicodeDigit: (Int) -> Unit,
    val deleteUnicodeDigit: () -> Unit,
    val commitUnicode: () -> Unit,
    val clear: () -> Unit,
    val back: () -> Unit,
    val inputContext: Any? = null,
    val revision: ULong = 0uL,
    val read: (Int, ULong) -> Int = { _, _ -> -1 },
)

@Composable internal fun PassphraseReviewContent(
    length: Int,
    revision: ULong,
    inputContext: Any?,
    read: (Int, ULong) -> Int,
) {
    var revealed by remember(inputContext, length == 0) { mutableStateOf(false) }
    SubtleCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(CardText.quantity(R.plurals.card_init_total_characters, length, length), style = AppText.Caption, color = TextSecondary)
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xfff8fafc))
                    .border(1.dp, Line, RoundedCornerShape(999.dp))
                    .clickable(enabled = length > 0, role = Role.Button) { revealed = !revealed }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    if (revealed) CardText.get(R.string.card_init_hide_plaintext) else CardText.get(R.string.card_init_review_plaintext),
                    style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold),
                    color = TextPrimary,
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        PassphraseReviewGrid(length, revision, revealed, read)
    }
    Tiny(CardText.get(R.string.card_init_invisible_characters))
}

@Composable internal fun ColumnScope.PassphraseKeypad(keys: PassphraseKeys) {
    var mode by remember(keys.inputContext) { mutableStateOf(0) }
    PassphraseDotsCard(keys.length)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tiny(CardText.quantity(R.plurals.card_init_characters, keys.length, keys.length))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (keys.length > 0 || keys.unicodeDigits > 0) {
                Chip(CardText.get(R.string.card_init_clear), enabled = keys.enabled, onClick = keys.clear)
            }
        }
    }
    when (mode) {
        0, 1 -> {
            val upper = mode == 1
            AlphaKeys(
                rowKeys = if (upper) qwerty.map { it.uppercase() } else qwerty,
                leading = { KeyboardKey(it, "⇧", if (upper) CardText.get(R.string.card_init_lowercase) else CardText.get(R.string.card_init_uppercase), keys.enabled, function = true) { mode = 1 - mode } },
                trailing = { KeyboardKey(it, "⌫", CardText.get(R.string.card_init_delete_character), keys.enabled && keys.length > 0, function = true, onClick = keys.deleteScalar) },
            ) { modifier, letter ->
                KeyboardKey(modifier, letter.toString(), CardText.get(R.string.card_init_key, letter.toString()), keys.enabled) { keys.typeScalar(letter.code) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KeyboardKey(Modifier.weight(1.2f), "123/#", CardText.get(R.string.card_init_symbols), keys.enabled, function = true) { mode = 2 }
                KeyboardKey(Modifier.weight(2.4f), CardText.get(R.string.card_init_space), CardText.get(R.string.card_init_space_key), keys.enabled, function = true) { keys.typeScalar(' '.code) }
                KeyboardKey(Modifier.weight(1.4f), "Unicode", CardText.get(R.string.card_init_advanced), keys.enabled, function = true) { mode = 3 }
            }
        }
        2 -> {
            KeyRows(("0123456789" + " !\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~").chunked(8), keys)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KeyboardKey(Modifier.weight(1.2f), "ABC", CardText.get(R.string.card_init_alphabet), keys.enabled, function = true) { mode = 0 }
                KeyboardKey(Modifier.weight(2.0f), CardText.get(R.string.card_init_space), CardText.get(R.string.card_init_space_key), keys.enabled, function = true) { keys.typeScalar(' '.code) }
                KeyboardKey(Modifier.weight(1.0f), "⌫", CardText.get(R.string.card_init_delete_character), keys.enabled && keys.length > 0, function = true, onClick = keys.deleteScalar)
                KeyboardKey(Modifier.weight(1.3f), "Unicode", CardText.get(R.string.card_init_advanced), keys.enabled, function = true) { mode = 3 }
            }
        }
        3 -> {
            Tiny(CardText.get(R.string.card_init_codepoint_hint, keys.unicodeDigits))
            for (row in "0123456789ABCDEF".chunked(6)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (symbol in row) {
                        KeyboardKey(Modifier.weight(1f), symbol.toString(), CardText.get(R.string.card_init_codepoint_digit, symbol.toString()), keys.enabled && keys.unicodeDigits < 6) {
                            keys.typeUnicodeDigit(symbol.digitToInt(16))
                        }
                    }
                    repeat(6 - row.length) { Spacer(Modifier.weight(1f)) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KeyboardKey(Modifier.weight(1f), "ABC", CardText.get(R.string.card_init_alphabet), keys.enabled, function = true) { mode = 0 }
                KeyboardKey(Modifier.weight(1f), "123/#", CardText.get(R.string.card_init_symbols), keys.enabled, function = true) { mode = 2 }
                Chip(CardText.get(R.string.card_init_codepoint_delete), Modifier.weight(1.2f), enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.deleteUnicodeDigit)
                Chip(CardText.get(R.string.card_init_codepoint_confirm), Modifier.weight(1.2f), selected = true, enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.commitUnicode)
            }
        }
    }
}

@Composable private fun KeyRows(rows: List<String>, keys: PassphraseKeys) {
    for (row in rows) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (symbol in row) {
                val name = if (symbol == ' ') CardText.get(R.string.card_init_space) else symbol.toString()
                KeyboardKey(Modifier.weight(1f), name, CardText.get(R.string.card_init_function_key, name), keys.enabled, function = symbol == ' ') { keys.typeScalar(symbol.code) }
            }
            repeat(8 - row.length) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable private fun AlphaKeys(
    rowKeys: List<String>,
    leading: @Composable (Modifier) -> Unit,
    trailing: @Composable (Modifier) -> Unit,
    letterKey: @Composable (Modifier, Char) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 6.dp
        val keyWidth = ((maxWidth - gap * 9) / 10).coerceAtLeast(0.dp)
        val functionWidth = keyWidth * 1.5f + gap / 2
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            rowKeys.forEachIndexed { index, row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally)) {
                    if (index == 2) leading(Modifier.width(functionWidth))
                    row.forEach { letterKey(Modifier.width(keyWidth), it) }
                    if (index == 2) trailing(Modifier.width(functionWidth))
                }
            }
        }
    }
}

@Composable internal fun KeyboardKey(
    modifier: Modifier,
    label: String,
    description: String,
    enabled: Boolean,
    function: Boolean = false,
    pinStyle: Boolean = false,
    onClick: () -> Unit,
) {
    val haptics = rememberAppHaptics()
    val foreground = when {
        !enabled -> if (pinStyle) TextTertiary else DisabledText
        function -> TextSecondary
        else -> TextPrimary
    }
    val background = when {
        pinStyle -> SurfaceWhite
        function || !enabled -> Soft
        else -> SurfaceWhite
    }
    Box(
        modifier.heightIn(min = if (pinStyle) 46.dp else 42.dp).clip(AppShape.Control)
            .background(background)
            .border(1.dp, Hair, AppShape.Control)
            .clickable(enabled = enabled, role = Role.Button) {
                haptics.tap()
                onClick()
            }
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        when (label) {
            "⇧" -> Icon(IconKind.SHIFT, foreground, size = 19.dp)
            "⌫" -> Icon(IconKind.BACKSPACE, foreground, size = 19.dp)
            else -> Text(label, style = if (function) AppText.Quiet else AppText.BodyStrong, color = foreground, maxLines = 1)
        }
    }
}
