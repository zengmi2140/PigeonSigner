package org.oms.signer.session

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.CardCredentialAction
import org.oms.signer.bindings.CardCredentialOutcomeCheck
import org.oms.signer.bindings.CardCredentialProbe
import org.oms.signer.bindings.CardCredentialResult
import org.oms.signer.bindings.CardCredentialSession
import org.oms.signer.bindings.CardCredentialStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.SessionException
import java.security.MessageDigest

internal interface CardPinManagePort : AutoCloseable {
    fun step(): CardCredentialStep
    fun probeCard(channel: CardChannel): CardCredentialProbe
    fun confirmFirstUseRisk(accepted: Boolean): CardCredentialStep
    fun prepareChangePin(oldPin: ByteArray, newPin: ByteArray, confirmNewPin: ByteArray): CardCredentialStep
    fun prepareUnblockPin(puk: ByteArray, newPin: ByteArray, confirmNewPin: ByteArray): CardCredentialStep
    fun submitOnCard(channel: CardChannel): CardCredentialResult
    fun checkUnknownOutcomeStatus(channel: CardChannel): CardCredentialOutcomeCheck
    fun verifyNewPinOnce(channel: CardChannel, candidatePin: ByteArray): CardCredentialOutcomeCheck
    fun clearPendingCredentials()
    fun cancel()
}

internal class FfiCardPinManagePort(
    satochipRegistered: List<SatochipRegistration>,
    keycardRegistered: List<ByteArray>,
    useTestCa: Boolean = false,
) : CardPinManagePort {
    private val session = CardCredentialSession(satochipRegistered, keycardRegistered, useTestCa)

    override fun step(): CardCredentialStep = session.step()

    override fun probeCard(channel: CardChannel): CardCredentialProbe =
        CardChannelAdapter(channel).use { session.probeCard(it) }

    override fun confirmFirstUseRisk(accepted: Boolean): CardCredentialStep =
        session.confirmFirstUseRisk(accepted)

    override fun prepareChangePin(
        oldPin: ByteArray,
        newPin: ByteArray,
        confirmNewPin: ByteArray,
    ): CardCredentialStep = session.prepareChangePin(oldPin, newPin, confirmNewPin)

    override fun prepareUnblockPin(
        puk: ByteArray,
        newPin: ByteArray,
        confirmNewPin: ByteArray,
    ): CardCredentialStep = session.prepareUnblockPin(puk, newPin, confirmNewPin)

    override fun submitOnCard(channel: CardChannel): CardCredentialResult =
        CardChannelAdapter(channel).use { session.submitOnCard(it) }

    override fun checkUnknownOutcomeStatus(channel: CardChannel): CardCredentialOutcomeCheck =
        CardChannelAdapter(channel).use { session.checkUnknownOutcomeStatus(it) }

    override fun verifyNewPinOnce(channel: CardChannel, candidatePin: ByteArray): CardCredentialOutcomeCheck =
        CardChannelAdapter(channel).use { session.verifyNewPinOnce(it, candidatePin) }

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
    val registryDamaged: Boolean = false,
    val notice: String? = null,
    val unknownCheck: CardCredentialOutcomeCheck? = null,
    val verifyAttempted: Boolean = false,
    val result: CardCredentialResult? = null,
)

/**
 * Coordinates cross-family PIN change and Keycard PUK unblock in `:session`.
 * Never places PIN or PUK bytes in Compose/view state or `String` values; all
 * transient buffers live only as wipeable `ByteArray`s zeroed in `try/finally`
 * when handed to Rust or wiped on Tier B background/focus-loss events.
 */
class CardPinManageFlow internal constructor(
    private val readRegistry: () -> CardPinRegistrySnapshot,
    private val host: CardPinManageHost,
    private val create: (List<SatochipRegistration>, List<ByteArray>) -> CardPinManagePort = { sato, kc ->
        FfiCardPinManagePort(sato, kc)
    },
) : SessionSubflow {
    var view = CardPinManageView()
        private set

    private var port: CardPinManagePort? = null
    private var registry: CardPinRegistrySnapshot? = null
    private var activeChannel: CardChannel? = null
    private var pendingOldPin: ByteArray? = null
    private var pendingPuk: ByteArray? = null
    private var pendingNewPin: ByteArray? = null
    private var pendingVerifyPin: ByteArray? = null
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
        registry = snapshot
        port = create(snapshot.satochipRegistrations(), snapshot.keycardKeys())
        closed = false
        firstUseRiskAccepted = false
        epoch++
        taps++
        publish(
            CardPinManageView(
                stage = CardPinManageStage.TAP_IDENTIFY,
                waitingForTap = true,
                tapToken = taps,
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
            clearStagingBuffers()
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
                clearStagingBuffers()
                publish(
                    view.copy(
                        stage = CardPinManageStage.ENTER_OLD_PIN,
                        selectedAction = CardCredentialAction.CHANGE_PIN,
                        pinRevision = view.pinRevision + 1,
                        notice = null,
                    ),
                )
            } else {
                clearStagingBuffers()
                publish(
                    view.copy(
                        stage = CardPinManageStage.STOPPED,
                        waitingForTap = false,
                        notice = "已取消未登记卡的首次 PIN 修改，未发送任何凭据。",
                    ),
                )
            }
        } catch (failure: Exception) {
            clearStagingBuffers()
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
        clearStagingBuffers()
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
        if (!ready() || view.stage != CardPinManageStage.ENTER_OLD_PIN) {
            bytes.fill(0)
            return false
        }
        val probe = view.probe
        if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
            bytes.fill(0)
            publish(view.copy(pinRevision = view.pinRevision + 1, notice = "当前 PIN 长度不符合卡片规则，请重新输入。"))
            return false
        }
        wipeArray(pendingOldPin)
        pendingOldPin = bytes.copyOf()
        bytes.fill(0)
        publish(
            view.copy(
                stage = CardPinManageStage.ENTER_NEW_PIN,
                pinRevision = view.pinRevision + 1,
                notice = null,
            ),
        )
        return false
    }

    fun submitPuk(bytes: ByteArray): Boolean {
        if (!ready() || view.stage != CardPinManageStage.ENTER_PUK) {
            bytes.fill(0)
            return false
        }
        if (bytes.size != 12) {
            bytes.fill(0)
            publish(view.copy(pinRevision = view.pinRevision + 1, notice = "请输入完整的 12 位数字 PUK。"))
            return false
        }
        wipeArray(pendingPuk)
        pendingPuk = bytes.copyOf()
        bytes.fill(0)
        publish(
            view.copy(
                stage = CardPinManageStage.ENTER_NEW_PIN,
                pinRevision = view.pinRevision + 1,
                notice = null,
            ),
        )
        return false
    }

    fun submitNewPin(bytes: ByteArray): Boolean {
        if (!ready() || view.stage != CardPinManageStage.ENTER_NEW_PIN) {
            bytes.fill(0)
            return false
        }
        val probe = view.probe
        if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
            bytes.fill(0)
            publish(view.copy(pinRevision = view.pinRevision + 1, notice = "新 PIN 长度不符合卡片规则，请重新输入。"))
            return false
        }
        if (view.selectedAction == CardCredentialAction.CHANGE_PIN) {
            val old = pendingOldPin
            if (old != null && MessageDigest.isEqual(old, bytes)) {
                bytes.fill(0)
                publish(
                    view.copy(
                        pinRevision = view.pinRevision + 1,
                        notice = "新 PIN 不能与当前 PIN 相同，请更换其他 PIN。",
                    ),
                )
                return false
            }
        }
        if (view.selectedAction == CardCredentialAction.UNBLOCK_PIN) {
            val puk = pendingPuk
            if (puk != null && puk.size >= 6) {
                val prefix = puk.copyOf(6)
                val collides = try {
                    MessageDigest.isEqual(prefix, bytes)
                } finally {
                    prefix.fill(0)
                }
                if (collides) {
                    bytes.fill(0)
                    publish(
                        view.copy(
                            pinRevision = view.pinRevision + 1,
                            notice = "新 PIN 不能与当前 12 位 PUK 的前 6 位相同，请更换其他 6 位数字。",
                        ),
                    )
                    return false
                }
            }
        }
        wipeArray(pendingNewPin)
        pendingNewPin = bytes.copyOf()
        bytes.fill(0)
        publish(
            view.copy(
                stage = CardPinManageStage.CONFIRM_NEW_PIN,
                pinRevision = view.pinRevision + 1,
                notice = null,
            ),
        )
        return false
    }

    fun submitConfirmNewPin(bytes: ByteArray): Boolean {
        if (!ready() || view.stage != CardPinManageStage.CONFIRM_NEW_PIN) {
            bytes.fill(0)
            return false
        }
        val current = port ?: run {
            bytes.fill(0)
            clearStagingBuffers()
            return false
        }
        val action = view.selectedAction
        val old = pendingOldPin
        val puk = pendingPuk
        val candidate = pendingNewPin
        var preserveFirstFactor = false
        return try {
            when {
                action == CardCredentialAction.CHANGE_PIN && old != null && candidate != null -> {
                    current.prepareChangePin(old, candidate, bytes)
                }
                action == CardCredentialAction.UNBLOCK_PIN && puk != null && candidate != null -> {
                    current.prepareUnblockPin(puk, candidate, bytes)
                }
                else -> {
                    publish(
                        view.copy(
                            stage = CardPinManageStage.CARD_OVERVIEW,
                            pinRevision = view.pinRevision + 1,
                            notice = "凭据状态已重置，请重新开始输入。",
                        ),
                    )
                    return false
                }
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
            true
        } catch (failure: SessionException.CardPinRejected) {
            preserveFirstFactor = true
            wipeArray(pendingNewPin)
            pendingNewPin = null
            publish(
                view.copy(
                    stage = CardPinManageStage.ENTER_NEW_PIN,
                    waitingForTap = false,
                    pinRevision = view.pinRevision + 1,
                    notice = "两次输入的新 PIN 不一致，已清零重填；请重新输入新 PIN。",
                ),
            )
            false
        } catch (failure: Exception) {
            publish(
                view.copy(
                    stage = CardPinManageStage.CARD_OVERVIEW,
                    waitingForTap = false,
                    pinRevision = view.pinRevision + 1,
                    notice = pinManageError(failure, view.probe?.model),
                ),
            )
            false
        } finally {
            bytes.fill(0)
            if (!preserveFirstFactor) {
                clearStagingBuffers()
            }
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
        if (view.verifyAttempted) return
        val probe = view.probe ?: return
        if (probe.identityPublicKey == null) return
        wipeArray(pendingVerifyPin)
        pendingVerifyPin = null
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
        if (!ready() || view.stage != CardPinManageStage.VERIFY_NEW_PIN_INPUT) {
            bytes.fill(0)
            return false
        }
        val probe = view.probe
        if (probe == null || bytes.size !in probe.pinRules.minLen.toInt()..probe.pinRules.maxLen.toInt()) {
            bytes.fill(0)
            publish(view.copy(pinRevision = view.pinRevision + 1, notice = "PIN 长度不符合卡片规则，请重新输入。"))
            return false
        }
        wipeArray(pendingVerifyPin)
        pendingVerifyPin = bytes.copyOf()
        bytes.fill(0)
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
                            TapOutcome.Probe(current.probeCard(channel))
                        }
                        CardPinManageStage.TAP_SUBMIT -> {
                            TapOutcome.Submit(current.submitOnCard(channel))
                        }
                        CardPinManageStage.UNKNOWN_OUTCOME -> {
                            check(modeAtTap == PendingUnknownTapMode.CHECK_STATUS)
                            TapOutcome.Checked(current.checkUnknownOutcomeStatus(channel))
                        }
                        CardPinManageStage.TAP_VERIFY_NEW_PIN -> {
                            val candidate = checkNotNull(pendingVerifyPin) { "verify pin missing" }
                            try {
                                TapOutcome.Verified(current.verifyNewPinOnce(channel, candidate))
                            } finally {
                                candidate.fill(0)
                                pendingVerifyPin = null
                            }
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
                    val label = registry?.findLabel(value.probe.model, value.probe.identityPublicKey)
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
                            notice = null,
                        ),
                    )
                }
                is TapOutcome.Submit -> {
                    val existing = view.probe
                    val updatedProbe = existing?.copy(
                        pinBlocked = false,
                        supportsPukUnblock = false,
                        pinTriesRemaining = value.result.pinTriesRemaining ?: existing.pinTriesRemaining,
                        pukTriesRemaining = value.result.pukTriesRemaining ?: existing.pukTriesRemaining,
                        identityPublicKey = value.result.identityPublicKey ?: existing.identityPublicKey,
                        identityFingerprint = value.result.identityFingerprint ?: existing.identityFingerprint,
                    )
                    publish(
                        view.copy(
                            stage = CardPinManageStage.SUCCESS,
                            waitingForTap = false,
                            probe = updatedProbe,
                            result = value.result,
                            notice = null,
                        ),
                    )
                }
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
                        append("。如无法确定刚提交的新 PIN 是否生效，可执行一次单次验证。")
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
                    val existing = view.probe
                    val act = view.selectedAction ?: CardCredentialAction.CHANGE_PIN
                    val res = CardCredentialResult(
                        model = existing?.model ?: CardModel.SATOCHIP_V0_12,
                        action = act,
                        identityPublicKey = existing?.identityPublicKey,
                        identityFingerprint = existing?.identityFingerprint,
                        pinTriesRemaining = value.check.pinTriesRemaining,
                        pukTriesRemaining = value.check.pukTriesRemaining,
                    )
                    publish(
                        view.copy(
                            stage = CardPinManageStage.SUCCESS,
                            waitingForTap = false,
                            verifyAttempted = true,
                            unknownCheck = value.check,
                            result = res,
                            notice = null,
                        ),
                    )
                }
            }
        }.onFailure { failure ->
            val currentPort = port
            val rustStep = runCatching { currentPort?.step() }.getOrNull()
            if (stageAtTap == CardPinManageStage.TAP_SUBMIT &&
                (failure is SessionException.CardPinChangeOutcomeUnknown || rustStep == CardCredentialStep.UNKNOWN_OUTCOME)
            ) {
                pendingUnknownTapMode = null
                publish(
                    view.copy(
                        stage = CardPinManageStage.UNKNOWN_OUTCOME,
                        waitingForTap = false,
                        notice = pinManageError(SessionException.CardPinChangeOutcomeUnknown(), view.probe?.model),
                    ),
                )
                return@onFailure
            }
            if (stageAtTap == CardPinManageStage.TAP_VERIFY_NEW_PIN) {
                pendingUnknownTapMode = null
                val existing = view.probe
                val updated = applyFailureToProbe(existing, failure)
                publish(
                    view.copy(
                        stage = CardPinManageStage.UNKNOWN_OUTCOME,
                        waitingForTap = false,
                        verifyAttempted = true,
                        probe = updated,
                        notice = pinManageError(failure, existing?.model),
                    ),
                )
                return@onFailure
            }
            if (stageAtTap == CardPinManageStage.TAP_IDENTIFY) {
                publish(
                    view.copy(
                        stage = CardPinManageStage.TAP_IDENTIFY,
                        waitingForTap = false,
                        notice = pinManageError(failure, null),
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
        epoch++
        activeChannel?.close()
        activeChannel = null
        clearStagingBuffers()
        port?.clearPendingCredentials()
        pendingUnknownTapMode = null
        taps++
        val rustStep = runCatching { port?.step() }.getOrNull()
        val nextStage = when {
            rustStep == CardCredentialStep.UNKNOWN_OUTCOME ||
                view.stage == CardPinManageStage.UNKNOWN_OUTCOME ||
                view.stage == CardPinManageStage.TAP_VERIFY_NEW_PIN -> CardPinManageStage.UNKNOWN_OUTCOME
            view.stage == CardPinManageStage.TAP_IDENTIFY -> CardPinManageStage.TAP_IDENTIFY
            else -> CardPinManageStage.CARD_OVERVIEW
        }
        val msg = if (nextStage == CardPinManageStage.UNKNOWN_OUTCOME) {
            "贴卡已取消，结果未知或尚待验证，不会自动重发。请只读检查或进行单次验证。"
        } else {
            "贴卡已取消，暂存凭据已安全清零。"
        }
        publish(
            view.copy(
                stage = nextStage,
                waitingForTap = false,
                tapToken = taps,
                pinRevision = view.pinRevision + 1,
                notice = msg,
            ),
        )
    }

    /** Returns true if handled locally (stepped back safely), false if caller should exit the flow. */
    fun back(): Boolean {
        host.checkOwner()
        if (closed || inFlight) return false
        clearStagingBuffers()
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
            CardPinManageStage.TAP_IDENTIFY,
            CardPinManageStage.CARD_OVERVIEW,
            CardPinManageStage.UNKNOWN_OUTCOME,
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
        epoch++
        activeChannel?.close()
        activeChannel = null
        clearStagingBuffers()
        port?.clearPendingCredentials()
        pendingUnknownTapMode = null
        taps++
        val nextStage = when (view.stage) {
            CardPinManageStage.ENTER_OLD_PIN,
            CardPinManageStage.ENTER_PUK,
            CardPinManageStage.ENTER_NEW_PIN,
            CardPinManageStage.CONFIRM_NEW_PIN,
            CardPinManageStage.TAP_SUBMIT -> CardPinManageStage.CARD_OVERVIEW
            CardPinManageStage.VERIFY_NEW_PIN_INPUT,
            CardPinManageStage.TAP_VERIFY_NEW_PIN -> CardPinManageStage.UNKNOWN_OUTCOME
            else -> view.stage
        }
        val clearedInput = nextStage != view.stage || view.waitingForTap
        val noticeText = when {
            nextStage == CardPinManageStage.UNKNOWN_OUTCOME && view.stage != CardPinManageStage.UNKNOWN_OUTCOME ->
                "应用进入后台或失去焦点，已清除待验证输入，请重新核对状态。"
            nextStage == CardPinManageStage.CARD_OVERVIEW && view.stage != CardPinManageStage.CARD_OVERVIEW ->
                "应用进入后台或失去焦点，已清除刚才输入的 PIN / PUK（卡片未被修改）。请重新输入后再提交。"
            else -> view.notice
        }
        publish(
            view.copy(
                stage = nextStage,
                waitingForTap = false,
                tapToken = taps,
                pinRevision = view.pinRevision + 1,
                notice = if (clearedInput) noticeText else view.notice,
            ),
        )
    }

    internal fun hasPendingCredentials(): Boolean =
        pendingOldPin != null ||
            pendingPuk != null ||
            pendingNewPin != null ||
            pendingVerifyPin != null ||
            runCatching { port?.step() == CardCredentialStep.READY_TO_SUBMIT }.getOrDefault(false)

    internal fun close(): CardPinManagePort? {
        host.checkOwner()
        closed = true
        epoch++
        activeChannel?.close()
        activeChannel = null
        clearStagingBuffers()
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

    private fun clearStagingBuffers() {
        wipeArray(pendingOldPin)
        pendingOldPin = null
        wipeArray(pendingPuk)
        pendingPuk = null
        wipeArray(pendingNewPin)
        pendingNewPin = null
        wipeArray(pendingVerifyPin)
        pendingVerifyPin = null
    }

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

private fun wipeArray(bytes: ByteArray?) {
    bytes?.fill(0)
}

internal fun pinManageError(failure: Throwable, model: CardModel?): String = when (failure) {
    is SessionException.CardWrongPin -> if (failure.remaining == 0.toUByte()) {
        "PIN 不正确，剩余尝试次数已耗尽，卡片 PIN 现已锁定。"
    } else {
        "PIN 不正确，还剩 ${failure.remaining} 次尝试机会（耗尽后卡片将锁定）；临时输入已清除。"
    }
    is SessionException.CardWrongPuk -> if (failure.remaining == 0.toUByte()) {
        "PUK 解锁码错误，PUK 剩余次数已耗尽，无法再通过 PUK 解锁。"
    } else {
        "PUK 解锁码错误，PUK 还剩 ${failure.remaining} 次尝试；请核对纸质备份。"
    }
    is SessionException.InvalidCardIdentity ->
        "当前贴上的卡片未在本机有效登记，或与前一步核对过的卡不一致。已停止通信，未发送任何凭据。"
    is SessionException.CardAppletUnavailable ->
        "没有检测到兼容的 Satochip 或 Keycard 芯片应用，连接已关闭。"
    is SessionException -> hostErrorMessage(
        hostErrorFor(failure, cardContext = true),
        model ?: CardModel.SATOCHIP_V0_12,
    )
    else -> "贴卡或通信未能完成，暂存凭据已安全清除，请重试。"
}
