package org.oms.signer.session

import org.oms.signer.R
import org.oms.signer.i18n.CardText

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
    CardInitProblem.RANDOM_UNAVAILABLE -> CardText.get(R.string.card_init_random_unavailable)
    CardInitProblem.BACKUP_MISMATCH -> CardText.get(R.string.card_init_backup_mismatch)
    CardInitProblem.INVALID_CHECKSUM -> CardText.get(R.string.card_init_invalid_checksum)
    CardInitProblem.INVALID_WORD -> CardText.get(R.string.card_init_invalid_word)
    CardInitProblem.INVALID_CODEPOINT -> CardText.get(R.string.card_init_invalid_codepoint)
    CardInitProblem.INVALID_PASSPHRASE -> CardText.get(R.string.card_init_invalid_passphrase)
    CardInitProblem.PASSPHRASE_MISMATCH -> CardText.get(R.string.card_init_passphrase_mismatch)
    CardInitProblem.INVALID_PIN -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_init_invalid_keycard_pin)
        else CardText.get(R.string.card_init_invalid_pin)
    CardInitProblem.PIN_MISMATCH -> CardText.get(R.string.card_init_pin_mismatch)
    CardInitProblem.WRONG_PIN -> if (notice.detail >= 0)
        CardText.quantity(R.plurals.card_init_pin_attempts, notice.detail, notice.detail)
        else CardText.get(R.string.card_init_pin_rejected)
    CardInitProblem.PIN_BLOCKED -> CardText.get(R.string.card_init_pin_blocked)
    CardInitProblem.CARD_STATE_CHANGED -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_init_keycard_state_changed)
        else CardText.get(R.string.card_init_state_changed)
    CardInitProblem.CHANNEL_LOST -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_init_retry_keycard)
        else CardText.get(R.string.card_init_retry_satochip)
    CardInitProblem.ALREADY_SEEDED -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_init_keycard_seeded)
        else CardText.get(R.string.card_init_already_seeded)
    CardInitProblem.PARTIAL_SETUP -> CardText.get(R.string.card_init_partial_setup)
    CardInitProblem.READBACK_MISMATCH -> CardText.get(R.string.card_init_readback_mismatch)
    CardInitProblem.IDENTITY_FAILED -> CardText.get(R.string.card_init_identity_failed)
    CardInitProblem.WALLET_NOT_WRITTEN -> CardText.get(R.string.card_init_wallet_not_written)
    CardInitProblem.APPLET_UNAVAILABLE -> if (model == CardModel.KEYCARD4) CardText.get(R.string.card_init_missing_keycard)
        else CardText.get(R.string.card_init_missing_satochip)
    CardInitProblem.UNSUPPORTED_VERSION -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_init_unsupported_keycard)
        else CardText.get(R.string.card_init_unsupported_satochip)
    CardInitProblem.VERSION_MISMATCH -> CardText.get(R.string.card_init_version_mismatch)
    CardInitProblem.NFC_DISABLED -> CardText.get(R.string.card_init_nfc_disabled)
    CardInitProblem.TWO_FACTOR -> CardText.get(R.string.card_init_two_factor)
    CardInitProblem.SECURITY_FAILURE -> CardText.get(R.string.card_init_security_failure)
    CardInitProblem.RISK_DECLINED -> CardText.get(R.string.card_init_risk_declined)
    CardInitProblem.SETUP_RESULT_UNKNOWN -> CardText.get(R.string.card_init_setup_unknown)
    CardInitProblem.INTERNAL -> CardText.get(R.string.card_init_internal_error)
}

internal fun cardInitOutcomeMessage(outcome: CardInitOutcome?, model: CardModel = CardModel.SATOCHIP_V0_12): String = when (outcome) {
    CardInitOutcome.SEED_NOT_SENT -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_init_keycard_not_sent)
        else CardText.get(R.string.card_init_seed_not_sent)
    CardInitOutcome.RESULT_UNKNOWN_KEEP_BACKUP -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_init_keycard_write_unknown)
        else CardText.get(R.string.card_init_seed_write_unknown)
    CardInitOutcome.READBACK_MATCHED -> CardText.get(R.string.card_init_readback_matched)
    null -> CardText.get(R.string.card_init_not_started)
}

/** Shown wherever the user can cancel: ending the phone session never undoes card commands. */
internal val CARD_INIT_CANCEL_NOTE: String get() = CardText.get(R.string.card_init_cancel_note)
internal enum class CardSetupRecoveryStep { RESTART_SEED, CHECK_SEED, UNKNOWN_SEED, KEYCARD_IDENTITY, UNKNOWN_SETUP }

/** Only public data needed to reopen an interrupted hardware-card operation. */
internal data class CardSetupRecovery(
    val step: CardSetupRecoveryStep,
    val model: CardModel,
    val network: AppNetwork,
    val identity: ByteArray? = null,
    val account: CardInitAccount? = null,
)
