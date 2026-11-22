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
    WALLET_ACCOUNT_MISMATCH,
    CARD_APPLET_UNAVAILABLE,
    CARD_UNINITIALIZED,
    CARD_UNSUPPORTED_VERSION,
    CARD_VERSION_MISMATCH,
    CARD_NFC_DISABLED,
    CARD_TWO_FACTOR,
    CARD_PIN_REJECTED,
    CARD_PIN_BLOCKED,
    CARD_WRONG_PUK,
    CARD_PUK_BLOCKED,
    CARD_PIN_NOT_BLOCKED,
    CARD_SAME_PIN,
    CARD_PIN_MATCHES_DURESS_DEFAULT,
    CARD_INVALID_PUK,
    CARD_FIRST_USE_RISK_REQUIRED,
    CARD_PIN_CHANGE_OUTCOME_UNKNOWN,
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
    is SessionException.WalletAccountMismatch -> HostError.WALLET_ACCOUNT_MISMATCH
    is SessionException.CardAppletUnavailable -> HostError.CARD_APPLET_UNAVAILABLE
    is SessionException.CardUninitialized -> HostError.CARD_UNINITIALIZED
    is SessionException.CardUnsupportedVersion -> HostError.CARD_UNSUPPORTED_VERSION
    is SessionException.CardVersionMismatch -> HostError.CARD_VERSION_MISMATCH
    is SessionException.CardNfcDisabled -> HostError.CARD_NFC_DISABLED
    is SessionException.CardTwoFactorEnabled -> HostError.CARD_TWO_FACTOR
    is SessionException.CardWrongPin -> HostError.CARD_PIN_REJECTED
    is SessionException.CardPinRejected -> HostError.CARD_PIN_REJECTED
    is SessionException.CardPinBlocked -> HostError.CARD_PIN_BLOCKED
    is SessionException.CardWrongPuk -> HostError.CARD_WRONG_PUK
    is SessionException.CardPukBlocked -> HostError.CARD_PUK_BLOCKED
    is SessionException.CardPinNotBlocked -> HostError.CARD_PIN_NOT_BLOCKED
    is SessionException.CardSamePin -> HostError.CARD_SAME_PIN
    is SessionException.CardPinMatchesDuressDefault -> HostError.CARD_PIN_MATCHES_DURESS_DEFAULT
    is SessionException.CardInvalidPuk -> HostError.CARD_INVALID_PUK
    is SessionException.CardFirstUseRiskNotConfirmed -> HostError.CARD_FIRST_USE_RISK_REQUIRED
    is SessionException.CardPinChangeOutcomeUnknown -> HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN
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
    resume && sessionPin -> "签名中断。请重新贴回同一张卡，本次无需重新输入 PIN，验证通过后会继续签完剩余部分。"
    resume -> "签名中断。请输入 PIN 码并重新贴卡，验证通过后会继续签完剩余部分。"
    sessionPin -> "交易审核已确认。请贴回同一张卡，本次无需重新输入 PIN。"
    else -> "交易审核已确认。请输入 PIN 码并贴卡完成签名。"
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
    HostError.KEYCARD_RESET_PENDING -> "存在上次重置未核实的记录，或记录无法读取。请先进入「卡片工具 → 初始化新卡」或「重置卡片」贴卡只读核查。"
    HostError.INVALID_WORD -> "选择的单词无效或词数已满，请重新选择。"
    HostError.INVALID_CHECKSUM -> "助记词校验和无效。请对照你的纸质备份检查后重试。"
    HostError.INVALID_PASSPHRASE -> "密码短语格式无效，请使用内置键盘重新输入。"
    HostError.INVALID_CODEPOINT -> "不是有效的字符编号，请重新输入。"
    HostError.INVALID_ACCOUNT -> "账户编号无效，请输入 0 到 2147483647 之间的整数。"
    HostError.INVALID_CARD_IDENTITY -> if (model == CardModel.KEYCARD4)
        "卡片身份与已确认的记录不符，连接已关闭，未发送 PIN 码。"
        else "卡片身份校验未通过：不是刚才锁定的那张卡，或存在冒充卡片风险。连接已关闭，不会接受新的卡片身份；如发生在首次贴卡，建议修改环境或换卡重试。"
    HostError.INVALID_PIN -> if (model == CardModel.KEYCARD4)
        "PIN 码格式有误，输入已清除；请输入 6 位数字。"
        else "PIN 码格式有误，输入已清除；请输入 4 到 16 位数字。"
    HostError.FINGERPRINT_MISMATCH -> "钱包指纹与预期不符，未建立钱包。请核对助记词备份后重试。"
    HostError.WALLET_ACCOUNT_MISMATCH -> "当前助记词或密码短语生成的账户与所选钱包不一致，无法签署此交易。"
    HostError.CARD_APPLET_UNAVAILABLE -> cardAppletUnavailableMessage(model)
    HostError.CARD_UNINITIALIZED -> if (model == CardModel.KEYCARD4)
        "这张 Keycard 还没有创建钱包，本次未发送 PIN 码。请先前往「卡片工具 → 初始化新卡」设置钱包。"
        else "卡片尚未完成初始化。请先前往「卡片工具 → 初始化新卡」设置 PIN 码并写入助记词，再回来使用。"
    HostError.CARD_UNSUPPORTED_VERSION -> "暂不支持这张卡片的芯片版本或配置，连接已安全关闭。"
    HostError.CARD_VERSION_MISMATCH -> "卡片实际型号与所选版本不一致，连接已关闭，未发送 PIN 码。"
    HostError.CARD_NFC_DISABLED -> "这张卡片的 NFC 功能未开启或不可用，请用电脑读卡器处理。"
    HostError.CARD_TWO_FACTOR -> "卡片开启了双重验证 (2FA)，当前应用暂不支持，连接已关闭。"
    HostError.CARD_PIN_REJECTED -> "PIN 码错误，卡片已拒绝本次请求（不会自动重试，临时保存的 PIN 已清除）。请核对后重新输入 PIN 码。"
    HostError.CARD_PIN_BLOCKED -> "卡片报告 PIN 码已锁定，请立即停止尝试。本应用不提供猜解或解锁功能。"
    HostError.CARD_WRONG_PUK -> "PUK 解锁码错误，请核对纸质备份后重试。"
    HostError.CARD_PUK_BLOCKED -> "卡片 PUK 已耗尽锁定，已无法解锁 PIN，请前往「重置卡片」恢复出厂设置。"
    HostError.CARD_PIN_NOT_BLOCKED -> "当前卡片 PIN 尚未锁定，无需使用 PUK 解锁；可直接修改卡片 PIN。"
    HostError.CARD_SAME_PIN -> "新 PIN 不能与当前 PIN 相同，请更换其他数字后再试。"
    HostError.CARD_PIN_MATCHES_DURESS_DEFAULT -> "该 6 位新 PIN 与此卡片 PUK 的默认派生片段冲突，请更换其他 6 位数字。"
    HostError.CARD_INVALID_PUK -> "PUK 格式有误，输入已清除；请输入 12 位数字 PUK。"
    HostError.CARD_FIRST_USE_RISK_REQUIRED -> "未登记 Satochip 0.12 卡在首次验证前无法预先核对芯片身份，请先确认风险提示后再继续。"
    HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN -> "写入期间连接中断，卡片是否已更新 PIN 尚不明确。请勿自动重发，请先只读检查状态或用新 PIN 单次验证。"
    HostError.CARD_REAUTHORIZATION_REQUIRED -> "当前操作需要重新验证卡片。请再次贴卡并输入 PIN 码。"
    HostError.CARD_CHANNEL_FAILED -> "卡片移开太快或通信超时，连接已关闭。请确认卡片放稳后重新贴卡；如无自动记住 PIN 码，需重新输入。"
    HostError.CARD_SECURITY_FAILURE -> "卡片响应或签名校验异常，连接已安全关闭。为保护通信安全，不展示底层细节；请退出会话并核查卡片。"
    HostError.CARD_WALLET_MISMATCH -> "当前卡片返回的账户与所选钱包不一致，无法签署此交易。"
    HostError.CARD_AUTHORIZATION -> "卡片授权未通过，连接已关闭。请确认使用的是本次会话的同一张卡。"
    HostError.SESSION_ENDED -> "当前钱包会话已结束，请返回首页重新开始。"
    HostError.INTERNAL -> "操作未成功。请返回重试，若持续出现请退出当前会话后重试。"
}

internal fun cardEntryMessage(availability: NfcAvailability, model: CardModel?): String? = when (availability) {
    NfcAvailability.NO_HARDWARE -> cardModeUnavailableMessage(model)
    NfcAvailability.DISABLED -> "手机 NFC 已关闭；请先在系统设置中开启 NFC 再使用卡片钱包（临时使用模式不受影响）。"
    NfcAvailability.ENABLED -> null
}

internal fun cardNfcMessage(status: NfcReaderStatus): String = when (status) {
    NfcReaderStatus.IDLE -> "准备读取 NFC。请保持在此页面，将卡片贴在手机背面。"
    NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件，请更换支持 NFC 的手机。"
    NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭。请在系统设置开启 NFC 后重新贴卡。"
    NfcReaderStatus.SCANNING -> "请将卡片贴在手机背面的 NFC 感应区。"
    NfcReaderStatus.CONNECTING -> "已感应到卡片，正在建立加密连接…"
    NfcReaderStatus.CONNECTED -> "卡片已连接，正在安全通信，请保持不要移动…"
    NfcReaderStatus.UNSUPPORTED_TAG -> "无法识别这张卡片（非兼容的芯片卡）。连接已关闭，请更换支持的硬件卡后再试。"
    NfcReaderStatus.CONNECTION_FAILED -> "卡片连接中断，本次 PIN 码输入已清除。请稳稳贴住卡片后重试。"
}
