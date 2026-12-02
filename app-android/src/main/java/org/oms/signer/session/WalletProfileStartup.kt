package org.oms.signer.session

import java.util.UUID
import org.oms.signer.bindings.AppNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class WalletProfileStage { Checking, Locked, Working, Open, Failed }

internal data class WalletProfileStartupState(
    val stage: WalletProfileStage = WalletProfileStage.Checking,
    val profiles: List<WalletProfile> = emptyList(),
    val passwordProtectionEnabled: Boolean = false,
    val authenticationUnavailable: Boolean = false,
)

internal enum class WalletProfileAction { Unlock, Rebuild }

internal class WalletProfileStartup(private val registry: WalletProfileRegistry) {
    private val mutable = MutableStateFlow(WalletProfileStartupState())
    val state = mutable.asStateFlow()

    suspend fun checkPresence() {
        if (state.value.stage != WalletProfileStage.Checking) return
        try {
            val opened = registry.openIfUnprotected()
            mutable.value = if (opened == null) {
                WalletProfileStartupState(
                    stage = WalletProfileStage.Locked,
                    passwordProtectionEnabled = true,
                )
            } else {
                WalletProfileStartupState(
                    stage = WalletProfileStage.Open,
                    profiles = opened.profiles,
                    passwordProtectionEnabled = opened.passwordProtectionEnabled,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.value = WalletProfileStartupState(stage = WalletProfileStage.Failed)
        }
    }

    suspend fun unlock() {
        val stage = state.value.stage
        if (stage == WalletProfileStage.Locked || stage == WalletProfileStage.Failed) {
            readOrWrite(stage, expectedProtected = true, operation = registry::unlock)
        }
    }

    suspend fun setPasswordProtection(enabled: Boolean) {
        val current = state.value
        if (current.stage != WalletProfileStage.Open || current.passwordProtectionEnabled == enabled) return
        try {
            val updated = registry.setPasswordProtection(enabled)
            mutable.value = WalletProfileStartupState(
                stage = WalletProfileStage.Open,
                profiles = updated.profiles,
                passwordProtectionEnabled = updated.passwordProtectionEnabled,
            )
        } catch (cancelled: CancellationException) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            mutable.value = current.copy(authenticationUnavailable = error.result == DeviceAuthResult.UNAVAILABLE)
            throw error
        } catch (error: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw error
        }
    }

    suspend fun rebuild() = readOrWrite(WalletProfileStage.Failed, expectedProtected = false, operation = registry::rebuild)

    suspend fun add(profile: WalletProfile) {
        val stage = state.value.stage
        check(stage == WalletProfileStage.Open)
        val previous = state.value
        try {
            mutable.value = previous.copy(
                profiles = registry.add(profile),
                authenticationUnavailable = false,
            )
        } catch (cancelled: CancellationException) {
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            throw error
        } catch (error: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
            throw error
        }
    }

    suspend fun reorder(network: AppNetwork, orderedIds: List<UUID>) =
        change { registry.reorder(network, orderedIds) }

    suspend fun associatedWallets(binding: WalletSignerBinding): List<WalletProfile> {
        val current = state.value
        check(current.stage == WalletProfileStage.Open)
        val wallets = registry.associatedWallets(binding)
        check(state.value === current) { "Wallet session changed" }
        return wallets
    }

    suspend fun rename(id: java.util.UUID, name: String) = change { registry.rename(id, name) }
    suspend fun delete(id: java.util.UUID) = change { registry.delete(id) }
    suspend fun updateMultisigDescriptor(id: java.util.UUID, descriptor: String) =
        change { registry.updateMultisigDescriptor(id, descriptor) }
    suspend fun reuseMultisigPolicy(source: WalletProfile, newId: UUID, descriptor: String, createdAt: Long) =
        change { registry.reuseMultisigPolicy(source, newId, descriptor, createdAt) }

    private suspend fun change(operation: suspend () -> List<WalletProfile>) {
        check(state.value.stage == WalletProfileStage.Open)
        val previous = state.value
        try {
            val result = operation()
            if (state.value === previous) {
                mutable.value = previous.copy(profiles = result, authenticationUnavailable = false)
            }
        } catch (cancelled: CancellationException) {
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Checking)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            throw error
        } catch (error: WalletProfileConflictException) {
            throw error
        } catch (error: Exception) {
            if (state.value === previous) mutable.value = WalletProfileStartupState(WalletProfileStage.Failed)
            throw error
        }
    }

    fun relock() {
        registry.lock()
        val current = state.value
        if (current.stage == WalletProfileStage.Open) {
            mutable.value = if (current.passwordProtectionEnabled) {
                WalletProfileStartupState(
                    stage = WalletProfileStage.Locked,
                    passwordProtectionEnabled = true,
                )
            } else {
                WalletProfileStartupState(
                    stage = WalletProfileStage.Checking,
                    passwordProtectionEnabled = false,
                )
            }
        }
    }

    fun acceptSessionUnlock(opened: WalletProfileOpenResult) {
        check(opened.passwordProtectionEnabled)
        mutable.value = WalletProfileStartupState(WalletProfileStage.Open, opened.profiles, passwordProtectionEnabled = true)
    }

    private suspend fun readOrWrite(
        stage: WalletProfileStage,
        expectedProtected: Boolean,
        operation: suspend () -> WalletProfileOpenResult,
    ) {
        if (state.value.stage != stage) return
        val wasProtected = state.value.passwordProtectionEnabled || expectedProtected
        mutable.value = WalletProfileStartupState(WalletProfileStage.Working, passwordProtectionEnabled = wasProtected)
        try {
            val result = operation()
            mutable.value = WalletProfileStartupState(
                stage = WalletProfileStage.Open,
                profiles = result.profiles,
                passwordProtectionEnabled = result.passwordProtectionEnabled,
            )
        } catch (cancelled: CancellationException) {
            mutable.value = WalletProfileStartupState(stage, passwordProtectionEnabled = wasProtected)
            throw cancelled
        } catch (error: WalletProfileAuthException) {
            mutable.value = WalletProfileStartupState(
                stage,
                passwordProtectionEnabled = wasProtected,
                authenticationUnavailable = error.result == DeviceAuthResult.UNAVAILABLE,
            )
        } catch (_: Exception) {
            mutable.value = WalletProfileStartupState(WalletProfileStage.Failed, passwordProtectionEnabled = wasProtected)
        }
    }
}
