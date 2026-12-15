package org.oms.signer.session

import org.oms.signer.R
import org.oms.signer.i18n.CardText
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
    resume && sessionPin -> CardText.get(R.string.card_error_sign_resume_retained)
    resume -> CardText.get(R.string.card_error_sign_resume_pin)
    sessionPin -> CardText.get(R.string.card_error_sign_confirm_retained)
    else -> CardText.get(R.string.card_error_sign_confirm_pin)
}

internal fun cardErrorAction(error: HostError): CardErrorAction? = when (error) {
    HostError.CARD_PIN_BLOCKED -> CardErrorAction(CardText.get(R.string.card_error_action_stop), CardErrorActionKind.END_SESSION)
    HostError.CARD_SECURITY_FAILURE,
    HostError.INVALID_CARD_IDENTITY -> CardErrorAction(CardText.get(R.string.card_error_action_exit), CardErrorActionKind.END_SESSION)
    HostError.CARD_APPLET_UNAVAILABLE,
    HostError.CARD_UNINITIALIZED,
    HostError.CARD_UNSUPPORTED_VERSION,
    HostError.CARD_VERSION_MISMATCH,
    HostError.CARD_NFC_DISABLED,
    HostError.CARD_TWO_FACTOR,
    HostError.CARD_WALLET_MISMATCH -> CardErrorAction(CardText.get(R.string.card_error_action_back), CardErrorActionKind.CLOSE_FLOW)
    HostError.INVALID_PIN -> CardErrorAction(CardText.get(R.string.card_error_action_pin), CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_PIN_REJECTED -> CardErrorAction(CardText.get(R.string.card_error_action_pin_check), CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_REAUTHORIZATION_REQUIRED -> CardErrorAction(CardText.get(R.string.card_error_action_reauthorize), CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_CHANNEL_FAILED -> CardErrorAction(CardText.get(R.string.card_error_action_tap), CardErrorActionKind.RETURN_TO_FLOW)
    HostError.CARD_AUTHORIZATION -> CardErrorAction(CardText.get(R.string.card_error_action_authorize), CardErrorActionKind.RETURN_TO_FLOW)
    else -> null
}

internal fun hostErrorTitle(error: HostError): String = when (error) {
    HostError.KEYCARD_RESET_PENDING -> CardText.get(R.string.card_error_title_reset_pending)
    HostError.INVALID_WORD -> CardText.get(R.string.card_error_title_word)
    HostError.INVALID_CHECKSUM -> CardText.get(R.string.card_error_title_checksum)
    HostError.INVALID_PASSPHRASE -> CardText.get(R.string.card_error_title_passphrase)
    HostError.INVALID_CODEPOINT -> CardText.get(R.string.card_error_title_codepoint)
    HostError.INVALID_ACCOUNT -> CardText.get(R.string.card_error_title_account)
    HostError.INVALID_CARD_IDENTITY -> CardText.get(R.string.card_error_title_identity)
    HostError.INVALID_PIN -> CardText.get(R.string.card_error_title_pin)
    HostError.FINGERPRINT_MISMATCH -> CardText.get(R.string.card_error_title_fingerprint)
    HostError.WALLET_ACCOUNT_MISMATCH -> CardText.get(R.string.card_error_title_wallet)
    HostError.CARD_APPLET_UNAVAILABLE -> CardText.get(R.string.card_error_title_applet)
    HostError.CARD_UNINITIALIZED -> CardText.get(R.string.card_error_title_uninitialized)
    HostError.CARD_UNSUPPORTED_VERSION -> CardText.get(R.string.card_error_title_version)
    HostError.CARD_VERSION_MISMATCH -> CardText.get(R.string.card_error_title_model)
    HostError.CARD_NFC_DISABLED -> CardText.get(R.string.card_error_title_nfc)
    HostError.CARD_TWO_FACTOR -> CardText.get(R.string.card_error_title_2fa)
    HostError.CARD_PIN_REJECTED -> CardText.get(R.string.card_error_title_wrong_pin)
    HostError.CARD_PIN_BLOCKED -> CardText.get(R.string.card_error_title_pin_locked)
    HostError.CARD_WRONG_PUK -> CardText.get(R.string.card_error_title_wrong_puk)
    HostError.CARD_PUK_BLOCKED -> CardText.get(R.string.card_error_title_puk_locked)
    HostError.CARD_PIN_NOT_BLOCKED -> CardText.get(R.string.card_error_title_pin_unlocked)
    HostError.CARD_SAME_PIN -> CardText.get(R.string.card_error_title_same_pin)
    HostError.CARD_PIN_MATCHES_DURESS_DEFAULT -> CardText.get(R.string.card_error_title_pin_conflict)
    HostError.CARD_INVALID_PUK -> CardText.get(R.string.card_error_title_puk_format)
    HostError.CARD_FIRST_USE_RISK_REQUIRED -> CardText.get(R.string.card_error_title_first_use)
    HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN -> CardText.get(R.string.card_error_title_unknown_write)
    HostError.CARD_REAUTHORIZATION_REQUIRED -> CardText.get(R.string.card_error_title_reauthorization)
    HostError.CARD_CHANNEL_FAILED -> CardText.get(R.string.card_error_title_connection)
    HostError.CARD_SECURITY_FAILURE -> CardText.get(R.string.card_error_title_security)
    HostError.CARD_WALLET_MISMATCH -> CardText.get(R.string.card_error_title_wallet_card)
    HostError.CARD_AUTHORIZATION -> CardText.get(R.string.card_error_title_auth)
    HostError.SESSION_ENDED -> CardText.get(R.string.card_error_title_ended)
    HostError.INTERNAL -> CardText.get(R.string.card_error_title_internal)
}

/** Card copy that names a card family comes from [cardAppletUnavailableMessage]; [model] is the
 *  card type the session is running, so a seed-mode page simply never reaches that branch. */
internal fun hostErrorMessage(error: HostError, model: CardModel): String = when (error) {
    HostError.KEYCARD_RESET_PENDING -> CardText.get(R.string.card_error_message_reset_pending)
    HostError.INVALID_WORD -> CardText.get(R.string.card_error_message_word)
    HostError.INVALID_CHECKSUM -> CardText.get(R.string.card_error_message_checksum)
    HostError.INVALID_PASSPHRASE -> CardText.get(R.string.card_error_message_passphrase)
    HostError.INVALID_CODEPOINT -> CardText.get(R.string.card_error_message_codepoint)
    HostError.INVALID_ACCOUNT -> CardText.get(R.string.card_error_message_account)
    HostError.INVALID_CARD_IDENTITY -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_error_message_identity_keycard)
        else CardText.get(R.string.card_error_message_identity_other)
    HostError.INVALID_PIN -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_error_message_pin_keycard)
        else CardText.get(R.string.card_error_message_pin_other)
    HostError.FINGERPRINT_MISMATCH -> CardText.get(R.string.card_error_message_fingerprint)
    HostError.WALLET_ACCOUNT_MISMATCH -> CardText.get(R.string.card_error_message_wallet)
    HostError.CARD_APPLET_UNAVAILABLE -> cardAppletUnavailableMessage(model)
    HostError.CARD_UNINITIALIZED -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_error_message_uninitialized_keycard)
        else CardText.get(R.string.card_error_message_uninitialized_other)
    HostError.CARD_UNSUPPORTED_VERSION -> CardText.get(R.string.card_error_message_version)
    HostError.CARD_VERSION_MISMATCH -> CardText.get(R.string.card_error_message_model)
    HostError.CARD_NFC_DISABLED -> CardText.get(R.string.card_error_message_nfc)
    HostError.CARD_TWO_FACTOR -> CardText.get(R.string.card_error_message_2fa)
    HostError.CARD_PIN_REJECTED -> CardText.get(R.string.card_error_message_wrong_pin)
    HostError.CARD_PIN_BLOCKED -> if (model == CardModel.KEYCARD4)
        CardText.get(R.string.card_error_message_pin_locked_keycard)
        else CardText.get(R.string.card_error_message_pin_locked_other)
    HostError.CARD_WRONG_PUK -> CardText.get(R.string.card_error_message_wrong_puk)
    HostError.CARD_PUK_BLOCKED -> CardText.get(R.string.card_error_message_puk_locked)
    HostError.CARD_PIN_NOT_BLOCKED -> CardText.get(R.string.card_error_message_pin_unlocked)
    HostError.CARD_SAME_PIN -> CardText.get(R.string.card_error_message_same_pin)
    HostError.CARD_PIN_MATCHES_DURESS_DEFAULT -> CardText.get(R.string.card_error_message_pin_conflict)
    HostError.CARD_INVALID_PUK -> CardText.get(R.string.card_error_message_puk_format)
    HostError.CARD_FIRST_USE_RISK_REQUIRED -> CardText.get(R.string.card_error_message_first_use)
    HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN -> CardText.get(R.string.card_error_message_unknown_write)
    HostError.CARD_REAUTHORIZATION_REQUIRED -> CardText.get(R.string.card_error_message_reauthorization)
    HostError.CARD_CHANNEL_FAILED -> CardText.get(R.string.card_error_message_connection)
    HostError.CARD_SECURITY_FAILURE -> CardText.get(R.string.card_error_message_security)
    HostError.CARD_WALLET_MISMATCH -> CardText.get(R.string.card_error_message_wallet_card)
    HostError.CARD_AUTHORIZATION -> CardText.get(R.string.card_error_message_auth)
    HostError.SESSION_ENDED -> CardText.get(R.string.card_error_message_ended)
    HostError.INTERNAL -> CardText.get(R.string.card_error_message_internal)
}

internal fun cardEntryMessage(availability: NfcAvailability, model: CardModel?): String? = when (availability) {
    NfcAvailability.NO_HARDWARE -> cardModeUnavailableMessage(model)
    NfcAvailability.DISABLED -> CardText.get(R.string.card_error_nfc_disabled)
    NfcAvailability.ENABLED -> null
}

internal fun cardNfcMessage(status: NfcReaderStatus): String = when (status) {
    NfcReaderStatus.IDLE -> CardText.get(R.string.card_error_nfc_idle)
    NfcReaderStatus.UNAVAILABLE -> CardText.get(R.string.card_error_nfc_unavailable)
    NfcReaderStatus.NFC_DISABLED -> CardText.get(R.string.card_error_nfc_settings)
    NfcReaderStatus.SCANNING -> CardText.get(R.string.card_error_nfc_scan)
    NfcReaderStatus.CONNECTING -> CardText.get(R.string.card_error_nfc_connecting)
    NfcReaderStatus.CONNECTED -> CardText.get(R.string.card_error_nfc_connected)
    NfcReaderStatus.UNSUPPORTED_TAG -> CardText.get(R.string.card_error_nfc_unsupported)
    NfcReaderStatus.CONNECTION_FAILED -> CardText.get(R.string.card_error_nfc_failed)
}
