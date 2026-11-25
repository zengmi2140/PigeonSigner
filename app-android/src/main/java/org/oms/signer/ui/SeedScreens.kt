package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController

private val qwerty = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")

/** Word-entry controls shared by seed import and card initialization; the prefix stays in its owner. */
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in 0 until grid.target / 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (column in 0 until 2) {
                    val position = row * 2 + column
                    val entered = position < grid.entered
                    val highlighted = position == current
                    val status = when {
                        position == grid.editing -> "正在修改"
                        entered -> "已输入，点按修改"
                        highlighted -> "当前输入"
                        else -> "未输入"
                    }
                    Box(Modifier.weight(1f).height(36.dp)
                        .background(if (highlighted) Color(0xfffff8ef) else PaperWhite, RoundedCornerShape(8.dp))
                        .border(if (highlighted) 2.dp else 1.dp, if (highlighted) Color(0xffb66a60) else Line, RoundedCornerShape(8.dp))
                        .clickable(enabled = grid.enabled && entered) { grid.edit(position) }
                        .clearAndSetSemantics { contentDescription = "第 ${position + 1} 词，$status" }) {
                        Canvas(Modifier.fillMaxSize()) {
                            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                color = if (entered) android.graphics.Color.rgb(0x1a, 0x26, 0x43) else android.graphics.Color.rgb(0x8a, 0x8d, 0x91)
                                textSize = 13.sp.toPx()
                                typeface = android.graphics.Typeface.MONOSPACE
                            }
                            val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
                            val canvas = drawContext.canvas.nativeCanvas
                            canvas.drawText((position + 1).toString().padStart(2, '0'), 8.dp.toPx(), y, paint)
                            val index = if (entered) grid.read(position) else -1
                            if (index in words.indices) {
                                val x = 34.dp.toPx()
                                val available = size.width - x - 4.dp.toPx()
                                val width = paint.measureText(words[index])
                                if (width > available && available > 0) paint.textScaleX = available / width
                                canvas.drawText(words[index], x, y, paint)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Public controls around the word grid, shared by both import entries. */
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

/** Only the word grid scrolls; candidate rows, keyboard and actions stay on screen. */
@Composable internal fun WordEntryLayout(controls: WordEntryControls, grid: WordGridState, keys: WordKeys,
    words: List<String>, notice: String?, header: @Composable ColumnScope.() -> Unit = {},
    foot: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val rowHeight = with(LocalDensity.current) { 44.dp.toPx() }
    LaunchedEffect(keys.position, controls.target, scroll.maxValue) {
        scroll.animateScrollTo((keys.position / 2 * rowHeight).toInt().coerceAtMost(scroll.maxValue))
    }
    Column(Modifier.fillMaxSize().paperSurface().padding(horizontal = 26.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        header()
        Tiny("请在无人窥视的环境中操作。")
        Segmented(listOf("12 词", "24 词"), if (controls.target == 24) 1 else 0,
            enabled = controls.enabled && controls.pendingTarget == null) { controls.requestTarget(if (it == 1) 24 else 12) }
        notice?.let { Sub(it) }
        if (controls.pendingTarget != null) {
            Sub("已输入超过 12 个词，切换为 ${controls.pendingTarget} 词将清空已输入的助记词，是否继续？")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("清空并切换", Modifier.weight(1f), selected = true, enabled = controls.enabled, onClick = controls.confirmTarget)
                Chip("保留已输入", Modifier.weight(1f), enabled = controls.enabled, onClick = controls.cancelTarget)
            }
            Spacer(Modifier.weight(1f))
        } else {
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) { EnteredWordGrid(grid, words) }
            if (controls.editing != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Tiny("正在修改第 ${controls.editing + 1} 词", Modifier.weight(1f))
                    Chip("取消修改", enabled = controls.enabled, onClick = controls.cancelEdit)
                }
            }
            if (controls.complete) {
                Tiny("请逐一核对全部单词，点按任一词可修改，确认后再校验。")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { WordKeypad(keys, words) }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp), content = foot)
    }
}

/** K3: dictionary candidates come from the public wordlist; prefix bytes are wipeable; entered indices are read back from Rust only for drawing. */
@Composable internal fun WordKeyboard(state: HostState, session: SessionController, words: List<String>) {
    var confirmDiscard by remember { mutableStateOf(false) }
    val hasEnteredWords = state.seedDraft.wordCount > 0 &&
        state.seedDraft.editingWord == null &&
        state.seedDraft.pendingWordTarget == null
    BackHandler(enabled = hasEnteredWords && !confirmDiscard) {
        confirmDiscard = true
    }
    val controls = WordEntryControls(state.seedDraft.targetWords, state.seedDraft.wordCount, state.seedDraft.editingWord, state.seedDraft.pendingWordTarget,
        !state.busy, session::requestWordTarget, session::confirmWordTarget,
        session::cancelWordTarget, session::cancelWordEdit)
    WordEntryLayout(controls,
        WordGridState(state.seedDraft.targetWords, state.seedDraft.wordCount, state.seedDraft.editingWord, !state.busy, session::displayedWord, session::editWord),
        WordKeys(state.seedDraft.editingWord ?: state.seedDraft.wordCount, state.seedDraft.prefixLength, state.seedDraft.inputRevision, !state.busy,
            state.seedDraft.wordCount > 0 && state.seedDraft.editingWord == null,
            session::canTypeLetter, session::matchesWord, session::typeLetter, session::deletePrefix,
            session::selectWord, session::popWord),
        words, if (state.seedDraft.wordsRejected) "助记词校验和无效。请对照你的纸质备份检查，点击输错的单词即可直接修改。" else null,
        foot = {
            if (controls.complete && controls.pendingTarget == null) {
                Primary("确认并校验", enabled = !state.busy, onClick = session::confirmWords)
                Ghost("撤销最后一词", enabled = !state.busy, onClick = session::popWord)
            }
            Quiet("重新输入全部", enabled = !state.busy && state.seedDraft.wordCount > 0 && state.seedDraft.pendingWordTarget == null, onClick = session::resetWords)
        })
    if (confirmDiscard) {
        Sheet(onDismiss = { confirmDiscard = false }) {
            Title("放弃已输入的助记词？")
            Sub("返回后，当前已输入的 ${state.seedDraft.wordCount} 个单词将被全部清空。")
            DangerPrimary("确认返回并清空") {
                confirmDiscard = false
                session.cancelWords()
            }
            Ghost("继续输入") { confirmDiscard = false }
        }
    }
}
@Composable internal fun ColumnScope.WordKeypad(keys: WordKeys, words: List<String>) {
    // Only the length of the private prefix is shown, never its letters.
    Text("●".repeat(keys.prefixLength), Modifier.fillMaxWidth().height(28.dp),
        fontFamily = FontFamily.Monospace, style = AppText.H1, color = TextPrimary)
    Divider()
    // Prefix bytes are private mutable state; scope all dependent controls to their public revision.
    key(keys.inputRevision) {
        Column(Modifier.fillMaxWidth().height(100.dp), verticalArrangement = Arrangement.Center) {
            when (keys.prefixLength) {
                0 -> Text(
                    "输入单词前 2 个字母，点选上方匹配词",
                    Modifier.fillMaxWidth(),
                    style = AppText.Secondary,
                    color = TextTertiary,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                1 -> Text(
                    "再输入 1 个字母显示候选词…",
                    Modifier.fillMaxWidth(),
                    style = AppText.Secondary,
                    color = TextTertiary,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                else -> {
                    val candidates = words.filter { keys.matches(it) }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (row in candidates.take(6).withIndex().chunked(3)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((ordinal, word) in row) Candidate(word, Modifier.weight(1f),
                                    "选择候选 ${ordinal + 1} · 第 ${keys.position + 1} 词 · ${keys.prefixLength} 个字母", keys.enabled) {
                                    keys.select(words.indexOf(word), keys.inputRevision)
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((rowIndex, row) in qwerty.withIndex()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (rowIndex == 2) Key(Modifier.weight(1.5f), "撤销", "撤销上一词",
                        keys.enabled && keys.undoEnabled, small = true, onClick = keys.undo)
                    for (letter in row) {
                        Key(Modifier.weight(1f), letter.toString(), "字母 $letter",
                            keys.enabled && keys.canType(letter)) { keys.type(letter) }
                    }
                    if (rowIndex == 2) Key(Modifier.weight(1.5f), "⌫", "删除字母",
                        keys.enabled && keys.prefixLength > 0, onClick = keys.delete)
                }
            }
        }
    }
}

@Composable internal fun Candidate(word: String, modifier: Modifier, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 44.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
        // Draw a public dictionary label without putting the narrowed candidate in semantics.
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.rgb(0x22, 0x22, 0x22)
                textSize = 15.sp.toPx()
                typeface = android.graphics.Typeface.MONOSPACE
                textAlign = android.graphics.Paint.Align.CENTER
            }
            drawContext.canvas.nativeCanvas.drawText(word, size.width / 2,
                size.height / 2 - (paint.ascent() + paint.descent()) / 2, paint)
        }
    }
}

/** K4: passphrase is an explicit step; skipping submits an empty passphrase. */
@Composable internal fun PassphraseChoice(state: HostState, session: SessionController) {
    Page {
        Sub("密码短语相当于在助记词之外加一把隐藏锁，会生成完全不同的钱包。")
        HintCard("注意：它不是日常解锁 PIN！大多数人不需要设置密码短语。", kind = HintKind.WARNING)
        ModeCard("不使用（推荐）", "大多数人选这项，日常只需助记词", enabled = !state.busy, accented = true, appIcon = IconKind.CIRCLE) {
            session.choosePassphrase(ByteArray(0))
        }
        ModeCard("使用密码短语", "高级功能，忘记密码短语将无法恢复资金", enabled = !state.busy, appIcon = IconKind.KEYBOARD, onClick = session::showPassphraseEntry)
    }
}

/** Passphrase controls shared by seed import and card initialization. */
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

/** Input is owned by Rust; the panel confirms the frozen revision before derivation. */
@Composable internal fun PassphraseKeyboard(state: HostState, session: SessionController) {
    var confirmDiscard by remember { mutableStateOf(false) }
    BackHandler(enabled = state.seedDraft.passphraseLength > 0 && !state.seedDraft.passphraseReviewing && !confirmDiscard) {
        confirmDiscard = true
    }
    Page(compactHeight = 660.dp * LocalDensity.current.fontScale, foot = {
        PassphraseKeypad(PassphraseKeys(state.seedDraft.passphraseLength, state.seedDraft.unicodeDigits, !state.busy && !state.seedDraft.passphraseReviewing,
            session::typeScalar, session::deleteScalar, session::typeUnicodeDigit, session::deleteUnicodeDigit,
            session::commitUnicode, session::clearPassphrase, session::backToPassphraseChoice,
            revision = state.seedDraft.passphraseRevision, read = session::readPassphrase))
        Primary("核对密码短语", enabled = !state.busy && !state.seedDraft.passphraseReviewing && state.seedDraft.passphraseLength > 0 && state.seedDraft.unicodeDigits == 0,
            onClick = session::submitTypedPassphrase)
    }) {
        Sub("密码短语不保存到本机，仅用于本次使用。")
    }
    if (state.seedDraft.passphraseReviewing && state.foreground) PassphraseReviewPanel(state.seedDraft.passphraseLength, state.seedDraft.passphraseRevision,
        session::readPassphrase, !state.busy, session::resumePassphraseEditing, session::confirmTypedPassphrase)
    if (confirmDiscard) {
        Sheet(onDismiss = { confirmDiscard = false }) {
            Title("放弃已输入的密码短语？")
            Sub("返回后，当前已输入的密码短语内容将被清空。")
            DangerPrimary("确认返回并清空") {
                confirmDiscard = false
                session.backToPassphraseChoice()
            }
            Ghost("继续输入") { confirmDiscard = false }
        }
    }
}

@Composable internal fun PassphraseReviewPanel(length: Int, revision: ULong, read: (Int, ULong) -> Int,
    enabled: Boolean, edit: () -> Unit, confirm: () -> Unit) {
    Sheet(onDismiss = edit) {
        Title("核对密码短语")
        PassphraseDisplay(length, revision, true, read)
        Tiny("空格以 ␣ 标记，不可见字符与组合标记显示码点。标记不会写入密码短语。")
        Sub("请核对大小写、空格和符号。恢复钱包时需要使用相同的密码短语，请另行可靠备份。")
        Primary("确认并继续", enabled = enabled, onClick = confirm)
        Ghost("返回修改", enabled = enabled, onClick = edit)
    }
}

@Composable internal fun ColumnScope.PassphraseKeypad(keys: PassphraseKeys) {
    var tab by remember { mutableStateOf(0) }
    var revealed by remember(keys.inputContext, keys.length == 0) { mutableStateOf(false) }
    if (keys.length == 0) Tiny("未输入")
    PassphraseDisplay(keys.length, keys.revision, revealed, keys.read)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Tiny("${keys.length} 个字符", Modifier.weight(1f))
        Chip(if (revealed) "隐藏密码短语" else "显示密码短语", enabled = keys.enabled && keys.length > 0) { revealed = !revealed }
    }
    Divider()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 450.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Segmented(listOf("小写", "大写"), if (tab < 2) tab else -1) { tab = it }
                Segmented(listOf("数字与符号", "高级字符"), if (tab >= 2) tab - 2 else -1) { tab = it + 2 }
            }
        } else {
            Segmented(listOf("小写", "大写", "数字与符号", "高级字符"), tab) { tab = it }
        }
    }
    when (tab) {
        0 -> KeyRows("abcdefghijklmnopqrstuvwxyz".chunked(8), keys)
        1 -> KeyRows("ABCDEFGHIJKLMNOPQRSTUVWXYZ".chunked(8), keys)
        2 -> KeyRows(("0123456789" + " !\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~").chunked(8), keys)
        3 -> {
            Tiny("逐位输入码点的十六进制数字，然后确认。已输入 ${keys.unicodeDigits}/6 位。")
            for (row in "0123456789ABCDEF".chunked(6)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (symbol in row) {
                        Key(Modifier.weight(1f), symbol.toString(), "码点 $symbol", keys.enabled && keys.unicodeDigits < 6) {
                            keys.typeUnicodeDigit(symbol.digitToInt(16))
                        }
                    }
                    repeat(6 - row.length) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    if (tab == 3) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("删除一位码点", Modifier.weight(1f), enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.deleteUnicodeDigit)
            Chip("确认码点", Modifier.weight(1f), selected = true, enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.commitUnicode)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (tab != 3) {
            Chip("删除字符", Modifier.weight(1f), enabled = keys.enabled && keys.length > 0, onClick = keys.deleteScalar)
        }
        Chip("清空", Modifier.weight(1f), enabled = keys.enabled && (keys.length > 0 || keys.unicodeDigits > 0),
            onClick = keys.clear)
        Chip("返回选择", Modifier.weight(1f), enabled = keys.enabled, onClick = keys.back)
    }
}

@Composable private fun KeyRows(rows: List<String>, keys: PassphraseKeys) {
    for (row in rows) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (symbol in row) {
                val name = if (symbol == ' ') "空格" else symbol.toString()
                Key(Modifier.weight(1f), name, "键 $name", keys.enabled, small = symbol == ' ') { keys.typeScalar(symbol.code) }
            }
            repeat(8 - row.length) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** K6: the fingerprint is the only seed-derived value shown; the user must compare it against their records. */
@Composable internal fun FingerprintConfirm(state: HostState, session: SessionController) {
    Page(foot = {
        Primary("指纹一致，继续", enabled = !state.busy, onClick = session::confirmFingerprint)
        Quiet("不一致，返回检查", enabled = !state.busy, onClick = session::beginImport)
    }) {
        Sub("就像核对银行卡尾号一样，请确认下方 8 位钱包指纹与电脑观察钱包或备份记录完全一致。")
        Spacer(Modifier.height(16.dp))
        FingerprintBadgeCard(state.fingerprint ?: "", sourceLabel = if (state.seedDraft.passphraseUsed) "已使用密码短语" else null)
        Spacer(Modifier.height(8.dp))
        Tiny("确认一致后，下一步将选择地址格式并进入钱包。", center = true)
    }
}

@Composable internal fun Key(modifier: Modifier = Modifier, label: String, description: String, enabled: Boolean,
    small: Boolean = false, onClick: () -> Unit) {
    val haptics = rememberAppHaptics()
    Button(
        onClick = {
            haptics.tap()
            onClick()
        },
        enabled = enabled,
        modifier = modifier.heightIn(min = 46.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Soft, contentColor = TextPrimary,
            disabledContainerColor = Soft.copy(alpha = 0.5f), disabledContentColor = Line),
        contentPadding = PaddingValues(horizontal = 1.dp, vertical = 4.dp)) {
        Text(label, style = if (small) AppText.Caption else AppText.Body, maxLines = 1)
    }
}
