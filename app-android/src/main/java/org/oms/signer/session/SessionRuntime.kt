package org.oms.signer.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/** Two-phase native teardown handle: revoke in parallel before acquiring the worker lock, then close. */
interface SubflowTeardown {
    fun revoke(): Boolean
    fun close(): Boolean
}

internal fun simpleSubflowTeardown(
    revokeAction: () -> Unit,
    closeAction: () -> Unit,
): SubflowTeardown = object : SubflowTeardown {
    override fun revoke(): Boolean = runCatching(revokeAction).isSuccess
    override fun close(): Boolean = runCatching(closeAction).isSuccess
}

/**
 * Uniform lifecycle and teardown contract implemented by each independent session subflow so
 * [SessionController] does not inspect internal subflow handles or pages by name.
 */
internal interface SessionSubflow {
    fun lifecycleTier(currentPage: HostPage): LifecycleTier
    fun onTierBBackground(currentPage: HostPage) = Unit
    fun onTierCBackground(currentPage: HostPage) = Unit
    fun detachForTeardown(): SubflowTeardown?
}

/** Runs serialized off-owner subflow work while dropping stale completions on cancel or teardown. */
internal class SessionTaskRunner(
    private val scope: CoroutineScope,
    private val operations: Mutex,
    private val isClosing: () -> Boolean,
    private val currentGeneration: () -> Long,
    private val startBusy: () -> Unit,
    private val clearBusy: () -> Unit,
) {
    fun <T> runSubflow(
        work: () -> T,
        discard: (T) -> Unit = {},
        keepBusyOnComplete: () -> Boolean = { false },
        done: (Result<T>) -> Unit,
    ) {
        val started = currentGeneration()
        startBusy()
        scope.launch {
            val result = try {
                Result.success(operations.withLock { withContext(Dispatchers.Default) { work() } })
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            if (!isClosing() && currentGeneration() == started) {
                if (!keepBusyOnComplete()) clearBusy()
                done(result)
            } else {
                result.onSuccess { runCatching { discard(it) } }
            }
        }
    }
}
