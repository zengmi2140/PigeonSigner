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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.session.DeviceAuthResult
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRegistry
import org.oms.signer.session.WalletEnrollmentResult
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileAction
import org.oms.signer.session.WalletProfileAuthException
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartup
import org.oms.signer.session.WalletSignerBinding
import org.oms.signer.session.normalizeCardLabel
import org.oms.signer.session.validWalletName

/**
 * Coordinates main-process wallet profile unlocking, editing, enrollment persistence and saved
 * profile session launches while respecting host foreground and device-lock boundaries.
 */
internal class WalletProfileHostCoordinator(
    val startup: WalletProfileStartup,
    private val scope: CoroutineScope,
    private val cardRegistry: CardIdentityRegistry,
    private val canAccessProfiles: () -> Boolean,
    private val isForegroundReady: () -> Boolean,
    private val authenticate: (title: String, description: String, onResult: (DeviceAuthResult) -> Unit) -> Unit,
    private val onLaunchSavedWallet: (action: SessionAction, network: AppNetwork, selection: WalletEnrollmentResult, initialPsbt: ByteArray?) -> Unit,
    private val onNotice: (String) -> Unit,
) {
    private var walletProfileJob: Job? = null
    private var enrollmentId: UUID? = null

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

    fun performAction(action: WalletProfileAction) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true) return
        when (action) {
            WalletProfileAction.Skip -> startup.skip()
            WalletProfileAction.ReturnToUnlock -> startup.returnToUnlock()
            else -> walletProfileJob = scope.launch {
                when (action) {
                    WalletProfileAction.Unlock -> startup.unlock()
                    WalletProfileAction.Enable -> startup.enable()
                    WalletProfileAction.Rebuild -> startup.rebuild()
                }
            }
        }
    }

    fun revokeAccess(relock: Boolean) {
        walletProfileJob?.cancel()
        if (relock) {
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

    fun editProfile(id: UUID, operation: suspend (WalletProfileStartup) -> Unit) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open ||
            startup.state.value.profiles.none { it.profileId == id }
        ) return
        profileEditBusy = true
        profileEditError = null
        walletProfileJob = scope.launch {
            try {
                operation(startup)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: WalletProfileAuthException) {
                profileEditError = if (failure.result == DeviceAuthResult.CANCELLED) {
                    "认证已取消，钱包档案未修改。"
                } else {
                    "无法完成系统认证，请检查锁屏设置后重试。"
                }
            } catch (_: Exception) {
                profileEditError = "无法更新钱包档案，请检查存储后重试。"
            } finally {
                profileEditBusy = false
            }
        }
    }

    fun launchSavedWallet(profile: WalletProfile, initialPsbt: ByteArray? = null) {
        if (!canAccessProfiles() || profileEditBusy || walletProfileJob?.isActive == true ||
            startup.state.value.stage != WalletProfileStage.Open ||
            startup.state.value.profiles.singleOrNull { it.profileId == profile.profileId } != profile
        ) return
        val selection = WalletEnrollmentResult(profile.account, profile.signerBinding)
        if (!selection.validate(profile.account.network)) return
        val binding = profile.signerBinding
        if (binding is WalletSignerBinding.BoundCard &&
            runCatching {
                cardRegistry.readAll().none {
                    it.model == binding.cardModel && it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
                }
            }.getOrDefault(true)
        ) {
            profileEditError = "无法读取绑定的卡片记录，请先检查已登记卡片。"
            return
        }
        profileEditError = null
        onLaunchSavedWallet(
            if (binding is WalletSignerBinding.BoundCard) SessionAction.PROFILE_CARD else SessionAction.PROFILE_SEED,
            profile.account.network,
            selection,
            initialPsbt,
        )
    }

    fun acceptEnrollment(result: WalletEnrollmentResult) {
        pendingEnrollment = result
        enrollmentId = UUID.randomUUID()
        enrollmentSaveError = null
    }

    fun saveEnrollment(name: String, cardLabel: String?) {
        if (!canAccessProfiles() || !isForegroundReady() || walletProfileJob?.isActive == true ||
            startup.state.value.stage !in setOf(WalletProfileStage.Disabled, WalletProfileStage.Open)
        ) return
        val result = pendingEnrollment ?: return
        val id = enrollmentId ?: return
        val normalizedName = name.trim()
        if (!validWalletName(normalizedName)) return
        enrollmentSaving = true
        enrollmentSaveError = null
        walletProfileJob = scope.launch {
            var registeredNow = false
            try {
                val binding = result.binding as? WalletSignerBinding.BoundCard
                if (binding != null) {
                    val registered = withContext(Dispatchers.IO) { readBoundCard(binding) != null }
                    if (!registered) {
                        val label = normalizeCardLabel(cardLabel.orEmpty()) ?: return@launch
                        val auth = suspendCancellableCoroutine { continuation ->
                            authenticate("登记已核对卡片", "验证设备锁屏凭据后保存卡片。") {
                                if (continuation.isActive) continuation.resume(it)
                            }
                        }
                        if (auth != DeviceAuthResult.AUTHENTICATED) throw WalletProfileAuthException(auth)
                        registeredNow = withContext(Dispatchers.IO) {
                            ensureActive()
                            if (readBoundCard(binding) == null) {
                                val key = binding.cardIdentityPublicKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                                cardRegistry.addFirstUseConfirmed(binding.cardModel, key, label)
                                true
                            } else false
                        }
                    }
                }
                startup.add(WalletProfile(id, normalizedName, result.account, result.binding, System.currentTimeMillis()))
                pendingEnrollment = null
                enrollmentId = null
                onNotice("钱包档案已保存。")
            } catch (cancelled: CancellationException) {
                pendingEnrollment = null
                enrollmentId = null
                throw cancelled
            } catch (failure: WalletProfileAuthException) {
                enrollmentSaveError = when {
                    registeredNow -> "卡片已登记，钱包档案尚未保存。"
                    failure.result == DeviceAuthResult.UNAVAILABLE -> "系统认证暂不可用，钱包档案尚未保存。"
                    else -> "认证已取消，钱包档案尚未保存。"
                }
            } catch (_: Exception) {
                enrollmentSaveError = "无法保存钱包档案，请检查设备存储和系统锁屏设置。"
            } finally {
                enrollmentSaving = false
            }
        }
    }

    private fun readBoundCard(binding: WalletSignerBinding.BoundCard): CardIdentityRecord? =
        cardRegistry.readFor(binding.cardModel).singleOrNull {
            it.keyHex.equals(binding.cardIdentityPublicKeyHex, ignoreCase = true)
        }
}
