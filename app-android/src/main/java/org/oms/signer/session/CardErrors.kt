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
    resume -> "签名中断。请输入 PIN 并重新贴卡，验证通过后会继续签完剩余部分。"
    sessionPin -> "交易审核已确认。请贴回同一张卡，本次无需重新输入 PIN。"
    else -> "交易审核已确认。请输入 PIN 并贴卡完成签名。"
}

internal fun cardErrorAction(error: HostError): CardErrorAction? = when (error) {
    HostError.CARD_PIN_BLOCKED -> CardErrorAction("停止尝试并退出", CardErrorActionKind.END_SESSION)
    HostError.CARD_SECURITY_FAILURE,
    HostError.INVALID_CARD_IDENTITY -> CardErrorAction("退出并返回首页", CardErrorActionKind.END_SESSION)
    HostError.CARD_APPLET_UNAVAILABLE,
    HostError.CARD_UNINITIALIZED,
    HostError.CARD_UNSUPPORTED_VERSION,
    HostError.CARD_VERSION_MISMATCH,
    HostError.CARD_NFC_DISABLED,
    HostError.CARD_TWO_FACTOR,
    HostError.CARD_WALLET_MISMATCH -> CardErrorAction("返回上一步", CardErrorActionKind.CLOSE_FLOW)
    HostError.INVALID_PIN -> CardErrorAction("重新输入 PIN", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_PIN_REJECTED -> CardErrorAction("核对后重新输入 PIN", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_REAUTHORIZATION_REQUIRED -> CardErrorAction("重新贴卡并输入 PIN", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_CHANNEL_FAILED -> CardErrorAction("确认卡片后重新贴卡", CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_AUTHORIZATION -> CardErrorAction("重新授权", CardErrorActionKind.RETURN_TO_FLOW)
    else -> null
}

internal fun hostErrorTitle(error: HostError): String = when (error) {
    HostError.KEYCARD_RESET_PENDING -> "有未完成的重置核对"
    HostError.INVALID_WORD -> "助记词输入无效"
    HostError.INVALID_CHECKSUM -> "助记词校验和有误"
    HostError.INVALID_PASSPHRASE -> "密码短语格式无效"
    HostError.INVALID_CODEPOINT -> "字符编号无效"
    HostError.INVALID_ACCOUNT -> "账户编号无效"
    HostError.INVALID_CARD_IDENTITY -> "卡片身份不符"
    HostError.INVALID_PIN -> "PIN 格式不正确"
    HostError.FINGERPRINT_MISMATCH -> "钱包指纹不一致"
    HostError.WALLET_ACCOUNT_MISMATCH -> "助记词与当前钱包不符"
    HostError.CARD_APPLET_UNAVAILABLE -> "未识别到兼容卡片"
    HostError.CARD_UNINITIALIZED -> "卡片尚未初始化"
    HostError.CARD_UNSUPPORTED_VERSION -> "暂不支持此卡片版本"
    HostError.CARD_VERSION_MISMATCH -> "卡片型号与所选不符"
    HostError.CARD_NFC_DISABLED -> "卡片未开启 NFC"
    HostError.CARD_TWO_FACTOR -> "卡片开启了双重验证"
    HostError.CARD_PIN_REJECTED -> "PIN 不正确"
    HostError.CARD_PIN_BLOCKED -> "卡片 PIN 已锁定"
    HostError.CARD_WRONG_PUK -> "PUK 解锁码不正确"
    HostError.CARD_PUK_BLOCKED -> "卡片 PUK 已锁定"
    HostError.CARD_PIN_NOT_BLOCKED -> "卡片 PIN 未锁定"
    HostError.CARD_SAME_PIN -> "新旧 PIN 不能相同"
    HostError.CARD_PIN_MATCHES_DURESS_DEFAULT -> "新 PIN 不可用"
    HostError.CARD_INVALID_PUK -> "PUK 格式不正确"
    HostError.CARD_FIRST_USE_RISK_REQUIRED -> "请先确认安全提示"
    HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN -> "写入结果尚未确认"
    HostError.CARD_REAUTHORIZATION_REQUIRED -> "需要重新贴卡验证"
    HostError.CARD_CHANNEL_FAILED -> "卡片连接中断"
    HostError.CARD_SECURITY_FAILURE -> "这张卡的响应异常"
    HostError.CARD_WALLET_MISMATCH -> "卡片与当前钱包不符"
    HostError.CARD_AUTHORIZATION -> "卡片授权未通过"
    HostError.SESSION_ENDED -> "本次使用已结束"
    HostError.INTERNAL -> "操作未能完成"
}

internal fun hostErrorTechnicalCode(error: HostError): String? = when (error) {
    HostError.CARD_SECURITY_FAILURE,
    HostError.CARD_CHANNEL_FAILED,
    HostError.CARD_AUTHORIZATION,
    HostError.INTERNAL -> error.name
    else -> null
}

/** Card copy that names a card family comes from [cardAppletUnavailableMessage]; [model] is the
 *  card type the session is running, so a seed-mode page simply never reaches that branch. */
internal fun hostErrorMessage(error: HostError, model: CardModel): String = when (error) {
    HostError.KEYCARD_RESET_PENDING -> "检测到上次重置卡片的结果尚未核实。\n你的助记词备份仍可正常恢复钱包。\n请先进入「卡片工具 → 初始化新卡」或「重置卡片」贴卡只读核查。"
    HostError.INVALID_WORD -> "选择的单词不在词表中或词数已满。\n当前已输入的单词不受影响。\n请重新点选正确的单词。"
    HostError.INVALID_CHECKSUM -> "助记词校验和未通过。\n本机未保存任何私钥，你可以直接修改输错的词。\n请对照纸质备份逐词检查并修改后重试。"
    HostError.INVALID_PASSPHRASE -> "密码短语包含不支持的格式。\n你的助记词仍保留在当前界面。\n请使用内置键盘重新输入。"
    HostError.INVALID_CODEPOINT -> "输入的字符编号无效。\n之前的输入不受影响。\n请重新输入有效编号。"
    HostError.INVALID_ACCOUNT -> "账户编号超出了有效范围。\n当前钱包和资金不受影响。\n请输入 0 到 2147483647 之间的整数。"
    HostError.INVALID_CARD_IDENTITY -> if (model == CardModel.KEYCARD4)
        "这张卡的身份与本机记录不符。\n连接已立即关闭，没有发送 PIN，你的资金安全不受影响。\n请确认使用的是同一张卡后重试。"
        else "这张卡的身份校验未通过，可能换了卡或存在冒充风险。\n连接已立即关闭，不会接受新的卡片身份，资金不受影响。\n请确认环境安全并换回正确的卡片重试。"
    HostError.INVALID_PIN -> if (model == CardModel.KEYCARD4)
        "输入的 PIN 位数不符合要求。\n不会消耗卡片尝试次数，资金不受影响。\n请输入 6 位数字 PIN。"
        else "输入的 PIN 位数不符合要求。\n不会消耗卡片尝试次数，资金不受影响。\n请输入 4 到 16 位数字 PIN。"
    HostError.FINGERPRINT_MISMATCH -> "算出的钱包指纹与预期不一致。\n未建立钱包，你的助记词或资金不受影响。\n请核对助记词与密码短语后重试。"
    HostError.WALLET_ACCOUNT_MISMATCH -> "当前助记词或密码短语生成的账户与所选钱包不一致。\n交易未签名，你的资金没有受到影响。\n请核对后使用正确的助记词与密码短语。"
    HostError.CARD_APPLET_UNAVAILABLE -> cardAppletUnavailableMessage(model)
    HostError.CARD_UNINITIALIZED -> if (model == CardModel.KEYCARD4)
        "这张 Keycard 还没有创建钱包。\n本次未发送 PIN，也没有修改卡片。\n请先前往「卡片工具 → 初始化新卡」设置钱包。"
        else "这张卡片尚未完成初始化。\n本次未发送 PIN，也没有修改卡片。\n请先前往「卡片工具 → 初始化新卡」设置 PIN 并写入助记词。"
    HostError.CARD_UNSUPPORTED_VERSION -> "暂不支持这张卡片的芯片版本或配置。\n连接已安全关闭，卡片内数据不受影响。\n请更换受支持的硬件卡片。"
    HostError.CARD_VERSION_MISMATCH -> "卡片实际型号与刚才选择的版本不一致。\n连接已安全关闭，未发送 PIN，卡片不受影响。\n请返回重新选择或自动识别卡片型号。"
    HostError.CARD_NFC_DISABLED -> "这张卡片的 NFC 功能未开启或不可用。\n卡片内钱包和资金不受影响。\n请通过电脑读卡器检查或处理。"
    HostError.CARD_TWO_FACTOR -> "这张卡片开启了双重验证 (2FA)，当前应用暂不支持。\n连接已安全关闭，未发送 PIN。\n请使用未开启 2FA 的卡片或通过备份恢复。"
    HostError.CARD_PIN_REJECTED -> "刚才输入的 PIN 不正确，卡片已拒绝本次请求。\n你的资金没有受到影响，请勿盲目反复试错。\n请核对后再重新输入正确的 PIN。"
    HostError.CARD_PIN_BLOCKED -> if (model == CardModel.KEYCARD4)
        "卡片 PIN 已锁定。\n你的卡内资金与链上资产没有受到影响。\n若你保留了初始化时抄写的 12 位 PUK 解锁码，可前往『卡片工具 → 修改 PIN / PUK 解锁』重设 PIN；若无 PUK，需使用助记词备份在『重置卡片』后恢复。"
        else "卡片 PIN 已锁定。\n你的卡内资金与链上资产没有受到影响。\n该卡片协议不支持 PUK 解锁，若已备好助记词可前往「卡片工具 → 重置卡片」恢复出厂后重新导入。"
    HostError.CARD_WRONG_PUK -> "输入的 PUK 解锁码不正确。\n你的卡内钱包没有受到影响，但连续输错 PUK 将永久锁死。\n请仔细对照纸质备份后重试。"
    HostError.CARD_PUK_BLOCKED -> "卡片 PUK 尝试次数已耗尽并永久锁定。\n卡内钱包无法再通过 PUK 解锁，但链上资金不受影响。\n请备好助记词后前往「卡片工具 → 重置卡片」恢复出厂。"
    HostError.CARD_PIN_NOT_BLOCKED -> "当前卡片 PIN 尚未锁定。\n你的卡内钱包和设置不受影响。\n无需使用 PUK 解锁，可直接前往修改卡片 PIN。"
    HostError.CARD_SAME_PIN -> "新 PIN 与当前正在使用的 PIN 相同。\n卡片设置没有被修改。\n请换一组不同的数字作为新 PIN。"
    HostError.CARD_PIN_MATCHES_DURESS_DEFAULT -> "该 6 位新 PIN 与此卡片 PUK 的默认派生片段冲突。\n卡片设置没有被修改。\n请更换其他 6 位数字。"
    HostError.CARD_INVALID_PUK -> "输入的 PUK 位数不正确。\n不会消耗卡片尝试次数。\n请输入完整的 12 位数字 PUK。"
    HostError.CARD_FIRST_USE_RISK_REQUIRED -> "该型号首次使用前需要先确认安全提示。\n未发送 PIN，卡片不受影响。\n请返回确认提示后再贴卡继续。"
    HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN -> "写入新 PIN 期间连接中断，卡片状态尚不明确。\n你的助记词和资金没有受到影响，系统已禁止自动重发。\n请先只读检查卡片状态，或用新 PIN 执行一次单次验证。"
    HostError.CARD_REAUTHORIZATION_REQUIRED -> "当前操作需要重新验证卡片身份。\n已核对的交易进度不受影响。\n请再次贴卡并输入 PIN。"
    HostError.CARD_CHANNEL_FAILED -> "卡片移开太快或通信超时，连接已关闭。\n你的资金与卡内钱包没有受到影响。\n请将卡片稳稳贴在手机背面感应区后重试。"
    HostError.CARD_SECURITY_FAILURE -> "卡片响应或签名校验异常，连接已安全关闭。\n你的资金没有受到影响，本次未采信异常响应。\n请退出当前操作，确认卡片来源与环境安全后重试。"
    HostError.CARD_WALLET_MISMATCH -> "当前卡片返回的账户与所选钱包不一致。\n交易未签名，你的资金没有受到影响。\n请换回对应的卡片，或在首页确认所选钱包是否正确。"
    HostError.CARD_AUTHORIZATION -> "卡片授权未通过，连接已关闭。\n你的资金与卡内钱包没有受到影响。\n请确认使用的是同一张卡后重试。"
    HostError.SESSION_ENDED -> "本次使用已结束，临时数据已清理。\n你的资金和硬件卡内钱包不受影响。\n请返回首页重新开始。"
    HostError.INTERNAL -> "操作未能完成。\n你的资金和卡内钱包没有受到影响。\n请返回重试，若持续出现请退出后重新开始。"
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
    NfcReaderStatus.CONNECTION_FAILED -> "卡片连接中断，本次输入已清除。请稳稳贴住卡片后重试。"
}
