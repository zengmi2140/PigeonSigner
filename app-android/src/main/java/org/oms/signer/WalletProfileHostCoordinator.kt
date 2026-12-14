package org.oms.signer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.session.DeviceAuthResult
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileAuthException
import org.oms.signer.session.WalletProfileConflictException
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartup
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName

/**
 * Coordinates main-process wallet profile unlocking, password-protection toggling, editing,
 * enrollment persistence and saved profile session launches while respecting foreground boundaries.
 */
internal class WalletProfileHostCoordinator(
    private val text: (Int) -> String,
    val startup: WalletProfileStartup,
    private val scope: CoroutineScope,
    private val cardRegistry: CardIdentityRegistry,
    private val canAccessProfiles: () -> Boolean,
    private val isForegroundReady: () -> Boolean,
    private val onLaunchSavedWallet: (action: SessionAction, network: AppNetwork, selection: WalletEnrollmentResult, id: UUID) -> Unit,
    private val onNotice: (String) -> Unit,
    private val onFirstWalletSaved: () -> Unit = {},
) {
    private var walletProfileJob: Job? = null
    private var enrollmentId: UUID? = null
    private var autoUnlockAttempted = false

    var pendingEnrollment by mutableStateOf<WalletEnrollmentResult?>(null)
        private set
    var enrollmentSaveError by mutableStateOf<String?>(null)
        private set
    var enrollmentSaving by mutableStateOf(false)
        private set
    var profileEditBusy by mutableStateOf(false)
        private set
    var profileEditError by mutableStateOf<String?>(null)
        private set
    var passwordToggleBusy by mutableStateOf(false)
        private set
    var passwordToggleError by mutableStateOf<String?>(null)
        private set
    var lastSavedProfileId by mutableStateOf<UUID?>(null)
        private set
    var requestedProfileId by mutableStateOf<UUID?>(null)
        private set

    fun consumeLastSavedProfileId() {
        lastSavedProfileId = null
    }

    fun requestOpenProfile(id: UUID, network: AppNetwork): Boolean {
        val current = startup.state.value
        if (current.stage != WalletProfileStage.Open ||
            current.profiles.none { it.profileId == id && it.account.network == network }) return false
        requestedProfileId = id
        return true
    }

    fun consumeRequestedProfileId() {
        requestedProfileId = null
    }

    fun attemptAutoUnlockIfNeeded() {
        val current = startup.state.value
        if (current.stage != WalletProfileStage.Locked) {
            if (current.stage == WalletProfileStage.Open) autoUnlockAttempted = false
            return
        }
        if (autoUnlockAttempted || !canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true) return
        autoUnlockAttempted = true
        performAction(WalletProfileAction.Unlock)
    }

    fun performAction(action: WalletProfileAction) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true) return
        walletProfileJob = scope.launch {
            when (action) {
                WalletProfileAction.Unlock -> {
                    autoUnlockAttempted = true
                    startup.unlock()
                }
                WalletProfileAction.Rebuild -> startup.rebuild()
            }
        }
    }

    fun togglePasswordProtection(
        enabled: Boolean,
        deviceSecure: Boolean,
        onRequireDeviceLock: () -> Unit,
    ) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open
        ) return
        if (enabled && !deviceSecure) {
            passwordToggleError = null
            onRequireDeviceLock()
            return
        }
        passwordToggleBusy = true
        passwordToggleError = null
        walletProfileJob = scope.launch {
            try {
                startup.setPasswordProtection(enabled)
                onNotice(if (enabled) text(R.string.common_protection_on) else text(R.string.common_protection_off))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: WalletProfileAuthException) {
                passwordToggleError = if (failure.result == DeviceAuthResult.CANCELLED) {
                    text(R.string.common_auth_cancelled)
                } else {
                    text(R.string.common_auth_retry)
                }
            } catch (_: Exception) {
                passwordToggleError = text(R.string.common_protection_error)
            } finally {
                passwordToggleBusy = false
            }
        }
    }

    fun revokeAccess(relock: Boolean) {
        walletProfileJob?.cancel()
        if (relock) {
            autoUnlockAttempted = false
            consumeRequestedProfileId()
            startup.relock()
            clearEnrollment()
        }
    }

    fun clearEnrollment() {
        if (enrollmentSaving && walletProfileJob?.isActive == true) return
        pendingEnrollment = null
        enrollmentSaveError = null
        enrollmentId = null
    }

    fun clearProfileEditError() {
        profileEditError = null
    }

    fun editProfile(id: UUID, operation: suspend (WalletProfileStartup) -> Unit) {
        if (startup.state.value.profiles.none { it.profileId == id }) return
        changeProfiles(operation)
    }

    fun reorder(network: AppNetwork, orderedIds: List<UUID>) = changeProfiles { it.reorder(network, orderedIds) }

    fun completeMultisigPolicy(id: UUID, descriptor: String) = changeProfiles { it.updateMultisigDescriptor(id, descriptor) }

    fun reuseMultisigPolicy(id: UUID, descriptor: String) = changeProfiles { startup ->
        val source = startup.state.value.profiles.singleOrNull { it.profileId == id }
            ?: throw WalletProfileConflictException(text(R.string.common_source_removed))
        val newId = UUID.randomUUID()
        startup.reuseMultisigPolicy(source, newId, descriptor, System.currentTimeMillis())
        requestOpenProfile(newId, source.account.network)
    }

    private fun changeProfiles(operation: suspend (WalletProfileStartup) -> Unit) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open
        ) return
        profileEditBusy = true
        profileEditError = null
        walletProfileJob = scope.launch {
            try {
                operation(startup)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (conflict: WalletProfileConflictException) {
                profileEditError = conflict.message
            } catch (_: Exception) {
                profileEditError = text(R.string.common_update_error)
            } finally {
                profileEditBusy = false
            }
        }
    }

    fun launchSavedWallet(profile: WalletProfile) {
        if (!canAccessProfiles() || profileEditBusy || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open ||
            startup.state.value.profiles.singleOrNull { it.profileId == profile.profileId } != profile
        ) return
        val selection = WalletEnrollmentResult(profile.account, profile.signerBinding, walletName = profile.name)
        if (!selection.validate(profile.account.network)) return
        val binding = profile.signerBinding
        if (
            runCatching {
                cardRegistry.readAll().none {
                    it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
                }
            }.getOrDefault(true)
        ) {
            profileEditError = text(R.string.common_bound_error)
            return
        }
        profileEditError = null
        onLaunchSavedWallet(
            if (profile.pendingMultisig) SessionAction.PROFILE_CARD_LIMITED else SessionAction.PROFILE_CARD,
            profile.account.network,
            selection,
            profile.profileId,
        )
    }

    fun acceptEnrollment(result: WalletEnrollmentResult) {
        pendingEnrollment = result
        enrollmentId = UUID.randomUUID()
        enrollmentSaveError = null
    }

    fun saveEnrollment(name: String, cardLabel: String?) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open
        ) return
        val result = pendingEnrollment ?: return
        val id = enrollmentId ?: return
        val normalizedName = name.trim()
        if (!validWalletName(normalizedName)) return
        val hadProfilesBefore = startup.state.value.profiles.isNotEmpty()
        enrollmentSaving = true
        enrollmentSaveError = null
        walletProfileJob = scope.launch {
            var registeredNow = false
            try {
                val binding = result.binding
                val registered = withContext(Dispatchers.IO) { readBoundCard(binding) != null }
                if (!registered) {
                    val label = normalizeCardLabel(cardLabel.orEmpty())
                        ?: cardRegistry.nextDefaultLabel(binding.cardModel)
                    registeredNow = withContext(Dispatchers.IO) {
                        ensureActive()
                        if (readBoundCard(binding) == null) {
                            val key = binding.cardIdentityPublicKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                            cardRegistry.addFirstUseConfirmed(binding.cardModel, key, label)
                            true
                        } else false
                    }
                }
                startup.add(WalletProfile(id, normalizedName, result.account, result.binding, System.currentTimeMillis()))
                pendingEnrollment = null
                enrollmentId = null
                lastSavedProfileId = id
                if (!hadProfilesBefore && !startup.state.value.passwordProtectionEnabled) {
                    onFirstWalletSaved()
                } else {
                    onNotice(text(R.string.common_saved))
                }
            } catch (cancelled: CancellationException) {
                pendingEnrollment = null
                enrollmentId = null
                throw cancelled
            } catch (_: Exception) {
                enrollmentSaveError = if (registeredNow) {
                    text(R.string.common_card_only)
                } else {
                    text(R.string.common_save_error)
                }
            } finally {
                enrollmentSaving = false
            }
        }
    }

    private fun readBoundCard(binding: WalletSignerBinding): CardIdentityRecord? =
        cardRegistry.readFor(binding.cardModel).singleOrNull {
            it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
        }
}
