package org.oms.signer.session

import org.oms.signer.i18n.CardText
import org.oms.signer.R

import org.oms.signer.bindings.CardChannel
import org.oms.signer.bindings.CardChannelAdapter
import org.oms.signer.bindings.KeycardIdentitySetup
import org.oms.signer.bindings.KeycardSetupStatus
import org.oms.signer.bindings.verifyKeycardSetup

internal interface KeycardSetupPort : AutoCloseable {
    fun certificate(): ByteArray
    fun confirm()
    fun attempted(): Boolean
    fun write(channel: CardChannel): KeycardSetupStatus
    fun cancel()
}

internal class FfiKeycardSetupPort : KeycardSetupPort {
    private val setup = KeycardIdentitySetup()
    override fun certificate() = setup.certificate()
    override fun confirm() = setup.confirm()
    override fun attempted() = setup.attempted()
    override fun write(channel: CardChannel) = CardChannelAdapter(channel).use { setup.write(it) }
    override fun cancel() = setup.cancel()
    override fun close() = setup.close()
}

internal interface KeycardSetupHost {
    fun checkOwner()
    fun available(): Boolean
    fun beginSecretSession()
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
    fun publish(view: KeycardSetupView)
    fun onIdentityReady(identityKey: ByteArray, status: KeycardSetupStatus): Boolean = false
}

enum class KeycardSetupStage { WARNING, PENDING, WAIT_WRITE, WAIT_RECOVERY, REVIEW, SUCCESS, STOPPED }

data class KeycardSetupView(
    val stage: KeycardSetupStage = KeycardSetupStage.WARNING,
    val waitingForTap: Boolean = false,
    val tapToken: Long = 0,
    val oldSettings: Boolean = false,
    val notice: String? = null,
)

/** UI coordinates an explicit write and durable public recovery marker. */
class KeycardSetupFlow internal constructor(
    private val registry: CardIdentityRegistry,
    private val journal: KeycardSetupJournal,
    private val host: KeycardSetupHost,
    private val create: () -> KeycardSetupPort = { FfiKeycardSetupPort() },
    private val verify: (CardChannel, ByteArray) -> KeycardSetupStatus = { channel, certificate ->
        CardChannelAdapter(channel).use { verifyKeycardSetup(it, certificate) }
    },
) : SessionSubflow {
    var view = KeycardSetupView()
        private set
    private var setup: KeycardSetupPort? = null
    private var certificate: ByteArray? = null
    private var activeChannel: CardChannel? = null
    private var epoch = 0L
    private var taps = 0L
    private var closed = true
    private var inFlight = false

    fun start() {
        host.checkOwner()
        if (!closed) return
        closed = false
        epoch++
        try {
            certificate = journal.read()
            publish(KeycardSetupView(stage = if (certificate == null) KeycardSetupStage.WARNING else KeycardSetupStage.PENDING))
        } catch (_: Exception) {
            publish(KeycardSetupView(stage = KeycardSetupStage.STOPPED,
                notice = CardText.get(R.string.card_manage_pending_unreadable)))
        }
    }

    fun confirmWrite() {
        if (!ready() || view.stage != KeycardSetupStage.WARNING) return
        host.beginSecretSession()
        var current: KeycardSetupPort? = null
        var publicCertificate: ByteArray? = null
        try {
            current = create()
            setup = current
            publicCertificate = current.certificate()
            journal.begin(publicCertificate)
            certificate = publicCertificate
            current.confirm()
            wait(KeycardSetupStage.WAIT_WRITE)
        } catch (_: Exception) {
            current?.cancel()
            current?.close()
            setup = null
            if (publicCertificate != null) runCatching { journal.clear(publicCertificate) }
            certificate = runCatching { journal.read() }.getOrNull()
            publish(view.copy(stage = KeycardSetupStage.STOPPED,
                notice = CardText.get(R.string.card_manage_preparation_failed)))
        }
    }

    fun checkPending() {
        if (!ready() || view.stage != KeycardSetupStage.PENDING || certificate == null) return
        host.beginSecretSession()
        wait(KeycardSetupStage.WAIT_RECOVERY)
    }

    private fun wait(stage: KeycardSetupStage) {
        taps++
        publish(view.copy(stage = stage, waitingForTap = true, tapToken = taps, notice = null))
    }

    fun onChannel(channel: CardChannel, token: Long) {
        host.checkOwner()
        if (!ready() || !view.waitingForTap || token != view.tapToken) { channel.close(); return }
        val current = setup
        val expected = certificate?.copyOf() ?: run { channel.close(); return }
        val writing = view.stage == KeycardSetupStage.WAIT_WRITE
        if (writing && current == null) { channel.close(); return }
        val started = epoch
        activeChannel = channel
        inFlight = true
        publish(view.copy(waitingForTap = false))
        host.run(work = {
            try { if (writing) requireNotNull(current).write(channel) else verify(channel, expected) }
            finally { channel.close() }
        }) { result ->
            if (activeChannel === channel) activeChannel = null
            inFlight = false
            if (closed || epoch != started) return@run
            result.onSuccess { status ->
                current?.close()
                if (setup === current) setup = null
                val hasOldSettings = status.initialized || status.hasWallet
                if (!hasOldSettings) {
                    val key = expected.copyOfRange(0, 33)
                    val saved = runCatching {
                        if (registry.read().none { it.key.contentEquals(key) }) {
                            registry.addFromNfc(key, null)
                        }
                        journal.clear(expected)
                        certificate = null
                    }.isSuccess
                    if (saved) {
                        if (!host.onIdentityReady(key, status)) {
                            publish(view.copy(stage = KeycardSetupStage.SUCCESS, oldSettings = false, notice = null))
                        }
                    } else {
                        publish(view.copy(stage = KeycardSetupStage.PENDING,
                            notice = CardText.get(R.string.card_manage_save_incomplete)))
                    }
                } else {
                    publish(view.copy(stage = KeycardSetupStage.REVIEW,
                        oldSettings = true, notice = null))
                }
            }.onFailure {
                val attempted = current?.attempted() == true
                current?.cancel()
                current?.close()
                if (setup === current) setup = null
                if (writing && !attempted && runCatching { journal.clear(expected) }.isSuccess) {
                    certificate = null
                    publish(view.copy(stage = KeycardSetupStage.STOPPED,
                        notice = CardText.get(R.string.card_manage_identity_pending)))
                } else {
                    publish(view.copy(stage = KeycardSetupStage.PENDING,
                        notice = CardText.get(R.string.card_manage_write_pending)))
                }
            }
        }
    }

    fun confirmRegistration(label: String? = null) {
        if (!ready() || view.stage != KeycardSetupStage.REVIEW) return
        val normalized = if (label == null) null else normalizeCardLabel(label) ?: run {
            publish(view.copy(notice = CardText.get(R.string.card_manage_invalid_name, CARD_LABEL_MAX_LENGTH)))
            return
        }
        val expected = certificate ?: return
        try {
            val key = expected.copyOfRange(0, 33)
            if (registry.read().none { it.key.contentEquals(key) }) {
                registry.addFromNfc(key, normalized)
            }
            journal.clear(expected)
            certificate = null
            publish(view.copy(stage = KeycardSetupStage.SUCCESS, notice = null))
        } catch (_: Exception) {
            publish(view.copy(stage = KeycardSetupStage.PENDING,
                notice = CardText.get(R.string.card_manage_save_failed)))
        }
    }

    fun onTapCancelled() {
        host.checkOwner()
        if (closed || !(view.waitingForTap || inFlight)) return
        epoch++
        setup?.cancel()
        activeChannel?.close()
        val expected = certificate
        if (expected != null && setup?.attempted() == false && runCatching { journal.clear(expected) }.isSuccess) {
            certificate = null
            publish(view.copy(stage = KeycardSetupStage.STOPPED, waitingForTap = false,
                notice = CardText.get(R.string.card_manage_identity_not_sent)))
        } else {
            publish(view.copy(stage = KeycardSetupStage.PENDING, waitingForTap = false,
                notice = CardText.get(R.string.card_manage_write_read_only)))
        }
    }

    internal fun hasSecretMaterial(): Boolean = setup != null

    internal fun cancelWaitOnBackground() {
        host.checkOwner()
        if (closed || setup != null) return
        if (inFlight) epoch++
        activeChannel?.close()
        activeChannel = null
        if (view.waitingForTap) {
            taps++
            publish(view.copy(waitingForTap = false, tapToken = taps))
        }
    }

    /** Caller revokes immediately and disposes after the worker drains. */
    internal fun close(): KeycardSetupPort? {
        host.checkOwner()
        closed = true
        epoch++
        activeChannel?.close()
        activeChannel = null
        setup?.cancel()
        val expected = certificate
        if (expected != null && setup?.attempted() == false) runCatching { journal.clear(expected) }
        return setup.also { setup = null }
    }

    override fun lifecycleTier(currentPage: HostPage): LifecycleTier =
        if (hasSecretMaterial()) LifecycleTier.TIER_A_SEED else LifecycleTier.TIER_C_PUBLIC

    override fun onTierCBackground(currentPage: HostPage) = cancelWaitOnBackground()

    override fun detachForTeardown(): SubflowTeardown? =
        close()?.let { handle -> simpleSubflowTeardown({ handle.cancel() }, { handle.close() }) }

    private fun ready(): Boolean { host.checkOwner(); return !closed && !inFlight && host.available() }
    private fun publish(next: KeycardSetupView) { view = next; host.publish(next) }
}
