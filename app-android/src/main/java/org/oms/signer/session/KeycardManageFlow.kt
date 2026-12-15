package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardResetException
import org.oms.signer.bindings.KeycardCardState
import org.oms.signer.bindings.KeycardResetReadback
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.identifyKeycard
import org.oms.signer.bindings.verifyKeycardReset

internal interface KeycardManagePort : AutoCloseable {
    fun identify(channel: CardChannel): KeycardCardState
    fun verifyReset(channel: CardChannel, identity: ByteArray): KeycardResetReadback
}

internal class FfiKeycardManagePort : KeycardManagePort {
    override fun identify(channel: CardChannel) =
        CardChannelAdapter(channel).use { identifyKeycard(it) }

    override fun verifyReset(channel: CardChannel, identity: ByteArray) =
        CardChannelAdapter(channel).use { verifyKeycardReset(it, identity) }

    override fun close() = Unit
}

internal interface KeycardManageHost {
    fun checkOwner()
    fun available(): Boolean
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
    fun publish(view: KeycardManageView)
    fun clearPendingReset(key: ByteArray)
}

enum class KeycardManageStage { IDENTIFY, STATE, STOPPED }

data class KeycardManageView(
    val stage: KeycardManageStage = KeycardManageStage.IDENTIFY,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val card: KeycardCardState? = null,
    val pendingReset: Boolean = false,
    val verifying: Boolean = false,
    val notice: String? = null,
)

/**
 * Card management: one read-only identification, then the user chooses the next step.
 * Rust owns every card decision; this flow only carries taps and navigation.
 */
class KeycardManageFlow internal constructor(
    private val create: () -> KeycardManagePort,
    private val hasPendingReset: (ByteArray) -> Boolean,
    private val host: KeycardManageHost,
) : SessionSubflow {
    var view = KeycardManageView()
        private set
    private var port: KeycardManagePort? = null
    private var epoch = 0L
    private var taps = 0L
    private var inFlight = false
    private var closed = true

    fun start() {
        host.checkOwner()
        if (!closed) return
        port = create()
        closed = false
        epoch++
        publish(KeycardManageView())
    }

    /** Enters STATE directly using a KeycardCardState already read by cross-family discovery. */
    fun startWithState(card: KeycardCardState) {
        host.checkOwner()
        if (!closed) return
        port = create()
        closed = false
        epoch++
        val pending = try {
            card.hasIdentity && hasPendingReset(card.identityPublicKey)
        } catch (_: Exception) {
            publish(KeycardManageView(stage = KeycardManageStage.STOPPED, verifying = false,
                notice = CardText.get(R.string.card_manage_reset_unreadable)))
            return
        }
        publish(KeycardManageView(stage = KeycardManageStage.STATE, card = card,
            pendingReset = pending, verifying = false))
    }

    fun waitForTap() {
        if (!ready() || view.waitingForTap || view.stage != KeycardManageStage.IDENTIFY) return
        taps++
        publish(view.copy(waitingForTap = true, tapToken = taps, notice = null, verifying = false))
    }

    /** Read-only check of the card named by a pending-reset marker. */
    fun verifyPendingReset() {
        if (!ready() || view.waitingForTap || view.stage != KeycardManageStage.STATE ||
            !view.pendingReset || view.card == null) return
        taps++
        publish(view.copy(waitingForTap = true, tapToken = taps, verifying = true, notice = null))
    }

    fun onChannel(channel: CardChannel, token: Long) {
        host.checkOwner()
        if (!ready() || !view.waitingForTap || token != view.tapToken) {
            channel.close()
            return
        }
        val current = port ?: run { channel.close(); return }
        val verifying = view.verifying
        val identity = view.card?.identityPublicKey
        publish(view.copy(waitingForTap = false))
        if (verifying && identity != null) {
            verify(current, channel, identity)
        } else {
            identify(current, channel)
        }
    }

    internal fun close(): KeycardManagePort? {
        host.checkOwner()
        closed = true
        epoch++
        inFlight = false
        view = KeycardManageView()
        return port.also { port = null }
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier = LifecycleTier.TIER_C_PUBLIC

    override fun detachForTeardown(): SubflowTeardown? {
        close()?.close()
        return null
    }

    private fun identify(current: KeycardManagePort, channel: CardChannel) {
        val started = epoch
        inFlight = true
        host.run({ current.identify(channel) }) { result ->
            if (closed || started != epoch) return@run
            inFlight = false
            result.onSuccess { card ->
                val key = card.identityPublicKey
                val pending = try { card.hasIdentity && hasPendingReset(key) } catch (_: Exception) {
                    publish(view.copy(stage = KeycardManageStage.STOPPED, verifying = false,
                        notice = CardText.get(R.string.card_manage_reset_unreadable)))
                    return@run
                }
                publish(view.copy(stage = KeycardManageStage.STATE, card = card,
                    pendingReset = pending, verifying = false))
            }.onFailure { failure ->
                publish(view.copy(stage = KeycardManageStage.STOPPED, verifying = false,
                    notice = manageErrorMessage(failure)))
            }
        }
    }

    private fun verify(current: KeycardManagePort, channel: CardChannel, identity: ByteArray) {
        val started = epoch
        inFlight = true
        host.run({ current.verifyReset(channel, identity) }) { result ->
            if (closed || started != epoch) return@run
            inFlight = false
            result.onSuccess { readback ->
                try { host.clearPendingReset(identity) } catch (_: Exception) {
                    publish(view.copy(stage = KeycardManageStage.STATE, pendingReset = true, verifying = false,
                        notice = CardText.get(R.string.card_manage_pending_clear_failed)))
                    return@run
                }
                publish(view.copy(stage = KeycardManageStage.STATE, pendingReset = false, verifying = false,
                    card = view.card?.copy(pinSet = readback.pinSet, hasWallet = readback.hasWallet),
                    notice = if (readback.blank) CardText.get(R.string.card_manage_blank_read)
                    else CardText.get(R.string.card_manage_configured_after_reset)))
            }.onFailure { failure ->
                publish(view.copy(stage = KeycardManageStage.STATE, verifying = false,
                    notice = manageErrorMessage(failure)))
            }
        }
    }

    private fun ready(): Boolean {
        host.checkOwner()
        return !closed && !inFlight && host.available()
    }

    private fun publish(next: KeycardManageView) {
        view = next
        host.publish(next)
    }
}

internal fun manageErrorMessage(failure: Throwable): String = when (failure) {
    is SessionException.CardAppletUnavailable -> CardText.get(R.string.card_manage_no_keycard)
    is SessionException.CardUnsupportedVersion -> CardText.get(R.string.card_manage_unsupported_version)
    is SessionException.CardChannelFailed -> CardText.get(R.string.card_manage_channel_lost)
    is SessionException.InvalidCardIdentity -> CardText.get(R.string.card_manage_handshake_failed)
    is CardResetException.NoIdentity -> CardText.get(R.string.card_manage_no_identity)
    is CardResetException.UnsupportedCapability -> CardText.get(R.string.card_manage_no_certificate)
    is CardResetException.IdentityMismatch -> CardText.get(R.string.card_manage_record_mismatch)
    is CardResetException.ChannelFailed -> CardText.get(R.string.card_manage_reset_connection_lost)
    else -> CardText.get(R.string.card_manage_identity_unavailable)
}
