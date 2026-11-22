package org.oms.signer.session

enum class DeviceAuthResult {
    AUTHENTICATED,
    CANCELLED,
    UNAVAILABLE,
}

/**
 * Delegates local device-credential verification (system screen lock PIN/pattern/password/biometric)
 * to the host platform for protected card registrations and wallet profiles.
 */
interface DeviceAuthenticator {
    fun authenticate(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    )
}

internal object AlwaysAllowDeviceAuthenticator : DeviceAuthenticator {
    override fun authenticate(
        title: String,
        description: String,
        onResult: (DeviceAuthResult) -> Unit,
    ) {
        onResult(DeviceAuthResult.AUTHENTICATED)
    }
}
