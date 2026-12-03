package org.oms.signer

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.oms.signer.session.DeviceAuthResult

/**
 * Coordinates Activity result launchers and BiometricPrompt / KeyguardManager credential requests
 * on behalf of [MainActivity] while preserving exact cancellation and focus delivery semantics.
 */
internal class ActivityDeviceAuthBridge(
    private val activity: ComponentActivity,
    private val isSessionReady: () -> Boolean,
    private val canHostDeviceAuth: () -> Boolean,
    private val canAccessWalletProfiles: () -> Boolean,
    private val isForegroundReady: () -> Boolean,
) {
    private class WalletCredentialRequest(val complete: (DeviceAuthResult) -> Unit) {
        var signal: CancellationSignal? = null
        var authenticated = false
    }

    private var deviceAuthInFlight = false
    private var pendingDeviceAuthCallback: ((DeviceAuthResult) -> Unit)? = null
    private var walletCredential: WalletCredentialRequest? = null
    private var legacyWalletCredential: WalletCredentialRequest? = null

    val isDeviceAuthInFlight: Boolean get() = deviceAuthInFlight
    val hasPendingWalletCredential: Boolean get() = walletCredential != null
    val hasPendingLegacyWalletCredential: Boolean get() = walletCredential != null && legacyWalletCredential != null

    private val deviceAuthLauncher =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingDeviceAuthCallback
            pendingDeviceAuthCallback = null
            deviceAuthInFlight = false
            if (callback == null || !isSessionReady()) return@registerForActivityResult
            val secure = activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
            val authResult = when {
                !secure -> DeviceAuthResult.UNAVAILABLE
                result.resultCode == Activity.RESULT_OK -> DeviceAuthResult.AUTHENTICATED
                else -> DeviceAuthResult.CANCELLED
            }
            callback(authResult)
        }

    private val walletCredentialLauncher =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val request = legacyWalletCredential
            legacyWalletCredential = null
            if (request != null) {
                walletCredentialResult(
                    request,
                    if (result.resultCode == Activity.RESULT_OK) DeviceAuthResult.AUTHENTICATED else DeviceAuthResult.CANCELLED,
                )
            }
        }

    fun cancelPendingDeviceAuth() {
        deviceAuthInFlight = false
        pendingDeviceAuthCallback = null
    }

    fun cancelWalletCredential() {
        val request = walletCredential
        walletCredential = null
        request?.signal?.cancel()
    }

    fun requestDeviceAuthentication(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        if (!isSessionReady() || deviceAuthInFlight || !canHostDeviceAuth()) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val confirmIntent = deviceCredentialIntent(title, description)
        if (confirmIntent == null) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        deviceAuthInFlight = true
        pendingDeviceAuthCallback = onResult
        try {
            deviceAuthLauncher.launch(confirmIntent)
        } catch (_: Exception) {
            cancelPendingDeviceAuth()
            onResult(DeviceAuthResult.UNAVAILABLE)
        }
    }

    fun authenticateWalletProfile(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        if (!canAccessWalletProfiles() || !isForegroundReady() ||
            walletCredential != null || legacyWalletCredential != null || deviceAuthInFlight
        ) {
            onResult(DeviceAuthResult.UNAVAILABLE)
            return
        }
        val request = WalletCredentialRequest(onResult)
        walletCredential = request
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val signal = CancellationSignal()
                request.signal = signal
                BiometricPrompt.Builder(activity)
                    .setTitle(title)
                    .setDescription(description)
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                    .build()
                    .authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            walletCredentialResult(request, DeviceAuthResult.AUTHENTICATED)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            val result = when (errorCode) {
                                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> DeviceAuthResult.CANCELLED
                                else -> DeviceAuthResult.UNAVAILABLE
                            }
                            walletCredentialResult(request, result)
                        }
                    })
            } else {
                val intent = checkNotNull(deviceCredentialIntent(title, description))
                legacyWalletCredential = request
                walletCredentialLauncher.launch(intent)
            }
        } catch (_: Exception) {
            legacyWalletCredential = null
            walletCredentialResult(request, DeviceAuthResult.UNAVAILABLE)
        }
    }

    fun deliverWalletCredential() {
        val request = walletCredential ?: return
        if (!request.authenticated || !isForegroundReady()) return
        walletCredential = null
        request.complete(if (canAccessWalletProfiles()) DeviceAuthResult.AUTHENTICATED else DeviceAuthResult.CANCELLED)
    }

    private fun walletCredentialResult(request: WalletCredentialRequest, result: DeviceAuthResult) {
        if (request !== walletCredential) return
        if (result == DeviceAuthResult.AUTHENTICATED) {
            request.authenticated = true
            deliverWalletCredential()
        } else {
            walletCredential = null
            request.complete(result)
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceCredentialIntent(title: String, description: String): Intent? =
        activity.getSystemService(KeyguardManager::class.java)?.createConfirmDeviceCredentialIntent(title, description)
}

/**
 * Returns whether the main process must revoke unlocked wallet access on `onStop`.
 * Legacy API < 30 credential prompts cover the activity in a separate system screen; BiometricPrompt
 * on API 30+ does not trigger `onStop`, so any other stop revokes and relocks immediately.
 */
internal fun shouldRevokeMainWalletAccessOnStop(
    sessionActivity: Boolean,
    isChangingConfigurations: Boolean,
    waitingForSession: Boolean,
    hasPendingLegacyWalletCredential: Boolean,
): Boolean = !sessionActivity &&
    !isChangingConfigurations &&
    !waitingForSession &&
    !hasPendingLegacyWalletCredential
