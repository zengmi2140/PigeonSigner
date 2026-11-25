package org.oms.signer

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
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.session.MAX_ENROLLMENT_POLICY
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.CardEntryAction
import org.oms.signer.session.CardIdentityStorage
import org.oms.signer.session.MAX_CARD_REGISTRY_BYTES

/** The session action contains no secrets; selected public profiles travel only through the binder. */
internal enum class SessionAction { IMPORT, IMPORT_WORDS, IMPORT_SCAN, CARD_SIGN, CARD_ACCOUNT, CARD_INIT, CARD_RESET, CARD_PIN_MANAGE, KEYCARD_REGISTRY, KEYCARD_MANAGE, KEYCARD_OTHER, KEYCARD_SETUP, KEYCARD_SIGN, KEYCARD_RESET, ADD_CARD, ADD_CARD_INIT, TEMP_CARD, PROFILE_CARD }

/** Cross-family entry actions; [HANDOFF_MODEL] may be -1 when auto-detection settles the model. */
internal fun CardEntryAction.sessionAction(): SessionAction = when (this) {
    CardEntryAction.SIGN -> SessionAction.CARD_SIGN
    CardEntryAction.INIT -> SessionAction.CARD_INIT
    CardEntryAction.RESET -> SessionAction.CARD_RESET
}

internal data class SessionResult(val cleaned: Boolean, val cardModel: CardModel?, val interrupted: Boolean,
    val initializationFinished: Boolean, val enrollment: WalletEnrollmentResult? = null)

internal const val HANDOFF_BINDER = "handoff"
internal const val HANDOFF_ACTION = "action"
internal const val HANDOFF_MODEL = "model"
internal const val HANDOFF_NETWORK = "network"
internal const val HANDOFF_STRICT_UTXO = "strict_utxo"
internal const val HANDOFF_PASSWORD_PROTECTED = "password_protected"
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

/** The object is an unforgeable, one-use capability for one Activity instance. */
internal class SessionHandoff(
    private val handler: Handler,
    private val enrollmentAction: SessionAction? = null,
    private val policy: String? = null,
    private val profile: WalletEnrollmentResult? = null,
    private val onClosing: () -> Unit = {},
    private val cardStorage: CardIdentityStorage? = null,
    private val canUseCardStorage: () -> Boolean = { false },
    private val resetCardStorage: () -> Unit = {},
    private val lockCardStorage: () -> Unit = {},
    private val unlockCardStorage: () -> Unit = {},
    private val onDeath: (SessionResult?) -> Unit,
) : Binder() {
    private val lock = Any()
    private var registered = false
    private var revoked = false
    private var dead = false
    private var remote: IBinder? = null
    private var result: SessionResult? = null
    private var policyDelivered = false
    private var profileDelivered = false
    private var childPid = 0
    private var cardAccessLocked = false
    private var closing = false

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
            onDeath(value)
        }, 500)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (Binder.getCallingUid() != Process.myUid()) return false
        return when (code) {
            REGISTER -> {
                val child = data.readStrongBinder() ?: return false
                synchronized(lock) {
                    if (registered || revoked || dead) return false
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
                        SessionAction.ADD_CARD, SessionAction.ADD_CARD_INIT -> decoded.binding is WalletSignerBinding.BoundCard
                        SessionAction.CARD_INIT, SessionAction.KEYCARD_SETUP, SessionAction.KEYCARD_MANAGE, SessionAction.CARD_PIN_MANAGE ->
                            policy == null && initializationFinished && decoded.binding is WalletSignerBinding.BoundCard
                        SessionAction.TEMP_CARD, SessionAction.CARD_SIGN ->
                            policy == null && !initializationFinished && decoded.binding is WalletSignerBinding.BoundCard
                        else -> false
                    }
                    if (!clean || interrupted || !validBinding || decoded.initializedCard != initializationFinished ||
                        (policy != null && decoded.account.multisigDescriptor != policy)) return false
                    decoded
                } else null
                if (data.dataAvail() != 0) return false
                val card = when (model) {
                    0 -> CardModel.SATOCHIP_V0_12
                    1 -> CardModel.SATOCHIP_V0_16
                    2 -> CardModel.KEYCARD4
                    else -> null
                }
                synchronized(lock) {
                    if (!registered || revoked || result != null || model !in -1..2) return false
                    result = SessionResult(clean, if (clean && !interrupted) card else null, interrupted,
                        clean && !interrupted && initializationFinished, enrollment)
                }
                reply?.writeNoException()
                true
            }
            ENROLLMENT_POLICY -> synchronized(lock) {
                if (!registered || revoked || dead || policyDelivered || reply == null) return false
                policyDelivered = true
                reply.writeNoException()
                reply.writeString(policy)
                true
            }
            SELECTED_PROFILE -> synchronized(lock) {
                if (!registered || revoked || dead || profileDelivered || reply == null || profile == null) return false
                profileDelivered = true
                reply.writeNoException()
                reply.writeEnrollment(profile)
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
                if (!registered || revoked || dead || closing || result != null ||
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
                                CARD_REGISTRY_WRITE -> { storage.write(checkNotNull(payload)); null }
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

    fun hasUnlockedCardAccess(): Boolean = synchronized(lock) {
        registered && !revoked && !dead && !closing && !cardAccessLocked
    }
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

internal fun reportSessionResult(parent: IBinder, cleaned: Boolean, model: CardModel?, interrupted: Boolean,
    initializationFinished: Boolean, enrollment: WalletEnrollmentResult? = null) {
    val data = Parcel.obtain()
    try {
        data.writeInt(if (cleaned) 1 else 0)
        data.writeInt(model?.let(::cardModelCode) ?: -1)
        data.writeInt(if (interrupted) 1 else 0)
        data.writeInt(if (initializationFinished) 1 else 0)
        data.writeInt(if (enrollment != null) 1 else 0)
        if (enrollment != null) data.writeEnrollment(enrollment)
        parent.transact(COMPLETE, data, null, IBinder.FLAG_ONEWAY)
    } catch (_: Exception) {
        // The entry process has already gone away.
    } finally { data.recycle() }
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
    val binding = result.binding as WalletSignerBinding.BoundCard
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
    val binding = WalletSignerBinding.BoundCard(key, checkNotNull(cardModelFromCode(model)))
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
