package org.oms.signer.session

import org.oms.signer.bindings.AccountExportView
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardFamily
import org.oms.signer.bindings.CardInitCardState
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardModelInfo
import org.oms.signer.bindings.KeycardCardState
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.MultisigPreview
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.SignProgress
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.bindings.cardModelInfo

/** Only list models with a wired reset flow. A new model must make an explicit choice. */
internal fun supportsCardFactoryReset(model: CardModel?): Boolean = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16, CardModel.KEYCARD4, null -> true
}

/** This is the existing PIN-first screen, not a general card authentication flow. */
internal fun supportsPinFirstTap(model: CardModel, info: CardModelInfo = cardModelInfo(model)): Boolean = info.pinBeforeIdentity

/** Entry actions that need the Satochip protocol version before a session starts. */
enum class CardEntryAction { SIGN, INIT, RESET }

/** Where `P11` (select hardware card family) was opened from. */
enum class CardFamilyContext { WALLET, INIT, RESET }

/** Public summary of a saved wallet linked to a registered hardware card across all networks. */
data class LinkedWalletSummary(
    val profileId: java.util.UUID,
    val name: String,
    val network: AppNetwork,
    val accountType: AccountType,
    val derivationPath: String,
    val pendingMultisig: Boolean,
)

/** Result of querying saved wallets linked to a card across all networks (fail-closed on unavailable). */
sealed interface AssociatedWalletsLookup {
    data class Ready(val wallets: List<LinkedWalletSummary>) : AssociatedWalletsLookup
    data class Unavailable(val reason: String) : AssociatedWalletsLookup
}

/** Expected hardware card identity passed from P32 into `:session` for PIN manage or reset. */
data class ExpectedCardTarget(
    val model: CardModel,
    val key: ByteArray,
    val displayName: String,
)

/** Three-tier foreground lifecycle classification (docs/02 section 4). */
enum class LifecycleTier { TIER_A_SEED, TIER_B_CARD_PIN, TIER_C_PUBLIC }

/**
 * Read-only identification before the Satochip version is known. A result only selects the protocol
 * rule set; authorization still re-checks the profile before sending a PIN.
 */
data class CardIdentifyView(
    val action: CardEntryAction,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val identified: CardModel? = null,
    val notice: String? = null,
)

/** Shown on the signing tap page when a blank / uninitialized card is detected. */
data class BlankCardGuide(
    val model: CardModel,
    val satochipState: CardInitCardState? = null,
    val keycardState: KeycardCardState? = null,
    val keycardPendingReset: Boolean = false,
)

// These are navigation states; Rust remains the authority for seed and wallet validity.
enum class HostPage {
    HOME, CARD_FAMILY, CARD_IDENTIFY, CARD_VERSION, CARD_ACTIONS,
    KEYCARD_REGISTRY, KEYCARD_DETAIL, KEYCARD_MANAGE, KEYCARD_SETUP, KEYCARD_CREDENTIALS,
    CARD_PIN_MANAGE, CARD_FIRST_TAP, CARD_REAUTHORIZE, CARD_FINGERPRINT, CARD_INIT, CARD_RESET,
    PSBT_SCAN, POLICY_SCAN, POLICY_REVIEW, REVIEW, ADDRESS_DETAIL, REJECTED, SIGNING, INTERRUPTED, SIGNED_QR,
    ACCOUNT_QR, ADDRESS, ADDRESS_SCAN, ADDRESS_RESULT, ACCOUNT, WALLET, ENDED,
}

internal fun sessionContentReady(started: Boolean, page: HostPage, visible: Boolean, foreground: Boolean): Boolean =
    started && visible && foreground && page !in setOf(HostPage.HOME, HostPage.CARD_ACTIONS, HostPage.ENDED)

data class AccountSelection(val returnPage: HostPage, val types: List<AccountType>, val fixedAccount: UInt? = null)
data class RejectionView(val code: String, val reason: String)

/** System settings snapshot; it cannot prove the radios are physically off (docs/02 section 3). */
data class Connectivity(
    val airplane: Boolean,
    val wifi: Boolean,
    val bluetooth: Boolean,
    val deviceSecure: Boolean = true,
) {
    val radiosOffline: Boolean get() = airplane && !wifi && !bluetooth
    val offline: Boolean get() = radiosOffline
}

/** Parsed public address and the core lookup outcome. */
data class AddressLookupView(
    val address: String?,
    val match: AddressMatch?,
    val invalid: Boolean,
    val networkHint: AppNetwork? = null,
)

data class CardWalletReference(
    val path: String,
    val xpub: String,
    val firstReceiveAddress: String?,
    val unknownIdentity: Boolean = true,
    val accountType: AccountType? = null,
)

data class AddressBookUiState(
    val chain: AddressChain = AddressChain.RECEIVE,
    val page: Int = 0,
    val rows: List<String> = emptyList(),
    val qrIndex: UInt? = null,
    val lookup: AddressLookupView? = null,
)

data class TransactionUiState(
    val unverifiedMultisigScan: Boolean = false,
    val review: ReviewSnapshot? = null,
    val rejection: RejectionView? = null,
    val reviewConfirmed: Boolean = false,
    val detailAddress: String? = null,
    val detailAddressIsChange: Boolean = false,
    val signProgress: SignProgress? = null,
    val confirmSigningAbandon: Boolean = false,
    val signReason: String? = null,
    val signedPsbt: ByteArray? = null,
)

data class CardSessionUiState(
    val identityKey: String? = null,
    val fingerprintPreview: String? = null,
    val walletReference: CardWalletReference? = null,
    val targetAccount: UInt? = null,
    val autoDetect: Boolean = false,
    val selectedFamily: CardFamily? = null,
    val familyContext: CardFamilyContext = CardFamilyContext.WALLET,
    val blankGuide: BlankCardGuide? = null,
    val probeFailed: Boolean = false,
    val message: String? = null,
    val waitingForTap: Boolean = false,
    /** Public flag mirrored from Rust: a session PIN is held, so later taps need no PIN entry. */
    val sessionPin: Boolean = false,
    val pinRevision: Int = 0,
    val attemptToken: Long = 0,
    val keycardIdentityStatus: KeycardIdentityStatus? = null,
    val satochipIdentityStatus: SatochipIdentityStatus? = null,
    val satochipFirstUseFallback: Boolean = false,
    val canRegisterOnFingerprint: Boolean = false,
    val registeredNotice: Boolean = false,
    val verifiedKey: String? = null,
    val matchedRecord: CardIdentityRecord? = null,
    val pinAllowed: Boolean = false,
    val canAcceptRisk: Boolean = false,
    /** Identity-management verification: one probe, no confirmation, no PIN. */
    val verifyOnly: Boolean = false,
    /** Remaining PIN tries from the last failed card verification (-1 if rejected without count). */
    val remainingPinTries: Int? = null,
    /** Saved-wallet signing hit a mismatched card; preserves reviewed tx and offers retry. */
    val wrongCardRetry: Boolean = false,
)

data class CardRegistryUiState(
    val records: List<CardIdentityRecord> = emptyList(),
    val selected: CardIdentityRecord? = null,
    val error: String? = null,
    val associatedWallets: AssociatedWalletsLookup? = null,
    val deleteBlockedExpandWallets: Boolean = false,
    val crossNetworkNotice: String? = null,
)

data class HostState(
    val page: HostPage,
    val homeNetwork: AppNetwork = defaultHomeNetwork(),
    val enrollingWallet: Boolean = false,
    val temporaryCard: Boolean = false,
    val savedProfile: Boolean = false,
    val walletName: String? = null,
    val enrollmentAccount: PublicWalletAccount? = null,
    val strictFeeVerification: Boolean = false,
    val busy: Boolean = false,
    val foreground: Boolean = true,
    val fingerprint: String? = null,
    val wallet: WalletSnapshot? = null,
    val error: HostError? = null,
    val timedOut: Boolean = false,
    val externalConnection: Boolean = false,
    val connectivity: Connectivity = Connectivity(airplane = true, wifi = false, bluetooth = false),
    val endConfirmation: Boolean = false,
    val editingAccount: Boolean = false,
    val accountSelection: AccountSelection? = null,
    val receiveAddress: String? = null,
    val walletXpub: String? = null,
    val multisigPreview: MultisigPreview? = null,
    val accountExport: AccountExportView? = null,
    /** The reset entry opens the read-only identification with only the reset branch. */
    val keycardResetIntent: Boolean = false,
    val keycardSetup: KeycardSetupView? = null,
    val keycardManage: KeycardManageView? = null,
    val keycardCredentials: KeycardCredentialView? = null,
    val cardPinManage: CardPinManageView? = null,
    val scanRevision: Long = 0,
    val scanError: ScanFailure? = null,
    val scanPercent: Int = 0,
    val scanCameraRunning: Boolean = false,
    /** Card initialization progress; public values only (CardInitView). */
    val cardInit: CardInitView? = null,
    val cardReset: CardResetView? = null,
    val cardIdentify: CardIdentifyView? = null,
    /** The entry process hands a chosen action to the session process instead of starting it locally. */
    val pendingSessionLaunch: CardEntryAction? = null,
    val cardInitFinished: Boolean = false,
    val startupRiskAcknowledged: Boolean = false,
    val startupRiskSavePending: Boolean = false,
    val startupRiskSaveFailed: Boolean = false,
    val addressBook: AddressBookUiState = AddressBookUiState(),
    val transaction: TransactionUiState = TransactionUiState(),
    val cardSession: CardSessionUiState = CardSessionUiState(),
    val cardRegistry: CardRegistryUiState = CardRegistryUiState(),
)

internal val HostState.isTemporaryWalletExit: Boolean
    get() = page == HostPage.WALLET && wallet != null && !savedProfile && !enrollingWallet && endConfirmation

/** Scanner messages still supplied as text are migrated by the scanner module. */
sealed interface ScanFailure {
    data class Scanner(val text: String) : ScanFailure
    data class Policy(val resourceId: Int) : ScanFailure

    fun resolve(text: (Int) -> String): String = when (this) {
        is Scanner -> this.text
        is Policy -> text(resourceId)
    }
}
