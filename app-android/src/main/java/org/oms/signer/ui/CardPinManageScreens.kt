package org.oms.signer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.CardCredentialAction
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIssuer
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.CardPinManageStage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardSessionLabel

private fun pinManageTapMessage(nfc: NfcReaderState): String =
    if (nfc.status == NfcReaderStatus.IDLE || nfc.status == NfcReaderStatus.SCANNING) ""
    else cardNfcMessage(nfc.status)

@Composable
private fun PinManagePrompt(title: String, guidance: String) {
    Text(title, Modifier.fillMaxWidth(), color = DeepInk, textAlign = TextAlign.Center,
        style = AppText.H1.copy(fontSize = 18.sp, lineHeight = 24.sp))
    Text(guidance, Modifier.fillMaxWidth(), color = TextSecondary, textAlign = TextAlign.Center,
        style = AppText.Body.copy(fontSize = 13.sp, lineHeight = 20.sp))
}

@Composable
internal fun CardPinManageScreen(
    state: HostState,
    session: SessionController,
    nfc: NfcReaderState,
    words: List<String> = emptyList(),
) {
    val view = state.cardPinManage ?: return
    val flow = session.cardPinManage
    val enabled = !state.busy && nfc.availability == NfcAvailability.ENABLED
    val probe = view.probe
    val cardCaption = view.matchedCardLabel ?: view.expectedCardLabel ?: cardSessionLabel(probe?.model ?: CardModel.KEYCARD4)
    val unblockFlow = view.selectedAction == CardCredentialAction.UNBLOCK_PIN

    when (view.stage) {
        CardPinManageStage.ENTER_OLD_PIN,
        CardPinManageStage.ENTER_NEW_PIN,
        CardPinManageStage.CONFIRM_NEW_PIN,
        CardPinManageStage.VERIFY_NEW_PIN_INPUT -> {
            val activeModel = probe?.model ?: CardModel.SATOCHIP_V0_16
            val rules = probe?.pinRules
            val range = if (rules != null) {
                rules.minLen.toInt()..rules.maxLen.toInt()
            } else {
                4..16
            }
            val pillText = when (view.stage) {
                CardPinManageStage.VERIFY_NEW_PIN_INPUT -> "验证新 PIN · 仅试 1 次"
                else -> if (unblockFlow) "PUK 解锁并重设 · $cardCaption" else "修改卡片 PIN · $cardCaption"
            }
            val oldTriesText = probe?.pinTriesRemaining?.let { "剩余 $it 次尝试机会" } ?: "剩余尝试机会待读取"
            val headingText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> "输入当前卡片 PIN"
                CardPinManageStage.ENTER_NEW_PIN -> "设置新的卡片 PIN"
                CardPinManageStage.CONFIRM_NEW_PIN -> "再次输入新的卡片 PIN"
                else -> "输入刚设置的新 PIN"
            }
            val guidanceText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> "当前卡片 PIN $oldTriesText；仅在提交时贴卡验证。"
                CardPinManageStage.ENTER_NEW_PIN -> if (activeModel == CardModel.KEYCARD4) {
                    "新 PIN 为 6 位数字，不能与 12 位 PUK 的前 6 位相同。"
                } else {
                    "新 PIN 为 ${range.first} 到 ${range.last} 位数字。"
                }
                CardPinManageStage.CONFIRM_NEW_PIN -> "请确认两次输入的新 PIN 完全一致。"
                else -> "仅发往刚才同一张卡验证 1 次，不会自动重试。请勿尝试旧 PIN。"
            }
            val buttonText = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> "设置新 PIN"
                CardPinManageStage.ENTER_NEW_PIN -> "确认新 PIN"
                CardPinManageStage.CONFIRM_NEW_PIN -> "贴卡提交修改"
                else -> "贴卡验证新 PIN"
            }
            val onSubmit: (ByteArray) -> Boolean = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> flow::submitOldPin
                CardPinManageStage.ENTER_NEW_PIN -> flow::submitNewPin
                CardPinManageStage.CONFIRM_NEW_PIN -> flow::submitConfirmNewPin
                else -> flow::submitVerifyNewPin
            }
            key(view.stage, view.pinRevision) {
                CardPinKeyboard(
                    model = activeModel,
                    registerCleanup = session::registerSecretCleanup,
                    onSubmit = onSubmit,
                    onCancel = {
                        if (!flow.back()) session.leaveCardPinManage()
                    },
                    onDisposeCancel = {},
                    submitEnabled = enabled,
                    title = headingText,
                    submitLabel = buttonText,
                    customRange = range,
                    credentialLabel = "PIN",
                    revision = view.pinRevision,
                    notice = {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            StatusBadge(pillText, color = TextSecondary, backgroundColor = Color(0xffe6ebf2))
                        }
                        val triesLeft = probe?.pinTriesRemaining
                        val triesLow = view.stage == CardPinManageStage.ENTER_OLD_PIN &&
                            triesLeft != null && triesLeft <= 2.toUByte() && triesLeft > 0.toUByte()
                        if (triesLow && view.notice == null) {
                            HintCard("注意：卡片 PIN 仅剩 $triesLeft 次尝试机会，耗尽后卡片将锁定。", kind = HintKind.WARNING)
                        }
                        view.notice?.let {
                            val danger = view.stage == CardPinManageStage.ENTER_OLD_PIN ||
                                view.stage == CardPinManageStage.VERIFY_NEW_PIN_INPUT
                            HintCard(it, kind = if (danger) HintKind.DANGER else HintKind.WARNING)
                        }
                    },
                    inputPrompt = {
                        PinManagePrompt(headingText, guidanceText)
                    },
                )
            }
        }

        CardPinManageStage.ENTER_PUK -> key(view.pinRevision) {
            val triesLeft = probe?.pukTriesRemaining
            val triesLabel = triesLeft?.let { "$it 次" } ?: "可用"
            val triesLow = triesLeft != null && triesLeft <= 2.toUByte() && triesLeft > 0.toUByte()
            CardPinKeyboard(
                model = CardModel.KEYCARD4,
                registerCleanup = session::registerSecretCleanup,
                onSubmit = flow::submitPuk,
                onCancel = {
                    if (!flow.back()) session.leaveCardPinManage()
                },
                onDisposeCancel = {},
                submitEnabled = enabled,
                title = "输入 12 位 PUK",
                submitLabel = "继续设置新 PIN",
                customRange = 12..12,
                credentialLabel = "PUK",
                fixedSlots = 12,
                revision = view.pinRevision,
                notice = {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        StatusBadge(
                            "$cardCaption · PUK 剩余 $triesLabel",
                            color = TextSecondary,
                            backgroundColor = Color(0xffe6ebf2),
                        )
                    }
                    if (triesLow && view.notice == null) {
                        HintCard("注意：PUK 仅剩 $triesLeft 次尝试机会，耗尽后卡片将永久锁定。", kind = HintKind.WARNING)
                    }
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    PinManagePrompt("输入 12 位 PUK", "连续输错会导致 PUK 永久锁定，请对照纸质备份输入。")
                },
            )
        }

        CardPinManageStage.TAP_IDENTIFY -> {
            val promptTarget = view.expectedCardLabel?.let { "请将「$it」" } ?: "将卡片"
            Page(
                spacing = 12.dp,
                centerBody = true,
                foot = {
                    if (!view.waitingForTap) {
                        Primary("重新贴卡识别", enabled = enabled, onClick = flow::retryIdentifyTap)
                    }
                    Quiet("取消", enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = pinManageTapMessage(nfc),
                        title = "贴卡识别",
                        instruction = "${promptTarget}贴在手机背面感应区，完成前请勿移开。这一步仅读取状态，不输入 PIN。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    HeroBadge(IconKind.CARD, HintKind.INFO)
                    Title("识别卡片", center = true)
                    Sub("${promptTarget}贴在手机背面感应区，完成前请勿移开。这一步仅读取状态，不输入 PIN。", center = true)
                    view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }

        CardPinManageStage.FIRST_USE_RISK -> {
            Page(
                spacing = 12.dp,
                foot = {
                    Primary("继续修改 PIN", enabled = enabled) {
                        flow.confirmFirstUseRisk(true)
                    }
                    Quiet("取消", enabled = !state.busy) {
                        flow.confirmFirstUseRisk(false)
                    }
                },
            ) {
                Title("首次使用此卡片", center = true)
                Sub("本机还没有记住这张 Satochip 0.12 卡片。", center = true)
                CardIdentityStatusCard(
                    name = "Satochip 0.12",
                    subtitle = "尚未保存到我的卡片",
                    rows = listOf(
                        Triple("证书状态", "无出厂硬件证书链", null),
                        Triple("身份读取", "需先验证 PIN", HintKind.WARNING),
                    ),
                )
                Disclosure(
                    "为什么需先验证 PIN",
                    listOf("受 0.12 协议限制，首次贴卡须先验证当前 PIN 后才能读取卡片身份。请在私密安全的环境操作，防范附近假卡或中继设备套取 PIN。"),
                )
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }

        CardPinManageStage.CARD_OVERVIEW -> {
            val currentProbe = probe ?: return
            val label = view.matchedCardLabel
            val modelLabel = cardSessionLabel(currentProbe.model)
            val triesLeft = currentProbe.pinTriesRemaining
            val recoveryLeft = currentProbe.pukTriesRemaining
            val triesLow = triesLeft != null && triesLeft <= 2.toUByte()
            val recoveryLow = recoveryLeft != null && recoveryLeft <= 2.toUByte()
            val uninit = !currentProbe.initialized
            val noRecoveryLeft = currentProbe.pinBlocked && currentProbe.model == CardModel.KEYCARD4 && recoveryLeft == 0.toUByte()
            val satoBlocked = currentProbe.pinBlocked && currentProbe.model != CardModel.KEYCARD4
            val keycardBlocked = currentProbe.pinBlocked && currentProbe.model == CardModel.KEYCARD4 && !noRecoveryLeft
            val headingText = when {
                uninit -> "卡片尚未初始化"
                noRecoveryLeft -> "PIN 与 PUK 均已锁定"
                currentProbe.pinBlocked -> "卡片 PIN 已锁定"
                else -> "卡片状态正常"
            }
            val savedSubtitle = when {
                label != null -> "$modelLabel · 已保存到我的卡片"
                view.identityVerified || currentProbe.registered -> "$modelLabel · 已保存到我的卡片"
                else -> "$modelLabel · 尚未保存到我的卡片"
            }
            Page(
                spacing = 12.dp,
                foot = {
                    when {
                        uninit -> Primary("开始初始化", enabled = enabled) { session.startInitFromPinManage(words) }
                        keycardBlocked -> Primary("使用 PUK 解锁并重设 PIN", enabled = enabled, onClick = flow::startUnblockPin)
                        currentProbe.pinBlocked -> Primary("前往重置卡片", enabled = enabled, onClick = session::startResetFromPinManage)
                        else -> Primary("修改卡片 PIN", enabled = enabled, onClick = flow::startChangePin)
                    }
                    Quiet("返回", enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                Title(headingText, center = true)
                if (!uninit && !currentProbe.pinBlocked) {
                    Sub("修改 PIN 不会影响卡内钱包与助记词备份。", center = true)
                }
                CardIdentityStatusCard(
                    name = label ?: modelLabel,
                    subtitle = savedSubtitle,
                    rows = buildList {
                        add(
                            Triple(
                                "卡片状态",
                                if (uninit) "未初始化" else if (currentProbe.pinBlocked) "PIN 已锁定" else "正常",
                                if (uninit) HintKind.WARNING else if (currentProbe.pinBlocked) HintKind.DANGER else HintKind.SUCCESS,
                            ),
                        )
                        add(
                            Triple(
                                "PIN 剩余次数",
                                when {
                                    uninit -> "未设置"
                                    currentProbe.pinBlocked -> "0 次"
                                    else -> triesLeft?.let { "$it 次" } ?: "可用"
                                },
                                if (currentProbe.pinBlocked || triesLow) HintKind.DANGER else null,
                            ),
                        )
                        recoveryLeft?.let { rem ->
                            add(
                                Triple(
                                    "PUK 剩余次数",
                                    "$rem 次",
                                    when {
                                        rem == 0.toUByte() -> HintKind.DANGER
                                        rem <= 2.toUByte() -> HintKind.WARNING
                                        else -> null
                                    },
                                ),
                            )
                        }
                    },
                )
                when {
                    uninit -> HintCard("此卡尚未设置 PIN，请先完成初始化。", kind = HintKind.WARNING)
                    keycardBlocked -> HintCard("PIN 已锁定，请使用初始化时备份的 12 位 PUK 解锁并重设。", kind = HintKind.DANGER)
                    noRecoveryLeft -> HintCard("PIN 与 PUK 均已锁死，需重置卡片后重新导入备份。", kind = HintKind.DANGER)
                    satoBlocked -> HintCard("PIN 已锁定且该卡不支持 PUK 解锁；备好助记词后可重置卡片。", kind = HintKind.DANGER)
                    triesLow || recoveryLow -> HintCard("剩余尝试次数较低，请仔细确认后再输入，避免卡片锁定。", kind = HintKind.WARNING)
                }
                currentProbe.identityFingerprint?.let { fp ->
                    val issuerText = when (currentProbe.issuer) {
                        KeycardIssuer.TEST -> "测试证书"
                        KeycardIssuer.OTHER -> "未知签发者"
                        KeycardIssuer.PRODUCTION, null -> null
                    }
                    val matchLine = if (view.identityVerified || currentProbe.registered) "已匹配本机记录" else null
                    Disclosure(
                        "查看卡片身份信息",
                        listOfNotNull(
                            "卡片身份：$fp",
                            issuerText?.let { "证书状态：$it" },
                            matchLine?.let { "身份核验：$it" },
                        ),
                    )
                }
                view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
            }
        }

        CardPinManageStage.TAP_SUBMIT -> {
            Page(
                centerBody = true,
                foot = {
                    Quiet("取消", enabled = !state.busy, onClick = flow::onTapCancelled)
                },
            ) {
                TapWaiting(
                    message = pinManageTapMessage(nfc),
                    title = if (unblockFlow) "贴卡执行 PUK 解锁" else "贴卡提交新 PIN",
                    instruction = "请将「$cardCaption」贴在手机背面感应区，完成前请勿移开。",
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.UNKNOWN_OUTCOME -> {
            val canVerify = view.canVerifyNewPin()
            val modelLabel = probe?.let { cardSessionLabel(it.model) } ?: cardSessionLabel(CardModel.KEYCARD4)
            Page(
                spacing = 12.dp,
                centerBody = view.waitingForTap,
                foot = {
                    if (view.waitingForTap) {
                        Quiet("取消", enabled = !state.busy, onClick = flow::onTapCancelled)
                    } else {
                        Primary("只读检查卡片状态", enabled = enabled, onClick = flow::startUnknownCheckTap)
                        if (canVerify) {
                            Ghost("验证新 PIN（消耗 1 次机会）", enabled = enabled, onClick = flow::startVerifyNewPinEntry)
                        }
                        Quiet("退出核对", enabled = !state.busy, onClick = session::leaveCardPinManage)
                    }
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = pinManageTapMessage(nfc),
                        title = "贴卡只读检查",
                        instruction = "请贴回同一张卡只读检查状态，不会再次提交修改指令。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title("PIN 修改结果待确认", center = true)
                    Sub("新 PIN 可能已生效。请先贴回同一张卡只读检查状态。", center = true)
                    CardIdentityStatusCard(
                        name = cardCaption,
                        subtitle = "$modelLabel · ${if (view.matchedCardLabel != null || probe?.registered == true) "已保存到我的卡片" else "等待核对"}",
                        rows = listOf(
                            Triple("新 PIN", "结果待确认", HintKind.WARNING),
                            Triple("PIN 剩余次数", view.unknownCheck?.pinTriesRemaining?.let { "$it 次" } ?: "待读取", null),
                        ),
                    )
                    HintCard("若只读检查后仍不确定，可用新 PIN 验证 1 次；切勿用旧 PIN 试错锁卡。", kind = HintKind.WARNING)
                    view.notice?.let { HintCard(it, kind = HintKind.INFO) }
                    if (view.verifyAttempted) {
                        HintCard("已执行过单次新 PIN 验证，本次操作不允许继续在此页反复尝试。", kind = HintKind.INFO)
                    }
                }
            }
        }

        CardPinManageStage.TAP_VERIFY_NEW_PIN -> {
            Page(
                centerBody = true,
                foot = {
                    Quiet("取消", enabled = !state.busy, onClick = flow::onTapCancelled)
                },
            ) {
                TapWaiting(
                    message = pinManageTapMessage(nfc),
                    title = "贴卡单次验证新 PIN",
                    instruction = "请将「$cardCaption」贴在手机背面感应区，完成前请勿移开。",
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.SUCCESS -> {
            val res = view.result
            val isUnblock = res?.action == CardCredentialAction.UNBLOCK_PIN
            Page(
                spacing = 12.dp,
                centerBody = true,
                foot = {
                    Primary("完成", enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                HeroBadge(IconKind.CHECK, HintKind.SUCCESS)
                Title(if (isUnblock) "PIN 已解锁并重设" else "卡片 PIN 已更新", center = true)
                Sub("新 PIN 已写入并通过验证，卡内私钥、地址与原备份均保持不变。", center = true)
            }
        }

        CardPinManageStage.STOPPED -> {
            Page(
                centerBody = true,
                foot = {
                    Primary("返回", enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                HeroBadge(IconKind.WARNING, HintKind.DANGER)
                Title("PIN 管理已结束", center = true)
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                    ?: Sub("暂存凭据已安全清除。", center = true)
            }
        }
    }
}
