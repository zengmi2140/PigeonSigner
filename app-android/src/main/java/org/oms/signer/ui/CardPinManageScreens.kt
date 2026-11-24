package org.oms.signer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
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
                    HintCard("请输入初始化时抄写的 12 位数字 PUK 解锁码（仅在本地内存短暂校验并清零）。", kind = HintKind.INFO)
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
                        title = "贴卡识别卡片与 PIN 状态",
                        instruction = "自动识别 Satochip 0.12 / 0.16 或 Keycard 4.0，并匹配本机「我的卡片」；不会发送任何 PIN 或 PUK。",
                        animate = state.foreground && !state.endConfirmation,
                    )
                } else {
                    Title("识别卡片")
                    Sub("将硬件签名卡贴在手机背面，先零 PIN 核对型号与尝试次数。")
                    view.notice?.let { HintCard(it, kind = HintKind.WARNING) }
                }
            }
        }

        CardPinManageStage.FIRST_USE_RISK -> {
            Page(foot = {
                Primary("我已了解风险，继续修改 PIN", enabled = enabled) {
                    flow.confirmFirstUseRisk(true)
                }
                Ghost("取消并退出", enabled = !state.busy) {
                    flow.confirmFirstUseRisk(false)
                }
            }) {
                Title("未记录 Satochip 0.12 安全提示")
                Sub("这张 Satochip 0.12 卡片尚未保存在本机「我的卡片」中。")
                HintCard(
                    "受 0.12 协议限制，首次贴卡必须先验证当前 PIN 后才能读取并绑定卡片 Authentikey；请确认您处在私密安全的环境，且这是您本人持有的卡片。",
                    kind = HintKind.WARNING,
                )
                view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
            }
        }

        CardPinManageStage.CARD_OVERVIEW -> {
            val currentProbe = probe ?: return
            val label = view.matchedCardLabel
            val modelLabel = cardSessionLabel(currentProbe.model)
            val protocolLabel = cardProtocolLabel(currentProbe.model)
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
                Title("卡片 PIN 状态")
                Sub(protocolLabel ?: modelLabel)
                if (label != null) {
                    HintCard("已认出「我的卡片」：$label", kind = HintKind.INFO)
                } else if (currentProbe.registered) {
                    HintCard("已匹配本机「我的卡片」，提交时将锁定核对同一张卡。", kind = HintKind.INFO)
                } else {
                    HintCard("此卡尚未保存到本机「我的卡片」；修改 PIN 期间仍会锁定本次会话核对的芯片身份。", kind = HintKind.WARNING)
                }
                currentProbe.identityFingerprint?.let { fp ->
                    val issuerSuffix = when (currentProbe.issuer) {
                        KeycardIssuer.PRODUCTION -> " · 正式证书"
                        KeycardIssuer.TEST -> " · 测试证书"
                        KeycardIssuer.OTHER -> " · 未知签发者"
                        null -> ""
                    }
                    HintCard("芯片识别指纹：$fp$issuerSuffix", kind = HintKind.INFO)
                }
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
                } else {
                    val pinLeft = currentProbe.pinTriesRemaining?.toString() ?: "可用"
                    val pukNote = currentProbe.pukTriesRemaining?.let { " · PUK 剩余 $it 次" } ?: ""
                    HintCard("当前 PIN 可用（剩余尝试：$pinLeft 次$pukNote）。修改 PIN 不会改动卡内助记词、钱包地址与既有备份。", kind = HintKind.INFO)
                    if (currentProbe.model == CardModel.KEYCARD4) {
                        Tiny("提示：若连续 3 次输错 PIN 导致卡片锁定，再次贴卡后可在本页使用 12 位 PUK 解锁并重设 PIN。")
                    }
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
                        HintCard("已执行过单次新 PIN 验证，本会话不允许继续在此页反复猜解。", kind = HintKind.INFO)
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
                    "新 PIN 已写入并通过验证。卡内助记词 / 私钥、衍生地址、钱包账户以及您原有的纸质与多签备份均保持不变。",
                    kind = HintKind.INFO,
                )
                res?.identityFingerprint?.let { fp ->
                    HintCard("卡片识别指纹：$fp", kind = HintKind.INFO)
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
