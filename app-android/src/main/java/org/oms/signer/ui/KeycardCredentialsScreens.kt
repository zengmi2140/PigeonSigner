package org.oms.signer.ui

import androidx.compose.foundation.Canvas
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
        KeycardCredentialStage.PIN, KeycardCredentialStage.PIN_CONFIRM, KeycardCredentialStage.VERIFY_PIN -> key(view.pinRevision) {
            val first = view.stage == KeycardCredentialStage.PIN
            val verifying = view.stage == KeycardCredentialStage.VERIFY_PIN
            val pinTitle = when {
                first -> "设置 6 位卡片 PIN"
                verifying -> "重新输入 6 位 PIN 验证"
                else -> "再次输入 6 位 PIN"
            }
            CardPinKeyboard(
                model = CardModel.KEYCARD4,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPin,
                onCancel = session::leaveKeycardCredentials,
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = pinTitle,
                submitLabel = if (first || verifying) "继续" else "查看 12 位 PUK",
                notice = {
                    KeycardSetupStepHint(2)
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    CardActionTitle(pinTitle, center = true)
                    Sub(
                        when {
                            first -> "请避开生日或连号。下一步将生成仅显示一次的 12 位 PUK 解锁码，请备好纸笔。"
                            verifying -> "手机已清掉上次输入的 PIN。请重新输入，再贴回刚才的卡验证一次。"
                            else -> "再次输入刚才的 6 位 PIN；连续错 3 次锁卡后需用 PUK 解锁。"
                        },
                        center = true,
                    )
                },
            )
        }
        else -> {
            val centerStages = setOf(
                KeycardCredentialStage.WAIT_WRITE,
                KeycardCredentialStage.WAIT_CHECK,
                KeycardCredentialStage.WAIT_VERIFY,
                KeycardCredentialStage.VERIFIED,
                KeycardCredentialStage.STOPPED,
            )
            Page(
                spacing = 12.dp,
                centerBody = view.stage in centerStages,
                head = if (view.stage in centerStages && view.stage != KeycardCredentialStage.STOPPED) ({ KeycardSetupStepHint(2) }) else null,
                foot = {
                    when (view.stage) {
                        KeycardCredentialStage.WARNING -> Primary("开始设置 PIN", enabled = enabled, onClick = flow::confirmRisk)
                        KeycardCredentialStage.PUK -> {
                            Primary("已抄写，贴卡设置", enabled = enabled, onClick = flow::acknowledgePuk)
                            Quiet("取消", onClick = session::leaveKeycardCredentials)
                        }
                        KeycardCredentialStage.WAIT_CHECK -> {
                            if (!view.waitingForTap) Primary("贴卡核对", enabled = enabled, onClick = flow::retryTap)
                        }
                        KeycardCredentialStage.REVIEW -> {
                            if (view.status?.keysInitialized == false) {
                                Primary("继续写入密钥", enabled = enabled) { session.continueKeycardEnrollment(words) }
                            }
                            if (!view.pinVerified && view.verifyAvailable) {
                                Ghost("验证 PIN（消耗 1 次机会）", enabled = enabled, onClick = flow::startVerification)
                            }
                            Quiet("返回", onClick = session::leaveKeycardCredentials)
                        }
                        KeycardCredentialStage.WAIT_VERIFY -> {
                            if (!view.waitingForTap && view.verifyAvailable) {
                                Primary("贴卡验证", enabled = enabled, onClick = flow::retryTap)
                            }
                        }
                        KeycardCredentialStage.VERIFIED -> {
                            if (view.pinVerified) {
                                if (view.status?.keysInitialized == false) {
                                    Primary("继续写入密钥", enabled = enabled) { session.continueKeycardEnrollment(words) }
                                    Quiet("返回", onClick = session::leaveKeycardCredentials)
                                } else {
                                    Primary("完成", onClick = session::leaveKeycardCredentials)
                                }
                            } else {
                                Primary("返回查看状态", enabled = !state.busy, onClick = flow::returnToReview)
                                if (view.verifyBlocked) Quiet("返回", onClick = session::leaveKeycardCredentials)
                            }
                        }
                        else -> Unit
                    }
                },
            ) {
                if (view.stage !in centerStages && view.stage != KeycardCredentialStage.STOPPED) {
                    KeycardSetupStepHint(2)
                }
                when (view.stage) {
                    KeycardCredentialStage.WARNING -> {
                        Title("设置卡片 PIN / PUK", center = true)
                        Sub("为这张 Keycard 设置 6 位日常解锁 PIN；下一步将生成仅显示一次的 12 位 PUK 解锁码，本机不会保存。", center = true)
                        Disclosure(
                            "关于 PIN / PUK 传输",
                            listOf(
                                "凭据仅在已核验卡片身份的加密连接中发送，身份不符的卡片收不到任何凭据。",
                                "卡片已有 PIN 时不会发送凭据，也不会覆盖。",
                            ),
                        )
                    }
                    KeycardCredentialStage.PUK -> {
                        Title("抄写 12 位 PUK", center = true)
                        Sub("PUK 仅显示这一次，请立即抄在纸上并与 PIN 分开保管。PIN 连续输错锁卡后需靠它解锁。", center = true)
                        SubtleCard {
                            key(view.pukRevision, view.pukLength) { PukPanel(flow, view.pukLength) }
                        }
                    }
                    KeycardCredentialStage.WAIT_WRITE -> TapWaiting(
                        message = "",
                        title = "贴卡设置 PIN / PUK",
                        instruction = "贴在手机背面感应区，完成前请勿移开。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.WAIT_CHECK -> TapWaiting(
                        message = "",
                        title = "正在核对写入结果",
                        instruction = "请贴回同一张卡只读检查状态，不会重复发送 PIN 或 PUK。",
                        placement = if (view.waitingForTap) CardTapPlacement.APPROACH else CardTapPlacement.READY,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.REVIEW -> {
                        Title("PIN / PUK 已设置", center = true)
                        CardIdentityStatusCard(
                            name = "Keycard 4.0",
                            rows = buildList {
                                add(Triple("PIN 状态", "已设置", null))
                                view.status?.let { status ->
                                    add(Triple("PIN 剩余次数", "${status.pinTries} 次", null))
                                    add(Triple("PUK 剩余次数", "${status.pukTries} 次", null))
                                }
                            },
                        )
                        HintCard("卡片无法回传 PIN 明文。若输入无误可直接继续；如曾中断不确定，可先验证一次（消耗 1 次机会）。", kind = HintKind.WARNING)
                    }
                    KeycardCredentialStage.WAIT_VERIFY -> TapWaiting(
                        message = "",
                        title = "贴卡验证 PIN",
                        instruction = "请贴回刚才同一张卡验证一次（消耗 1 次机会），不会自动重试。",
                        placement = if (view.waitingForTap) CardTapPlacement.APPROACH else CardTapPlacement.READY,
                        animate = view.waitingForTap && state.foreground && !state.endConfirmation,
                    )
                    KeycardCredentialStage.VERIFIED -> {
                        HeroBadge(
                            if (view.pinVerified) IconKind.CHECK else IconKind.WARNING,
                            if (view.pinVerified) HintKind.SUCCESS else HintKind.DANGER,
                        )
                        Title(if (view.pinVerified) "PIN 已验证" else "PIN 未通过", center = true)
                        Sub(
                            when {
                                view.pinVerified -> "卡片已接受刚设置的 6 位 PIN，接下来可继续写入钱包助记词。"
                                view.verifyBlocked -> "PIN 已锁定，请使用 PUK 解锁或重置卡片。"
                                else -> "PIN 不正确，剩余 ${view.verifyRemaining} 次尝试机会。请核对后谨慎输入。"
                            },
                            center = true,
                        )
                    }
                    KeycardCredentialStage.STOPPED -> {
                        HeroBadge(IconKind.WARNING, HintKind.DANGER)
                        Title("本次操作已停止", center = true)
                    }
                }
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }
    }
}

private val PUK_DIGITS = arrayOf("0", "1", "2", "3", "4", "5", "6", "7", "8", "9")

/** Draws the twelve PUK digits one scalar at a time on one line; no multi-digit buffer enters the Kotlin heap. */
@Composable private fun ColumnScope.PukPanel(flow: KeycardCredentialsFlow, length: Int) {
    Canvas(Modifier.fillMaxWidth().height(56.dp)
        .clearAndSetSemantics { contentDescription = "PUK 共 $length 位" }) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0x0f, 0x17, 0x2a)
            textSize = 24.sp.toPx()
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
        val groups = (length + 3) / 4
        var digitWidth = paint.measureText("0")
        var groupGap = 14.dp.toPx()
        val maxTotalWidth = size.width - 8.dp.toPx()
        val needed = length * digitWidth + (groups - 1).coerceAtLeast(0) * groupGap
        if (needed > maxTotalWidth && needed > 0f && maxTotalWidth > 0f) {
            val scale = maxTotalWidth / needed
            paint.textSize *= scale
            digitWidth *= scale
            groupGap *= scale
        }
        val groupWidth = 4 * digitWidth + groupGap
        val totalWidth = groups * 4 * digitWidth + (groups - 1).coerceAtLeast(0) * groupGap
        val start = ((size.width - totalWidth) / 2f).coerceAtLeast(0f)
        val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
        for (index in 0 until length) {
            val digit = flow.pukDigit(index)
            if (digit in 0..9) {
                val group = index / 4
                val offsetInGroup = index % 4
                val x = start + group * groupWidth + offsetInGroup * digitWidth
                drawContext.canvas.nativeCanvas.drawText(PUK_DIGITS[digit], x, y, paint)
            }
        }
    }
}
