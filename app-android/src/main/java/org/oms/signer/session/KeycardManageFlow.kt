package org.oms.signer.session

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
                notice = "无法读取待核查记录，已停止。请勿重置或使用卡片。"))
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
                        notice = "无法读取待核查记录，已停止。请勿重置或使用卡片。"))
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
                        notice = "无法解除待核查记录，请再次只读核查。"))
                    return@run
                }
                publish(view.copy(stage = KeycardManageStage.STATE, pendingReset = false, verifying = false,
                    card = view.card?.copy(pinSet = readback.pinSet, hasWallet = readback.hasWallet),
                    notice = if (readback.blank) "已读到未设置 PIN 和钱包的状态，待核查标记已解除。"
                    else "卡片仍报告已设置，未核实重置卡片。再次重置须重新识别并确认；不会自动重发。"))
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
    is SessionException.CardAppletUnavailable -> "未找到兼容的 Keycard Applet。"
    is SessionException.CardUnsupportedVersion -> "此卡版本不受支持。"
    is SessionException.CardChannelFailed -> "卡片连接中断或超时，请移开卡片后重试。"
    is SessionException.InvalidCardIdentity -> "卡片身份或握手不符合预期，已停止。"
    is CardResetException.NoIdentity -> "卡片没有身份，请先初始化身份。"
    is CardResetException.UnsupportedCapability -> "这张卡没有声明重置卡片能力。"
    is CardResetException.IdentityMismatch -> "卡片身份与记录不符，未发送重置命令。"
    is CardResetException.ChannelFailed -> "卡片连接中断或超时，请检查卡片状态。"
    else -> "无法安全识别卡片，已停止。"
}
