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

    val abandoned = SessionHandoff(handler, onClosing = {}, onDeath = {})
    check(abandoned.revokeIfUnregistered())
    check(!abandoned.revokeIfUnregistered())
    check(!registerSession(abandoned, SessionLifetime(handler) {}))
    return "PASS: one-use session registration, invalid result rejection and revoked launch"
}
