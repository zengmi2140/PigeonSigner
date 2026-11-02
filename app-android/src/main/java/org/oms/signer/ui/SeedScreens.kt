package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (row in 0 until grid.target / 3) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (column in 0 until 3) {
                    val position = row * 3 + column
                    val entered = position < grid.entered
                    val highlighted = position == current
                    val status = when {
                        position == grid.editing -> "正在修改"
                        entered -> "已输入，点按修改"
                        highlighted -> "当前输入"
                        else -> "未输入"
                    }
                    Box(Modifier.weight(1f).height(34.dp)
                        .border(if (highlighted) 2.dp else 1.dp, if (highlighted) Ink else Line, RoundedCornerShape(8.dp))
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
                            canvas.drawText("${position + 1}", 6.dp.toPx(), y, paint)
                            val index = if (entered) grid.read(position) else -1
                            if (index in words.indices) {
                                val x = 26.dp.toPx()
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

/** Body of the word entry page: count switch, grid, and either the keypad or the completion note. */
@Composable internal fun ColumnScope.WordEntryBody(controls: WordEntryControls, grid: WordGridState, keys: WordKeys,
    words: List<String>, notice: String?) {
    Tiny("请在无人窥视的环境中操作。")
    Segmented(listOf("12 词", "24 词"), if (controls.target == 24) 1 else 0,
        enabled = controls.enabled && controls.pendingTarget == null) { controls.requestTarget(if (it == 1) 24 else 12) }
    notice?.let { Sub(it) }
    if (controls.pendingTarget != null) {
        Sub("切换到 ${controls.pendingTarget} 词会清空已输入的 ${controls.entered} 个词。")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("清空并切换", Modifier.weight(1f), selected = true, enabled = controls.enabled, onClick = controls.confirmTarget)
            Chip("保留已输入", Modifier.weight(1f), enabled = controls.enabled, onClick = controls.cancelTarget)
        }
        return
    }
    EnteredWordGrid(grid, words)
    if (controls.editing != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tiny("正在修改第 ${controls.editing + 1} 词，选择新词后替换。", Modifier.weight(1f))
            Chip("取消修改", enabled = controls.enabled, onClick = controls.cancelEdit)
        }
    }
    if (controls.complete) {
        Sub("已输入全部 ${controls.target} 个词。请逐一与备份核对，点按任一词可修改，确认后再校验。")
    } else {
        WordKeypad(keys, words)
    }
}

/** K3: dictionary candidates come from the public wordlist; prefix bytes are wipeable; entered indices are read back from Rust only for drawing. */
@Composable internal fun WordKeyboard(state: HostState, session: SessionController, words: List<String>) {
    val controls = WordEntryControls(state.targetWords, state.wordCount, state.editingWord, state.pendingWordTarget,
        !state.busy, session::requestWordTarget, session::confirmWordTarget,
        session::cancelWordTarget, session::cancelWordEdit)
    Page(foot = {
        if (controls.complete && controls.pendingTarget == null) {
            Primary("确认并校验", enabled = !state.busy, onClick = session::confirmWords)
            Ghost("撤销最后一词", enabled = !state.busy, onClick = session::popWord)
        }
        Quiet("重新输入全部", enabled = !state.busy && state.wordCount > 0 && state.pendingWordTarget == null, onClick = session::resetWords)
    }) {
        WordEntryBody(controls,
            WordGridState(state.targetWords, state.wordCount, state.editingWord, !state.busy, session::displayedWord, session::editWord),
            WordKeys(state.editingWord ?: state.wordCount, state.prefixLength, state.inputRevision, !state.busy,
                state.wordCount > 0 && state.editingWord == null,
                session::canTypeLetter, session::matchesWord, session::typeLetter, session::deletePrefix,
                session::selectWord, session::popWord),
            words, if (state.wordsRejected) "校验和不正确，已清除全部已输入的词。请核对备份后重新输入。" else null)
    }
}
@Composable internal fun ColumnScope.WordKeypad(keys: WordKeys, words: List<String>) {
    // Only the length of the private prefix is shown, never its letters.
    Text(if (keys.prefixLength == 0) "输入单词的前几个字母" else "●".repeat(keys.prefixLength),
        Modifier.fillMaxWidth().padding(vertical = 6.dp), fontFamily = FontFamily.Monospace,
        fontSize = if (keys.prefixLength == 0) 15.sp else 26.sp, color = if (keys.prefixLength == 0) Faint else Ink)
    Divider()
    // Prefix bytes are private mutable state; scope all dependent controls to their public revision.
    key(keys.inputRevision) {
        if (keys.prefixLength >= 2) {
            val candidates = words.filter { keys.matches(it) }
            for (row in candidates.take(6).withIndex().chunked(3)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((ordinal, word) in row) Candidate(word, Modifier.weight(1f),
                        "选择候选 ${ordinal + 1} · 第 ${keys.position + 1} 词 · ${keys.prefixLength} 个字母", keys.enabled) {
                        keys.select(words.indexOf(word), keys.inputRevision)
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (candidates.size > 6) Tiny("候选较多，继续输入字母可缩小范围。")
        } else {
            Tiny("至少输入两个字母后显示候选词。")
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
        shape = RoundedCornerShape(22.dp), border = BorderStroke(1.5.dp, Ink),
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
    Page(foot = {
        Primary("跳过 passphrase", enabled = !state.busy) { session.choosePassphrase(ByteArray(0)) }
        Ghost("输入 passphrase", enabled = !state.busy, onClick = session::showPassphraseEntry)
    }) {
        Title("使用 passphrase？")
        Sub("忘记 passphrase 将无法找回钱包。")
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
)

/** K5: only wipeable UTF-8 bytes enter Rust; nothing typed is ever rendered as content. */
@Composable internal fun PassphraseKeyboard(state: HostState, session: SessionController) {
    Page(foot = {
        Primary("提交 passphrase", enabled = !state.busy && state.passphraseLength > 0 && state.unicodeDigits == 0,
            onClick = session::submitTypedPassphrase)
    }) {
        PassphraseKeypad(PassphraseKeys(state.passphraseLength, state.unicodeDigits, !state.busy,
            session::typeScalar, session::deleteScalar, session::typeUnicodeDigit, session::deleteUnicodeDigit,
            session::commitUnicode, session::clearPassphrase, session::backToPassphraseChoice))
    }
}

@Composable internal fun ColumnScope.PassphraseKeypad(keys: PassphraseKeys) {
    var tab by remember { mutableStateOf(0) }
    Text(if (keys.length == 0) "未输入" else "●".repeat(keys.length.coerceAtMost(40)) +
        if (keys.length > 40) "…" else "", Modifier.padding(top = 6.dp),
        fontFamily = FontFamily.Monospace, fontSize = 20.sp, color = if (keys.length == 0) Faint else Ink)
    Tiny("${keys.length} 个字符 · 内容不显示，只用应用内置键盘")
    Divider()
    Segmented(listOf("小写", "大写", "数字与符号", "Unicode 码点"), tab) { tab = it }
    when (tab) {
        0 -> KeyRows("abcdefghijklmnopqrstuvwxyz".chunked(7), keys)
        1 -> KeyRows("ABCDEFGHIJKLMNOPQRSTUVWXYZ".chunked(7), keys)
        2 -> KeyRows(("0123456789" + " !\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~").chunked(7), keys)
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
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (tab == 3) {
            Chip("删除一位码点", Modifier.weight(1f), enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.deleteUnicodeDigit)
            Chip("确认码点", Modifier.weight(1f), selected = true, enabled = keys.enabled && keys.unicodeDigits > 0, onClick = keys.commitUnicode)
        } else {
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
            repeat(7 - row.length) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** K6: the fingerprint is the only seed-derived value shown; the user must compare it against their records. */
@Composable internal fun FingerprintConfirm(state: HostState, session: SessionController) {
    Page(foot = {
        Primary("一致，开始会话", enabled = !state.busy, onClick = session::confirmFingerprint)
        Quiet("不一致，重新导入", enabled = !state.busy, onClick = session::beginImport)
    }) {
        Title("核对指纹")
        Sub("与备份记录或桌面钱包显示的一致才确认。")
        Spacer(Modifier.height(24.dp))
        Fingerprint(state.fingerprint ?: "")
        Tiny("主密钥指纹")
        Tiny(if (state.passphraseUsed) "已使用 passphrase" else "未使用 passphrase")
    }
}

@Composable internal fun Key(modifier: Modifier = Modifier, label: String, description: String, enabled: Boolean,
    small: Boolean = false, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 46.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Soft, contentColor = Ink,
            disabledContainerColor = Soft.copy(alpha = 0.5f), disabledContentColor = Line),
        contentPadding = PaddingValues(horizontal = 1.dp, vertical = 4.dp)) {
        Text(label, fontSize = if (small) 12.sp else 16.sp, maxLines = 1)
    }
}
