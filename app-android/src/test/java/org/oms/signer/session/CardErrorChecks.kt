package org.oms.signer.session

import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.bindings.SessionException

fun main() {
    val matrix = listOf(
        SessionException.CardAppletUnavailable() to HostError.CARD_APPLET_UNAVAILABLE,
        SessionException.CardUninitialized() to HostError.CARD_UNINITIALIZED,
        SessionException.CardUnsupportedProfile() to HostError.CARD_UNSUPPORTED_PROFILE,
        SessionException.CardProfileMismatch() to HostError.CARD_PROFILE_MISMATCH,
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
        val message = hostErrorMessage(expected)
        check(message.isNotBlank()) { expected.name }
        if (expected == HostError.CARD_UNINITIALIZED) {
            check(message == "卡片尚未初始化，或准备流程未完成。请先通过“初始化卡片”完成设置与种子注入，再重新建立钱包；本次无法继续签名。")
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

    check(cardEntryMessage(NfcAvailability.NO_HARDWARE)?.contains("没有 NFC") == true)
    check(cardEntryMessage(NfcAvailability.DISABLED)?.contains("NFC 已关闭") == true)
    check(cardEntryMessage(NfcAvailability.ENABLED) == null)
    check(cardNfcMessage(NfcReaderStatus.UNAVAILABLE) != cardNfcMessage(NfcReaderStatus.NFC_DISABLED))
    check(cardNfcMessage(NfcReaderStatus.UNSUPPORTED_TAG).contains("通道已关闭"))

    check(cardTrustDisclosure[0].contains("卡内保管私钥"))
    check(cardTrustDisclosure[0].contains("审核交易"))
    check(cardTrustDisclosure[1].contains("响应没有 MAC"))
    check(cardTrustDisclosure[1].contains("不能据此声称双向认证"))
    check(cardTrustDisclosure[1].contains("第一次贴卡时卡片身份未经认证"))
    check(cardTrustDisclosure.none { it.contains("已认证") || it.contains("独立保管") })
    check(cardErrorAction(HostError.INVALID_CARD_IDENTITY)?.kind == CardErrorActionKind.END_SESSION)
    check(hostErrorMessage(HostError.INVALID_CARD_IDENTITY).contains("不会接受新的卡片身份"))
    check(cardTrustDisclosure.none { it.contains("真实资产安全") || it.contains("资金安全") })

    // Every SessionException variant follows the Rust retention rule: a tap with no
    // verdict on the PIN keeps it, anything else erases it.
    val pinKept = listOf(
        SessionException.CardChannelFailed(),
        SessionException.Busy(),
        SessionException.InvalidState(),
        SessionException.SessionEnded(),
    )
    for (failure in pinKept) check(cardSessionPinKeptAfter(failure)) {
        "${failure.javaClass.simpleName} keeps the session PIN"
    }
    val pinErased = listOf(
        SessionException.InvalidWordCount(),
        SessionException.WordOutOfRange(),
        SessionException.TooManyWords(),
        SessionException.InvalidPosition(),
        SessionException.InvalidChecksum(),
        SessionException.InvalidPassphrase(),
        SessionException.InvalidFrame(),
        SessionException.MultipleCodes(),
        SessionException.NotSeedQr(),
        SessionException.DecoderFailure(),
        SessionException.FingerprintMismatch(),
        SessionException.InvalidAccount(),
        SessionException.InvalidAddress(),
        SessionException.InvalidCardIdentity(),
        SessionException.InvalidPin(),
        SessionException.CardAuthorizationRequired(),
        SessionException.CardAuthorizationFailed(),
        SessionException.ReviewRejected("public", "public reason"),
        SessionException.Internal(),
        SessionException.CardAppletUnavailable(),
        SessionException.CardUninitialized(),
        SessionException.CardUnsupportedProfile(),
        SessionException.CardProfileMismatch(),
        SessionException.CardNfcDisabled(),
        SessionException.CardTwoFactorEnabled(),
        SessionException.CardPinRejected(),
        SessionException.CardPinBlocked(),
        SessionException.CardSecurityFailure(),
        SessionException.CardWalletMismatch(),
        IllegalStateException("unexpected"),
    )
    for (failure in pinErased) check(!cardSessionPinKeptAfter(failure)) {
        "${failure.javaClass.simpleName} must erase the session PIN"
    }
    check(cardSigningPrompt(resume = false, sessionPin = true).contains("无需重新输入 PIN"))
    check(cardSigningPrompt(resume = true, sessionPin = true).contains("无需重新输入 PIN"))
    check(cardSigningPrompt(resume = false, sessionPin = false).contains("输入 PIN"))
    check(!cardSigningPrompt(resume = true, sessionPin = false).contains("无需"))

    check(hostErrorFor(SessionException.InvalidPassphrase(), cardContext = false) == HostError.INVALID_PASSPHRASE)
    check(hostErrorMessage(HostError.INVALID_PASSPHRASE).contains("密码短语"))
    println("PASS: card error matrix, safe action policy, NFC availability and seed error copy")
}
