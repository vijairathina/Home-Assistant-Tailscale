package io.homeassistant.companion.android.tailscale

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import libtailscale.NotificationManager
import org.json.JSONObject
import timber.log.Timber

/**
 * Coordinates [TailscaleEngine] LocalAPI calls and `ipn.Notify` event streams
 * into a single reactive [StateFlow] of [TailscaleState].
 */
@Singleton
class TailscaleRepository @Inject constructor(
    private val engine: TailscaleEngine,
    private val config: TailscaleConfig,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(
        TailscaleState(
            autoConnectEnabled = config.autoConnectEnabled,
        ),
    )
    val state: StateFlow<TailscaleState> = _state.asStateFlow()

    @Volatile
    private var notificationManager: NotificationManager? = null

    private val initLock = Any()

    fun initialize() {
        if (notificationManager != null) return
        synchronized(initLock) {
            if (notificationManager != null) return
            runCatching {
                engine.ensureStarted()
                notificationManager = engine.watchNotifications(NOTIFY_WATCH_MASK) { bytes ->
                    handleNotifyBytes(bytes)
                }
                scope.launch {
                    val options = JSONObject().apply {
                        put("UpdatePrefs", JSONObject().apply {
                            put("WantRunning", config.wantRunning)
                            config.customControlUrl?.let { put("ControlURL", it) }
                        })
                    }
                    engine.callLocalApi("POST", "start", options.toString().toByteArray(Charsets.UTF_8))
                    if (config.wantRunning) {
                        engine.ensureEmbeddedProxy()
                    }
                    refreshStatus()
                }
            }.onFailure { e ->
                Timber.e(e, "Failed to initialize Tailscale engine")
                _state.update {
                    it.copy(
                        connectionStatus = TailscaleConnectionStatus.ERROR,
                        lastError = e.message ?: "Failed to start Tailscale",
                    )
                }
            }
        }
    }

    suspend fun connectEmbedded(): Result<Unit> {
        initialize()
        return runCatching {
            setWantRunning(true).getOrThrow()
            engine.ensureEmbeddedProxy()
            refreshStatus()
            if (_state.value.backendState == IpnBackendState.RUNNING) {
                updateVpnActive(true)
            }
        }.onFailure { e ->
            Timber.w(e, "Failed to connect embedded Tailscale")
            setError(e.message ?: "Failed to connect Tailscale")
        }
    }

    fun disconnectEmbedded() {
        config.wantRunning = false
        scope.launch { setWantRunning(false) }
        engine.stopEmbeddedProxy()
        _state.update {
            it.copy(
                connectionStatus = if (it.isAuthenticated) {
                    TailscaleConnectionStatus.DISCONNECTED
                } else {
                    TailscaleConnectionStatus.NEEDS_LOGIN
                },
                isVpnActive = false,
                haReachableOverTailscale = null,
            )
        }
    }

    suspend fun setWantRunning(wantRunning: Boolean): Result<Unit> {
        config.wantRunning = wantRunning
        val maskedPrefs = JSONObject().apply {
            put("WantRunning", wantRunning)
            put("WantRunningSet", true)
        }
        return engine.callLocalApi(
            method = "PATCH",
            endpoint = "prefs",
            body = maskedPrefs.toString().toByteArray(Charsets.UTF_8),
        ).mapCatching { result ->
            if (!result.isSuccess) {
                error("Failed to update WantRunning (HTTP ${result.statusCode})")
            }
        }.onFailure { e ->
            Timber.w(e, "Failed to update WantRunning")
            _state.update { it.copy(lastError = e.message ?: "Failed to update preferences") }
        }
    }

    suspend fun startInteractiveLogin(): Result<Unit> {
        config.wantRunning = true
        initialize()
        _state.update {
            it.copy(
                connectionStatus = TailscaleConnectionStatus.CONNECTING,
                lastError = null,
            )
        }
        return engine.callLocalApi(
            method = "POST",
            endpoint = "login-interactive",
            timeoutMillis = 30_000L,
        ).mapCatching { result ->
            if (!result.isSuccess) {
                error("Login failed (HTTP ${result.statusCode})")
            }
            engine.ensureEmbeddedProxy()
            Unit
        }.onFailure { e ->
            Timber.w(e, "Interactive login failed")
            _state.update {
                it.copy(
                    connectionStatus = TailscaleConnectionStatus.ERROR,
                    lastError = e.message ?: "Tailscale login failed",
                )
            }
        }
    }

    suspend fun logout(): Result<Unit> {
        initialize()
        return engine.callLocalApi(
            method = "POST",
            endpoint = "logout",
        ).mapCatching { result ->
            if (!result.isSuccess) {
                error("Logout failed (HTTP ${result.statusCode})")
            }
            engine.stopEmbeddedProxy()
            config.clearAllEncryptedState()
            _state.update {
                it.copy(
                    connectionStatus = TailscaleConnectionStatus.NEEDS_LOGIN,
                    backendState = IpnBackendState.NEEDS_LOGIN,
                    isAuthenticated = false,
                    isVpnActive = false,
                    tailnetIp = null,
                    tailnetIps = emptyList(),
                    deviceName = null,
                    tailnetName = null,
                    authUrl = null,
                    lastError = null,
                    haReachableOverTailscale = null,
                )
            }
        }.onFailure { e ->
            Timber.w(e, "Logout failed")
            _state.update { it.copy(lastError = e.message ?: "Logout failed") }
        }
    }

    suspend fun refreshStatus() {
        engine.callLocalApi("GET", "status").onSuccess { result ->
            if (result.isSuccess && result.body.isNotBlank()) {
                runCatching { JSONObject(result.body) }
                    .onSuccess { statusJson -> applyStatusJson(statusJson) }
            }
        }
    }

    fun updateVpnPermission(granted: Boolean) {
        _state.update { it.copy(isVpnPermissionGranted = granted) }
    }

    fun updateVpnActive(active: Boolean) {
        _state.update { current ->
            val nextStatus = when {
                active && current.backendState == IpnBackendState.RUNNING -> TailscaleConnectionStatus.CONNECTED
                !active && current.connectionStatus == TailscaleConnectionStatus.CONNECTED ->
                    TailscaleConnectionStatus.DISCONNECTED
                else -> current.connectionStatus
            }
            current.copy(isVpnActive = active, connectionStatus = nextStatus)
        }
    }

    fun updateAutoConnect(enabled: Boolean) {
        config.autoConnectEnabled = enabled
        _state.update { it.copy(autoConnectEnabled = enabled) }
    }

    fun updateReconnectionStatus(status: ReconnectionStatus) {
        _state.update { it.copy(reconnectionStatus = status) }
    }

    fun updateHaReachable(reachable: Boolean?) {
        _state.update { it.copy(haReachableOverTailscale = reachable) }
    }

    fun setError(message: String?) {
        _state.update {
            it.copy(
                lastError = message,
                connectionStatus = if (message != null && !it.isVpnActive) {
                    TailscaleConnectionStatus.ERROR
                } else {
                    it.connectionStatus
                },
            )
        }
    }

    fun clearAuthUrl() {
        _state.update { it.copy(authUrl = null) }
    }

    private fun handleNotifyBytes(bytes: ByteArray) {
        val raw = String(bytes, Charsets.UTF_8)
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return

        val stateCode = if (json.has("State") && !json.isNull("State")) json.optInt("State", -1) else -1
        val errMessage = json.optString("ErrMessage", "").takeIf { it.isNotBlank() }
        val browseToUrl = json.optString("BrowseToURL", "").takeIf { it.isNotBlank() }
        val hasLoginFinished = json.has("LoginFinished") && !json.isNull("LoginFinished")
        val initialStatus = json.optJSONObject("InitialStatus")
        val selfChange = json.optJSONObject("SelfChange")
        val health = json.optJSONObject("Health")

        _state.update { current ->
            var backendState = current.backendState
            if (stateCode >= 0) {
                backendState = IpnBackendState.fromInt(stateCode)
            }

            val isAuthenticated = when (backendState) {
                IpnBackendState.NEEDS_LOGIN,
                IpnBackendState.IN_USE_OTHER_USER,
                IpnBackendState.NO_STATE -> false
                IpnBackendState.NEEDS_MACHINE_AUTH,
                IpnBackendState.STOPPED,
                IpnBackendState.STARTING,
                IpnBackendState.RUNNING,
                IpnBackendState.STOPPING -> true
            }
            if (isAuthenticated && !config.wantRunning) {
                config.wantRunning = true
            }

            val connectionStatus = when (backendState) {
                IpnBackendState.NEEDS_LOGIN -> TailscaleConnectionStatus.NEEDS_LOGIN
                IpnBackendState.NEEDS_MACHINE_AUTH -> TailscaleConnectionStatus.NEEDS_MACHINE_AUTH
                IpnBackendState.STARTING -> TailscaleConnectionStatus.CONNECTING
                IpnBackendState.RUNNING -> TailscaleConnectionStatus.CONNECTED
                IpnBackendState.STOPPING -> TailscaleConnectionStatus.DISCONNECTING
                IpnBackendState.STOPPED,
                IpnBackendState.NO_STATE,
                IpnBackendState.IN_USE_OTHER_USER -> TailscaleConnectionStatus.DISCONNECTED
            }

            val nextAuthUrl = when {
                hasLoginFinished || backendState == IpnBackendState.RUNNING -> null
                browseToUrl != null -> browseToUrl
                else -> current.authUrl
            }

            val healthWarnings = health?.let { parseHealthWarnings(it) } ?: current.healthWarnings

            current.copy(
                backendState = backendState,
                connectionStatus = if (errMessage != null && connectionStatus == TailscaleConnectionStatus.DISCONNECTED) {
                    TailscaleConnectionStatus.ERROR
                } else {
                    connectionStatus
                },
                isAuthenticated = isAuthenticated,
                authUrl = nextAuthUrl,
                lastError = errMessage ?: if (backendState == IpnBackendState.RUNNING) null else current.lastError,
                healthWarnings = healthWarnings,
            )
        }

        initialStatus?.let { applyStatusJson(it) }
        selfChange?.let { applySelfNodeJson(it, tailnetName = null) }
    }

    private fun applyStatusJson(status: JSONObject) {
        val tailnetName = status.optJSONObject("CurrentTailnet")?.optString("Name")?.takeIf { it.isNotBlank() }
        val self = status.optJSONObject("Self")
        if (self != null) {
            applySelfNodeJson(self, tailnetName)
        } else if (tailnetName != null) {
            _state.update { it.copy(tailnetName = tailnetName) }
        }
    }

    private fun applySelfNodeJson(self: JSONObject, tailnetName: String?) {
        val ipsArray = self.optJSONArray("TailscaleIPs") ?: self.optJSONArray("Addresses")
        val ips = buildList {
            if (ipsArray != null) {
                for (i in 0 until ipsArray.length()) {
                    val raw = ipsArray.optString(i).substringBefore('/').trim()
                    if (raw.isNotEmpty()) add(raw)
                }
            }
        }
        val ipv4 = ips.firstOrNull { !it.contains(':') } ?: ips.firstOrNull()
        val dnsName = self.optString("DNSName", "").trimEnd('.').takeIf { it.isNotBlank() }
        val hostName = self.optString("HostName", "").takeIf { it.isNotBlank() }
        val deviceName = dnsName?.substringBefore('.') ?: hostName

        _state.update { current ->
            current.copy(
                tailnetIp = ipv4 ?: current.tailnetIp,
                tailnetIps = if (ips.isNotEmpty()) ips else current.tailnetIps,
                deviceName = deviceName ?: current.deviceName,
                tailnetName = tailnetName ?: current.tailnetName,
            )
        }
    }

    private fun parseHealthWarnings(health: JSONObject): List<String> {
        val warningsObj = health.optJSONObject("Warnings") ?: return emptyList()
        val result = mutableListOf<String>()
        for (key in warningsObj.keys()) {
            val warning = warningsObj.optJSONObject(key) ?: continue
            val text = warning.optString("Text", "").takeIf { it.isNotBlank() } ?: continue
            result.add(text)
        }
        return result
    }

    companion object {
        // EngineUpdates (1) | InitialState (2) | Prefs (4) | InitialHealthState (128) |
        // PeerChanges (4096) | NoNetmap (8192) | InitialStatus (16384)
        private const val NOTIFY_WATCH_MASK = (1 or 2 or 4 or 128 or 4096 or 8192 or 16384).toLong()
    }
}
