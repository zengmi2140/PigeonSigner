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

/** The session action contains no secrets; selected public profiles travel only through the binder. */
internal enum class SessionAction { IMPORT, CARD_SIGN, CARD_ACCOUNT, CARD_INIT, CARD_RESET, CARD_PIN_MANAGE, KEYCARD_REGISTRY, KEYCARD_MANAGE, KEYCARD_OTHER, KEYCARD_SETUP, KEYCARD_SIGN, KEYCARD_RESET, ADD_SEED, ADD_CARD, ADD_CARD_INIT, TEMP_CARD, PROFILE_SEED, PROFILE_CARD, CARD_BACKUP_RECOVERY }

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
private const val REGISTER = IBinder.FIRST_CALL_TRANSACTION
private const val COMPLETE = IBinder.FIRST_CALL_TRANSACTION + 1
private const val ABORT = IBinder.FIRST_CALL_TRANSACTION + 2
private const val CLOSING = IBinder.FIRST_CALL_TRANSACTION + 3
private const val ENROLLMENT_POLICY = IBinder.FIRST_CALL_TRANSACTION + 4
private const val SELECTED_PROFILE = IBinder.FIRST_CALL_TRANSACTION + 5
private const val INITIAL_PSBT_META = IBinder.FIRST_CALL_TRANSACTION + 6
private const val INITIAL_PSBT_CHUNK = IBinder.FIRST_CALL_TRANSACTION + 7
private const val CARD_BACKUP_TEXT = IBinder.FIRST_CALL_TRANSACTION + 8
private const val MAX_RESULT_PARCEL = 8192
private const val INITIAL_PSBT_CHUNK_BYTES = 64 * 1024
private const val MAX_INITIAL_PSBT_BYTES = 4 * 1024 * 1024
private const val MAX_CARD_BACKUP_BYTES = 512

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
        keyguard.isDeviceSecure &&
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
    private val initialPsbt: ByteArray? = null,
    private val cardBackupText: String? = null,
    private val onClosing: () -> Unit = {},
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
    private var initialPsbtMetaDelivered = false
    private var nextPsbtChunkOffset = 0
    private var cardBackupDelivered = false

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
                        SessionAction.ADD_SEED -> decoded.binding == WalletSignerBinding.SeedOnDemand
                        SessionAction.ADD_CARD, SessionAction.ADD_CARD_INIT -> decoded.binding is WalletSignerBinding.BoundCard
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
            INITIAL_PSBT_META -> synchronized(lock) {
                if (!registered || revoked || dead || initialPsbtMetaDelivered || reply == null) return false
                val psbt = initialPsbt
                if (psbt != null && psbt.size !in 1..MAX_INITIAL_PSBT_BYTES) return false
                initialPsbtMetaDelivered = true
                reply.writeNoException()
                reply.writeInt(psbt?.size ?: -1)
                true
            }
            INITIAL_PSBT_CHUNK -> synchronized(lock) {
                val psbt = initialPsbt
                if (!registered || revoked || dead || psbt == null || reply == null) return false
                val offset = data.readInt()
                if (offset != nextPsbtChunkOffset || offset < 0 || offset >= psbt.size) return false
                val len = minOf(INITIAL_PSBT_CHUNK_BYTES, psbt.size - offset)
                nextPsbtChunkOffset = offset + len
                reply.writeNoException()
                reply.writeByteArray(psbt, offset, len)
                true
            }
            CARD_BACKUP_TEXT -> synchronized(lock) {
                if (!registered || revoked || dead || cardBackupDelivered || reply == null) return false
                val backup = cardBackupText
                if (backup != null && backup.length !in 1..MAX_CARD_BACKUP_BYTES) return false
                cardBackupDelivered = true
                reply.writeNoException()
                reply.writeString(backup)
                true
            }
            CLOSING -> {
                synchronized(lock) { if (!registered || revoked || dead) return false }
                handler.post(onClosing)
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

internal fun readInitialPsbt(parent: IBinder): ByteArray? {
    val metaData = Parcel.obtain()
    val metaReply = Parcel.obtain()
    val totalBytes = try {
        check(parent.transact(INITIAL_PSBT_META, metaData, metaReply, 0))
        metaReply.readException()
        metaReply.readInt().also { check(metaReply.dataAvail() == 0) }
    } finally {
        metaData.recycle()
        metaReply.recycle()
    }
    if (totalBytes == -1) return null
    check(totalBytes in 1..MAX_INITIAL_PSBT_BYTES)
    val assembled = ByteArray(totalBytes)
    var offset = 0
    while (offset < totalBytes) {
        val chunkData = Parcel.obtain()
        val chunkReply = Parcel.obtain()
        try {
            chunkData.writeInt(offset)
            check(parent.transact(INITIAL_PSBT_CHUNK, chunkData, chunkReply, 0))
            chunkReply.readException()
            val chunk = checkNotNull(chunkReply.createByteArray())
            check(chunkReply.dataAvail() == 0)
            check(chunk.isNotEmpty() && offset + chunk.size <= totalBytes)
            chunk.copyInto(assembled, offset)
            offset += chunk.size
        } finally {
            chunkData.recycle()
            chunkReply.recycle()
        }
    }
    return assembled
}

internal fun readCardBackupText(parent: IBinder): String? {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        check(parent.transact(CARD_BACKUP_TEXT, data, reply, 0))
        reply.readException()
        reply.readString()?.also {
            check(it.length in 1..MAX_CARD_BACKUP_BYTES)
            check(reply.dataAvail() == 0)
        }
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
    val binding = result.binding as? WalletSignerBinding.BoundCard
    writeInt(binding?.cardModel?.let(::cardModelCode) ?: -1)
    writeString(binding?.cardIdentityPublicKeyHex)
    writeInt(if (result.initializedCard) 1 else 0)
}

private fun Parcel.readEnrollment(): WalletEnrollmentResult {
    val network = AppNetwork.entries[readInt()]
    val type = AccountType.entries[readInt()]
    val account = PublicWalletAccount(network, type, checkNotNull(readString()), checkNotNull(readString()),
        checkNotNull(readString()), readString())
    val model = readInt()
    val key = readString()
    val binding = if (model == -1 && key == null) WalletSignerBinding.SeedOnDemand
    else WalletSignerBinding.BoundCard(checkNotNull(key), checkNotNull(cardModelFromCode(model)))
    val initialized = readInt()
    check(initialized in 0..1)
    return WalletEnrollmentResult(account, binding, initialized == 1)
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
