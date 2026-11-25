package org.oms.signer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardCredentialStage
import org.oms.signer.session.KeycardCredentialsFlow
import org.oms.signer.session.SessionController

@Composable internal fun KeycardCredentialsScreen(state: HostState, session: SessionController, nfc: NfcAvailability, words: List<String> = emptyList()) {
    val view = state.keycardCredentials ?: return
    val flow = session.keycardCredentials
    val enabled = !state.busy && nfc == NfcAvailability.ENABLED
    when (view.stage) {
        KeycardCredentialStage.PIN, KeycardCredentialStage.PIN_CONFIRM -> key(view.pinRevision) {
            val first = view.stage == KeycardCredentialStage.PIN
            CardPinKeyboard(
                model = CardModel.KEYCARD4,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = session::leaveKeycardCredentials,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = if (first) "设置 6 位 PIN" else "再次输入 PIN",
                submitLabel = if (first) "下一步" else "确认 PIN",
                notice = {
                    KeycardSetupStepHint(2)
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    CardActionTitle(if (first) "设置 6 位 PIN" else "再次输入 PIN", center = true)
                    CardInstruction(if (first) "PIN 用于日常贴卡授权。遗忘或锁定后只能用 PUK 解锁。" else "请再次输入同一个 PIN。", center = true)
                },
            )
        }
        else -> Page {
            if (view.stage != KeycardCredentialStage.STOPPED) KeycardSetupStepHint(2)
            when (view.stage) {
                KeycardCredentialStage.WARNING -> {
                    Title("设置卡片 PIN／PUK")
                    Sub("为这张已核验的 Keycard 设置 6 位日常解锁 PIN。")
                    HintCard("PUK 解锁码由本机生成并只显示一次，应用不会保存 PIN 或 PUK。", kind = HintKind.INFO)
                    Disclosure(
                        "了解详情",
                        listOf(
                            "凭据只在本次已核验卡片身份的加密连接中发送；身份不符的卡片收不到任何凭据。",
                            "卡片已有 PIN 时不会发送凭据，也不会覆盖。",
                        ),
                        dropdown = true,
                    )
                    Primary("我已了解，设置 PIN", enabled = enabled, onClick = flow::confirmRisk)
                }
                KeycardCredentialStage.PUK, KeycardCredentialStage.SHOW_PUK -> {
                    val first = view.stage == KeycardCredentialStage.PUK
                    Title(if (first) "抄写 PUK" else "卡片 PUK")
                    Sub(if (first) "PUK 只在本机显示这一次。请立即抄写，并与 PIN 分开保管。" else "这是本次生成的 PUK，离开后不再显示。")
                    key(view.pukRevision, view.pukLength) { PukPanel(flow, view.pukLength) }
                    HintCard("PIN 连续错误后可用 PUK 解锁。应用不会保存或再次生成 PUK。")
                    if (first) {
                        Primary("我已抄写 PUK，贴卡设置", enabled = enabled, onClick = flow::acknowledgePuk)
                        Quiet("取消", onClick = session::leaveKeycardCredentials)
                    } else {
                        Primary("返回", onClick = flow::hidePuk)
                    }
                }
                KeycardCredentialStage.WAIT_WRITE -> {
                    Title("贴卡设置 PIN／PUK")
                    Sub("请贴这张已核验的卡并保持贴合。凭据只发送一次，完成前不要移开。")
                }
                KeycardCredentialStage.WAIT_CHECK -> {
                    Title("贴卡核对状态")
                    Sub("请再次贴卡，用新通道只读核对。不会再次发送 PIN 或 PUK。")
                    if (!view.waitingForTap) Primary("贴卡核对", enabled = enabled, onClick = flow::retryTap)
                }
                KeycardCredentialStage.REVIEW -> {
                    Title("PIN／PUK 已设置")
                    view.status?.let { status ->
                        HintCard("卡片报告已设置 PIN：PIN 剩余 ${status.pinTries} 次，PUK 剩余 ${status.pukTries} 次。")
                        HintCard(if (status.keysInitialized) "卡片报告已有钱包。本步骤没有修改钱包。" else "卡片报告尚无钱包。")
                    }
                    HintCard("已设置状态不能证明 PIN 就是你刚输入的 PIN。验证会消耗一次 PIN 尝试。")
                    if (!view.pinVerified && view.pukAvailable) {
                        Primary("验证 PIN（消耗一次尝试）", enabled = enabled, onClick = flow::startVerification)
                    }
                    if (view.status?.keysInitialized == false) {
                        Primary("继续写入密钥", enabled = enabled) { session.continueKeycardEnrollment(words) }
                    }
                    if (view.pukAvailable) Ghost("再次显示 PUK", onClick = flow::showPuk)
                    Ghost("返回", onClick = session::leaveKeycardCredentials)
                }
                KeycardCredentialStage.WAIT_VERIFY -> {
                    Title("贴卡验证 PIN")
                    Sub("请贴同一张卡。PIN 只发送一次；错误会消耗一次剩余尝试。")
                    if (!view.waitingForTap) Primary("贴卡验证", enabled = enabled, onClick = flow::retryTap)
                }
                KeycardCredentialStage.VERIFIED -> {
                    Title(if (view.pinVerified) "PIN 已验证" else "PIN 未通过")
                    HintCard(when {
                        view.pinVerified -> "卡片接受了刚设置的 PIN。"
                        view.verifyBlocked -> "PIN 已锁定。请用 PUK 解锁，或按备份恢复卡片。"
                        else -> "PIN 不正确，剩余 ${view.verifyRemaining} 次尝试。没有自动重试。"
                    })
                    if (view.pinVerified && view.status?.keysInitialized == false) {
                        Primary("继续写入密钥", enabled = enabled) { session.continueKeycardEnrollment(words) }
                        Ghost("返回", onClick = session::leaveKeycardCredentials)
                    } else Primary(if (view.pinVerified) "完成" else "返回", onClick = session::leaveKeycardCredentials)
                }
                KeycardCredentialStage.STOPPED -> Title("本次操作已停止")
            }
            view.notice?.let { HintCard(it) }
        }
    }
}

/** Draws the twelve PUK digits on a canvas; the complete secret never becomes a String. */
@Composable private fun ColumnScope.PukPanel(flow: KeycardCredentialsFlow, length: Int) {
    Canvas(Modifier.fillMaxWidth().height(64.dp)
        .clearAndSetSemantics { contentDescription = "PUK 共 $length 位" }) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0x1a, 0x26, 0x43)
            textSize = 24.sp.toPx()
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val chars = CharArray(length)
        try {
            for (index in 0 until length) {
                val digit = flow.pukDigit(index)
                chars[index] = if (digit in 0..9) ('0' + digit) else ' '
            }
            val digitWidth = paint.measureText("0")
            val groupGap = 16.dp.toPx()
            val groupWidth = 4 * digitWidth + groupGap
            val groups = (length + 3) / 4
            val start = (size.width - (groups * groupWidth - groupGap)) / 2
            val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
            for (group in 0 until groups) {
                val offset = group * 4
                val count = minOf(4, length - offset)
                drawContext.canvas.nativeCanvas.drawText(chars, offset, count, start + group * groupWidth, y, paint)
            }
        } finally {
            chars.fill('\u0000')
        }
    }
}
