package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.bindings.SessionException

fun main() {
    org.oms.signer.i18n.installCardLanguage()
    val matrix = listOf(
        SessionException.CardAppletUnavailable() to HostError.CARD_APPLET_UNAVAILABLE,
        SessionException.CardUninitialized() to HostError.CARD_UNINITIALIZED,
        SessionException.CardUnsupportedVersion() to HostError.CARD_UNSUPPORTED_VERSION,
        SessionException.CardVersionMismatch() to HostError.CARD_VERSION_MISMATCH,
        SessionException.CardNfcDisabled() to HostError.CARD_NFC_DISABLED,
        SessionException.CardTwoFactorEnabled() to HostError.CARD_TWO_FACTOR,
        SessionException.CardPinRejected() to HostError.CARD_PIN_REJECTED,
        SessionException.CardPinBlocked() to HostError.CARD_PIN_BLOCKED,
        SessionException.CardAuthorizationRequired() to HostError.CARD_REAUTHORIZATION_REQUIRED,
        SessionException.CardChannelFailed() to HostError.CARD_CHANNEL_FAILED,
        SessionException.CardSecurityFailure() to HostError.CARD_SECURITY_FAILURE,
        SessionException.InvalidCardIdentity() to HostError.INVALID_CARD_IDENTITY,
        SessionException.CardWalletMismatch() to HostError.CARD_WALLET_MISMATCH,
        SessionException.CardAuthorizationFailed() to HostError.CARD_AUTHORIZATION,
    )
    for ((exception, expected) in matrix) {
        check(hostErrorFor(exception, cardContext = true) == expected) { exception.javaClass.simpleName }
        val message = hostErrorMessage(expected, CardModel.SATOCHIP_V0_12)
        check(message.isNotBlank()) { expected.name }
        if (expected == HostError.CARD_UNINITIALIZED) {
            check(message.contains("尚未完成初始化") && message.contains("初始化新卡") && message.contains("PIN"))
        }
        check(!Regex("(?i)\\b0x[0-9a-f]{2,}\\b").containsMatchIn(message)) { expected.name }
        check(!Regex("\\b[0-9]+\\s*(次|tries)\\b").containsMatchIn(message)) { expected.name }
    }

    check(hostErrorFor(SessionException.FingerprintMismatch(), cardContext = true) == HostError.CARD_WALLET_MISMATCH)
    check(hostErrorFor(SessionException.FingerprintMismatch(), cardContext = false) == HostError.FINGERPRINT_MISMATCH)
    check(hostErrorFor(SessionException.InvalidPin(), cardContext = true) == HostError.INVALID_PIN)

    check(cardErrorAction(HostError.CARD_PIN_BLOCKED)?.kind == CardErrorActionKind.END_SESSION)
    check(cardErrorAction(HostError.CARD_PIN_BLOCKED)?.label?.contains("停止") == true)
    check(cardErrorAction(HostError.CARD_PIN_REJECTED)?.kind == CardErrorActionKind.RETURN_TO_FLOW)
    check(cardErrorAction(HostError.CARD_PIN_REJECTED)?.label?.contains("重新输入 PIN") == true)
    check(cardErrorAction(HostError.CARD_UNINITIALIZED)?.kind == CardErrorActionKind.CLOSE_FLOW)
    check(cardErrorAction(HostError.CARD_SECURITY_FAILURE)?.kind == CardErrorActionKind.END_SESSION)

    check(cardEntryMessage(NfcAvailability.NO_HARDWARE, CardModel.SATOCHIP_V0_12)?.contains("没有 NFC") == true)
    check(cardEntryMessage(NfcAvailability.NO_HARDWARE, null)?.contains("Satochip") == false)
    check(cardEntryMessage(NfcAvailability.DISABLED, null)?.contains("NFC 已关闭") == true)
    check(cardEntryMessage(NfcAvailability.ENABLED, null) == null)
    check(cardNfcMessage(NfcReaderStatus.UNAVAILABLE) != cardNfcMessage(NfcReaderStatus.NFC_DISABLED))
    check(cardNfcMessage(NfcReaderStatus.UNSUPPORTED_TAG).contains("连接已关闭"))

    val disclosure = cardTrustDisclosure(CardModel.SATOCHIP_V0_12)
    check(disclosure[0].contains("卡内保管私钥"))
    check(disclosure[0].contains("审核交易"))
    check(disclosure[1].contains("响应没有 MAC"))
    check(disclosure[1].contains("不能据此声称双向认证"))
    check(disclosure[1].contains("第一次贴卡不发送 PIN"))
    check(disclosure[1].contains("不能证明卡片的出厂来源"))
    check(disclosure[1].contains("身份一致才会发送 PIN"))
    check(disclosure.none { it.contains("已认证") || it.contains("独立保管") })
    check(cardErrorAction(HostError.INVALID_CARD_IDENTITY)?.kind == CardErrorActionKind.END_SESSION)
    check(hostErrorMessage(HostError.INVALID_CARD_IDENTITY, CardModel.SATOCHIP_V0_12).contains("不会接受新的卡片身份"))
    check(disclosure.none { it.contains("真实资产安全") || it.contains("资金安全") })

    check(cardSigningPrompt(resume = false, sessionPin = true).contains("无需重新输入 PIN"))
    check(cardSigningPrompt(resume = true, sessionPin = true).contains("无需重新输入 PIN"))
    check(cardSigningPrompt(resume = false, sessionPin = false).contains("输入 PIN"))
    check(!cardSigningPrompt(resume = true, sessionPin = false).contains("无需"))

    check(hostErrorTitle(HostError.CARD_CHANNEL_FAILED) == "卡片连接已中断")
    check(hostErrorTitle(HostError.CARD_PIN_REJECTED) == "PIN 不正确")
    check(hostErrorTitle(HostError.CARD_UNINITIALIZED) == "卡片尚未初始化")
    check(hostErrorTitle(HostError.CARD_WALLET_MISMATCH) == "卡片与当前钱包不符")
    check(hostErrorTitle(HostError.CARD_SECURITY_FAILURE) == "这张卡的响应异常")

    val keycardBlocked = hostErrorMessage(HostError.CARD_PIN_BLOCKED, CardModel.KEYCARD4)
    check(keycardBlocked.contains("12 位 PUK") && keycardBlocked.contains("我的卡片") && keycardBlocked.contains("未保存"))
    val satochipBlocked = hostErrorMessage(HostError.CARD_PIN_BLOCKED, CardModel.SATOCHIP_V0_16)
    check(satochipBlocked.contains("不支持 PUK 解锁") && satochipBlocked.contains("重置卡片"))

    check(hostErrorFor(SessionException.InvalidPassphrase(), cardContext = false) == HostError.INVALID_PASSPHRASE)
    check(hostErrorMessage(HostError.INVALID_PASSPHRASE, CardModel.SATOCHIP_V0_12).contains("密码短语"))
    org.oms.signer.i18n.installCardLanguage(english = true)
    try {
        for (error in HostError.entries) {
            check(hostErrorTitle(error).isNotBlank()) { error.name }
            for (model in listOf(CardModel.KEYCARD4, CardModel.SATOCHIP_V0_16)) {
                val message = hostErrorMessage(error, model)
                check(message.isNotBlank() && !Regex("[\u4e00-\u9fff]").containsMatchIn(message)) { error.name }
            }
        }
        val locked = hostErrorMessage(HostError.CARD_PIN_BLOCKED, CardModel.KEYCARD4)
        check("12-digit PUK" in locked && "cannot be unlocked from that screen" in locked)
        val otherLocked = hostErrorMessage(HostError.CARD_PIN_BLOCKED, CardModel.SATOCHIP_V0_16)
        check("does not support PUK unlock" in otherLocked && "Reset card" in otherLocked)
        val unknown = hostErrorMessage(HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN, CardModel.KEYCARD4)
        check("state is unknown" in unknown && "read-only" in unknown && "one verification" in unknown)
        check(cardErrorAction(HostError.CARD_PIN_BLOCKED)?.label == "Stop trying and exit")
        check(cardSigningPrompt(resume = true, sessionPin = true).contains("No PIN"))
        check(cardNfcMessage(NfcReaderStatus.UNSUPPORTED_TAG).contains("connection was closed"))
    } finally {
        org.oms.signer.i18n.installCardLanguage()
    }
    println("PASS: card error matrix, safe action policy, NFC availability and seed error copy")
}
