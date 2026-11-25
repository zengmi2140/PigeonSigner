package org.oms.signer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIssuer
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.session.CardPinManageStage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.session.cardNfcMessage
import org.oms.signer.session.cardProtocolLabel
import org.oms.signer.session.cardSessionLabel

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
            val (promptTitle, promptSub, submitLabel) = when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN -> Triple(
                    "输入当前卡片 PIN",
                    "请使用内置数字键盘输入卡片当前 PIN（${range.first} 到 ${range.last} 位）。",
                    "下一步",
                )
                CardPinManageStage.ENTER_NEW_PIN -> Triple(
                    "设置新卡片 PIN",
                    "请输入新的卡片 PIN（${range.first} 到 ${range.last} 位数字）。",
                    "下一步",
                )
                CardPinManageStage.CONFIRM_NEW_PIN -> Triple(
                    "再次确认新 PIN",
                    "请再次输入同一个新 PIN，确认一致后贴卡写入。",
                    "确认并贴卡",
                )
                else -> Triple(
                    "输入刚设置的新 PIN",
                    "请使用内置键盘输入刚提交的新 PIN，贴同一张卡进行单次验证。",
                    "贴卡验证一次",
                )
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
                    title = promptTitle,
                    submitLabel = submitLabel,
                    customRange = range,
                    credentialLabel = "PIN",
                    dotGroupSize = 8,
                    minDots = range.first.coerceAtMost(6),
                    revision = view.pinRevision,
                    notice = {
                        val pinLeft = probe?.pinTriesRemaining
                        val pinLow = view.stage == CardPinManageStage.ENTER_OLD_PIN &&
                            pinLeft != null && pinLeft <= 2.toUByte() && pinLeft > 0.toUByte()
                        if (pinLow && view.notice == null) {
                            HintCard("注意：卡片 PIN 仅剩 $pinLeft 次尝试机会，耗尽后卡片将锁定。", kind = HintKind.WARNING)
                        }
                        view.notice?.let {
                            val isWrongPinNotice = view.stage == CardPinManageStage.ENTER_OLD_PIN ||
                                view.stage == CardPinManageStage.VERIFY_NEW_PIN_INPUT
                            HintCard(it, kind = if (isWrongPinNotice) HintKind.DANGER else HintKind.WARNING)
                        }
                    },
                    inputPrompt = {
                        CardActionTitle(promptTitle, center = true)
                        CardInstruction(promptSub, center = true)
                    },
                )
            }
        }

        CardPinManageStage.ENTER_PUK -> key(view.pinRevision) {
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
                submitLabel = "下一步",
                customRange = 12..12,
                credentialLabel = "PUK",
                dotGroupSize = 6,
                minDots = 12,
                revision = view.pinRevision,
                notice = {
                    val pukLeft = probe?.pukTriesRemaining
                    val pukLow = pukLeft != null && pukLeft <= 2.toUByte() && pukLeft > 0.toUByte()
                    if (pukLow && view.notice == null) {
                        HintCard("注意：PUK 仅剩 $pukLeft 次尝试机会，耗尽后卡片将永久锁定。", kind = HintKind.WARNING)
                    } else {
                        HintCard("请输入初始化时抄写的 12 位数字 PUK 解锁码。", kind = HintKind.INFO)
                    }
                    view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                },
                inputPrompt = {
                    CardActionTitle("输入 12 位 PUK 解锁码", center = true)
                    CardInstruction("连续输错 PUK 会导致 PUK 永久锁定，请对照纸质备份仔细输入。", center = true)
                },
            )
        }

        CardPinManageStage.TAP_IDENTIFY -> {
            Page(
                centerBody = view.waitingForTap,
                foot = {
                    if (!view.waitingForTap) {
                        Primary("重新贴卡识别", enabled = enabled, onClick = flow::retryIdentifyTap)
                    }
                    Quiet("取消", enabled = !state.busy, onClick = session::leaveCardPinManage)
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = cardNfcMessage(nfc.status),
                        title = "贴卡识别",
                        instruction = "贴卡查看 PIN 状态，这一步不需要输入 PIN。把卡片贴在手机背面感应区，震动或跳转前不要移开。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title("识别卡片")
                    Sub("贴卡查看 PIN 状态，这一步不需要输入 PIN。")
                    view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }

        CardPinManageStage.FIRST_USE_RISK -> {
            Page(foot = {
                Primary("我已了解，继续修改 PIN", enabled = enabled) {
                    flow.confirmFirstUseRisk(true)
                }
                Ghost("取消并退出", enabled = !state.busy) {
                    flow.confirmFirstUseRisk(false)
                }
            }) {
                Title("首次使用此卡片")
                Sub("这台手机还没有记住这张 Satochip 0.12 卡片。")
                HintCard(
                    "该型号需先验证当前 PIN 才能确认卡片身份。请确认你在私密安全的环境中使用本人持有的卡片。",
                    kind = HintKind.WARNING,
                )
                Disclosure(
                    "了解详情",
                    listOf("受 0.12 协议限制，首次贴卡必须先验证当前 PIN 后才能读取并绑定卡片身份信息；请在私密安全的环境操作，防范附近假卡或中继设备套取 PIN。"),
                    dropdown = true,
                )
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }

        CardPinManageStage.CARD_OVERVIEW -> {
            val currentProbe = probe ?: return
            val label = view.matchedCardLabel
            val modelLabel = cardSessionLabel(currentProbe.model)
            val pinTries = currentProbe.pinTriesRemaining
            val pukTries = currentProbe.pukTriesRemaining
            val pinLow = pinTries != null && pinTries <= 2.toUByte()
            val pukLow = pukTries != null && pukTries <= 2.toUByte()
            Page(foot = {
                when {
                    !currentProbe.initialized -> {
                        Primary("前往「初始化新卡」", enabled = enabled) {
                            session.startInitFromPinManage(words)
                        }
                    }
                    currentProbe.pinBlocked && currentProbe.model == CardModel.KEYCARD4 -> {
                        if (currentProbe.pukTriesRemaining != 0.toUByte()) {
                            Primary("使用 PUK 解锁并重置 PIN", enabled = enabled, onClick = flow::startUnblockPin)
                        } else {
                            Primary("前往「重置卡片」恢复出厂", enabled = enabled, onClick = session::startResetFromPinManage)
                        }
                    }
                    currentProbe.pinBlocked -> {
                        Primary("前往「重置卡片」恢复出厂", enabled = enabled, onClick = session::startResetFromPinManage)
                    }
                    else -> {
                        Primary("修改卡片 PIN", enabled = enabled, onClick = flow::startChangePin)
                    }
                }
                Ghost("返回", enabled = !state.busy, onClick = session::leaveCardPinManage)
            }) {
                Title(label ?: modelLabel)
                Sub(if (label != null) "$modelLabel · 已保存到我的卡片" else if (currentProbe.registered) "$modelLabel · 已匹配我的卡片" else "$modelLabel · 尚未保存到我的卡片")
                SubtleCard {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Tiny("PIN 剩余尝试次数")
                            Text(
                                currentProbe.pinTriesRemaining?.let { "$it 次" } ?: "可用",
                                style = AppText.H2,
                                color = if (currentProbe.pinBlocked || pinLow) WarningFg else DeepInk,
                            )
                        }
                        if (currentProbe.pukTriesRemaining != null) {
                            Column(Modifier.weight(1f)) {
                                Tiny("PUK 剩余尝试次数")
                                Text(
                                    "${currentProbe.pukTriesRemaining} 次",
                                    style = AppText.H2,
                                    color = if (pukLow) WarningFg else DeepInk,
                                )
                            }
                        }
                    }
                }
                Tiny("修改 PIN 不会影响卡里的钱包和助记词备份。")
                if (!currentProbe.initialized) {
                    HintCard("这张卡尚未完成初始化（尚未设置 PIN），请先前往「初始化新卡」。", kind = HintKind.WARNING)
                } else if (currentProbe.pinBlocked) {
                    if (currentProbe.model == CardModel.KEYCARD4) {
                        if (currentProbe.pukTriesRemaining == 0.toUByte()) {
                            HintCard("当前 Keycard PIN 已锁定，且 PUK 尝试次数已耗尽（剩余 0 次），只能通过恢复出厂重置清空重来。", kind = HintKind.DANGER)
                        } else {
                            val pukLeft = currentProbe.pukTriesRemaining?.toString() ?: "未知"
                            HintCard("当前 Keycard PIN 已锁定（剩余 0 次）。请使用初始化时保存的 12 位 PUK 解锁并重设新 PIN（PUK 剩余 $pukLeft 次）。", kind = HintKind.DANGER)
                        }
                    } else {
                        HintCard("此 Satochip 卡片 PIN 已锁定（剩余 0 次），本协议不支持在线 PUK 解锁；如已备好助记词，可前往「重置卡片」恢复出厂设置。", kind = HintKind.DANGER)
                    }
                } else if (pinLow || pukLow) {
                    HintCard("剩余尝试次数较低，请仔细确认后再输入，避免卡片锁定。", kind = HintKind.WARNING)
                }
                currentProbe.identityFingerprint?.let { fp ->
                    val issuerSuffix = when (currentProbe.issuer) {
                        KeycardIssuer.PRODUCTION -> "正式证书"
                        KeycardIssuer.TEST -> "测试证书"
                        KeycardIssuer.OTHER -> "未知签发者"
                        null -> null
                    }
                    Disclosure(
                        "查看卡片身份信息",
                        listOfNotNull("卡片身份信息：$fp", issuerSuffix?.let { "证书状态：$it" }),
                        dropdown = true,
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
                    message = cardNfcMessage(nfc.status),
                    title = if (view.selectedAction?.name == "UNBLOCK_PIN") "贴卡执行 PUK 解锁" else "贴卡提交新 PIN",
                    instruction = "请贴回刚才识别的同一张卡，提交完成前请保持不要移开。凭据只单次发送，不自动重试。",
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.UNKNOWN_OUTCOME -> {
            val check = view.unknownCheck
            val blockedConfirmed = check?.pinBlocked == true || probe?.pinBlocked == true
            val canVerify = !view.verifyAttempted && !blockedConfirmed && probe?.identityPublicKey != null
            Page(
                centerBody = view.waitingForTap,
                foot = {
                    if (view.waitingForTap) {
                        Quiet("取消", enabled = !state.busy, onClick = flow::onTapCancelled)
                    } else {
                        Primary("只读检查卡片状态", enabled = enabled, onClick = flow::startUnknownCheckTap)
                        if (canVerify) {
                            Ghost("用新 PIN 单次验证", enabled = enabled, onClick = flow::startVerifyNewPinEntry)
                        }
                        Quiet("退出", enabled = !state.busy, onClick = session::leaveCardPinManage)
                    }
                },
            ) {
                if (view.waitingForTap) {
                    TapWaiting(
                        message = cardNfcMessage(nfc.status),
                        title = "贴卡只读检查",
                        instruction = "不会再次提交修改 PIN 或解锁指令，只检查卡片身份与剩余尝试次数。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title("写入结果未知")
                    Sub("提交指令发出后连接中断，系统已禁止自动重发，避免误耗卡片尝试次数。")
                    HintCard("请先执行「只读检查卡片状态」确认卡片是否锁定；若尚未锁定，可用刚设置的新 PIN 执行一次单次验证。", kind = HintKind.WARNING)
                    view.notice?.let { HintCard(it, kind = HintKind.INFO) }
                    if (view.verifyAttempted) {
                        HintCard("已执行过单次新 PIN 验证，本次操作不允许继续在此页反复猜解。", kind = HintKind.INFO)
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
                    message = cardNfcMessage(nfc.status),
                    title = "贴卡单次验证新 PIN",
                    instruction = "请贴回同一张卡片；只发送一次验证指令，验证完成前请保持不要移开。",
                    animate = state.foreground && !state.endConfirmation,
                )
            }
        }

        CardPinManageStage.SUCCESS -> {
            val res = view.result
            val isUnblock = res?.action?.name == "UNBLOCK_PIN"
            Page(foot = {
                Primary("完成并返回", enabled = !state.busy, onClick = session::leaveCardPinManage)
            }) {
                BigMark(Mark.OK)
                Title(if (isUnblock) "PIN 已解锁并重设" else "卡片 PIN 修改完成")
                Sub(res?.let { cardSessionLabel(it.model) } ?: "")
                HintCard(
                    "新 PIN 已写入并通过验证。卡内助记词 / 私钥、衍生地址、钱包账户以及你原有的纸质与多签备份均保持不变。",
                    kind = HintKind.INFO,
                )
                res?.identityFingerprint?.let { fp ->
                    HintCard("卡片身份信息：$fp", kind = HintKind.INFO)
                }
                res?.pinTriesRemaining?.let { pinLeft ->
                    val pukNote = res.pukTriesRemaining?.let { " · PUK 剩余 $it 次" } ?: ""
                    HintCard("当前卡片计数：PIN 剩余 $pinLeft 次$pukNote", kind = HintKind.INFO)
                }
            }
        }

        CardPinManageStage.STOPPED -> {
            Page(foot = {
                Primary("返回", enabled = !state.busy, onClick = session::leaveCardPinManage)
            }) {
                Title("PIN 管理已结束")
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
                    ?: Sub("暂存凭据已安全清除。")
            }
        }
    }
}
