package org.oms.signer.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class WalletProfileStage { Checking, Disabled, Locked, Working, Open, Failed, Temporary }

internal data class WalletProfileStartupState(
    val stage: WalletProfileStage = WalletProfileStage.Checking,
    val profiles: List<WalletProfile> = emptyList(),
    val authenticationUnavailable: Boolean = false,
)

internal enum class WalletProfileAction { Unlock, Enable, Rebuild, Skip, ReturnToUnlock }

internal class WalletProfileStartup(private val registry: WalletProfileRegistry) {
    private val mutable = MutableStateFlow(WalletProfileStartupState())
    val state = mutable.asStateFlow()

    suspend fun checkPresence() {
        if (state.value.stage != WalletProfileStage.Checking) return
        try {
            mutable.value = WalletProfileStartupState(
                if (registry.needsUnlock()) WalletProfileStage.Locked else WalletProfileStage.Disabled,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
        }
    }

    suspend fun unlock() {
        val stage = state.value.stage
        if (stage == WalletProfileStage.Locked || stage == WalletProfileStage.Failed) {
            readOrWrite(stage, registry::unlock)
        }
    }
    suspend fun enable() = readOrWrite(WalletProfileStage.Disabled, registry::enable)
    suspend fun rebuild() = readOrWrite(WalletProfileStage.Failed, registry::rebuild)

    suspend fun add(profile: WalletProfile) {
        val stage = state.value.stage
        check(stage == WalletProfileStage.Disabled || stage == WalletProfileStage.Open)
        val previous = state.value
        // Keep the existing list visible while the independent write prompt is open.
        try {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Open, registry.add(profile))
        } catch (cancelled: CancellationException) {
            // The write might have reached its atomic commit. Reload under authentication.
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            throw error
        } catch (error: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
            throw error
        }
    }

    suspend fun rename(id: java.util.UUID, name: String) = change { registry.rename(id, name) }
    suspend fun delete(id: java.util.UUID) = change { registry.delete(id) }
    suspend fun updateMultisigDescriptor(id: java.util.UUID, descriptor: String) =
        change { registry.updateMultisigDescriptor(id, descriptor) }

    private suspend fun change(operation: suspend () -> List<WalletProfile>) {
        check(state.value.stage == WalletProfileStage.Open)
        val previous = state.value
        try {
            val result = operation()
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Open, result)
        } catch (cancelled: CancellationException) {
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            throw error
        } catch (error: Exception) {
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
            throw error
        }
    }

    fun skip(): Boolean {
        if (state.value.stage !in setOf(WalletProfileStage.Locked, WalletProfileStage.Failed, WalletProfileStage.Temporary)) {
            return false
        }
        mutable.value = WalletProfileStartupState(WalletProfileStage.Temporary)
        return true
    }

    fun returnToUnlock() {
        if (state.value.stage == WalletProfileStage.Temporary) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Locked)
        }
    }

    fun relock() {
        if (state.value.stage == WalletProfileStage.Open) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Locked)
        }
    }

    private suspend fun readOrWrite(stage: WalletProfileStage, operation: suspend () -> List<WalletProfile>) {
        if (state.value.stage != stage) return
        mutable.value = WalletProfileStartupState(WalletProfileStage.Working)
        try {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Open, operation())
        } catch (cancelled: CancellationException) {
            // Recheck after a cancelled write, which may already have reached its atomic commit.
            mutable.value = WalletProfileStartupState(if (stage == WalletProfileStage.Disabled) WalletProfileStage.Checking else stage)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            mutable.value = WalletProfileStartupState(stage, authenticationUnavailable = error.result == DeviceAuthResult.UNAVAILABLE)
        } catch (_: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
        }
    }
}
