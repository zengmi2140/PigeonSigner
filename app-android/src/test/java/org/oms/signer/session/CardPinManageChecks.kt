package org.oms.signer.session

import kotlinx.coroutines.Dispatchers
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelException
import org.oms.signer.bindings.CardCredentialAction
import org.oms.signer.bindings.CardCredentialOutcomeCheck
import org.oms.signer.bindings.CardCredentialProbe
import org.oms.signer.bindings.CardCredentialProgress
import org.oms.signer.bindings.CardCredentialResult
import org.oms.signer.bindings.CardCredentialStep
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardPinRules
import org.oms.signer.bindings.KeycardIssuer
import org.oms.signer.bindings.SatochipRegistration
import org.oms.signer.bindings.SessionException
import java.io.File

private class ScriptPinChannel : CardChannel {
    var closed = false
    override fun transmit(apdu: ByteArray): ByteArray = throw CardChannelException.Disconnected()
    override fun isConnected(): Boolean = !closed
    override fun setTimeout(timeoutMs: UInt) = Unit
    override fun close() {
        closed = true
    }
}

private class ScriptPinManagePort(
    private val onProbe: () -> CardCredentialProbe,
    private val onSubmit: (CardCredentialAction) -> CardCredentialResult = { action ->
        CardCredentialResult(CardModel.KEYCARD4, action, ByteArray(33) { 2 }, "02020202…02020202", 3u, 5u)
    },
    private val onCheckUnknown: () -> CardCredentialOutcomeCheck = {
        CardCredentialOutcomeCheck(pinBlocked = false, pinTriesRemaining = 3u, pukTriesRemaining = 5u, pinVerified = false)
    },
    private val onVerifyOnce: (ByteArray) -> CardCredentialOutcomeCheck = {
        CardCredentialOutcomeCheck(pinBlocked = false, pinTriesRemaining = 3u, pukTriesRemaining = 5u, pinVerified = true)
    },
) : CardPinManagePort {
    var currentStep = CardCredentialStep.WAITING_FOR_CARD
    var stagedAction: CardCredentialAction? = null
    var clearedCount = 0
    var cancelled = false
    var submitCount = 0
    var verifyCount = 0
    var failPrepareWith: SessionException? = null
    private var currentProbe: CardCredentialProbe? = null
    private var completed: CardCredentialResult? = null
    private var stagedOldPin: ByteArray? = null
    private var stagedPuk: ByteArray? = null
    private var stagedNewPin: ByteArray? = null
    private var stagedVerifyPin: ByteArray? = null

    override fun step(): CardCredentialStep = currentStep

    override fun progress() = CardCredentialProgress(currentStep, currentProbe, completed, false, verifyCount > 0)

    override fun hasStagedCredentials(): Boolean =
        stagedOldPin != null || stagedPuk != null || stagedNewPin != null || stagedVerifyPin != null ||
            currentStep == CardCredentialStep.READY_TO_SUBMIT

    override fun probeCard(channel: CardChannel): CardCredentialProbe {
        val probe = onProbe()
        currentProbe = probe
        currentStep = if (probe.initialized && !probe.pinBlocked && probe.requiresFirstUseRiskConfirmation) {
            CardCredentialStep.CONFIRM_FIRST_USE_RISK
        } else {
            CardCredentialStep.CARD_READY
        }
        return probe
    }

    override fun confirmFirstUseRisk(accepted: Boolean): CardCredentialStep {
        currentStep = if (accepted) CardCredentialStep.CARD_READY else CardCredentialStep.ENDED
        return currentStep
    }

    override fun stageOldPin(oldPin: ByteArray) {
        failPrepareWith?.let { throw it }
        stagedOldPin = oldPin.copyOf()
        stagedPuk = null
        stagedNewPin = null
        stagedAction = CardCredentialAction.CHANGE_PIN
    }

    override fun stagePuk(puk: ByteArray) {
        failPrepareWith?.let { throw it }
        stagedPuk = puk.copyOf()
        stagedOldPin = null
        stagedNewPin = null
        stagedAction = CardCredentialAction.UNBLOCK_PIN
    }

    override fun stageNewPin(newPin: ByteArray) {
        failPrepareWith?.let { throw it }
        if (stagedAction == CardCredentialAction.CHANGE_PIN && stagedOldPin?.contentEquals(newPin) == true) {
            throw SessionException.CardSamePin()
        }
        if (stagedAction == CardCredentialAction.UNBLOCK_PIN && stagedPuk?.copyOf(6)?.contentEquals(newPin) == true) {
            throw SessionException.CardPinMatchesDuressDefault()
        }
        stagedNewPin = newPin.copyOf()
    }

    override fun confirmNewPin(confirmNewPin: ByteArray): CardCredentialStep {
        failPrepareWith?.let { throw it }
        if (stagedNewPin?.contentEquals(confirmNewPin) != true) {
            stagedNewPin = null
            throw SessionException.CardPinRejected()
        }
        currentStep = CardCredentialStep.READY_TO_SUBMIT
        return currentStep
    }

    override fun submitOnCard(channel: CardChannel): CardCredentialResult {
        submitCount++
        val action = stagedAction ?: CardCredentialAction.CHANGE_PIN
        return try {
            val res = onSubmit(action)
            completed = res
            currentStep = CardCredentialStep.COMPLETED
            res
        } catch (err: SessionException.CardPinChangeOutcomeUnknown) {
            currentStep = CardCredentialStep.UNKNOWN_OUTCOME
            throw err
        } catch (err: Exception) {
            currentStep = CardCredentialStep.CARD_READY
            throw err
        }
    }

    override fun checkUnknownOutcomeStatus(channel: CardChannel): CardCredentialOutcomeCheck =
        onCheckUnknown()

    override fun stageVerifyNewPin(candidatePin: ByteArray) {
        stagedVerifyPin = candidatePin.copyOf()
    }

    override fun verifyStagedNewPinOnce(channel: CardChannel): CardCredentialOutcomeCheck {
        verifyCount++
        if (verifyCount > 1) throw SessionException.InvalidState()
        val candidatePin = checkNotNull(stagedVerifyPin) { "verify pin not staged" }
        stagedVerifyPin = null
        val res = onVerifyOnce(candidatePin)
        val probe = checkNotNull(currentProbe)
        completed = CardCredentialResult(
            probe.model, checkNotNull(stagedAction), probe.identityPublicKey, probe.identityFingerprint,
            res.pinTriesRemaining, res.pukTriesRemaining,
        )
        currentStep = CardCredentialStep.COMPLETED
        return res
    }

    override fun clearPendingCredentials(): CardCredentialProgress {
        clearedCount++
        stagedOldPin = null
        stagedPuk = null
        stagedNewPin = null
        stagedVerifyPin = null
        if (currentStep == CardCredentialStep.READY_TO_SUBMIT) {
            stagedAction = null
            currentStep = CardCredentialStep.CARD_READY
        }
        return progress()
    }

    override fun cancel() {
        cancelled = true
        currentStep = CardCredentialStep.ENDED
    }

    override fun close() = Unit
}

private fun testHost(beforeDone: () -> Unit = {}): CardPinManageHost = object : CardPinManageHost {
    override fun checkOwner() = Unit
    override fun available(): Boolean = true
    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        val result = runCatching(work)
        beforeDone()
        done(result)
    }
    override fun publish(view: CardPinManageView) = Unit
}

private fun satochipRules() = CardPinRules(4u, 16u, digitsOnly = false, pukLen = null)
private fun keycardRules() = CardPinRules(6u, 6u, digitsOnly = true, pukLen = 12u)

fun main() {
    // 1. Keypad buffers (4..16 PIN & 12-digit PUK) redact toString and clear on takeValidatedBytes & close.
    val pukBuf = credentialInputBuffer(12, 12)
    "987654321098".forEach { pukBuf.appendDigit(it - '0') }
    check(pukBuf.toString() == "<redacted>")
    check(pukBuf.length == 12)
    val pukBytes = checkNotNull(pukBuf.takeValidatedBytes())
    check(pukBytes.size == 12 && pukBuf.length == 0)
    pukBytes.fill(0)
    pukBuf.close()

    // 2. Corrupted card registry fails closed without starting NFC probe.
    run {
        val flow = CardPinManageFlow(
            readRegistry = { error("registry damaged") },
            host = testHost(),
        )
        flow.start()
        check(flow.view.stage == CardPinManageStage.STOPPED)
        check(flow.view.registryDamaged)
        check(!flow.view.waitingForTap)
        flow.close()
    }

    // 3. Unregistered Satochip 0.12 requires risk gate -> rejects same PIN -> clears arrays on prepare.
    run {
        val port = ScriptPinManagePort(
            onProbe = {
                CardCredentialProbe(
                    model = CardModel.SATOCHIP_V0_12,
                    initialized = true,
                    seeded = true,
                    pinBlocked = false,
                    pinTriesRemaining = 5u,
                    pukTriesRemaining = null,
                    registered = false,
                    identityPublicKey = null,
                    identityFingerprint = null,
                    issuer = null,
                    supportsPukUnblock = false,
                    requiresFirstUseRiskConfirmation = true,
                    pinRules = satochipRules(),
                )
            },
            onSubmit = {
                CardCredentialResult(CardModel.SATOCHIP_V0_12, CardCredentialAction.CHANGE_PIN, ByteArray(33) { 3 }, "03030303…03030303", 5u, null)
            },
        )
        val flow = CardPinManageFlow(
            readRegistry = { CardPinRegistrySnapshot(emptyList()) },
            host = testHost(),
            create = { _, _ -> port },
        )
        flow.start()
        check(flow.view.stage == CardPinManageStage.TAP_IDENTIFY && flow.view.waitingForTap)
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.FIRST_USE_RISK)
        flow.confirmFirstUseRisk(true)
        check(flow.view.stage == CardPinManageStage.ENTER_OLD_PIN)

        val oldArr = "123456".toByteArray()
        check(!flow.submitOldPin(oldArr))
        check(oldArr.all { it == 0.toByte() })
        check(flow.view.stage == CardPinManageStage.ENTER_NEW_PIN)

        // Same PIN rejected locally before moving to CONFIRM_NEW_PIN.
        val sameArr = "123456".toByteArray()
        check(!flow.submitNewPin(sameArr))
        check(sameArr.all { it == 0.toByte() })
        check(flow.view.stage == CardPinManageStage.ENTER_NEW_PIN)

        val newArr = "654321".toByteArray()
        check(!flow.submitNewPin(newArr))
        check(newArr.all { it == 0.toByte() })
        check(flow.view.stage == CardPinManageStage.CONFIRM_NEW_PIN)

        // Mismatched confirmation returns to ENTER_NEW_PIN cleanly.
        val badConfirm = "654322".toByteArray()
        check(!flow.submitConfirmNewPin(badConfirm))
        check(badConfirm.all { it == 0.toByte() })
        check(flow.view.stage == CardPinManageStage.ENTER_NEW_PIN)

        val old2 = "123456".toByteArray()
        val new2 = "654321".toByteArray()
        // Navigate back to ENTER_OLD_PIN if needed? Actually submitNewPin from ENTER_NEW_PIN keeps pendingOldPin until CONFIRM succeeds/clears.
        check(!flow.submitNewPin(new2))
        val confirm = "654321".toByteArray()
        check(flow.submitConfirmNewPin(confirm))
        check(confirm.all { it == 0.toByte() })
        old2.fill(0)
        check(flow.view.stage == CardPinManageStage.TAP_SUBMIT && flow.view.waitingForTap)
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.SUCCESS)
        check(port.submitCount == 1)
        flow.close()
    }

    // 4. Keycard PIN blocked: PUK unblock rejects new_pin == puk[..6], enters UnknownOutcome on loss,
    //    never retries automatically, allows read-only check & one single verify.
    run {
        lateinit var flow: CardPinManageFlow
        lateinit var port: ScriptPinManagePort
        var failCheck = true
        port = ScriptPinManagePort(
            onProbe = {
                CardCredentialProbe(
                    model = CardModel.KEYCARD4,
                    initialized = true,
                    seeded = true,
                    pinBlocked = true,
                    pinTriesRemaining = 0u,
                    pukTriesRemaining = 5u,
                    registered = true,
                    identityPublicKey = ByteArray(33) { 2 },
                    identityFingerprint = "02020202…02020202",
                    issuer = KeycardIssuer.PRODUCTION,
                    supportsPukUnblock = true,
                    requiresFirstUseRiskConfirmation = false,
                    pinRules = keycardRules(),
                )
            },
            onSubmit = {
                port.currentStep = CardCredentialStep.UNKNOWN_OUTCOME
                flow.clearPendingCredentialsOnBackground()
                check(flow.view.stage == CardPinManageStage.UNKNOWN_OUTCOME)
                throw SessionException.CardPinChangeOutcomeUnknown()
            },
            onCheckUnknown = {
                if (failCheck) throw SessionException.InvalidCardIdentity()
                CardCredentialOutcomeCheck(false, 3u, 5u, false)
            },
        )
        flow = CardPinManageFlow(
            readRegistry = {
                CardPinRegistrySnapshot(
                    listOf(CardIdentityRecord(ByteArray(33) { 2 }, CardIdentityRecordSource.NFC_SETUP, CardModel.KEYCARD4, "我的主卡")),
                )
            },
            host = testHost(),
            create = { _, _ -> port },
        )
        flow.start()
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.CARD_OVERVIEW)
        check(flow.view.matchedCardLabel == "我的主卡")
        flow.startUnblockPin()
        check(flow.view.stage == CardPinManageStage.ENTER_PUK)
        check(!flow.submitPuk("987654321098".toByteArray()))
        check(flow.view.stage == CardPinManageStage.ENTER_NEW_PIN)
        // Conflict with puk[..6] = 987654 refused locally.
        check(!flow.submitNewPin("987654".toByteArray()))
        check(flow.view.stage == CardPinManageStage.ENTER_NEW_PIN)
        check(!flow.submitNewPin("654321".toByteArray()))
        check(flow.submitConfirmNewPin("654321".toByteArray()))
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.UNKNOWN_OUTCOME)
        check(!flow.view.waitingForTap)
        flow.startVerifyNewPinEntry()
        check(flow.view.stage == CardPinManageStage.UNKNOWN_OUTCOME)

        flow.startUnknownCheckTap()
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.UNKNOWN_OUTCOME && flow.view.unknownCheck == null)
        failCheck = false

        // Read-only check
        flow.startUnknownCheckTap()
        check(flow.view.waitingForTap)
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.UNKNOWN_OUTCOME && flow.view.unknownCheck?.pinTriesRemaining == 3.toUByte())

        // Single verify consumes one-shot attempt and completes
        flow.startVerifyNewPinEntry()
        check(flow.view.stage == CardPinManageStage.VERIFY_NEW_PIN_INPUT)
        check(flow.submitVerifyNewPin("654321".toByteArray()))
        check(flow.view.stage == CardPinManageStage.TAP_VERIFY_NEW_PIN)
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.SUCCESS)
        check(port.verifyCount == 1)
        flow.close()
    }

    // 5. Tier B background wipe in CardPinManageFlow clears pending Kotlin & Rust state and returns to CARD_OVERVIEW.
    run {
        lateinit var flow: CardPinManageFlow
        var interruptBeforeCallback = false
        val port = ScriptPinManagePort(
            onProbe = {
                CardCredentialProbe(
                    model = CardModel.SATOCHIP_V0_16,
                    initialized = true,
                    seeded = true,
                    pinBlocked = false,
                    pinTriesRemaining = 5u,
                    pukTriesRemaining = null,
                    registered = true,
                    identityPublicKey = ByteArray(33) { 4 },
                    identityFingerprint = "04040404…04040404",
                    issuer = null,
                    supportsPukUnblock = false,
                    requiresFirstUseRiskConfirmation = false,
                    pinRules = satochipRules(),
                )
            },
        )
        flow = CardPinManageFlow(
            readRegistry = { CardPinRegistrySnapshot(emptyList()) },
            host = testHost {
                if (interruptBeforeCallback) {
                    flow.onTapCancelled()
                    check(flow.view.stage == CardPinManageStage.SUCCESS)
                }
            },
            create = { _, _ -> port },
        )
        flow.start()
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        flow.startChangePin()
        flow.submitOldPin("123456".toByteArray())
        flow.submitNewPin("654321".toByteArray())
        val revBefore = flow.view.pinRevision
        check(flow.submitConfirmNewPin("654321".toByteArray()))
        check(flow.hasPendingCredentials())
        flow.clearPendingCredentialsOnBackground()
        check(!flow.hasPendingCredentials())
        check(port.clearedCount > 0)
        check(flow.view.stage == CardPinManageStage.CARD_OVERVIEW)
        check(!flow.view.waitingForTap)
        check(flow.view.pinRevision > revBefore)
        check(flow.view.notice?.contains("本次未提交") == true)

        flow.startChangePin()
        flow.submitOldPin("123456".toByteArray())
        flow.submitNewPin("654321".toByteArray())
        check(flow.submitConfirmNewPin("654321".toByteArray()))
        interruptBeforeCallback = true
        flow.onChannel(ScriptPinChannel(), flow.view.tapToken)
        check(flow.view.stage == CardPinManageStage.SUCCESS)
        check(port.submitCount == 1)
        flow.close()
    }

    // 6. SessionController treats HostPage.CARD_PIN_MANAGE as Tier B and preserves :session on background.
    run {
        val dir = java.nio.file.Files.createTempDirectory("oms-pin-manage-check-").toFile()
        try {
            val registry = CardIdentityRegistry(
                file = object : RegistryFile {
                    private var data: ByteArray? = null
                    override fun read(): ByteArray? = data
                    override fun write(bytes: ByteArray) { data = bytes }
                    override fun reset(bytes: ByteArray) { data = bytes }
                },
                crypto = TestCardIdentityCrypto(),
            )
            var exits = 0
            val controller = SessionController(
                guideComplete = true,
                dispatcher = Dispatchers.Unconfined,
                exitProcess = { exits++ },
                keycardRegistry = registry,
            )
            controller.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
            controller.restoreCardActions(null, identified = false)
            controller.beginCardPinManage()
            check(controller.state.value.page == HostPage.CARD_PIN_MANAGE)
            check(controller.currentLifecycleTier() == LifecycleTier.TIER_B_CARD_PIN)
            controller.background()
            check(exits == 0)
            check(controller.state.value.page == HostPage.CARD_PIN_MANAGE)
            controller.leaveCardPinManage()
            check(controller.state.value.page == HostPage.CARD_ACTIONS)
            controller.endSession()
            val unusedFile = File(dir, "unused")
            check(!unusedFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // 7. New HostError copy checks satisfy forbidden word & formatting constraints.
    val newErrors = listOf(
        HostError.CARD_WRONG_PUK,
        HostError.CARD_PUK_BLOCKED,
        HostError.CARD_PIN_NOT_BLOCKED,
        HostError.CARD_SAME_PIN,
        HostError.CARD_PIN_MATCHES_DURESS_DEFAULT,
        HostError.CARD_INVALID_PUK,
        HostError.CARD_FIRST_USE_RISK_REQUIRED,
        HostError.CARD_PIN_CHANGE_OUTCOME_UNKNOWN,
    )
    for (err in newErrors) {
        val msg = hostErrorMessage(err, CardModel.KEYCARD4)
        check(msg.isNotBlank())
        check(listOf("胁迫", "隐藏钱包", "真钱包", "链码异常").none(msg::contains))
        check(!Regex("(?i)\\b0x[0-9a-f]{2,}\\b").containsMatchIn(msg))
        check(!Regex("\\b[0-9]+\\s*(次|tries)\\b").containsMatchIn(msg))
    }

    println("PASS: cross-family card PIN/PUK management checks")
}
