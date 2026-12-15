package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus

/** A rejected request without a reported counter must not imply zero attempts. */
internal fun cardPinWarning(remaining: Int): String =
    if (remaining > 0) CardText.quantity(R.plurals.card_access_pin_attempts, remaining, remaining)
    else CardText.get(R.string.card_access_pin_rejected)

internal fun keycardIdentityMessage(status: KeycardIdentityStatus): String = when (status) {
    KeycardIdentityStatus.REGISTERED -> CardText.get(R.string.card_access_recognized_verified)
    KeycardIdentityStatus.TEST_CERTIFICATE -> CardText.get(R.string.card_access_test_unsaved)
    KeycardIdentityStatus.UNKNOWN_ISSUER -> CardText.get(R.string.card_access_issuer_unsaved)
    KeycardIdentityStatus.MISMATCH -> CardText.get(R.string.card_access_record_mismatch)
}

internal fun satochipIdentityMessage(status: SatochipIdentityStatus): String = when (status) {
    SatochipIdentityStatus.REGISTERED -> CardText.get(R.string.card_access_recognized_no_pin)
    SatochipIdentityStatus.UNREGISTERED_V0_16 -> CardText.get(R.string.card_access_first_016)
    SatochipIdentityStatus.UNREGISTERED_V0_12 -> CardText.get(R.string.card_access_first_012)
    SatochipIdentityStatus.MISMATCH -> CardText.get(R.string.card_access_expected_mismatch)
}

internal fun cardTrustDisclosure(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12 -> listOf(
        CardText.get(R.string.card_access_satochip_keys),
        CardText.get(R.string.card_access_trust_012),
    )
    CardModel.SATOCHIP_V0_16 -> listOf(
        CardText.get(R.string.card_access_satochip_keys),
        CardText.get(R.string.card_access_trust_016),
    )
    CardModel.KEYCARD4 -> listOf(CardText.get(R.string.card_access_trust_keycard))
}

/** Protocol and Applet versions as read from the card; null for a card type without a version pair. */
internal fun cardProtocolLabel(model: CardModel): String? = when (model) {
    CardModel.SATOCHIP_V0_12 -> CardText.get(R.string.card_access_protocol_012)
    CardModel.SATOCHIP_V0_16 -> CardText.get(R.string.card_access_protocol_016)
    CardModel.KEYCARD4 -> null
}

internal fun cardSessionLabel(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12 -> "Satochip 0.12"
    CardModel.SATOCHIP_V0_16 -> "Satochip 0.16"
    CardModel.KEYCARD4 -> "Keycard 4.0"
}

internal fun cardAppletUnavailableMessage(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        CardText.get(R.string.card_access_missing_satochip)
    CardModel.KEYCARD4 -> CardText.get(R.string.card_access_missing_keycard)
}

/** [model] is null on pages that run before a card type is chosen, so no family is named there. */
internal fun cardModeUnavailableMessage(model: CardModel?): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        CardText.get(R.string.card_access_nfc_satochip)
    CardModel.KEYCARD4 -> CardText.get(R.string.card_access_nfc_keycard)
    null -> CardText.get(R.string.card_access_nfc_generic)
}

internal enum class SessionExitKind {
    SEED_IN_MEMORY,
    CARD_SESSION,
    CARD_RESET,
}

internal data class SessionExitCopy(
    val kind: SessionExitKind,
    val sheetTitle: String,
    val sheetBody: String,
    val confirmLabel: String,
)

private val cardInitSeedStages = setOf(
    CardInitStage.COPY_GUIDE,
    CardInitStage.SHOW_WORD,
    CardInitStage.REENTER,
    CardInitStage.BACKUP_WORDS,
    CardInitStage.PASSPHRASE_CHOICE,
    CardInitStage.PASSPHRASE,
    CardInitStage.PASSPHRASE_REPEAT,
    CardInitStage.FINGERPRINT,
    CardInitStage.WRITE,
    CardInitStage.VERIFY,
)

private val nonTempWalletExitPages = setOf(
    HostPage.CARD_FAMILY,
    HostPage.CARD_IDENTIFY,
    HostPage.CARD_VERSION,
    HostPage.CARD_ACTIONS,
    HostPage.KEYCARD_REGISTRY,
    HostPage.KEYCARD_DETAIL,
    HostPage.KEYCARD_MANAGE,
    HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS,
    HostPage.CARD_PIN_MANAGE,
    HostPage.CARD_FIRST_TAP,
    HostPage.CARD_REAUTHORIZE,
    HostPage.CARD_FINGERPRINT,
)

/** Decouples exit wording by whether a mnemonic/seed currently resides in phone memory or the session is a temporary wallet. */
internal fun sessionExitCopy(state: HostState): SessionExitCopy {
    if (state.page == HostPage.CARD_RESET) {
        return SessionExitCopy(
            kind = SessionExitKind.CARD_RESET,
            sheetTitle = CardText.get(R.string.card_access_stop_reset_title),
            sheetBody = CardText.get(R.string.card_access_stop_reset_body),
            confirmLabel = CardText.get(R.string.card_access_stop_reset),
        )
    }
    val seedInMemory = state.page == HostPage.CARD_INIT && state.cardInit?.stage in cardInitSeedStages
    if (seedInMemory) {
        return SessionExitCopy(
            kind = SessionExitKind.SEED_IN_MEMORY,
            sheetTitle = CardText.get(R.string.card_access_exit_phrase_title),
            sheetBody = CardText.get(R.string.card_access_exit_phrase_body) + "\n" + CARD_INIT_CANCEL_NOTE,
            confirmLabel = CardText.get(R.string.card_access_exit_clear),
        )
    }
    val tempCardWallet = state.wallet != null && !state.savedProfile && state.page !in nonTempWalletExitPages
    if (tempCardWallet && state.page == HostPage.WALLET && !state.enrollingWallet) {
        return SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            sheetTitle = CardText.get(R.string.card_access_exit_wallet_title),
            sheetBody = CardText.get(R.string.card_access_exit_wallet_body),
            confirmLabel = CardText.get(R.string.card_access_exit_clear),
        )
    }
    return if (tempCardWallet) {
        SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            sheetTitle = CardText.get(R.string.card_access_leave_title),
            sheetBody = CardText.get(R.string.card_access_leave_body),
            confirmLabel = CardText.get(R.string.card_access_leave_clear),
        )
    } else {
        SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            sheetTitle = CardText.get(R.string.card_access_exit_title),
            sheetBody = CardText.get(R.string.card_access_exit_body),
            confirmLabel = CardText.get(R.string.help_startup_exit),
        )
    }
}
