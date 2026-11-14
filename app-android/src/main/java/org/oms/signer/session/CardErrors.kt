package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.WalletSession
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderStatus

enum class HostError {
    KEYCARD_RESET_PENDING,
    INVALID_WORD,
    INVALID_CHECKSUM,
    INVALID_PASSPHRASE,
    INVALID_CODEPOINT,
    INVALID_ACCOUNT,
    INVALID_CARD_IDENTITY,
    INVALID_PIN,
    FINGERPRINT_MISMATCH,
    CARD_APPLET_UNAVAILABLE,
    CARD_UNINITIALIZED,
    CARD_UNSUPPORTED_VERSION,
    CARD_VERSION_MISMATCH,
    CARD_NFC_DISABLED,
    CARD_TWO_FACTOR,
    CARD_PIN_REJECTED,
    CARD_PIN_BLOCKED,
    CARD_REAUTHORIZATION_REQUIRED,
    CARD_CHANNEL_FAILED,
    CARD_SECURITY_FAILURE,
    CARD_WALLET_MISMATCH,
    CARD_AUTHORIZATION,
    SESSION_ENDED,
    INTERNAL,
}

internal fun hostErrorFor(failure: Exception, cardContext: Boolean): HostError = when (failure) {
    is SessionException.WordOutOfRange, is SessionException.TooManyWords -> HostError.INVALID_WORD
    is SessionException.InvalidWordCount, is SessionException.InvalidChecksum -> HostError.INVALID_CHECKSUM
    is SessionException.InvalidPassphrase -> HostError.INVALID_PASSPHRASE
    is SessionException.InvalidAccount -> HostError.INVALID_ACCOUNT
    is SessionException.InvalidCardIdentity -> HostError.INVALID_CARD_IDENTITY
    is SessionException.InvalidPin -> HostError.INVALID_PIN
    is SessionException.FingerprintMismatch ->
        if (cardContext) HostError.CARD_WALLET_MISMATCH else HostError.FINGERPRINT_MISMATCH
    is SessionException.CardAppletUnavailable -> HostError.CARD_APPLET_UNAVAILABLE
    is SessionException.CardUninitialized -> HostError.CARD_UNINITIALIZED
    is SessionException.CardUnsupportedVersion -> HostError.CARD_UNSUPPORTED_VERSION
    is SessionException.CardVersionMismatch -> HostError.CARD_VERSION_MISMATCH
    is SessionException.CardNfcDisabled -> HostError.CARD_NFC_DISABLED
    is SessionException.CardTwoFactorEnabled -> HostError.CARD_TWO_FACTOR
    is SessionException.CardPinRejected -> HostError.CARD_PIN_REJECTED
    is SessionException.CardPinBlocked -> HostError.CARD_PIN_BLOCKED
    is SessionException.CardAuthorizationRequired -> HostError.CARD_REAUTHORIZATION_REQUIRED
    is SessionException.CardChannelFailed -> HostError.CARD_CHANNEL_FAILED
    is SessionException.CardSecurityFailure -> HostError.CARD_SECURITY_FAILURE
    is SessionException.CardWalletMismatch -> HostError.CARD_WALLET_MISMATCH
    is SessionException.CardAuthorizationFailed -> HostError.CARD_AUTHORIZATION
    is SessionException.SessionEnded -> HostError.SESSION_ENDED
    else -> HostError.INTERNAL
}

internal enum class CardErrorActionKind { RETURN_TO_FLOW, CLOSE_FLOW, END_SESSION }
internal data class CardErrorAction(val label: String, val kind: CardErrorActionKind)

/** Rust alone decides whether a session PIN survives a failed tap; a query that cannot be answered
 *  (for example an ended session) counts as no PIN, so the next tap asks for explicit entry. */
internal fun cardSessionPinRetained(wallet: WalletSession): Boolean = try {
    wallet.hasCardSessionPin()
} catch (_: Exception) {
    false
}

internal fun cardSigningPrompt(resume: Boolean, sessionPin: Boolean): String = when {
    resume && sessionPin -> "交易已中断。请重新贴卡，本会话已验证过 PIN，无需重新输入 PIN；新授权通过后只会继续签未完成的输入。"
    resume -> "交易已中断。请输入 PIN 并重新贴卡；确认新授权后只会继续签未完成的输入。"
    sessionPin -> "交易审核已确认。请贴卡签名，本会话已验证过 PIN，无需重新输入 PIN。"
    else -> "交易审核已确认。请输入 PIN 并贴卡以签名。"
}

internal fun cardErrorAction(error: HostError): CardErrorAction? = when (error) {
    HostError.CARD_PIN_BLOCKED -> CardErrorAction("停止尝试并结束会话", CardErrorActionKind.END_SESSION)
    HostError.CARD_SECURITY_FAILURE,
    HostError.INVALID_CARD_IDENTITY -> CardErrorAction("结束会话并退出", CardErrorActionKind.END_SESSION)
    HostError.CARD_APPLET_UNAVAILABLE,
    HostError.CARD_UNINITIALIZED,
    HostError.CARD_UNSUPPORTED_VERSION,
    HostError.CARD_VERSION_MISMATCH,
    HostError.CARD_NFC_DISABLED,
    HostError.CARD_TWO_FACTOR,
    HostError.CARD_WALLET_MISMATCH -> CardErrorAction("关闭卡片流程", CardErrorActionKind.CLOSE_FLOW)
    HostError.INVALID_PIN -> CardErrorAction("返回卡片流程", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_PIN_REJECTED -> CardErrorAction("核对后重新输入 PIN", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_REAUTHORIZATION_REQUIRED -> CardErrorAction("重新贴卡并输入 PIN", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_CHANNEL_FAILED -> CardErrorAction("确认卡片后重新贴卡", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_AUTHORIZATION -> CardErrorAction("返回卡片流程", CardErrorActionKind.RETURN_TO_FLOW)
    else -> null
}

/** Card copy that names a card family comes from [cardAppletUnavailableMessage]; [model] is the
 *  card type the session is running, so a seed-mode page simply never reaches that branch. */
internal fun hostErrorMessage(error: HostError, model: CardModel): String = when (error) {
    HostError.KEYCARD_RESET_PENDING -> "存在待核查的卡片重置记录，或记录无法读取。请先进入卡片管理并只读核查。"
    HostError.INVALID_WORD -> "词序号无效或词数已满，请重新选择。"
    HostError.INVALID_CHECKSUM -> "词数或校验和不正确，请核对备份后重新输入。"
    HostError.INVALID_PASSPHRASE -> "密码短语编码无效，请使用内置键盘重新输入。"
    HostError.INVALID_CODEPOINT -> "不是有效的 Unicode 码点，请重新输入。"
    HostError.INVALID_ACCOUNT -> "账户编号无效，请输入 0 到 2147483647 之间的整数。"
    HostError.INVALID_CARD_IDENTITY -> if (model == CardModel.KEYCARD4)
        "Keycard 与已核验的卡片身份不匹配。通道已关闭，本次未发送 PIN。"
        else "卡片身份校验失败：与本会话锁定的卡片不一致，或卡片返回的身份与本次握手不符，可能存在中间人。通道已关闭，不会接受新的卡片身份。若发生在会话首次贴卡，本次 PIN 可能已暴露。如需换卡，请结束会话后重新开始。"
    HostError.INVALID_PIN -> if (model == CardModel.KEYCARD4)
        "PIN 格式无效。输入缓冲已清除；请输入 6 位数字。"
        else "PIN 格式无效。输入缓冲已清除；请使用 4 到 16 位 ASCII 数字。"
    HostError.FINGERPRINT_MISMATCH -> "指纹与种子派生结果不匹配，钱包尚未建立。请核对备份后重新开始。"
    HostError.CARD_APPLET_UNAVAILABLE -> cardAppletUnavailableMessage(model)
    HostError.CARD_UNINITIALIZED -> if (model == CardModel.KEYCARD4)
        "这张 Keycard 未报告已有钱包，本次未发送 PIN。请使用已经设置且含有钱包的 Keycard。"
        else "卡片尚未初始化，或准备流程未完成。请先通过“初始化卡片”完成设置与种子注入，再重新建立钱包；本次无法继续签名。"
    HostError.CARD_UNSUPPORTED_VERSION -> "卡片协议或配置不受支持。本次通道已关闭，不能继续；请使用受支持的卡片配置。"
    HostError.CARD_VERSION_MISMATCH -> "卡片版本与所选版本不符，通道已关闭，没有发送 PIN。"
    HostError.CARD_NFC_DISABLED -> "卡片的 NFC 功能不可用，请使用读卡器和外部工具处理。"
    HostError.CARD_TWO_FACTOR -> "当前卡片启用了 2FA，本应用不支持此配置。通道已关闭；请停止本次操作。"
    HostError.CARD_PIN_REJECTED -> "卡片拒绝了本次 PIN，通道已关闭且不会自动重试；本会话保留的 PIN 已清除。核对后如继续，必须明确重新输入 PIN 并开始新授权。"
    HostError.CARD_PIN_BLOCKED -> "卡片报告 PIN 已锁定。请立刻停止输入和尝试；本应用不提供解锁或 PIN 猜测，也不显示重试次数。"
    HostError.CARD_REAUTHORIZATION_REQUIRED -> "当前操作需要新的卡片授权。旧通道已关闭；请明确重新贴卡并输入 PIN。"
    HostError.CARD_CHANNEL_FAILED -> "卡片掉线或通信超时，本次通道已关闭。确认卡片与 NFC 状态后再重新贴卡；如本会话没有保留 PIN，需要重新输入。"
    HostError.CARD_SECURITY_FAILURE -> "卡片响应或签名校验失败，通道已关闭。为避免暴露协议细节，不显示底层错误或 APDU；请结束会话并核查卡片。"
    HostError.CARD_WALLET_MISMATCH -> "卡片派生的钱包账户与已确认的钱包指纹不匹配，钱包没有建立或切换。请核对独立钱包记录。"
    HostError.CARD_AUTHORIZATION -> "卡片授权未通过，通道已关闭，不会自动重试。请确认使用的是本会话的同一张卡。"
    HostError.SESSION_ENDED -> "当前会话已经结束，请重新打开应用并重新开始。"
    HostError.INTERNAL -> "当前操作未成功。请返回重试；若仍失败，请结束当前会话后重新开始。"
}

internal fun cardEntryMessage(availability: NfcAvailability, model: CardModel?): String? = when (availability) {
    NfcAvailability.NO_HARDWARE -> cardModeUnavailableMessage(model)
    NfcAvailability.DISABLED -> "NFC 已关闭；开启 NFC 后才能开始卡片模式，种子模式仍可使用。"
    NfcAvailability.ENABLED -> null
}

internal fun cardNfcMessage(status: NfcReaderStatus): String = when (status) {
    NfcReaderStatus.IDLE -> "准备开启 NFC。保持本页，并将卡片贴近手机背部。"
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。请取消本次授权并使用支持 NFC 的设备。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭。开启 NFC 后重新输入 PIN 再贴卡。"
    NfcReaderStatus.SCANNING -> "请将卡片贴近手机背部 NFC 区域。"
    NfcReaderStatus.CONNECTING -> "已发现卡片，正在建立本次 NFC 通道。"
    NfcReaderStatus.CONNECTED -> "卡片已连接，正在执行本次授权。"
    NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是受支持的 ISO-DEP 卡。通道已关闭；请更换兼容卡后再重新输入 PIN。"
    NfcReaderStatus.CONNECTION_FAILED -> "卡片连接失败。本次 PIN 已清除；确认卡片与 NFC 后，如继续必须重新输入。"
}
