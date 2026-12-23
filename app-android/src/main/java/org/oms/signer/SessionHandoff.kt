package org.oms.signer

import org.oms.signer.i18n.CardText
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.PowerManager
import android.os.RemoteException
import android.provider.Settings
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardInitAccount
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.session.AssociatedWalletsLookup
import org.oms.signer.session.ExpectedCardTarget
import org.oms.signer.session.GuardedCardWriteResult
import org.oms.signer.session.LinkedWalletSummary
import org.oms.signer.session.MAX_ENROLLMENT_POLICY
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityStorage
import org.oms.signer.session.CardSetupRecovery
import org.oms.signer.session.CardSetupRecoveryStep
import org.oms.signer.session.SessionEndReason
import org.oms.signer.session.MAX_CARD_REGISTRY_BYTES
import java.util.UUID

/** The session action contains no secrets; selected public profiles travel only through the binder. */
internal enum class SessionAction {
    CARD_SIGN,
    RETIRED_ACTION_1, // Keep the active Intent ordinals stable.
    CARD_INIT, CARD_RESET, SATOCHIP_INIT, SATOCHIP_RESET,
    CARD_PIN_MANAGE, KEYCARD_REGISTRY, KEYCARD_MANAGE, KEYCARD_OTHER, KEYCARD_SETUP,
    KEYCARD_SIGN, KEYCARD_RESET, ADD_CARD,
    RETIRED_ACTION_14, // Keep the active Intent ordinals stable.
    PROFILE_CARD, PROFILE_CARD_LIMITED,
    CARD_SETUP_RECOVERY,
}

internal val SessionAction.opensSavedWallet: Boolean
    get() = this == SessionAction.PROFILE_CARD || this == SessionAction.PROFILE_CARD_LIMITED

/** Cross-family entry actions; [HANDOFF_MODEL] may be -1 when auto-detection settles the model. */
internal fun CardEntryAction.sessionAction(): SessionAction = when (this) {
    CardEntryAction.SIGN -> SessionAction.CARD_SIGN
    CardEntryAction.INIT -> SessionAction.CARD_INIT
    CardEntryAction.RESET -> SessionAction.CARD_RESET
}

internal data class SessionResult(
    val cleaned: Boolean,
    val cardModel: CardModel?,
    val interrupted: Boolean,
    val initializationFinished: Boolean,
    val enrollment: WalletEnrollmentResult? = null,
    val openProfileId: UUID? = null,
    val resetResultUnknown: Boolean = false,
    val cardSetupRecovery: CardSetupRecovery? = null,
    val endReason: SessionEndReason = SessionEndReason.NORMAL,
)

internal fun SessionResult.afterOfflineLoss() = SessionResult(
    cleaned = cleaned,
    cardModel = null,
    interrupted = true,
    initializationFinished = false,
    resetResultUnknown = resetResultUnknown,
    endReason = if (endReason == SessionEndReason.INTERNAL_ERROR) endReason else SessionEndReason.INTERRUPTED,
)

internal fun sessionFailureNotice(result: SessionResult?, validReturn: Boolean): Int? = when {
    result?.resetResultUnknown == true -> R.string.common_reset_unknown
    result?.endReason == SessionEndReason.INTERNAL_ERROR -> R.string.common_operation_failed
    result?.endReason == SessionEndReason.INTERRUPTED || result?.interrupted == true || (result != null && !validReturn) ->
        R.string.common_operation_interrupted
    result == null || !result.cleaned -> R.string.common_interrupted
    else -> null
}

internal const val HANDOFF_BINDER = "handoff"
internal const val HANDOFF_ACTION = "action"
internal const val HANDOFF_MODEL = "model"
internal const val HANDOFF_NETWORK = "network"
internal const val HANDOFF_STRICT_UTXO = "strict_utxo"
internal const val HANDOFF_PASSWORD_PROTECTED = "password_protected"
internal const val HANDOFF_TARGETED = "targeted"
private const val REGISTER = IBinder.FIRST_CALL_TRANSACTION
private const val COMPLETE = IBinder.FIRST_CALL_TRANSACTION + 1
private const val ABORT = IBinder.FIRST_CALL_TRANSACTION + 2
private const val CLOSING = IBinder.FIRST_CALL_TRANSACTION + 3
private const val ENROLLMENT_POLICY = IBinder.FIRST_CALL_TRANSACTION + 4
private const val SELECTED_PROFILE = IBinder.FIRST_CALL_TRANSACTION + 5
private const val CARD_REGISTRY_READ = IBinder.FIRST_CALL_TRANSACTION + 6
private const val CARD_REGISTRY_WRITE = IBinder.FIRST_CALL_TRANSACTION + 7
private const val CARD_REGISTRY_RESET = IBinder.FIRST_CALL_TRANSACTION + 8
private const val CARD_REGISTRY_LOCK = IBinder.FIRST_CALL_TRANSACTION + 9
private const val CARD_REGISTRY_UNLOCK = IBinder.FIRST_CALL_TRANSACTION + 10
private const val SELECTED_CARD_TARGET = IBinder.FIRST_CALL_TRANSACTION + 11
private const val CARD_ASSOCIATED_WALLETS = IBinder.FIRST_CALL_TRANSACTION + 12
private const val CARD_SETUP_RECOVERY = IBinder.FIRST_CALL_TRANSACTION + 13
private const val MAX_RESULT_PARCEL = 8192

internal fun Context.sessionProcessRunning(): Boolean {
    val manager = getSystemService(ActivityManager::class.java)
    return manager.runningAppProcesses?.any {
        it.uid == Process.myUid() && it.processName == "$packageName:session"
    } ?: true
}

internal fun Context.safeInitializationReturn(): Boolean {
    fun radioOff(setting: String, feature: String): Boolean =
        !packageManager.hasSystemFeature(feature) ||
            Settings.Global.getInt(contentResolver, setting, 1) !in 1..2
    val keyguard = getSystemService(KeyguardManager::class.java)
    return !keyguard.isKeyguardLocked &&
        getSystemService(PowerManager::class.java).isInteractive &&
        Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
        radioOff(Settings.Global.WIFI_ON, PackageManager.FEATURE_WIFI) &&
        radioOff(Settings.Global.BLUETOOTH_ON, PackageManager.FEATURE_BLUETOOTH)
}

private val OPEN_PROFILE_ALLOWED_ACTIONS = setOf(
    SessionAction.KEYCARD_REGISTRY,
    SessionAction.KEYCARD_OTHER,
    SessionAction.PROFILE_CARD,
    SessionAction.PROFILE_CARD_LIMITED,
    SessionAction.CARD_SIGN,
    SessionAction.KEYCARD_SIGN,
    SessionAction.CARD_INIT,
    SessionAction.SATOCHIP_INIT,
    SessionAction.KEYCARD_SETUP,
    SessionAction.KEYCARD_MANAGE,
    SessionAction.ADD_CARD,
)

/** The object is an unforgeable, one-use capability for one Activity instance. */
internal class SessionHandoff(
    private val handler: Handler,
    private val enrollmentAction: SessionAction? = null,
    private val policy: String? = null,
    private val profile: WalletEnrollmentResult? = null,
    private val cardTarget: ExpectedCardTarget? = null,
    private val recovery: CardSetupRecovery? = null,
    private val onClosing: () -> Unit = {},
    private val cardStorage: CardIdentityStorage? = null,
    private val canUseCardStorage: () -> Boolean = { false },
    private val resetCardStorage: () -> Unit = {},
    private val lockCardStorage: () -> Unit = {},
    private val unlockCardStorage: () -> Unit = {},
    private val queryAssociatedWallets: ((WalletSignerBinding) -> AssociatedWalletsLookup)? = null,
    private val decodeCardRecords: ((ByteArray) -> List<CardIdentityRecord>)? = null,
    private val guardedCardWrite: ((List<WalletSignerBinding>, () -> Unit) -> GuardedCardWriteResult)? = null,
    private val onDeath: (SessionResult?) -> Unit,
) : Binder() {
    private val lock = Any()
    @Volatile private var offlineLost = false
    @Volatile private var registered = false
    @Volatile private var revoked = false
    @Volatile private var dead = false
    private var remote: IBinder? = null
    private var result: SessionResult? = null
    private var policyDelivered = false
    private var profileDelivered = false
    private var cardTargetDelivered = false
    private var recoveryDelivered = false
    private var childPid = 0
    @Volatile private var cardAccessLocked = false
    @Volatile private var closing = false

    private val death = IBinder.DeathRecipient {
        synchronized(lock) {
            if (revoked) return@DeathRecipient
            dead = true
            remote = null
        }
        // A frozen entry process may receive the one-way result after the death notification.
        handler.postDelayed({
            val value = synchronized(lock) {
                if (revoked) return@postDelayed
                revoked = true
                result
            }
            onDeath(if (offlineLost) value?.afterOfflineLoss() else value)
        }, 500)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (Binder.getCallingUid() != Process.myUid()) return false
        return when (code) {
            REGISTER -> {
                val child = data.readStrongBinder() ?: return false
                synchronized(lock) {
                    if (registered || revoked || dead || offlineLost) return false
                    try { child.linkToDeath(death, 0) } catch (_: RemoteException) { return false }
                    registered = true
                    remote = child
                    childPid = Binder.getCallingPid()
                }
                reply?.writeNoException()
                true
            }
            COMPLETE -> {
                if (data.dataAvail() !in 20..MAX_RESULT_PARCEL) return false
                val clean = data.readInt() == 1
                val model = data.readInt()
                val interrupted = data.readInt() == 1
                val initializationFinished = data.readInt() == 1
                val hasEnrollment = data.readInt()
                if (hasEnrollment !in 0..1) return false
                val enrollment = if (hasEnrollment == 1) {
                    val decoded = runCatching { data.readEnrollment() }.getOrNull() ?: return false
                    val validBinding = when (enrollmentAction) {
                        SessionAction.ADD_CARD -> !initializationFinished
                        SessionAction.CARD_SIGN ->
                            policy == null && !initializationFinished
                        else -> false
                    }
                    if (!clean || interrupted || !validBinding || decoded.initializedCard != initializationFinished ||
                        (policy != null && decoded.account.multisigDescriptor != policy)) return false
                    decoded
                } else null
                val openProfileId = if (data.dataAvail() >= 4) {
                    val hasOpen = data.readInt()
                    if (hasOpen !in 0..1) return false
                    if (hasOpen == 1) {
                        if (enrollmentAction !in OPEN_PROFILE_ALLOWED_ACTIONS || !clean || interrupted) return false
                        runCatching { UUID.fromString(checkNotNull(data.readString())) }.getOrNull() ?: return false
                    } else null
                } else null
                val resetResultUnknown = if (data.dataAvail() >= 4) {
                    val hasUnknown = data.readInt()
                    if (hasUnknown !in 0..1) return false
                    hasUnknown == 1 && enrollmentAction in setOf(
                        SessionAction.CARD_RESET,
                        SessionAction.SATOCHIP_RESET,
                        SessionAction.KEYCARD_RESET,
                        SessionAction.CARD_PIN_MANAGE,
                    )
                } else false
                val resume = if (data.dataAvail() >= 4) {
                    when (data.readInt()) {
                        0 -> null
                        1 -> {
                            if (!clean || !interrupted) return false
                            runCatching { data.readCardSetupRecovery() }.getOrNull() ?: return false
                        }
                        else -> return false
                    }
                } else null
                val endReason = if (data.dataAvail() >= 4) {
                    SessionEndReason.entries.getOrNull(data.readInt()) ?: return false
                } else if (interrupted) SessionEndReason.INTERRUPTED else SessionEndReason.NORMAL
                if (data.dataAvail() != 0 ||
                    (endReason != SessionEndReason.NORMAL && (initializationFinished || enrollment != null || openProfileId != null))) return false
                val card = when (model) {
                    0 -> CardModel.SATOCHIP_V0_12
                    1 -> CardModel.SATOCHIP_V0_16
                    2 -> CardModel.KEYCARD4
                    else -> null
                }
                synchronized(lock) {
                    if (!registered || revoked || result != null || model !in -1..2) return false
                    result = SessionResult(
                        cleaned = clean,
                        cardModel = if (clean && !interrupted) card else null,
                        interrupted = interrupted,
                        initializationFinished = clean && !interrupted && initializationFinished,
                        enrollment = enrollment,
                        openProfileId = openProfileId,
                        resetResultUnknown = resetResultUnknown,
                        cardSetupRecovery = resume,
                        endReason = endReason,
                    )
                }
                reply?.writeNoException()
                true
            }
            ENROLLMENT_POLICY -> synchronized(lock) {
                if (!registered || revoked || offlineLost || dead || policyDelivered || reply == null) return false
                policyDelivered = true
                reply.writeNoException()
                reply.writeString(policy)
                true
            }
            SELECTED_PROFILE -> synchronized(lock) {
                if (!registered || revoked || offlineLost || dead || profileDelivered || reply == null || profile == null) return false
                profileDelivered = true
                reply.writeNoException()
                reply.writeEnrollment(profile)
                true
            }
            SELECTED_CARD_TARGET -> synchronized(lock) {
                if (!registered || revoked || offlineLost || dead || cardTargetDelivered || reply == null || cardTarget == null) return false
                cardTargetDelivered = true
                reply.writeNoException()
                reply.writeCardTarget(cardTarget)
                true
            }
            CARD_SETUP_RECOVERY -> synchronized(lock) {
                if (!registered || revoked || offlineLost || dead || recoveryDelivered || reply == null || recovery == null ||
                    childPid != Binder.getCallingPid() || enrollmentAction != SessionAction.CARD_SETUP_RECOVERY) return false
                recoveryDelivered = true
                reply.writeNoException()
                reply.writeCardSetupRecovery(recovery)
                true
            }
            CARD_ASSOCIATED_WALLETS -> synchronized(lock) {
                val query = queryAssociatedWallets
                if (!registered || revoked || offlineLost || dead || closing || result != null ||
                    childPid != Binder.getCallingPid() || reply == null) return false
                val model = cardModelFromCode(data.readInt()) ?: return false
                val keyHex = data.readString()?.takeIf { it.length == 66 } ?: return false
                if (data.dataAvail() != 0) return false
                val lookup = if (!canUseCardStorage() || cardAccessLocked || query == null) {
                    AssociatedWalletsLookup.Unavailable(CardText.get(R.string.common_unlock_linked))
                } else {
                    runCatching { query(WalletSignerBinding(keyHex, model)) }
                        .getOrElse { AssociatedWalletsLookup.Unavailable(CardText.get(R.string.common_check_linked)) }
                }
                reply.writeAssociatedWallets(lookup)
                true
            }
            CLOSING -> {
                synchronized(lock) {
                    if (!registered || revoked || dead) return false
                    closing = true
                }
                handler.post(onClosing)
                true
            }
            in CARD_REGISTRY_READ..CARD_REGISTRY_UNLOCK -> synchronized(lock) {
                val storage = cardStorage ?: return false
                if (!registered || revoked || offlineLost || dead || closing || result != null ||
                    childPid != Binder.getCallingPid() || reply == null) return false
                val payload = if (code == CARD_REGISTRY_WRITE) {
                    if (data.dataAvail() !in 4..(MAX_CARD_REGISTRY_BYTES + 7)) return false
                    data.createByteArray()?.takeIf { it.size in 3..MAX_CARD_REGISTRY_BYTES } ?: return false
                } else null
                if (data.dataAvail() != 0) return false
                val operation = runCatching {
                    if (code != CARD_REGISTRY_LOCK) check(canUseCardStorage())
                    when (code) {
                        CARD_REGISTRY_LOCK -> {
                            cardAccessLocked = true
                            lockCardStorage()
                            null
                        }
                        CARD_REGISTRY_UNLOCK -> {
                            check(cardAccessLocked)
                            unlockCardStorage()
                            check(canUseCardStorage())
                            cardAccessLocked = false
                            null
                        }
                        else -> {
                            check(!cardAccessLocked)
                            when (code) {
                                CARD_REGISTRY_READ -> storage.read()
                                CARD_REGISTRY_WRITE -> {
                                    val nextBytes = checkNotNull(payload)
                                    val decoder = decodeCardRecords
                                    val removed = if (decoder != null) {
                                        val previous = storage.read()?.let(decoder).orEmpty()
                                        val next = decoder(nextBytes)
                                        previous.filter { old ->
                                            next.none { it.model == old.model && it.key.contentEquals(old.key) }
                                        }
                                    } else emptyList()
                                    val removedBindings = removed.map { WalletSignerBinding(it.keyHex, it.model) }
                                    val guard = guardedCardWrite
                                    if (removedBindings.isNotEmpty() && guard != null) {
                                        check(guard(removedBindings) { storage.write(nextBytes) } == GuardedCardWriteResult.Committed) {
                                            "Card still has associated wallets or wallet storage is locked"
                                        }
                                    } else {
                                        val query = queryAssociatedWallets
                                        if (decoder != null && query != null) {
                                            for (binding in removedBindings) {
                                                val lookup = query(binding)
                                                check(lookup is AssociatedWalletsLookup.Ready && lookup.wallets.isEmpty()) {
                                                    "Card still has associated wallets or wallet storage is locked"
                                                }
                                            }
                                        }
                                        storage.write(nextBytes)
                                    }
                                    null
                                }
                                CARD_REGISTRY_RESET -> { resetCardStorage(); null }
                                else -> error("Unsupported card registry operation")
                            }
                        }
                    }
                }
                reply.writeInt(if (operation.isSuccess) 1 else 0)
                if (operation.isSuccess && code == CARD_REGISTRY_READ) reply.writeByteArray(operation.getOrNull())
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    // Keep the death recipient and final cleanup/unknown-result report, unlike revoke().
    fun interruptForConnectivity() {
        val child = synchronized(lock) {
            if (revoked || offlineLost) return
            offlineLost = true
            remote
        }
        if (child != null) transactOneWay(child, ABORT)
    }

    fun revoke() {
        val child = synchronized(lock) {
            if (revoked) return
            revoked = true
            remote.also { remote = null }
        }
        if (child != null) runCatching { child.unlinkToDeath(death, 0) }
        if (child != null) transactOneWay(child, ABORT)
    }

    fun revokeIfUnregistered(): Boolean = synchronized(lock) {
        if (registered || revoked) false else {
            revoked = true
            true
        }
    }

    fun hasUnlockedCardAccess(): Boolean =
        registered && !revoked && !offlineLost && !dead && !closing && !cardAccessLocked
}

internal class SessionCardStorage(private val parent: IBinder) : CardIdentityStorage {
    override fun read(): ByteArray? = call(CARD_REGISTRY_READ) { it.createByteArray() }
    override fun write(payload: ByteArray) = call(CARD_REGISTRY_WRITE, payload) { }
    override fun reset(payload: ByteArray) = call(CARD_REGISTRY_RESET) { }
    fun lock() = call(CARD_REGISTRY_LOCK) { }
    fun unlock() = call(CARD_REGISTRY_UNLOCK) { }

    private fun <T> call(code: Int, payload: ByteArray? = null, read: (Parcel) -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            if (payload != null) data.writeByteArray(payload)
            check(parent.transact(code, data, reply, 0) && reply.readInt() == 1) { "Card registry unavailable" }
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

internal fun cardModelCode(model: CardModel): Int = when (model) {
    CardModel.SATOCHIP_V0_12 -> 0
    CardModel.SATOCHIP_V0_16 -> 1
    CardModel.KEYCARD4 -> 2
}

internal fun cardModelFromCode(code: Int): CardModel? = when (code) {
    0 -> CardModel.SATOCHIP_V0_12
    1 -> CardModel.SATOCHIP_V0_16
    2 -> CardModel.KEYCARD4
    else -> null
}

internal fun registerSession(parent: IBinder, child: IBinder): Boolean {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        data.writeStrongBinder(child)
        parent.transact(REGISTER, data, reply, 0) && run { reply.readException(); true }
    } catch (_: Exception) { false }
    finally { data.recycle(); reply.recycle() }
}

internal fun reportSessionResult(
    parent: IBinder,
    cleaned: Boolean,
    model: CardModel?,
    interrupted: Boolean,
    initializationFinished: Boolean,
    enrollment: WalletEnrollmentResult? = null,
    openProfileId: UUID? = null,
    resetResultUnknown: Boolean = false,
    cardSetupRecovery: CardSetupRecovery? = null,
    endReason: SessionEndReason = if (interrupted) SessionEndReason.INTERRUPTED else SessionEndReason.NORMAL,
) {
    val data = Parcel.obtain()
    try {
        data.writeInt(if (cleaned) 1 else 0)
        data.writeInt(model?.let(::cardModelCode) ?: -1)
        data.writeInt(if (interrupted) 1 else 0)
        data.writeInt(if (initializationFinished) 1 else 0)
        data.writeInt(if (enrollment != null) 1 else 0)
        if (enrollment != null) data.writeEnrollment(enrollment)
        data.writeInt(if (openProfileId != null) 1 else 0)
        if (openProfileId != null) data.writeString(openProfileId.toString())
        data.writeInt(if (resetResultUnknown) 1 else 0)
        data.writeInt(if (cardSetupRecovery != null) 1 else 0)
        if (cardSetupRecovery != null) data.writeCardSetupRecovery(cardSetupRecovery)
        data.writeInt(endReason.ordinal)
        parent.transact(COMPLETE, data, null, IBinder.FLAG_ONEWAY)
    } catch (_: Exception) {
        // The entry process has already gone away.
    } finally { data.recycle() }
}

internal fun readCardSetupRecovery(parent: IBinder): CardSetupRecovery {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        check(parent.transact(CARD_SETUP_RECOVERY, data, reply, 0))
        reply.readException()
        reply.readCardSetupRecovery().also { check(reply.dataAvail() == 0) }
    } finally {
        data.recycle()
        reply.recycle()
    }
}

private fun Parcel.writeCardSetupRecovery(value: CardSetupRecovery) {
    writeInt(value.step.ordinal)
    writeInt(cardModelCode(value.model))
    writeInt(value.network.ordinal)
    writeByteArray(value.identity)
    value.account?.let {
        writeInt(it.account.toInt())
        writeString(it.path)
        writeByteArray(it.masterFingerprint)
        writeString(it.accountXpub)
        writeByteArray(it.child00PublicKey)
    }
}

private fun Parcel.readCardSetupRecovery(): CardSetupRecovery {
    val step = CardSetupRecoveryStep.entries[readInt()]
    val model = checkNotNull(cardModelFromCode(readInt()))
    val network = AppNetwork.entries[readInt()]
    val identity = createByteArray()?.also { check(it.size == 33) }
    val account = if (step == CardSetupRecoveryStep.CHECK_SEED) {
        check(identity != null)
        val index = readInt().also { check(it == 0) }
        val path = checkNotNull(readString()).also { check(it.length in 1..32) }
        val fingerprint = checkNotNull(createByteArray()).also { check(it.size == 4) }
        val xpub = checkNotNull(readString()).also { check(it.length in 100..120) }
        val child = checkNotNull(createByteArray()).also { check(it.size == 33) }
        CardInitAccount(network, index.toUInt(), path, fingerprint, xpub, child)
    } else null
    check(step != CardSetupRecoveryStep.KEYCARD_IDENTITY || model == CardModel.KEYCARD4 && identity == null)
    check(step != CardSetupRecoveryStep.RESTART_SEED || model != CardModel.KEYCARD4 || identity != null)
    return CardSetupRecovery(step, model, network, identity, account)
}

internal fun readSelectedCardTarget(parent: IBinder): ExpectedCardTarget? {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        check(parent.transact(SELECTED_CARD_TARGET, data, reply, 0)) { "Selected card target transaction failed" }
        reply.readException()
        reply.readCardTarget()
    } finally {
        data.recycle()
        reply.recycle()
    }
}

internal fun queryAssociatedWalletsFromParent(parent: IBinder, binding: WalletSignerBinding): AssociatedWalletsLookup {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        data.writeInt(cardModelCode(binding.cardModel))
        data.writeString(binding.cardIdentityPublicKeyHex.lowercase())
        if (!parent.transact(CARD_ASSOCIATED_WALLETS, data, reply, 0)) {
            AssociatedWalletsLookup.Unavailable(CardText.get(R.string.common_check_linked))
        } else {
            reply.readAssociatedWallets()
        }
    } catch (_: Exception) {
        AssociatedWalletsLookup.Unavailable(CardText.get(R.string.common_check_linked))
    } finally {
        data.recycle()
        reply.recycle()
    }
}

private fun Parcel.writeCardTarget(target: ExpectedCardTarget) {
    writeInt(cardModelCode(target.model))
    writeByteArray(target.key)
    writeString(target.displayName)
}

private fun Parcel.readCardTarget(): ExpectedCardTarget {
    val model = checkNotNull(cardModelFromCode(readInt()))
    val key = checkNotNull(createByteArray()).also { check(it.size == 33) }
    val label = checkNotNull(readString())
    return ExpectedCardTarget(model, key, label)
}

private fun Parcel.writeAssociatedWallets(lookup: AssociatedWalletsLookup) {
    when (lookup) {
        is AssociatedWalletsLookup.Ready -> {
            writeInt(1)
            writeInt(lookup.wallets.size)
            for (wallet in lookup.wallets) {
                writeString(wallet.profileId.toString())
                writeString(wallet.name)
                writeInt(wallet.network.ordinal)
                writeInt(wallet.accountType.ordinal)
                writeString(wallet.derivationPath)
                writeInt(if (wallet.pendingMultisig) 1 else 0)
            }
        }
        is AssociatedWalletsLookup.Unavailable -> {
            writeInt(0)
            writeString(lookup.reason)
        }
    }
}

private fun Parcel.readAssociatedWallets(): AssociatedWalletsLookup {
    return if (readInt() == 1) {
        val count = readInt()
        check(count in 0..256)
        val items = List(count) {
            LinkedWalletSummary(
                profileId = UUID.fromString(checkNotNull(readString())),
                name = checkNotNull(readString()),
                network = AppNetwork.entries[readInt()],
                accountType = AccountType.entries[readInt()],
                derivationPath = checkNotNull(readString()),
                pendingMultisig = readInt() == 1,
            )
        }
        AssociatedWalletsLookup.Ready(items)
    } else {
        AssociatedWalletsLookup.Unavailable(readString() ?: CardText.get(R.string.common_unlock_linked))
    }
}

internal fun readEnrollmentPolicy(parent: IBinder): String? {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        check(parent.transact(ENROLLMENT_POLICY, data, reply, 0))
        reply.readException()
        reply.readString()?.also { check(it.length in 1..MAX_ENROLLMENT_POLICY) }
    } finally {
        data.recycle()
        reply.recycle()
    }
}

internal fun readSelectedProfile(parent: IBinder): WalletEnrollmentResult {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        check(parent.transact(SELECTED_PROFILE, data, reply, 0))
        reply.readException()
        check(reply.dataAvail() in 20..MAX_RESULT_PARCEL)
        reply.readEnrollment().also { check(reply.dataAvail() == 0) }
    } finally {
        data.recycle()
        reply.recycle()
    }
}

private fun Parcel.writeEnrollment(result: WalletEnrollmentResult) {
    val account = result.account
    writeInt(account.network.ordinal)
    writeInt(account.accountType.ordinal)
    writeString(account.derivationPath)
    writeString(account.masterFingerprint)
    writeString(account.accountXpub)
    writeString(account.multisigDescriptor)
    val binding = result.binding
    writeInt(cardModelCode(binding.cardModel))
    writeString(binding.cardIdentityPublicKeyHex)
    writeInt(if (result.initializedCard) 1 else 0)
    writeString(result.walletName)
}

private fun Parcel.readEnrollment(): WalletEnrollmentResult {
    val network = AppNetwork.entries[readInt()]
    val type = AccountType.entries[readInt()]
    val account = PublicWalletAccount(network, type, checkNotNull(readString()), checkNotNull(readString()),
        checkNotNull(readString()), readString())
    val model = readInt()
    val key = checkNotNull(readString())
    val binding = WalletSignerBinding(key, checkNotNull(cardModelFromCode(model)))
    val initialized = readInt()
    check(initialized in 0..1)
    val walletName = readString()
    return WalletEnrollmentResult(account, binding, initialized == 1, walletName = walletName)
}

internal fun reportSessionClosing(parent: IBinder) = transactOneWay(parent, CLOSING)

private fun transactOneWay(target: IBinder, code: Int) {
    val data = Parcel.obtain()
    try { target.transact(code, data, null, IBinder.FLAG_ONEWAY) }
    catch (_: RemoteException) { }
    finally { data.recycle() }
}

internal class SessionLifetime(private val handler: Handler, private val abort: () -> Unit) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != ABORT || Binder.getCallingUid() != Process.myUid()) return super.onTransact(code, data, reply, flags)
        handler.post(abort)
        return true
    }
}
