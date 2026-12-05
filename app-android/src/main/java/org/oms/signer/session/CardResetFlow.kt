package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardResetException
import org.oms.signer.bindings.CardResetOutcome
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardResetProgress
import org.oms.signer.bindings.CardResetSession
import org.oms.signer.bindings.CardResetStep

internal interface CardResetPort : AutoCloseable {
    fun inspect(channel: CardChannel, tagId: ByteArray): CardResetProgress
    fun confirm(backupConfirmed: Boolean): CardResetProgress
    fun resetTap(channel: CardChannel, tagId: ByteArray): CardResetProgress
    fun verify(channel: CardChannel, tagId: ByteArray): CardResetProgress
    fun progress(): CardResetProgress
    fun outcome(): CardResetOutcome
    fun interrupt() = Unit
    fun cancel(): CardResetOutcome
}

internal class FfiCardResetPort(model: CardModel?, identity: ByteArray? = null) : CardResetPort {
    private val session = when (model) {
        null -> CardResetSession.newAuto()
        CardModel.KEYCARD4 -> CardResetSession.newForKeycard(requireNotNull(identity))
        else -> CardResetSession.newForModel(model)
    }
    override fun inspect(channel: CardChannel, tagId: ByteArray) = session.inspect(CardChannelAdapter(channel), tagId)
    override fun confirm(backupConfirmed: Boolean) = session.confirm(backupConfirmed)
    override fun resetTap(channel: CardChannel, tagId: ByteArray) = session.resetTap(CardChannelAdapter(channel), tagId)
    override fun verify(channel: CardChannel, tagId: ByteArray) = session.verify(CardChannelAdapter(channel), tagId)
    override fun progress() = session.progress()
    override fun outcome() = session.outcome()
    override fun interrupt() = session.interrupt()
    override fun cancel() = session.cancel()
    override fun close() = session.close()
}

internal enum class SatochipResetTargetCheck { MATCHED, ALREADY_BLANK, MISMATCH, FAILED }

private class SatochipTargetCheckException(val messageText: String) : Exception()

private class NonClosingCardChannel(private val delegate: CardChannel) : CardChannel {
    override fun transmit(apdu: ByteArray): ByteArray = delegate.transmit(apdu)
    override fun isConnected(): Boolean = delegate.isConnected()
    override fun setTimeout(timeoutMs: UInt) = delegate.setTimeout(timeoutMs)
    override fun close() = Unit
}

internal interface CardResetHost {
    fun checkOwner()
    fun available(): Boolean
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
    fun publish(view: CardResetView)
    /** The auto session identified the profile during its inspect tap; later steps and the label use it. */
    fun resolveCardModel(model: CardModel) = Unit
    fun verifySatochipTarget(channel: CardChannel, target: ExpectedCardTarget): SatochipResetTargetCheck =
        SatochipResetTargetCheck.MATCHED
    fun prepareKeycardReset() { error("Keycard reset marker unavailable") }
    fun finishKeycardReset(outcome: CardResetOutcome) = Unit
    fun onTeardownResetOutcome(outcome: CardResetOutcome) = Unit
}

private class PendingResetUnavailable : Exception()

enum class CardResetStage { IDENTIFY, CONFIRM, ROUNDS, VERIFY, RESULT, STOPPED }

/** The model stays null until an auto session reads it on the identification tap. */
data class CardResetView(
    val stage: CardResetStage = CardResetStage.IDENTIFY,
    val rounds: Int = 0,
    val model: CardModel? = null,
    val targetLabel: String? = null,
    val totalSteps: Int = 0,
    val backupConfirmed: Boolean = false,
    val waitingForTap: Boolean = false,
    val removed: Boolean = false,
    val tapToken: Long = 0,
    val outcome: CardResetOutcome = CardResetOutcome.NOT_SENT,
    val alreadyBlank: Boolean = false,
    val notice: String? = null,
)

/** Navigation only: Rust owns countdown, confirmation and target comparison. */
class CardResetFlow internal constructor(
    private val create: () -> CardResetPort,
    private val host: CardResetHost,
    private val model: () -> CardModel? = { CardModel.SATOCHIP_V0_12 },
) : SessionSubflow {
    var view = CardResetView()
        private set
    private var session: CardResetPort? = null
    private var expectedTarget: ExpectedCardTarget? = null
    private var epoch = 0L
    private var taps = 0L
    private var inFlight = false
    private var closed = true
    private var activeChannel: CardChannel? = null
    private var interrupted = false

    fun start(target: ExpectedCardTarget? = null) {
        host.checkOwner()
        if (!closed) return
        expectedTarget = target
        session = create()
        closed = false
        epoch++
        publish(CardResetView(model = target?.model ?: model(), targetLabel = target?.displayName))
    }

    fun setBackupConfirmed(confirmed: Boolean) {
        if (ready() && view.stage == CardResetStage.CONFIRM) publish(view.copy(backupConfirmed = confirmed))
    }

    fun confirm() {
        if (!ready() || view.stage != CardResetStage.CONFIRM || !view.backupConfirmed) return
        val current = session ?: return
        launch { current.confirm(true) }
    }

    fun waitForTap() {
        if (!ready() || view.waitingForTap) return
        if (view.stage != CardResetStage.IDENTIFY &&
            !(view.removed && view.stage in listOf(CardResetStage.ROUNDS, CardResetStage.VERIFY))) return
        taps++
        publish(view.copy(waitingForTap = true, removed = false, tapToken = taps, notice = null))
    }

    fun onChannel(channel: CardChannel, tagId: ByteArray, token: Long) {
        host.checkOwner()
        if (!ready() || !view.waitingForTap || token != view.tapToken) { channel.close(); return }
        val current = session ?: run { channel.close(); return }
        val stage = view.stage
        val target = expectedTarget
        activeChannel = channel
        publish(view.copy(waitingForTap = false))
        launch {
            when (stage) {
                CardResetStage.IDENTIFY -> {
                    if (target != null && target.model != CardModel.KEYCARD4) {
                        val checkResult = try {
                            host.verifySatochipTarget(NonClosingCardChannel(channel), target)
                        } catch (_: Exception) {
                            SatochipResetTargetCheck.FAILED
                        }
                        when (checkResult) {
                            SatochipResetTargetCheck.MATCHED,
                            SatochipResetTargetCheck.ALREADY_BLANK -> Unit
                            SatochipResetTargetCheck.MISMATCH -> {
                                channel.close()
                                throw SatochipTargetCheckException("这张卡片不是「${target.displayName}」，已拒绝重置；请贴回目标卡片。")
                            }
                            SatochipResetTargetCheck.FAILED -> {
                                channel.close()
                                throw SatochipTargetCheckException("无法核验目标卡片身份，已拒绝重置；请确认贴回「${target.displayName}」后重试。")
                            }
                        }
                    }
                    current.inspect(channel, tagId)
                }
                CardResetStage.ROUNDS -> {
                    if (model() == CardModel.KEYCARD4) {
                        try { host.prepareKeycardReset() } catch (failure: Exception) {
                            channel.close()
                            throw PendingResetUnavailable()
                        }
                    }
                    try { current.resetTap(channel, tagId) } finally {
                        if (model() == CardModel.KEYCARD4 && current.outcome() == CardResetOutcome.NOT_SENT)
                            host.finishKeycardReset(CardResetOutcome.NOT_SENT)
                    }
                }
                CardResetStage.VERIFY -> {
                    val progress = current.verify(channel, tagId)
                    if (model() == CardModel.KEYCARD4 && progress.outcome == CardResetOutcome.VERIFIED_BLANK)
                        host.finishKeycardReset(progress.outcome)
                    progress
                }
                else -> { channel.close(); error("no reset tap expected") }
            }
        }
    }

    fun onRemoved(accepted: Boolean, token: Long) {
        host.checkOwner()
        if (closed || token != view.tapToken) return
        if (accepted) {
            publish(view.copy(removed = true))
        } else {
            epoch++
            inFlight = false
            val outcome = session?.cancel() ?: view.outcome
            publish(view.copy(stage = CardResetStage.STOPPED, waitingForTap = false, outcome = outcome,
                notice = "未能可靠确认卡片已移开，本次操作已停止。请移开卡片后退出；不会自动重发。"))
        }
    }

    fun onTapCancelled() {
        host.checkOwner()
        if (closed || view.stage == CardResetStage.STOPPED || !(view.waitingForTap || inFlight || !view.removed)) return
        epoch++
        inFlight = false
        activeChannel?.close()
        activeChannel = null
        val outcome = session?.cancel() ?: view.outcome
        publish(view.copy(stage = CardResetStage.STOPPED, waitingForTap = false, outcome = outcome,
            notice = "NFC 等待或连接已停止。请移开卡片并退出，不会自动继续重置。"))
    }

    /** Revocation is separate from destruction so it can interrupt a blocked native call. */
    internal fun close(): CardResetPort? {
        host.checkOwner()
        closed = true
        epoch++
        inFlight = false
        expectedTarget = null
        view = CardResetView()
        return session.also { session = null }
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier = LifecycleTier.TIER_C_PUBLIC

    override fun onTierCBackground(currentPage: HostPage) {
        if (currentPage != HostPage.CARD_RESET || closed || interrupted ||
            view.stage in setOf(CardResetStage.RESULT, CardResetStage.STOPPED) ||
            view.stage == CardResetStage.IDENTIFY && !view.waitingForTap && !inFlight ||
            view.stage == CardResetStage.VERIFY && !view.waitingForTap && !inFlight) return
        val current = session ?: return
        current.interrupt()
        activeChannel?.close()
        taps++
        epoch++
        if (inFlight) {
            interrupted = true
            publish(view.copy(waitingForTap = false, tapToken = taps, backupConfirmed = false))
        } else {
            resolveInterruption(current)
        }
    }

    private fun resolveInterruption(current: CardResetPort) {
        val outcome = runCatching { current.outcome() }.getOrDefault(CardResetOutcome.RESULT_UNKNOWN)
        when (outcome) {
            CardResetOutcome.NOT_SENT -> {
                current.cancel()
                current.close()
                session = runCatching { create() }.getOrNull()
                if (session == null) {
                    publish(view.copy(stage = CardResetStage.STOPPED, waitingForTap = false, tapToken = taps,
                        backupConfirmed = false, notice = "无法重新准备重置。请返回卡片工具。"))
                    return
                }
                publish(CardResetView(model = view.model, targetLabel = view.targetLabel,
                    tapToken = taps, notice = "重置授权已撤销。请重新贴卡识别并确认。"))
            }
            CardResetOutcome.VERIFIED_BLANK -> publish(view.copy(stage = CardResetStage.RESULT,
                outcome = outcome, waitingForTap = false, tapToken = taps))
            else -> publish(view.copy(stage = CardResetStage.VERIFY, outcome = outcome,
                waitingForTap = false, tapToken = taps, backupConfirmed = false, removed = true,
                notice = "重置已停止。请贴回原卡只读检查结果。"))
        }
    }

    override fun detachForTeardown(): SubflowTeardown? =
        close()?.let { handle ->
            object : SubflowTeardown {
                override fun revoke(): Boolean = runCatching { handle.cancel() }.isSuccess
                override fun close(): Boolean {
                    val finalOutcome = runCatching { handle.outcome() }.getOrElse { CardResetOutcome.RESULT_UNKNOWN }
                    host.onTeardownResetOutcome(finalOutcome)
                    return runCatching { handle.close() }.isSuccess
                }
            }
        }

    private fun launch(work: () -> CardResetProgress) {
        val started = epoch
        inFlight = true
        host.run(work) { result ->
            if (closed) return@run
            activeChannel = null
            if (interrupted) {
                interrupted = false
                inFlight = false
                session?.let(::resolveInterruption)
                return@run
            }
            if (started != epoch) return@run
            inFlight = false
            result.onSuccess(::accept).onFailure { failure ->
                if (failure is SatochipTargetCheckException) {
                    publish(view.copy(stage = CardResetStage.IDENTIFY, waitingForTap = false, notice = failure.messageText))
                    return@onFailure
                }
                val current = session
                val progress = runCatching { current?.progress() }.getOrNull()
                val outcome = current?.outcome() ?: view.outcome
                if (progress?.step == CardResetStep.AWAITING_VERIFICATION) {
                    publish(view.copy(stage = CardResetStage.VERIFY, outcome = outcome, notice = resetErrorMessage(failure)))
                } else {
                    current?.cancel()
                    publish(view.copy(stage = CardResetStage.STOPPED, outcome = outcome, notice = resetErrorMessage(failure)))
                }
            }
        }
    }

    private fun accept(progress: CardResetProgress) {
        val stage = when (progress.step) {
            CardResetStep.AWAITING_INSPECTION -> CardResetStage.IDENTIFY
            CardResetStep.AWAITING_CONFIRMATION -> CardResetStage.CONFIRM
            CardResetStep.AWAITING_RESET -> CardResetStage.ROUNDS
            CardResetStep.AWAITING_VERIFICATION, CardResetStep.NOT_BLANK -> CardResetStage.VERIFY
            CardResetStep.ALREADY_BLANK, CardResetStep.COMPLETED -> CardResetStage.RESULT
            CardResetStep.ENDED -> CardResetStage.STOPPED
        }
        val resolved = progress.model
        if (resolved != null && model() == null) host.resolveCardModel(resolved)
        publish(view.copy(stage = stage, rounds = progress.completedRounds.toInt(), model = resolved ?: view.model,
            totalSteps = progress.totalSteps.toInt(), outcome = progress.outcome,
            alreadyBlank = progress.step == CardResetStep.ALREADY_BLANK,
            notice = if (progress.step == CardResetStep.NOT_BLANK) "卡片仍已设置，尚未核实重置卡片。可再次只读检查，或结束后重新识别；不会自动续擦。" else null))
    }

    private fun ready(): Boolean {
        host.checkOwner()
        return !closed && !inFlight && host.available()
    }
    private fun publish(next: CardResetView) { view = next; host.publish(next) }
}

internal fun resetErrorMessage(failure: Throwable): String = when (failure) {
    is PendingResetUnavailable -> "无法保存待核查记录，或已有记录尚未核查。本次没有发送重置命令。"
    is CardResetException.TargetUnavailable -> "卡片没有可用的固定标签标识，无法在本机重置卡片。没有发送重置命令。"
    is CardResetException.TargetChanged -> "卡片标签标识已变化，本次操作已停止；没有向这个标签发送重置命令。请勿换卡。"
    is CardResetException.AppletUnavailable -> "未找到兼容的 Satochip Applet。"
    is CardResetException.UnsupportedVersion -> "此卡版本或配置不受支持，未开始重置。"
    is CardResetException.VersionMismatch -> "卡片版本与所选版本不符，未开始重置。"
    is CardResetException.NfcDisabled -> "卡片的 NFC 功能不可用，请使用读卡器和外部工具处理。"
    is CardResetException.TwoFactorEnabled -> "此卡开启了 2FA，当前重置卡片功能不支持。"
    is CardResetException.InvalidResponse -> "卡片响应或重置计数不符合预期，本次操作已停止；不会自动重发。"
    is CardResetException.ChannelFailed -> "卡片连接中断或超时，操作结果可能未知；请先检查卡片状态，不要重复擦卡。"
    else -> "本次操作未成功，已停止。请检查卡片状态或退出。"
}

internal fun cardResetOutcomeMessage(outcome: CardResetOutcome): String = when (outcome) {
    CardResetOutcome.NOT_SENT -> "本次没有发送重置命令。"
    CardResetOutcome.COUNTDOWN_STARTED -> "已开始卡内重置计数，结束不会撤销已执行的操作。请保留备份并检查卡片状态。"
    CardResetOutcome.RESET_REPORTED -> "卡片报告重置完成，但后续只读核实尚未完成。请保留备份并检查卡片状态。"
    CardResetOutcome.VERIFIED_BLANK -> "已读到未设置状态。"
    CardResetOutcome.RESULT_UNKNOWN -> "卡片可能已经被修改，重置结果未知。请保留备份并检查卡片。"
}
