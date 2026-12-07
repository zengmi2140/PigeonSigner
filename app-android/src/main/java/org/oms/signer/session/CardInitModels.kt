package org.oms.signer.session

import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardInitException
import org.oms.signer.bindings.CardInitOutcome
import org.oms.signer.bindings.CardInitPinKind
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardRandomAvailability
import org.oms.signer.bindings.SatochipIdentityStatus

enum class CardInitSource { GENERATE, BACKUP }

enum class CardInitStage {
    SOURCE, CARD_ENTROPY, CARD_ENTROPY_NOTICE, COPY_GUIDE, SHOW_WORD, REENTER,
    BACKUP_WORDS,
    PASSPHRASE_CHOICE, PASSPHRASE, PASSPHRASE_REPEAT, FINGERPRINT,
    IDENTIFY, SEEDED, PIN, CONFIRM, WRITE, VERIFY, RESULT, STOPPED,
}

enum class CardInitProblem {
    RANDOM_UNAVAILABLE, BACKUP_MISMATCH, INVALID_CHECKSUM, INVALID_WORD, INVALID_CODEPOINT,
    INVALID_PASSPHRASE, PASSPHRASE_MISMATCH, INVALID_PIN, PIN_MISMATCH, WRONG_PIN, PIN_BLOCKED,
    CARD_STATE_CHANGED, CHANNEL_LOST, ALREADY_SEEDED, PARTIAL_SETUP, READBACK_MISMATCH,
    WALLET_NOT_WRITTEN,
    IDENTITY_FAILED, APPLET_UNAVAILABLE, UNSUPPORTED_VERSION, VERSION_MISMATCH, NFC_DISABLED, TWO_FACTOR, SECURITY_FAILURE,
    RISK_DECLINED, SETUP_RESULT_UNKNOWN, INTERNAL,
}

/** [detail] is a public count, such as remaining PIN tries. */
data class CardInitNotice(val problem: CardInitProblem, val detail: Int = 0)

/** Public navigation state only. Word indices, PIN and passphrase bytes never appear here. */
data class CardInitView(
    val stage: CardInitStage = CardInitStage.SOURCE,
    val model: CardModel = CardModel.SATOCHIP_V0_12,
    val source: CardInitSource? = null,
    val setupComplete: Boolean = false,
    val cardRandom: CardRandomAvailability? = null,
    val cardRandomRetryPinRequired: Boolean = false,
    val wordCount: Int = 12,
    val position: Int = 0,
    val wordRevision: Long = 0,
    /** The word display was opened from verification; the same words are only being reviewed. */
    val reviewing: Boolean = false,
    /** This round already displayed words, so regenerating replaces what the user wrote down. */
    val backupShown: Boolean = false,
    val enteredWords: Int = 0,
    /** Public position being corrected in backup entry. */
    val editingPosition: Int? = null,
    /** A word-count switch waiting for confirmation because words are entered. */
    val pendingWordCount: Int? = null,
    val prefixLength: Int = 0,
    val inputRevision: Long = 0,
    val passphraseLength: Int = 0,
    val passphraseRevision: ULong = 0uL,
    val passphraseReviewing: Boolean = false,
    val unicodeDigits: Int = 0,
    val passphraseUsed: Boolean = false,
    val account: CardInitAccount? = null,
    val cardState: CardInitCardState? = null,
    val pinKind: CardInitPinKind? = null,
    val pinConfirming: Boolean = false,
    val pinRevision: Int = 0,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val writing: Boolean = false,
    val notice: CardInitNotice? = null,
    val outcome: CardInitOutcome? = null,
    val scanRevision: Long = 0,
    val scanError: String? = null,
    val lockedIdentityHex: String? = null,
    val identityStatus: SatochipIdentityStatus? = null,
    val setupIdentityKeyHex: String? = null,
    val setupIdentityRegistered: Boolean = false,
    val setupIdentityRegisterError: String? = null,
)

internal fun initKeyHex(key: ByteArray): String = key.joinToString("") { "%02x".format(it) }

internal fun noticeFor(failure: Throwable): CardInitNotice = when (failure) {
    is CardInitException.RandomUnavailable -> CardInitNotice(CardInitProblem.RANDOM_UNAVAILABLE)
    is CardInitException.BackupMismatch -> CardInitNotice(CardInitProblem.BACKUP_MISMATCH)
    is CardInitException.InvalidChecksum, is CardInitException.InvalidWordCount -> CardInitNotice(CardInitProblem.INVALID_CHECKSUM)
    is CardInitException.WordOutOfRange, is CardInitException.TooManyWords -> CardInitNotice(CardInitProblem.INVALID_WORD)
    is CardInitException.InvalidPassphrase -> CardInitNotice(CardInitProblem.INVALID_PASSPHRASE)
    is CardInitException.PassphraseMismatch -> CardInitNotice(CardInitProblem.PASSPHRASE_MISMATCH)
    is CardInitException.InvalidPin -> CardInitNotice(CardInitProblem.INVALID_PIN)
    is CardInitException.PinMismatch -> CardInitNotice(CardInitProblem.PIN_MISMATCH)
    is CardInitException.WrongPin -> if (failure.remaining.toInt() == 0) CardInitNotice(CardInitProblem.PIN_BLOCKED)
        else CardInitNotice(CardInitProblem.WRONG_PIN, failure.remaining.toInt())
    is CardInitException.CardPinRejected -> CardInitNotice(CardInitProblem.WRONG_PIN, -1)
    is CardInitException.CardPinBlocked -> CardInitNotice(CardInitProblem.PIN_BLOCKED)
    is CardInitException.CardStateChanged -> CardInitNotice(CardInitProblem.CARD_STATE_CHANGED)
    is CardInitException.CardChannelFailed -> CardInitNotice(CardInitProblem.CHANNEL_LOST)
    is CardInitException.AlreadySeeded -> CardInitNotice(CardInitProblem.ALREADY_SEEDED)
    is CardInitException.PartialSetup -> CardInitNotice(CardInitProblem.PARTIAL_SETUP)
    is CardInitException.ReadbackMismatch -> CardInitNotice(CardInitProblem.READBACK_MISMATCH)
    is CardInitException.InvalidCardIdentity -> CardInitNotice(CardInitProblem.IDENTITY_FAILED)
    is CardInitException.CardAppletUnavailable -> CardInitNotice(CardInitProblem.APPLET_UNAVAILABLE)
    is CardInitException.CardUnsupportedVersion -> CardInitNotice(CardInitProblem.UNSUPPORTED_VERSION)
    is CardInitException.CardVersionMismatch -> CardInitNotice(CardInitProblem.VERSION_MISMATCH)
    is CardInitException.CardNfcDisabled -> CardInitNotice(CardInitProblem.NFC_DISABLED)
    is CardInitException.CardTwoFactorEnabled -> CardInitNotice(CardInitProblem.TWO_FACTOR)
    is CardInitException.CardSecurityFailure -> CardInitNotice(CardInitProblem.SECURITY_FAILURE)
    is CardInitException.RiskDeclined -> CardInitNotice(CardInitProblem.RISK_DECLINED)
    else -> CardInitNotice(CardInitProblem.INTERNAL)
}

internal fun cardInitNoticeMessage(notice: CardInitNotice, model: CardModel = CardModel.SATOCHIP_V0_12): String = when (notice.problem) {
    CardInitProblem.RANDOM_UNAVAILABLE -> "系统随机数不可用，没有生成助记词。请退出后重试。"
    CardInitProblem.BACKUP_MISMATCH -> "输入的助记词与本次生成的不一致。本轮输入已清空。请对照纸质备份查看原词，或重新输入。"
    CardInitProblem.INVALID_CHECKSUM -> "助记词校验未通过。请对照纸质备份检查词和顺序，点按单词即可修改。"
    CardInitProblem.INVALID_WORD -> "所选词与输入的字母不符，请重新选择。"
    CardInitProblem.INVALID_CODEPOINT -> "不是有效的 Unicode 码点，请重新输入。"
    CardInitProblem.INVALID_PASSPHRASE -> "密码短语编码无效，请使用内置键盘重新输入。"
    CardInitProblem.PASSPHRASE_MISMATCH -> "两次输入的密码短语不一致，已清除。请重新输入两次。"
    CardInitProblem.INVALID_PIN -> if (model == CardModel.KEYCARD4) "PIN 必须是 6 位数字，请重新输入。"
        else "PIN 必须是 4 到 16 位数字，请重新输入。"
    CardInitProblem.PIN_MISMATCH -> "两次输入的新 PIN 不一致，已清除。请重新设置。"
    CardInitProblem.WRONG_PIN -> if (notice.detail >= 0) "卡片拒绝了这个 PIN，没有自动重试。剩余 ${notice.detail} 次机会；次数用完卡片会锁定。"
        else "卡片拒绝了这个 PIN，没有自动重试。"
    CardInitProblem.PIN_BLOCKED -> "卡片报告 PIN 已锁定。请停止尝试；本应用不提供解锁。"
    CardInitProblem.CARD_STATE_CHANGED -> if (model == CardModel.KEYCARD4)
        "卡片状态与预期不符：可能尚未设置 PIN，或已有钱包。本次没有发送 PIN 或助记词。"
        else "卡片状态与识别时不同，没有写入种子，已输入的 PIN 不会用于另一种情况。请重新贴卡识别。"
    CardInitProblem.CHANNEL_LOST -> if (model == CardModel.KEYCARD4) "卡片连接中断。请重新贴同一张卡继续；会先核对卡片身份信息。"
        else "卡片连接中断。请重新贴同一张卡继续；会先核对本会话锁定的卡片身份信息。"
    CardInitProblem.ALREADY_SEEDED -> if (model == CardModel.KEYCARD4) "卡片已有钱包，拒绝写入，也不会覆盖。"
        else "卡片已有种子，拒绝写入。"
    CardInitProblem.PARTIAL_SETUP -> "SETUP 结果不明且卡片仍显示未设置，已停止。不会重发 SETUP，也不会轮试 PIN；请用外部工具诊断这张卡。"
    CardInitProblem.READBACK_MISMATCH -> "卡片读回的账户与备份派生的不一致。请不要使用这张卡。"
    CardInitProblem.IDENTITY_FAILED -> "卡片身份核验失败，没有写入种子，通道已关闭。"
    CardInitProblem.WALLET_NOT_WRITTEN -> "只读核对显示卡片仍没有钱包。本次没有重发助记词；如需继续，请重新开始流程。"
    CardInitProblem.APPLET_UNAVAILABLE -> if (model == CardModel.KEYCARD4) "没有检测到兼容的 Keycard Applet，没有发送 PIN。"
        else "没有检测到兼容的 Satochip Applet，没有发送 PIN。"
    CardInitProblem.UNSUPPORTED_VERSION -> if (model == CardModel.KEYCARD4)
        "卡片 Applet 版本或安全通道不受支持（需要 Keycard Applet 4.0 或 4.0.1），没有发送 PIN。"
        else "卡片协议版本或安全通道要求不受支持（需要协议 0.12 / Applet 0.5 或协议 0.16 / Applet 0.1），没有发送 PIN。"
    CardInitProblem.VERSION_MISMATCH -> "卡片版本与所选版本不符，通道已关闭，没有发送 PIN。"
    CardInitProblem.NFC_DISABLED -> "卡片的 NFC 功能不可用，请使用读卡器和外部工具处理。"
    CardInitProblem.TWO_FACTOR -> "卡片启用了 2FA，本应用不支持，没有发送 PIN。"
    CardInitProblem.SECURITY_FAILURE -> "卡片响应或安全通道校验失败，通道已关闭。"
    CardInitProblem.RISK_DECLINED -> "没有确认风险提示，没有写入种子。"
    CardInitProblem.SETUP_RESULT_UNKNOWN -> "卡片设置命令已发送，结果未知，卡片可能已被修改。请停止操作并使用外部工具诊断；没有发送种子。"
    CardInitProblem.INTERNAL -> "当前操作未成功。请退出后重新开始。"
}

internal fun cardInitOutcomeMessage(outcome: CardInitOutcome?, model: CardModel = CardModel.SATOCHIP_V0_12): String = when (outcome) {
    CardInitOutcome.SEED_NOT_SENT -> if (model == CardModel.KEYCARD4)
        "可以确认本流程没有向卡片写入钱包；卡片上已执行的命令不会撤销。"
        else "可以确认本流程没有向卡片写入种子。卡片可能已停在“已设置、未写种子”状态，继续时需要本次设置的 PIN。"
    CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP -> if (model == CardModel.KEYCARD4)
        "助记词已经发送一次，但没有完成读回或读回不符。必须保留助记词备份；请贴卡只读核对账户，不要重写。"
        else "种子写入命令已经发出，但没有完成读回，结果未知。必须保留助记词备份；重新打开后卡片若显示已有种子，请用卡片模式导出账户与备份核对。"
    CardInitOutcome.READBACK_MATCHED -> "卡片读回的账户与备份派生的一致。"
    null -> "还没有与卡片通信。"
}

/** Shown wherever the user can cancel: ending the phone session never undoes card commands. */
internal const val CARD_INIT_CANCEL_NOTE = "取消或退出只停止手机上的当前流程，不会撤销卡片上已经执行的命令。如种子写入命令已发出但尚未完成读回，结果未知，必须保留备份；重新打开后若卡片已有种子，请从卡片模式导出账户并与备份核对。"
internal enum class CardSetupRecoveryStep { RESTART_SEED, CHECK_SEED, UNKNOWN_SEED, KEYCARD_IDENTITY, UNKNOWN_SETUP }

/** Only public data needed to reopen an interrupted hardware-card operation. */
internal data class CardSetupRecovery(
    val step: CardSetupRecoveryStep,
    val model: CardModel,
    val network: AppNetwork,
    val identity: ByteArray? = null,
    val account: CardInitAccount? = null,
)
