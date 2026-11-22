package org.oms.signer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding

private val AUTO_CROSS_FAMILY_ACTIONS = setOf(
    SessionAction.CARD_SIGN,
    SessionAction.ADD_CARD,
    SessionAction.ADD_CARD_INIT,
    SessionAction.TEMP_CARD,
    SessionAction.PROFILE_CARD,
    SessionAction.CARD_INIT,
    SessionAction.CARD_RESET,
    SessionAction.CARD_PIN_MANAGE,
    SessionAction.KEYCARD_REGISTRY,
    SessionAction.KEYCARD_OTHER,
    SessionAction.CARD_BACKUP_RECOVERY,
)

private val CARD_TOOLS_ACTIONS = setOf(
    SessionAction.CARD_INIT,
    SessionAction.CARD_RESET,
    SessionAction.CARD_PIN_MANAGE,
    SessionAction.KEYCARD_REGISTRY,
    SessionAction.KEYCARD_MANAGE,
    SessionAction.KEYCARD_OTHER,
    SessionAction.KEYCARD_SETUP,
    SessionAction.KEYCARD_RESET,
    SessionAction.CARD_BACKUP_RECOVERY,
)

internal fun isCardToolsAction(action: SessionAction): Boolean = action in CARD_TOOLS_ACTIONS

internal fun explicitModelForSessionAction(action: SessionAction, selected: CardModel): CardModel? = when (action) {
    SessionAction.CARD_ACCOUNT,
    SessionAction.KEYCARD_MANAGE,
    SessionAction.KEYCARD_SETUP,
    SessionAction.KEYCARD_SIGN,
    SessionAction.KEYCARD_RESET -> selected
    else -> null
}

/**
 * Validated launch state for a `:session` process [SessionActivity], including its live parent
 * handoff binder and one-time staging payloads (policy, profile, PSBT, backup text).
 */
internal class PendingSessionLaunch(
    val parentHandoff: IBinder,
    private val lifetime: SessionLifetime,
    private val parentDeath: IBinder.DeathRecipient,
    private var pendingAction: SessionAction?,
    private val model: CardModel?,
    private val network: AppNetwork,
    private val strictUtxo: Boolean,
    private var enrollmentPolicy: String?,
    private var selectedProfile: WalletEnrollmentResult?,
    private var initialPsbt: ByteArray?,
    private var cardBackupText: String?,
) {
    val hasPendingAction: Boolean get() = pendingAction != null

    fun startOn(session: SessionController, wordList: List<String>) {
        val action = pendingAction ?: return
        session.selectHomeNetwork(network)
        session.selectStrictFeeVerification(strictUtxo)
        val backupPayload = cardBackupText
        try {
            session.configureEnrollment(
                action == SessionAction.ADD_SEED || action == SessionAction.ADD_CARD || action == SessionAction.ADD_CARD_INIT,
                action == SessionAction.TEMP_CARD,
                enrollmentPolicy,
            )
            session.configureInitialPsbt(initialPsbt)
            selectedProfile?.let(session::configureSelectedProfile)
        } catch (_: Exception) {
            session.endSession(internalError = true)
            return
        } finally {
            enrollmentPolicy = null
            selectedProfile = null
            initialPsbt = null
            cardBackupText = null
        }
        val explicitModel = model
        if (action !in setOf(
                SessionAction.IMPORT, SessionAction.ADD_SEED, SessionAction.ADD_CARD, SessionAction.ADD_CARD_INIT,
                SessionAction.TEMP_CARD, SessionAction.PROFILE_SEED, SessionAction.PROFILE_CARD, SessionAction.CARD_BACKUP_RECOVERY,
            )
        ) {
            session.restoreCardActions(
                model = explicitModel,
                identified = explicitModel != null && action !in setOf(
                    SessionAction.CARD_RESET, SessionAction.CARD_INIT, SessionAction.CARD_ACCOUNT, SessionAction.CARD_SIGN,
                ),
            )
        }
        when (action) {
            SessionAction.IMPORT -> session.beginImport()
            SessionAction.PROFILE_SEED -> session.openSavedSeedProfile()
            SessionAction.PROFILE_CARD -> session.openSavedCardProfile()
            SessionAction.ADD_SEED -> session.beginSeedEnrollment()
            SessionAction.CARD_SIGN, SessionAction.ADD_CARD, SessionAction.TEMP_CARD -> session.beginCardSign(explicitModel)
            SessionAction.ADD_CARD_INIT -> session.beginAutoCardInit(wordList)
            SessionAction.CARD_BACKUP_RECOVERY -> session.beginCardBackupRecovery(requireNotNull(backupPayload))
            SessionAction.CARD_ACCOUNT -> session.beginCardAction(CardEntryAction.SIGN, wordList)
            SessionAction.CARD_INIT -> if (explicitModel == null) session.beginAutoCardInit(wordList)
            else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardManage()
            else session.beginCardAction(CardEntryAction.INIT, wordList)
            SessionAction.CARD_RESET -> if (explicitModel == null) session.beginAutoCardReset()
            else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardReset()
            else session.beginCardAction(CardEntryAction.RESET, wordList)
            SessionAction.CARD_PIN_MANAGE -> session.beginCardPinManage()
            SessionAction.KEYCARD_REGISTRY -> session.showKeycardRegistry()
            SessionAction.KEYCARD_MANAGE -> session.beginKeycardManage()
            SessionAction.KEYCARD_OTHER -> session.beginKeycardVerify()
            SessionAction.KEYCARD_SETUP -> session.beginKeycardSetup()
            SessionAction.KEYCARD_SIGN -> session.beginKeycardSign()
            SessionAction.KEYCARD_RESET -> session.beginKeycardReset()
        }
        pendingAction = null
        if (!session.state.value.busy && session.state.value.page in setOf(HostPage.HOME, HostPage.CARD_ACTIONS)) {
            session.endSession()
        }
    }

    fun unlinkParent() {
        // Keep lifetime referenced until the session Activity exits.
        lifetime.let { runCatching { parentHandoff.unlinkToDeath(parentDeath, 0) } }
    }
}

internal fun registerSessionHandoff(
    intent: Intent,
    savedInstanceState: Bundle?,
    handler: Handler,
    onAbort: () -> Unit,
): PendingSessionLaunch? {
    if (savedInstanceState != null) return null
    val extras = intent.extras ?: return null
    val parent = extras.getBinder(HANDOFF_BINDER) ?: return null
    val action = SessionAction.entries.getOrNull(extras.getInt(HANDOFF_ACTION, -1)) ?: return null
    val modelCode = extras.getInt(HANDOFF_MODEL, -1)
    val model = cardModelFromCode(modelCode)
    val autoCrossFamily = action in AUTO_CROSS_FAMILY_ACTIONS
    val seedAction = action == SessionAction.IMPORT || action == SessionAction.ADD_SEED || action == SessionAction.PROFILE_SEED
    if (seedAction && modelCode != -1) return null
    if (!seedAction && !autoCrossFamily && model == null) return null
    if (modelCode != -1 && model == null) return null
    if (action in setOf(
            SessionAction.KEYCARD_MANAGE,
            SessionAction.KEYCARD_SETUP, SessionAction.KEYCARD_SIGN,
            SessionAction.KEYCARD_RESET,
        ) && model != CardModel.KEYCARD4
    ) return null
    if (action == SessionAction.CARD_ACCOUNT && model == CardModel.KEYCARD4) return null
    val network = AppNetwork.entries.getOrNull(extras.getInt(HANDOFF_NETWORK, -1)) ?: return null
    val strictUtxo = extras.getBoolean(HANDOFF_STRICT_UTXO, false)
    val child = SessionLifetime(handler, onAbort)
    val death = IBinder.DeathRecipient { handler.post(onAbort) }
    try {
        parent.linkToDeath(death, 0)
    } catch (_: android.os.RemoteException) {
        return null
    }
    if (!registerSession(parent, child)) {
        runCatching { parent.unlinkToDeath(death, 0) }
        return null
    }
    var enrollmentPolicy: String? = null
    if (action == SessionAction.ADD_SEED || action == SessionAction.ADD_CARD) {
        try {
            enrollmentPolicy = readEnrollmentPolicy(parent)
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    var selectedProfile: WalletEnrollmentResult? = null
    if (action == SessionAction.PROFILE_SEED || action == SessionAction.PROFILE_CARD) {
        try {
            selectedProfile = readSelectedProfile(parent).also {
                check(it.validate(network) && !it.initializedCard)
                check((it.binding is WalletSignerBinding.BoundCard) == (action == SessionAction.PROFILE_CARD))
            }
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    var initialPsbt: ByteArray? = null
    if (action in setOf(SessionAction.PROFILE_SEED, SessionAction.PROFILE_CARD, SessionAction.TEMP_CARD, SessionAction.IMPORT)) {
        try {
            initialPsbt = readInitialPsbt(parent)
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    var cardBackupText: String? = null
    if (action == SessionAction.CARD_BACKUP_RECOVERY) {
        try {
            cardBackupText = checkNotNull(readCardBackupText(parent))
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    intent.replaceExtras(Bundle())
    return PendingSessionLaunch(
        parentHandoff = parent,
        lifetime = child,
        parentDeath = death,
        pendingAction = action,
        model = model,
        network = network,
        strictUtxo = strictUtxo,
        enrollmentPolicy = enrollmentPolicy,
        selectedProfile = selectedProfile,
        initialPsbt = initialPsbt,
        cardBackupText = cardBackupText,
    )
}
