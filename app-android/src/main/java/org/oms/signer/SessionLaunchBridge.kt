package org.oms.signer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.CardSetupRecovery
import org.oms.signer.session.ExpectedCardTarget
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.restoreCardSetup

private val AUTO_CROSS_FAMILY_ACTIONS = setOf(
    SessionAction.CARD_SIGN,
    SessionAction.ADD_CARD,
    SessionAction.PROFILE_CARD,
    SessionAction.PROFILE_CARD_LIMITED,
    SessionAction.CARD_INIT,
    SessionAction.CARD_RESET,
    SessionAction.SATOCHIP_INIT,
    SessionAction.SATOCHIP_RESET,
    SessionAction.CARD_PIN_MANAGE,
    SessionAction.KEYCARD_REGISTRY,
    SessionAction.KEYCARD_OTHER,
)

private val CARD_TOOLS_ACTIONS = setOf(
    SessionAction.CARD_INIT,
    SessionAction.CARD_RESET,
    SessionAction.SATOCHIP_INIT,
    SessionAction.SATOCHIP_RESET,
    SessionAction.CARD_PIN_MANAGE,
    SessionAction.KEYCARD_REGISTRY,
    SessionAction.KEYCARD_MANAGE,
    SessionAction.KEYCARD_OTHER,
    SessionAction.KEYCARD_SETUP,
    SessionAction.KEYCARD_RESET,
    SessionAction.CARD_SETUP_RECOVERY,
)

internal fun isCardToolsAction(action: SessionAction): Boolean = action in CARD_TOOLS_ACTIONS

internal fun explicitModelForSessionAction(action: SessionAction): CardModel? = when (action) {
    SessionAction.KEYCARD_MANAGE,
    SessionAction.KEYCARD_SETUP,
    SessionAction.KEYCARD_SIGN,
    SessionAction.KEYCARD_RESET -> CardModel.KEYCARD4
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
    val passwordProtected: Boolean,
    private var enrollmentPolicy: String?,
    private var selectedProfile: WalletEnrollmentResult?,
    private var selectedCardTarget: ExpectedCardTarget? = null,
    private var cardSetupRecovery: CardSetupRecovery? = null,
) {
    val hasPendingAction: Boolean get() = pendingAction != null

    fun startOn(session: SessionController, wordList: List<String>) {
        val action = pendingAction ?: return
        val cardTarget = selectedCardTarget
        val recovery = cardSetupRecovery
        session.selectHomeNetwork(network)
        session.selectStrictFeeVerification(strictUtxo)
        try {
            session.configureEnrollment(
                action == SessionAction.ADD_CARD,
                enrollmentPolicy,
            )
            selectedProfile?.let(session::configureSelectedProfile)
        } catch (_: Exception) {
            session.endSession(internalError = true)
            return
        } finally {
            enrollmentPolicy = null
            selectedProfile = null
            selectedCardTarget = null
            cardSetupRecovery = null
        }
        val explicitModel = model
        if (action !in setOf(
                SessionAction.ADD_CARD,
                SessionAction.PROFILE_CARD, SessionAction.PROFILE_CARD_LIMITED,
            )
        ) {
            session.restoreCardActions(
                model = explicitModel,
                identified = explicitModel != null && action !in setOf(
                    SessionAction.CARD_RESET, SessionAction.SATOCHIP_RESET,
                    SessionAction.CARD_INIT, SessionAction.SATOCHIP_INIT,
                    SessionAction.CARD_SIGN,
                ),
            )
        }
        when (action) {
            SessionAction.PROFILE_CARD -> session.openSavedCardProfile()
            SessionAction.PROFILE_CARD_LIMITED -> session.openSavedCardProfile(allowUnverified = true)
            SessionAction.ADD_CARD -> session.showEnrollmentCardFamilies()
            SessionAction.CARD_SIGN -> session.beginCardSign(explicitModel)
            SessionAction.RETIRED_ACTION_1, SessionAction.RETIRED_ACTION_14 -> session.endSession(internalError = true)
            SessionAction.SATOCHIP_INIT -> session.beginCardInit(wordList)
            SessionAction.SATOCHIP_RESET -> session.beginCardReset()
            SessionAction.CARD_INIT -> if (explicitModel == null) session.beginAutoCardInit(wordList)
            else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardManage()
            else session.beginCardAction(CardEntryAction.INIT, wordList)
            SessionAction.CARD_RESET -> if (cardTarget != null) session.beginTargetedReset(cardTarget)
            else if (explicitModel == null) session.beginAutoCardReset()
            else if (explicitModel == CardModel.KEYCARD4) session.beginKeycardReset()
            else session.beginCardAction(CardEntryAction.RESET, wordList)
            SessionAction.CARD_PIN_MANAGE -> session.beginCardPinManage(cardTarget)
            SessionAction.KEYCARD_REGISTRY -> session.showKeycardRegistry()
            SessionAction.KEYCARD_MANAGE -> session.beginKeycardManage()
            SessionAction.KEYCARD_OTHER -> session.beginKeycardVerify()
            SessionAction.KEYCARD_SETUP -> session.beginKeycardSetup()
            SessionAction.KEYCARD_SIGN -> session.beginKeycardSign()
            SessionAction.KEYCARD_RESET -> if (cardTarget != null) session.beginTargetedReset(cardTarget)
            else session.beginKeycardReset()
            SessionAction.CARD_SETUP_RECOVERY -> session.restoreCardSetup(requireNotNull(recovery), wordList)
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
    if (action == SessionAction.RETIRED_ACTION_1 || action == SessionAction.RETIRED_ACTION_14) return null
    val modelCode = extras.getInt(HANDOFF_MODEL, -1)
    val model = cardModelFromCode(modelCode)
    val autoCrossFamily = action in AUTO_CROSS_FAMILY_ACTIONS
    if (!autoCrossFamily && model == null) return null
    if (modelCode != -1 && model == null) return null
    if (action in setOf(
            SessionAction.KEYCARD_MANAGE,
            SessionAction.KEYCARD_SETUP, SessionAction.KEYCARD_SIGN,
            SessionAction.KEYCARD_RESET,
        ) && model != CardModel.KEYCARD4
    ) return null
    val network = AppNetwork.entries.getOrNull(extras.getInt(HANDOFF_NETWORK, -1)) ?: return null
    val strictUtxo = extras.getBoolean(HANDOFF_STRICT_UTXO, false)
    val passwordProtected = extras.getBoolean(HANDOFF_PASSWORD_PROTECTED, false)
    val targeted = extras.getBoolean(HANDOFF_TARGETED, false)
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
    if (action == SessionAction.ADD_CARD) {
        try {
            enrollmentPolicy = readEnrollmentPolicy(parent)
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    var selectedProfile: WalletEnrollmentResult? = null
    if (action.opensSavedWallet) {
        try {
            selectedProfile = readSelectedProfile(parent).also {
                check(it.validate(network) && !it.initializedCard)
            }
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    }
    val selectedCardTarget = if (targeted) {
        if (action !in setOf(
                SessionAction.CARD_PIN_MANAGE,
                SessionAction.CARD_RESET,
                SessionAction.KEYCARD_RESET,
            )
        ) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
        try {
            checkNotNull(readSelectedCardTarget(parent)).also {
                check(it.model == model)
            }
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    } else null
    val recovery = if (action == SessionAction.CARD_SETUP_RECOVERY) {
        try {
            readCardSetupRecovery(parent).also { check(it.model == model && it.network == network) }
        } catch (_: Exception) {
            runCatching { parent.unlinkToDeath(death, 0) }
            return null
        }
    } else null
    intent.replaceExtras(Bundle())
    return PendingSessionLaunch(
        parentHandoff = parent,
        lifetime = child,
        parentDeath = death,
        pendingAction = action,
        model = model,
        network = network,
        strictUtxo = strictUtxo,
        passwordProtected = passwordProtected,
        enrollmentPolicy = enrollmentPolicy,
        selectedProfile = selectedProfile,
        selectedCardTarget = selectedCardTarget,
        cardSetupRecovery = recovery,
    )
}
