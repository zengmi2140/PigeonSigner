package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardCredentialAction
import org.oms.signer.bindings.CardCredentialOutcomeCheck
import org.oms.signer.bindings.CardCredentialProbe
import org.oms.signer.bindings.CardCredentialProgress
import org.oms.signer.bindings.CardCredentialResult
import org.oms.signer.bindings.CardCredentialSession
import org.oms.signer.bindings.CardCredentialStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.SessionException

internal interface CardPinManagePort : AutoCloseable {
    fun step(): CardCredentialStep
    fun progress(): CardCredentialProgress
    fun hasStagedCredentials(): Boolean
    fun probeCard(channel: CardChannel, model: CardModel?): CardCredentialProbe
    fun confirmFirstUseRisk(accepted: Boolean): CardCredentialStep
    fun stageOldPin(oldPin: ByteArray)
    fun stagePuk(puk: ByteArray)
    fun stageNewPin(newPin: ByteArray)
    fun confirmNewPin(confirmNewPin: ByteArray): CardCredentialStep
    fun submitOnCard(channel: CardChannel): CardCredentialResult
    fun checkUnknownOutcomeStatus(channel: CardChannel): CardCredentialOutcomeCheck
    fun stageVerifyNewPin(candidatePin: ByteArray)
    fun verifyStagedNewPinOnce(channel: CardChannel): CardCredentialOutcomeCheck
    fun clearPendingCredentials(): CardCredentialProgress
    fun cancel()
}

internal class FfiCardPinManagePort(
    satochipRegistered: List<SatochipRegistration>,
    keycardRegistered: List<ByteArray>,
    useTestCa: Boolean = false,
) : CardPinManagePort {
    private val session = CardCredentialSession(satochipRegistered, keycardRegistered, useTestCa)

    override fun step(): CardCredentialStep = session.step()
    override fun progress(): CardCredentialProgress = session.progress()
    override fun hasStagedCredentials(): Boolean = session.hasStagedCredentials()

    override fun probeCard(channel: CardChannel, model: CardModel?): CardCredentialProbe =
        CardChannelAdapter(channel).use { adapter ->
            if (model == null) session.probeCard(adapter) else session.probeCardForModel(adapter, model)
        }

    override fun confirmFirstUseRisk(accepted: Boolean): CardCredentialStep =
        session.confirmFirstUseRisk(accepted)

    override fun stageOldPin(oldPin: ByteArray) = session.stageOldPin(oldPin)
    override fun stagePuk(puk: ByteArray) = session.stagePuk(puk)
    override fun stageNewPin(newPin: ByteArray) = session.stageNewPin(newPin)
    override fun confirmNewPin(confirmNewPin: ByteArray): CardCredentialStep =
        session.confirmNewPin(confirmNewPin)

    override fun submitOnCard(channel: CardChannel): CardCredentialResult =
        CardChannelAdapter(channel).use { session.submitOnCard(it) }

    override fun checkUnknownOutcomeStatus(channel: CardChannel): CardCredentialOutcomeCheck =
        CardChannelAdapter(channel).use { session.checkUnknownOutcomeStatus(it) }

    override fun stageVerifyNewPin(candidatePin: ByteArray) = session.stageVerifyNewPin(candidatePin)

    override fun verifyStagedNewPinOnce(channel: CardChannel): CardCredentialOutcomeCheck =
        CardChannelAdapter(channel).use { session.verifyStagedNewPinOnce(it) }

    override fun clearPendingCredentials() = session.clearPendingCredentials()
    override fun cancel() = session.cancel()
    override fun close() = session.close()
}

internal interface CardPinManageHost {
    fun checkOwner()
    fun available(): Boolean
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
    fun publish(view: CardPinManageView)
}

internal data class CardPinRegistrySnapshot(
    val records: List<CardIdentityRecord>,
) {
    fun satochipRegistrations(): List<SatochipRegistration> = records
        .filter { it.model == CardModel.SATOCHIP_V0_12 || it.model == CardModel.SATOCHIP_V0_16 }
        .map { SatochipRegistration(it.model, it.key) }

    fun keycardKeys(): List<ByteArray> = records
        .filter { it.model == CardModel.KEYCARD4 }
        .map { it.key }

    fun findLabel(model: CardModel, key: ByteArray?): String? {
        if (key == null) return null
        return records.firstOrNull { it.model == model && it.key.contentEquals(key) }?.label
    }
}

enum class CardPinManageStage {
    TAP_IDENTIFY,
    CARD_OVERVIEW,
    FIRST_USE_RISK,
    ENTER_OLD_PIN,
    ENTER_PUK,
    ENTER_NEW_PIN,
    CONFIRM_NEW_PIN,
    TAP_SUBMIT,
    UNKNOWN_OUTCOME,
    VERIFY_NEW_PIN_INPUT,
    TAP_VERIFY_NEW_PIN,
    SUCCESS,
    STOPPED,
}

internal enum class PendingUnknownTapMode { CHECK_STATUS, VERIFY_NEW_PIN }

data class CardPinManageView(
    val stage: CardPinManageStage = CardPinManageStage.TAP_IDENTIFY,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val pinRevision: Int = 0,
    val probe: CardCredentialProbe? = null,
    val selectedAction: CardCredentialAction? = null,
    val matchedCardLabel: String? = null,
    val expectedCardLabel: String? = null,
    val identityVerified: Boolean = false,
    val registryDamaged: Boolean = false,
    val notice: String? = null,
    val unknownCheck: CardCredentialOutcomeCheck? = null,
    val verifyAttempted: Boolean = false,
    val result: CardCredentialResult? = null,
) {
    internal fun canVerifyNewPin(): Boolean = !verifyAttempted && probe?.identityPublicKey != null &&
        unknownCheck?.let { !it.pinBlocked && (it.pinTriesRemaining ?: 0u) > 0u } == true
}

/**
 * Coordinates cross-family PIN change and Keycard PUK unblock in `:session`.
 * Never places PIN or PUK bytes in Compose/view state, `String` values, or long-lived
 * Kotlin fields; each keyboard submission is staged directly into Rust `Zeroizing`
 * memory and zeroed in `try/finally`.
 */
class CardPinManageFlow internal constructor(
    private val readRegistry: () -> CardPinRegistrySnapshot,
    private val host: CardPinManageHost,
    private val create: (List<SatochipRegistration>, List<ByteArray>) -> CardPinManagePort = { sato, kc ->
        FfiCardPinManagePort(sato, kc)
    },
    private val expectedTarget: ExpectedCardTarget? = null,
) : SessionSubflow {
    var view = CardPinManageView()
        private set

    private var port: CardPinManagePort? = null
    private var registry: CardPinRegistrySnapshot? = null
    private var activeChannel: CardChannel? = null
    private var pendingUnknownTapMode: PendingUnknownTapMode? = null
    private var firstUseRiskAccepted = false
    private var epoch = 0L
    private var taps = 0L
    private var inFlight = false
    private var closed = true

    fun start() {
        host.checkOwner()
        if (!closed) return
        val snapshot = try {
            readRegistry()
        } catch (_: Exception) {
            closed = false
            registry = null
            port = null
            publish(
                CardPinManageView(
                    stage = CardPinManageStage.STOPPED,
                    registryDamaged = true,
                    notice = "本机「我的卡片」清单读取失败或校验受损，无法安全核对卡片身份。请先前往「我的卡片」检查后再操作。",
                ),
            )
            return
        }
        val effectiveSnapshot = if (expectedTarget != null) {
            val matched = snapshot.records.firstOrNull {
                it.model == expectedTarget.model && it.key.contentEquals(expectedTarget.key)
            }
            if (matched == null) {
                closed = false
                registry = null
                port = null
                publish(
                    CardPinManageView(
                        stage = CardPinManageStage.STOPPED,
                        notice = "该卡片已从本机「我的卡片」移除，请返回确认后再操作。",
                    ),
                )
                return
            }
            CardPinRegistrySnapshot(listOf(matched))
        } else {
            snapshot
        }
        registry = effectiveSnapshot
        port = create(effectiveSnapshot.satochipRegistrations(), effectiveSnapshot.keycardKeys())
        closed = false
        firstUseRiskAccepted = false
        epoch++
        taps++
        publish(
            CardPinManageView(
                stage = CardPinManageStage.TAP_IDENTIFY,
                waitingForTap = true,
                tapToken = taps,
                expectedCardLabel = expectedTarget?.displayName,
                identityVerified = false,
            ),
        )
    }

    fun retryIdentifyTap() {
        if (!ready() || view.stage != CardPinManageStage.TAP_IDENTIFY || view.waitingForTap) return
        taps++
        publish(view.copy(waitingForTap = true, tapToken = taps, notice = null))
    }

    fun startChangePin() {
        if (!ready() || view.stage != CardPinManageStage.CARD_OVERVIEW) return
        val probe = view.probe ?: return
        if (!probe.initialized || probe.pinBlocked) return
        if (probe.requiresFirstUseRiskConfirmation && !firstUseRiskAccepted) {
            publish(
                view.copy(
                    stage = CardPinManageStage.FIRST_USE_RISK,
                    selectedAction = CardCredentialAction.CHANGE_PIN,
                    waitingForTap = false,
                    notice = null,
                ),
            )
        } else {
            port?.clearPendingCredentials()
            publish(
                view.copy(
                    stage = CardPinManageStage.ENTER_OLD_PIN,
                    selectedAction = CardCredentialAction.CHANGE_PIN,
                    waitingForTap = false,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
        }
    }

    fun confirmFirstUseRisk(accepted: Boolean) {
        if (!ready() || view.stage != CardPinManageStage.FIRST_USE_RISK) return
        val current = port ?: return
        try {
            val nextStep = current.confirmFirstUseRisk(accepted)
            if (accepted && nextStep == CardCredentialStep.CARD_READY) {
                firstUseRiskAccepted = true
                publish(
                    view.copy(
                        stage = CardPinManageStage.ENTER_OLD_PIN,
                        selectedAction = CardCredentialAction.CHANGE_PIN,
                        pinRevision = view.pinRevision + 1,
                        notice = null,
                    ),
                )
            } else {
                publish(
                    view.copy(
                        stage = CardPinManageStage.STOPPED,
                        waitingForTap = false,
                        notice = "已取消未登记卡的首次 PIN 修改，未发送任何凭据。",
                    ),
                )
            }
        } catch (failure: Exception) {
            publish(
                view.copy(
                    stage = CardPinManageStage.STOPPED,
                    waitingForTap = false,
                    notice = pinManageError(failure, view.probe?.model),
                ),
            )
        }
    }

    fun startUnblockPin() {
        if (!ready() || view.stage != CardPinManageStage.CARD_OVERVIEW) return
        val probe = view.probe ?: return
        if (probe.model != CardModel.KEYCARD4 || !probe.initialized || !probe.pinBlocked) return
        if (probe.pukTriesRemaining == 0.toUByte()) return
        port?.clearPendingCredentials()
        publish(
            view.copy(
                stage = CardPinManageStage.ENTER_PUK,
                selectedAction = CardCredentialAction.UNBLOCK_PIN,
                waitingForTap = false,
                pinRevision = view.pinRevision + 1,
                notice = null,
            ),
        )
    }

    fun submitOldPin(bytes: ByteArray): Boolean {
        try {
            if (!ready() || view.stage != CardPinManageStage.ENTER_OLD_PIN) return false
            val current = port ?: return false
            val probe = view.probe
            if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "当前 PIN 长度不符合卡片规则，请重新输入。"))
                return false
            }
            try {
                current.stageOldPin(bytes)
            } catch (_: SessionException.InvalidPin) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "当前 PIN 长度不符合卡片规则，请重新输入。"))
                return false
            } catch (failure: Exception) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.CARD_OVERVIEW,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = pinManageError(failure, probe.model),
                    ),
                )
                return false
            }
            publish(
                view.copy(
                    stage = CardPinManageStage.ENTER_NEW_PIN,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
            return false
        } finally {
            bytes.fill(0)
        }
    }

    fun submitPuk(bytes: ByteArray): Boolean {
        try {
            if (!ready() || view.stage != CardPinManageStage.ENTER_PUK) return false
            val current = port ?: return false
            if (bytes.size != 12) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "请输入完整的 12 位数字 PUK。"))
                return false
            }
            try {
                current.stagePuk(bytes)
            } catch (_: SessionException.CardInvalidPuk) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "请输入完整的 12 位数字 PUK。"))
                return false
            } catch (failure: Exception) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.CARD_OVERVIEW,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = pinManageError(failure, view.probe?.model),
                    ),
                )
                return false
            }
            publish(
                view.copy(
                    stage = CardPinManageStage.ENTER_NEW_PIN,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
            return false
        } finally {
            bytes.fill(0)
        }
    }

    fun submitNewPin(bytes: ByteArray): Boolean {
        try {
            if (!ready() || view.stage != CardPinManageStage.ENTER_NEW_PIN) return false
            val current = port ?: return false
            val probe = view.probe
            if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "新 PIN 长度不符合卡片规则，请重新输入。"))
                return false
            }
            try {
                current.stageNewPin(bytes)
            } catch (_: SessionException.InvalidPin) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "新 PIN 长度不符合卡片规则，请重新输入。"))
                return false
            } catch (_: SessionException.CardSamePin) {
                publish(
                    view.copy(
                        pinRevision = view.pinRevision + 1,
                        notice = "新 PIN 不能与当前 PIN 相同，请更换其他 PIN。",
                    ),
                )
                return false
            } catch (_: SessionException.CardPinMatchesDuressDefault) {
                publish(
                    view.copy(
                        pinRevision = view.pinRevision + 1,
                        notice = "新 PIN 不能与当前 12 位 PUK 的前 6 位相同，请更换其他 6 位数字。",
                    ),
                )
                return false
            } catch (failure: Exception) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.CARD_OVERVIEW,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = pinManageError(failure, probe.model),
                    ),
                )
                return false
            }
            publish(
                view.copy(
                    stage = CardPinManageStage.CONFIRM_NEW_PIN,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
            return false
        } finally {
            bytes.fill(0)
        }
    }

    fun submitConfirmNewPin(bytes: ByteArray): Boolean {
        try {
            if (!ready() || view.stage != CardPinManageStage.CONFIRM_NEW_PIN) return false
            val current = port ?: return false
            try {
                current.confirmNewPin(bytes)
            } catch (_: SessionException.CardPinRejected) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.ENTER_NEW_PIN,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = "两次输入的新 PIN 不一致，已清零重填；请重新输入新 PIN。",
                    ),
                )
                return false
            } catch (failure: Exception) {
                current.clearPendingCredentials()
                publish(
                    view.copy(
                        stage = CardPinManageStage.CARD_OVERVIEW,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = pinManageError(failure, view.probe?.model),
                    ),
                )
                return false
            }
            taps++
            publish(
                view.copy(
                    stage = CardPinManageStage.TAP_SUBMIT,
                    waitingForTap = true,
                    tapToken = taps,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
            return true
        } finally {
            bytes.fill(0)
        }
    }

    fun startUnknownCheckTap() {
        if (!ready() || view.stage != CardPinManageStage.UNKNOWN_OUTCOME) return
        pendingUnknownTapMode = PendingUnknownTapMode.CHECK_STATUS
        taps++
        publish(view.copy(waitingForTap = true, tapToken = taps, notice = null))
    }

    fun startVerifyNewPinEntry() {
        if (!ready() || view.stage != CardPinManageStage.UNKNOWN_OUTCOME) return
        if (!view.canVerifyNewPin()) return
        val probe = view.probe ?: return
        if (probe.identityPublicKey == null) return
        publish(
            view.copy(
                stage = CardPinManageStage.VERIFY_NEW_PIN_INPUT,
                waitingForTap = false,
                pinRevision = view.pinRevision + 1,
                notice = null,
            ),
        )
    }

    fun submitVerifyNewPin(bytes: ByteArray): Boolean {
        try {
            if (!ready() || view.stage != CardPinManageStage.VERIFY_NEW_PIN_INPUT) return false
            val current = port ?: return false
            val probe = view.probe
            if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "PIN 长度不符合卡片规则，请重新输入。"))
                return false
            }
            try {
                current.stageVerifyNewPin(bytes)
            } catch (_: SessionException.InvalidPin) {
                publish(view.copy(pinRevision = view.pinRevision + 1, notice = "PIN 长度不符合卡片规则，请重新输入。"))
                return false
            } catch (failure: Exception) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.UNKNOWN_OUTCOME,
                        waitingForTap = false,
                        pinRevision = view.pinRevision + 1,
                        notice = pinManageError(failure, probe.model),
                    ),
                )
                return false
            }
            pendingUnknownTapMode = PendingUnknownTapMode.VERIFY_NEW_PIN
            taps++
            publish(
                view.copy(
                    stage = CardPinManageStage.TAP_VERIFY_NEW_PIN,
                    waitingForTap = true,
                    tapToken = taps,
                    pinRevision = view.pinRevision + 1,
                    notice = null,
                ),
            )
            return true
        } finally {
            bytes.fill(0)
        }
    }

    fun onChannel(channel: CardChannel, tapToken: Long) {
        host.checkOwner()
        if (!ready() || !view.waitingForTap || tapToken != view.tapToken) {
            channel.close()
            return
        }
        val current = port ?: run {
            channel.close()
            return
        }
        val stageAtTap = view.stage
        val modeAtTap = pendingUnknownTapMode
        val runEpoch = epoch
        activeChannel = channel
        inFlight = true
        host.run(
            work = {
                try {
                    when (stageAtTap) {
                        CardPinManageStage.TAP_IDENTIFY -> {
                            TapOutcome.Probe(current.probeCard(channel, expectedTarget?.model))
                        }
                        CardPinManageStage.TAP_SUBMIT -> {
                            TapOutcome.Submit(current.submitOnCard(channel))
                        }
                        CardPinManageStage.UNKNOWN_OUTCOME -> {
                            check(modeAtTap == PendingUnknownTapMode.CHECK_STATUS)
                            TapOutcome.Checked(current.checkUnknownOutcomeStatus(channel))
                        }
                        CardPinManageStage.TAP_VERIFY_NEW_PIN -> {
                            TapOutcome.Verified(current.verifyStagedNewPinOnce(channel))
                        }
                        else -> throw IllegalStateException("unexpected stage for tap: $stageAtTap")
                    }
                } finally {
                    channel.close()
                }
            },
            done = { result ->
                inFlight = false
                if (activeChannel === channel) activeChannel = null
                if (closed || !host.available() || runEpoch != epoch) return@run
                handleTapResult(stageAtTap, result)
            },
        )
    }

    private fun handleTapResult(stageAtTap: CardPinManageStage, outcome: Result<TapOutcome>) {
        outcome.onSuccess { value ->
            when (value) {
                is TapOutcome.Probe -> {
                    val expected = expectedTarget
                    if (expected != null && (
                            value.probe.model != expected.model ||
                                !value.probe.registered ||
                                value.probe.identityPublicKey?.contentEquals(expected.key) != true
                            )
                    ) {
                        port?.cancel()
                        port?.close()
                        val snap = registry
                        port = snap?.let { create(it.satochipRegistrations(), it.keycardKeys()) }
                        publish(
                            view.copy(
                                stage = CardPinManageStage.TAP_IDENTIFY,
                                waitingForTap = false,
                                probe = null,
                                matchedCardLabel = null,
                                identityVerified = false,
                                notice = "这不是「${expected.displayName}」，未发送任何凭据，请换回对应卡片重试。",
                            ),
                        )
                        return
                    }
                    val label = registry?.findLabel(value.probe.model, value.probe.identityPublicKey)
                        ?: expected?.displayName
                    val nextStage = if (
                        value.probe.initialized &&
                        !value.probe.pinBlocked &&
                        value.probe.requiresFirstUseRiskConfirmation
                    ) {
                        CardPinManageStage.FIRST_USE_RISK
                    } else {
                        CardPinManageStage.CARD_OVERVIEW
                    }
                    publish(
                        view.copy(
                            stage = nextStage,
                            waitingForTap = false,
                            probe = value.probe,
                            matchedCardLabel = label,
                            identityVerified = value.probe.registered,
                            notice = null,
                        ),
                    )
                }
                is TapOutcome.Submit -> publishCompleted(value.result)
                is TapOutcome.Checked -> {
                    pendingUnknownTapMode = null
                    val existing = view.probe
                    val updated = existing?.copy(
                        pinBlocked = value.check.pinBlocked,
                        pinTriesRemaining = value.check.pinTriesRemaining ?: existing.pinTriesRemaining,
                        pukTriesRemaining = value.check.pukTriesRemaining ?: existing.pukTriesRemaining,
                        supportsPukUnblock = existing.model == CardModel.KEYCARD4 && value.check.pinBlocked,
                    )
                    val msg = buildString {
                        append("只读检查完成：当前 PIN ")
                        append(if (value.check.pinBlocked) "已锁定" else "未锁定")
                        value.check.pinTriesRemaining?.let { append("，PIN 剩余 $it 次") }
                        value.check.pukTriesRemaining?.let { append("，PUK 剩余 $it 次") }
                        append("。此检查无法确认新 PIN 是否生效。")
                    }
                    publish(
                        view.copy(
                            stage = CardPinManageStage.UNKNOWN_OUTCOME,
                            waitingForTap = false,
                            probe = updated,
                            unknownCheck = value.check,
                            notice = msg,
                        ),
                    )
                }
                is TapOutcome.Verified -> {
                    pendingUnknownTapMode = null
                    val result = checkNotNull(port?.progress()?.result)
                    publishCompleted(result, value.check)
                }
            }
        }.onFailure { failure ->
            val progress = runCatching { port?.progress() }.getOrNull()
            if (progress?.step == CardCredentialStep.UNKNOWN_OUTCOME ||
                failure is SessionException.CardPinChangeOutcomeUnknown ||
                stageAtTap == CardPinManageStage.UNKNOWN_OUTCOME ||
                stageAtTap == CardPinManageStage.TAP_VERIFY_NEW_PIN
            ) {
                pendingUnknownTapMode = null
                publish(
                    view.copy(
                        stage = CardPinManageStage.UNKNOWN_OUTCOME,
                        waitingForTap = false,
                        verifyAttempted = progress?.verifyAttempted ?: view.verifyAttempted,
                        unknownCheck = if (stageAtTap == CardPinManageStage.UNKNOWN_OUTCOME) null else view.unknownCheck,
                        probe = progress?.probe ?: view.probe,
                        notice = when (stageAtTap) {
                            CardPinManageStage.TAP_SUBMIT -> null
                            CardPinManageStage.UNKNOWN_OUTCOME ->
                                "未能核对卡片状态。请贴回刚才那张卡再检查。"
                            else -> pinManageError(failure, view.probe?.model)
                        },
                    ),
                )
                return@onFailure
            }
            if (stageAtTap == CardPinManageStage.TAP_IDENTIFY) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.TAP_IDENTIFY,
                        waitingForTap = false,
                        notice = pinManageError(failure, expectedTarget?.model),
                    ),
                )
                return@onFailure
            }
            val existing = view.probe
            val updated = applyFailureToProbe(existing, failure)
            publish(
                view.copy(
                    stage = CardPinManageStage.CARD_OVERVIEW,
                    waitingForTap = false,
                    probe = updated,
                    pinRevision = view.pinRevision + 1,
                    notice = pinManageError(failure, existing?.model),
                ),
            )
        }
    }

    fun onTapCancelled() {
        host.checkOwner()
        if (closed || (!view.waitingForTap && !inFlight)) return
        interruptPendingCredentials()
    }

    /** Returns true if handled locally (stepped back safely), false if caller should exit the flow. */
    fun back(): Boolean {
        host.checkOwner()
        if (closed) return false
        if (inFlight || (view.stage == CardPinManageStage.UNKNOWN_OUTCOME && view.waitingForTap)) {
            onTapCancelled()
            return true
        }
        port?.clearPendingCredentials()
        pendingUnknownTapMode = null
        return when (view.stage) {
            CardPinManageStage.FIRST_USE_RISK,
            CardPinManageStage.ENTER_OLD_PIN,
            CardPinManageStage.ENTER_PUK,
            CardPinManageStage.ENTER_NEW_PIN,
            CardPinManageStage.CONFIRM_NEW_PIN,
            CardPinManageStage.TAP_SUBMIT -> {
                taps++
                publish(
                    view.copy(
                        stage = CardPinManageStage.CARD_OVERVIEW,
                        waitingForTap = false,
                        tapToken = taps,
                        pinRevision = view.pinRevision + 1,
                        notice = null,
                    ),
                )
                true
            }
            CardPinManageStage.VERIFY_NEW_PIN_INPUT,
            CardPinManageStage.TAP_VERIFY_NEW_PIN -> {
                taps++
                publish(
                    view.copy(
                        stage = CardPinManageStage.UNKNOWN_OUTCOME,
                        waitingForTap = false,
                        tapToken = taps,
                        pinRevision = view.pinRevision + 1,
                        notice = null,
                    ),
                )
                true
            }
            CardPinManageStage.UNKNOWN_OUTCOME -> {
                publish(view.copy(notice = "请记住这次设置的新 PIN，再选择「退出核对」。"))
                true
            }
            CardPinManageStage.TAP_IDENTIFY,
            CardPinManageStage.CARD_OVERVIEW,
            CardPinManageStage.SUCCESS,
            CardPinManageStage.STOPPED -> false
        }
    }

    /**
     * Tier B lifecycle handler: clears all pending PIN/PUK buffers in Kotlin & Rust,
     * closes active NFC channels, increments `pinRevision`, and returns to a safe
     * non-secret checkpoint without killing `:session`.
     */
    internal fun clearPendingCredentialsOnBackground() {
        host.checkOwner()
        if (closed) return
        interruptPendingCredentials()
    }

    private fun interruptPendingCredentials() {
        epoch++
        activeChannel?.close()
        activeChannel = null
        val progress = port?.clearPendingCredentials()
        pendingUnknownTapMode = null
        taps++
        progress?.result?.let {
            publishCompleted(it)
            return
        }
        val nextStage = when {
            progress?.step == CardCredentialStep.UNKNOWN_OUTCOME -> CardPinManageStage.UNKNOWN_OUTCOME
            view.stage == CardPinManageStage.VERIFY_NEW_PIN_INPUT ||
                view.stage == CardPinManageStage.TAP_VERIFY_NEW_PIN -> CardPinManageStage.UNKNOWN_OUTCOME
            else -> when (view.stage) {
                CardPinManageStage.ENTER_OLD_PIN,
                CardPinManageStage.ENTER_PUK,
                CardPinManageStage.ENTER_NEW_PIN,
                CardPinManageStage.CONFIRM_NEW_PIN,
                CardPinManageStage.TAP_SUBMIT -> CardPinManageStage.CARD_OVERVIEW
                else -> view.stage
            }
        }
        val noticeText = when {
            nextStage == view.stage && !view.waitingForTap -> view.notice
            nextStage == CardPinManageStage.UNKNOWN_OUTCOME -> null
            progress?.mutationRejected == true -> "卡片拒绝了这次操作。请先查看剩余尝试次数。"
            nextStage == CardPinManageStage.CARD_OVERVIEW -> "本次未提交 PIN 变更。已清除本次输入。"
            else -> view.notice
        }
        publish(
            view.copy(
                stage = nextStage,
                waitingForTap = false,
                tapToken = taps,
                pinRevision = view.pinRevision + 1,
                probe = progress?.probe ?: view.probe,
                verifyAttempted = progress?.verifyAttempted ?: view.verifyAttempted,
                unknownCheck = if (view.stage == CardPinManageStage.UNKNOWN_OUTCOME && view.waitingForTap) null else view.unknownCheck,
                notice = noticeText,
            ),
        )
    }

    private fun publishCompleted(result: CardCredentialResult, check: CardCredentialOutcomeCheck? = null) {
        val probe = view.probe?.copy(
            pinBlocked = false,
            supportsPukUnblock = false,
            pinTriesRemaining = result.pinTriesRemaining,
            pukTriesRemaining = result.pukTriesRemaining,
            identityPublicKey = result.identityPublicKey,
            identityFingerprint = result.identityFingerprint,
        )
        publish(view.copy(
            stage = CardPinManageStage.SUCCESS,
            waitingForTap = false,
            tapToken = taps,
            probe = probe,
            unknownCheck = check ?: view.unknownCheck,
            verifyAttempted = check != null || view.verifyAttempted,
            result = result,
            notice = null,
        ))
    }

    internal fun resolvedResetTarget(): ExpectedCardTarget? {
        expectedTarget?.let { return it.copy(key = it.key.copyOf()) }
        val probe = view.probe ?: return null
        val key = probe.identityPublicKey?.takeIf { it.size == 33 } ?: return null
        return ExpectedCardTarget(
            model = probe.model,
            key = key.copyOf(),
            displayName = view.matchedCardLabel
                ?: view.expectedCardLabel
                ?: probe.identityFingerprint?.takeIf { it.isNotBlank() }
                ?: cardSessionLabel(probe.model),
        )
    }

    internal fun hasPendingCredentials(): Boolean =
        runCatching { port?.hasStagedCredentials() == true }.getOrDefault(false)

    internal fun close(): CardPinManagePort? {
        host.checkOwner()
        closed = true
        epoch++
        activeChannel?.close()
        activeChannel = null
        port?.cancel()
        return port.also { port = null }
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier =
        if (hasPendingCredentials() || currentPage == HostPage.CARD_PIN_MANAGE) {
            LifecycleTier.TIER_B_CARD_PIN
        } else {
            LifecycleTier.TIER_C_PUBLIC
        }

    override fun onTierBBackground(currentPage: HostPage) {
        if (currentPage == HostPage.CARD_PIN_MANAGE) clearPendingCredentialsOnBackground()
    }

    override fun detachForTeardown(): SubflowTeardown? =
        close()?.let { handle -> simpleSubflowTeardown({ handle.cancel() }, { handle.close() }) }

    private fun applyFailureToProbe(existing: CardCredentialProbe?, failure: Throwable): CardCredentialProbe? {
        existing ?: return null
        return when (failure) {
            is SessionException.CardWrongPin -> {
                val rem = failure.remaining
                val blocked = rem == 0.toUByte()
                existing.copy(
                    pinTriesRemaining = rem,
                    pinBlocked = blocked,
                    supportsPukUnblock = existing.model == CardModel.KEYCARD4 && blocked,
                )
            }
            is SessionException.CardPinBlocked -> existing.copy(
                pinTriesRemaining = 0.toUByte(),
                pinBlocked = true,
                supportsPukUnblock = existing.model == CardModel.KEYCARD4,
            )
            is SessionException.CardWrongPuk -> existing.copy(pukTriesRemaining = failure.remaining)
            is SessionException.CardPukBlocked -> existing.copy(pukTriesRemaining = 0.toUByte())
            else -> existing
        }
    }

    private fun ready(): Boolean {
        host.checkOwner()
        return !closed && !inFlight && host.available()
    }

    private fun publish(next: CardPinManageView) {
        view = next
        host.publish(next)
    }

    private sealed interface TapOutcome {
        data class Probe(val probe: CardCredentialProbe) : TapOutcome
        data class Submit(val result: CardCredentialResult) : TapOutcome
        data class Checked(val check: CardCredentialOutcomeCheck) : TapOutcome
        data class Verified(val check: CardCredentialOutcomeCheck) : TapOutcome
    }
}

internal fun pinManageError(failure: Throwable, model: CardModel?): String = when (failure) {
    is SessionException.CardWrongPin -> if (failure.remaining == 0.toUByte()) {
        "PIN 不正确，剩余尝试次数已耗尽，卡片 PIN 现已锁定。"
    } else {
        "PIN 不正确，还剩 ${failure.remaining} 次尝试机会（耗尽后卡片将锁定）；临时输入已清除。"
    }
    is SessionException.CardWrongPuk -> if (failure.remaining == 0.toUByte()) {
        "PUK 错误，剩余尝试次数已耗尽，无法再通过 PUK 解锁。"
    } else {
        "PUK 错误，还剩 ${failure.remaining} 次尝试机会；请核对纸质备份。"
    }
    is SessionException.InvalidCardIdentity ->
        "当前贴上的卡片未在本机有效登记，或与前一步核对过的卡不一致。已停止通信，未发送任何凭据。"
    is SessionException.CardAppletUnavailable -> when (model) {
        CardModel.KEYCARD4 -> "没有检测到兼容的 Keycard 芯片应用，连接已关闭。"
        CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
            "没有检测到兼容的 Satochip 芯片应用，连接已关闭。"
        null -> "没有检测到兼容的 Satochip 或 Keycard 芯片应用，连接已关闭。"
    }
    is SessionException -> hostErrorMessage(
        hostErrorFor(failure, cardContext = true),
        model ?: CardModel.SATOCHIP_V0_12,
    )
    else -> "贴卡或通信未能完成，暂存凭据已安全清除，请重试。"
}
