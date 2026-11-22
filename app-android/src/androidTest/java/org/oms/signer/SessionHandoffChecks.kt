package org.oms.signer

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel

/** Binder contract is checked here; real process death is checked from the host script. */
internal fun checkSessionHandoffBinder(): String {
    val handler = Handler(Looper.getMainLooper())
    val gateway = SessionHandoff(handler, onClosing = {}, onDeath = {})
    val child = SessionLifetime(handler) {}
    check(registerSession(gateway, child))
    check(!registerSession(gateway, SessionLifetime(handler) {}))
    check(!gateway.revokeIfUnregistered())

    fun complete(model: Int, initializationFinished: Boolean = false): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInt(1)
            data.writeInt(model)
            data.writeInt(0)
            data.writeInt(if (initializationFinished) 1 else 0)
            data.writeInt(0)
            gateway.transact(IBinder.FIRST_CALL_TRANSACTION + 1, data, reply, 0)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    check(!complete(99))
    check(complete(-1))
    check(!complete(-1))
    gateway.revoke()
    check(!registerSession(gateway, SessionLifetime(handler) {}))

    val enrollment = SessionHandoff(handler, enrollmentAction = SessionAction.ADD_CARD, policy = "one use",
        onDeath = {})
    check(registerSession(enrollment, SessionLifetime(handler) {}))
    check(readEnrollmentPolicy(enrollment) == "one use")
    check(runCatching { readEnrollmentPolicy(enrollment) }.isFailure)
    enrollment.revoke()

    val profile = org.oms.signer.session.WalletEnrollmentResult(
        org.oms.signer.bindings.PublicWalletAccount(
            org.oms.signer.bindings.AppNetwork.SIGNET, org.oms.signer.bindings.AccountType.P2WPKH,
            "m/84h/1h/0h", "64D6B690",
            "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        org.oms.signer.session.WalletSignerBinding.SeedOnDemand,
    )
    val selected = SessionHandoff(handler, enrollmentAction = SessionAction.PROFILE_SEED, profile = profile, onDeath = {})
    check(registerSession(selected, SessionLifetime(handler) {}))
    check(readSelectedProfile(selected) == profile)
    check(runCatching { readSelectedProfile(selected) }.isFailure)
    check(readInitialPsbt(selected) == null)
    check(runCatching { readInitialPsbt(selected) }.isFailure)
    selected.revoke()

    val multiChunkPsbt = ByteArray(150 * 1024) { idx -> (idx % 251).toByte() }
    val withPsbt = SessionHandoff(handler, enrollmentAction = SessionAction.PROFILE_CARD, profile = profile, initialPsbt = multiChunkPsbt, onDeath = {})
    check(registerSession(withPsbt, SessionLifetime(handler) {}))
    check(readSelectedProfile(withPsbt) == profile)
    check(readInitialPsbt(withPsbt)?.contentEquals(multiChunkPsbt) == true)
    check(runCatching { readInitialPsbt(withPsbt) }.isFailure)
    withPsbt.revoke()

    val backupText = "PIGEON-SC1:v1:example"
    val backupGateway = SessionHandoff(handler, enrollmentAction = SessionAction.CARD_BACKUP_RECOVERY, cardBackupText = backupText, onDeath = {})
    check(registerSession(backupGateway, SessionLifetime(handler) {}))
    check(readCardBackupText(backupGateway) == backupText)
    check(runCatching { readCardBackupText(backupGateway) }.isFailure)
    backupGateway.revoke()

    val cardInitEnrollment = org.oms.signer.session.WalletEnrollmentResult(
        org.oms.signer.bindings.PublicWalletAccount(
            org.oms.signer.bindings.AppNetwork.SIGNET, org.oms.signer.bindings.AccountType.P2WPKH,
            "m/84h/1h/0h", "64D6B690",
            "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        org.oms.signer.session.WalletSignerBinding.BoundCard("02" + "11".repeat(32), org.oms.signer.bindings.CardModel.SATOCHIP_V0_16),
        initializedCard = true,
    )
    val initEnroll = SessionHandoff(handler, enrollmentAction = SessionAction.ADD_CARD_INIT, onDeath = { })
    check(registerSession(initEnroll, SessionLifetime(handler) {}))
    reportSessionResult(
        initEnroll,
        cleaned = true,
        model = org.oms.signer.bindings.CardModel.SATOCHIP_V0_16,
        interrupted = false,
        initializationFinished = true,
        enrollment = cardInitEnrollment,
    )
    val storedInit = SessionHandoff::class.java.getDeclaredField("result").apply { isAccessible = true }
        .get(initEnroll) as? SessionResult
    check(storedInit?.enrollment == cardInitEnrollment && storedInit.cardModel == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    initEnroll.revoke()

    val abandoned = SessionHandoff(handler, onClosing = {}, onDeath = {})
    check(abandoned.revokeIfUnregistered())
    check(!abandoned.revokeIfUnregistered())
    check(!registerSession(abandoned, SessionLifetime(handler) {}))
    return "PASS: one-use session registration, invalid result rejection and revoked launch"
}
