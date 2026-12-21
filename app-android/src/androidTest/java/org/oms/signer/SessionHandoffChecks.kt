package org.oms.signer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import org.oms.signer.session.CardIdentityStorage

private fun fails(block: () -> Unit): Boolean =
    try {
        block()
        false
    } catch (_: Throwable) {
        true
    }

/** Binder contract is checked here; real process death is checked from the host script. */
internal fun checkSessionHandoffBinder(context: android.content.Context): String {
    val zh = org.oms.signer.i18n.AppLanguages.localizedContext(context, org.oms.signer.i18n.AppLanguage.SIMPLIFIED_CHINESE)
    val en = org.oms.signer.i18n.AppLanguages.localizedContext(context, org.oms.signer.i18n.AppLanguage.ENGLISH)
    fun notice(result: SessionResult?, validReturn: Boolean): Int? {
        val id = sessionFailureNotice(result, validReturn) ?: return null
        check(en.getString(id) != zh.getString(id))
        return id
    }
    val handler = Handler(Looper.getMainLooper())
    checkCardStorageHandoff(handler)
    for (cleaned in listOf(false, true)) {
        val failed = SessionHandoff(handler, enrollmentAction = SessionAction.ADD_CARD, onDeath = {})
        check(registerSession(failed, SessionLifetime(handler) {}))
        reportSessionResult(failed, cleaned, null, false, false, endReason = org.oms.signer.session.SessionEndReason.INTERNAL_ERROR)
        val result = SessionHandoff::class.java.getDeclaredField("result").apply { isAccessible = true }
            .get(failed) as? SessionResult
        check(result?.endReason == org.oms.signer.session.SessionEndReason.INTERNAL_ERROR && result.cleaned == cleaned)
        check(notice(result, validReturn = true) == R.string.common_operation_failed)
        check(notice(result.copy(resetResultUnknown = true), validReturn = true) == R.string.common_reset_unknown)
        failed.revoke()
    }
    val normal = SessionResult(cleaned = true, cardModel = null, interrupted = false, initializationFinished = false)
    check(notice(normal, validReturn = true) == null)
    check(notice(normal.copy(endReason = org.oms.signer.session.SessionEndReason.INTERRUPTED), validReturn = false) ==
        R.string.common_operation_interrupted)
    check(notice(null, validReturn = false) == R.string.common_interrupted)
    check(SessionAction.RETIRED_ACTION_1.ordinal == 1 && SessionAction.CARD_INIT.ordinal == 2)
    val retiredGateway = SessionHandoff(handler, onDeath = {})
    for (action in intArrayOf(1, 14)) {
        val intent = Intent().putExtras(Bundle().apply {
            putBinder(HANDOFF_BINDER, retiredGateway)
            putInt(HANDOFF_ACTION, action)
            putInt(HANDOFF_MODEL, 1)
            putInt(HANDOFF_NETWORK, org.oms.signer.bindings.AppNetwork.SIGNET.ordinal)
        })
        check(registerSessionHandoff(intent, null, handler) {} == null)
    }
    check(retiredGateway.revokeIfUnregistered())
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
    check(fails { readEnrollmentPolicy(enrollment) })
    enrollment.revoke()

    val profile = org.oms.signer.session.WalletEnrollmentResult(
        org.oms.signer.bindings.PublicWalletAccount(
            org.oms.signer.bindings.AppNetwork.SIGNET, org.oms.signer.bindings.AccountType.P2WPKH,
            "m/84h/1h/0h", "64D6B690",
            "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        org.oms.signer.session.WalletSignerBinding(
            "02" + "1111111111111111111111111111111111111111111111111111111111111111",
            org.oms.signer.bindings.CardModel.SATOCHIP_V0_16,
        ),
    )
    val selected = SessionHandoff(handler, enrollmentAction = SessionAction.PROFILE_CARD, profile = profile, onDeath = {})
    check(registerSession(selected, SessionLifetime(handler) {}))
    check(readSelectedProfile(selected) == profile)
    check(fails { readSelectedProfile(selected) })
    selected.revoke()

    val recovery = org.oms.signer.session.CardSetupRecovery(
        org.oms.signer.session.CardSetupRecoveryStep.CHECK_SEED,
        profile.binding.cardModel,
        profile.account.network,
        ByteArray(33) { 2 },
        org.oms.signer.bindings.CardInitAccount(profile.account.network, 0u, profile.account.derivationPath,
            ByteArray(4), profile.account.accountXpub, ByteArray(33) { 3 }),
    )
    val recoveryGateway = SessionHandoff(handler, enrollmentAction = SessionAction.CARD_SETUP_RECOVERY,
        recovery = recovery, onDeath = {})
    check(registerSession(recoveryGateway, SessionLifetime(handler) {}))
    val restored = readCardSetupRecovery(recoveryGateway)
    check(restored.step == recovery.step && restored.model == recovery.model && restored.network == recovery.network)
    check(restored.identity.contentEquals(recovery.identity))
    check(restored.account?.accountXpub == recovery.account?.accountXpub)
    check(fails { readCardSetupRecovery(recoveryGateway) })
    recoveryGateway.revoke()

    val tempEnroll = org.oms.signer.session.WalletEnrollmentResult(
        profile.account,
        profile.binding,
        initializedCard = false,
    )
    val tempCard = SessionHandoff(handler, enrollmentAction = SessionAction.CARD_SIGN, onDeath = {})
    check(registerSession(tempCard, SessionLifetime(handler) {}))
    reportSessionResult(
        tempCard,
        cleaned = true,
        model = org.oms.signer.bindings.CardModel.SATOCHIP_V0_16,
        interrupted = false,
        initializationFinished = false,
        enrollment = tempEnroll,
    )
    val storedTemp = SessionHandoff::class.java.getDeclaredField("result").apply { isAccessible = true }
        .get(tempCard) as? SessionResult
    check(storedTemp?.enrollment == tempEnroll && storedTemp.cardModel == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16)
    tempCard.revoke()

    val cardInitEnrollment = org.oms.signer.session.WalletEnrollmentResult(
        org.oms.signer.bindings.PublicWalletAccount(
            org.oms.signer.bindings.AppNetwork.SIGNET, org.oms.signer.bindings.AccountType.P2WPKH,
            "m/84h/1h/0h", "64D6B690",
            "tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S", null),
        org.oms.signer.session.WalletSignerBinding("02" + "1111111111111111111111111111111111111111111111111111111111111111", org.oms.signer.bindings.CardModel.SATOCHIP_V0_16),
        initializedCard = true,
    )
    check(SessionAction.ADD_CARD.ordinal == 13 && SessionAction.RETIRED_ACTION_14.ordinal == 14 &&
        SessionAction.PROFILE_CARD.ordinal == 15 && SessionAction.PROFILE_CARD_LIMITED.ordinal == 16)
    val initEnroll = SessionHandoff(handler, enrollmentAction = SessionAction.ADD_CARD, onDeath = { })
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
    check(storedInit == null) { "initialization must not return a wallet enrollment" }
    initEnroll.revoke()

    val abandoned = SessionHandoff(handler, onClosing = {}, onDeath = {})
    check(abandoned.revokeIfUnregistered())
    check(!abandoned.revokeIfUnregistered())
    check(!registerSession(abandoned, SessionLifetime(handler) {}))
    return "PASS: one-use session registration, invalid result rejection and revoked launch"
}

private fun checkCardStorageHandoff(handler: Handler) {
    var bytes: ByteArray? = null
    var foreground = true
    var authenticated = false
    val publicStore = object : CardIdentityStorage {
        override fun read() = bytes
        override fun write(payload: ByteArray) { bytes = payload }
        override fun reset(payload: ByteArray) { bytes = payload }
    }
    val gateway = SessionHandoff(
        handler, cardStorage = publicStore, canUseCardStorage = { foreground },
        resetCardStorage = { bytes = null },
        lockCardStorage = { authenticated = false },
        unlockCardStorage = { check(authenticated) },
        onDeath = {},
    )
    val client = SessionCardStorage(gateway)
    check(fails { client.read() })
    check(registerSession(gateway, SessionLifetime(handler) {}))
    check(client.read() == null)
    val record = byteArrayOf(3, 0, 0)
    client.write(record)
    check(checkNotNull(client.read()).contentEquals(record))
    foreground = false
    check(fails { client.write(record) })
    client.lock()
    foreground = true
    check(fails { client.read() })
    check(fails { client.reset(record) })
    check(fails { client.unlock() })
    authenticated = true
    client.unlock()
    check(checkNotNull(client.read()).contentEquals(record))
    client.reset(record)
    check(client.read() == null)
    gateway.revoke()
    check(fails { client.read() })
}
