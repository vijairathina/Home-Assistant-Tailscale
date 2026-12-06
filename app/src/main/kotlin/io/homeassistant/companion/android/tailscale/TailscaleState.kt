package io.homeassistant.companion.android.tailscale

import androidx.compose.runtime.Immutable

/**
 * High-level connection status for the embedded Tailscale VPN.
 */
enum class TailscaleConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    NEEDS_LOGIN,
    NEEDS_MACHINE_AUTH,
    ERROR,
}

/**
 * Automatic reconnection state tracked by [TailscaleManager].
 */
enum class ReconnectionStatus {
    IDLE,
    WAITING_FOR_NETWORK,
    RECONNECTING,
    BACKOFF,
    FAILED,
}

/**
 * Mirrors Tailscale's Go `ipn.State` enum values.
 */
enum class IpnBackendState(val value: Int) {
    NO_STATE(0),
    IN_USE_OTHER_USER(1),
    NEEDS_LOGIN(2),
    NEEDS_MACHINE_AUTH(3),
    STOPPED(4),
    STARTING(5),
    RUNNING(6),
    STOPPING(7),
    ;

    companion object {
        fun fromInt(value: Int): IpnBackendState =
            entries.firstOrNull { it.value == value } ?: NO_STATE
    }
}

/**
 * Immutable UI and service state for the embedded Tailscale integration.
 */
@Immutable
data class TailscaleState(
    val connectionStatus: TailscaleConnectionStatus = TailscaleConnectionStatus.DISCONNECTED,
    val backendState: IpnBackendState = IpnBackendState.NO_STATE,
    val isAuthenticated: Boolean = false,
    val isVpnActive: Boolean = false,
    val isVpnPermissionGranted: Boolean = false,
    val tailnetIp: String? = null,
    val tailnetIps: List<String> = emptyList(),
    val deviceName: String? = null,
    val tailnetName: String? = null,
    val authUrl: String? = null,
    val autoConnectEnabled: Boolean = false,
    val reconnectionStatus: ReconnectionStatus = ReconnectionStatus.IDLE,
    val lastError: String? = null,
    val healthWarnings: List<String> = emptyList(),
    val haReachableOverTailscale: Boolean? = null,
)
