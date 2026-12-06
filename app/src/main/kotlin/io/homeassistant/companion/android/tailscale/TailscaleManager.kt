package io.homeassistant.companion.android.tailscale

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import dagger.hilt.android.qualifiers.ApplicationContext
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.data.servers.TailscaleConnectionStateProvider
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Orchestrates the embedded Tailscale VPN lifecycle, network transitions,
 * automatic reconnection, and Home Assistant reachability verification.
 */
@Singleton
class TailscaleManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: TailscaleEngine,
    private val repository: TailscaleRepository,
    private val config: TailscaleConfig,
    private val serverManagerProvider: Provider<ServerManager>,
) : TailscaleConnectionStateProvider {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivityManager: ConnectivityManager? = context.getSystemService()

    private data class TrackedNetwork(
        var capabilities: NetworkCapabilities,
        var linkProperties: LinkProperties? = null,
    )

    private val activeNonVpnNetworks = ConcurrentHashMap<Network, TrackedNetwork>()
    private var networkMonitorRegistered = false
    private var reconnectJob: Job? = null
    private var initialized = false

    val state: StateFlow<TailscaleState> = repository.state

    override val isTailscaleConnected: StateFlow<Boolean> = repository.state
        .map { it.connectionStatus == TailscaleConnectionStatus.CONNECTED }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, false)

    override fun isTailscaleVpnActive(): Boolean =
        repository.state.value.connectionStatus == TailscaleConnectionStatus.CONNECTED

    override fun getTailnetIps(): List<String> = repository.state.value.tailnetIps

    override fun getEmbeddedProxyPort(): Int? =
        if (isTailscaleVpnActive()) engine.getEmbeddedProxyPort() else null

    override suspend fun resolveTailscaleHostname(hostname: String): List<String> =
        engine.resolveEmbeddedHost(hostname)

    override suspend fun checkReachableViaTailscale(hostname: String, port: Int): Boolean =
        engine.checkEmbeddedReachable(hostname, port)

    fun initialize() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            registerNetworkCallback()
            observeStateForAutoReconnectAndReachability()
            if (config.wantRunning) {
                scope.launch {
                    repository.initialize()
                    repository.updateVpnPermission(isVpnPrepared())
                    if (config.autoConnectEnabled && repository.state.value.isAuthenticated && !isTailscaleVpnActive()) {
                        connect()
                    }
                }
            }
        }
    }

    fun isVpnPrepared(): Boolean = true

    fun prepareVpnIntent(): Intent? = null

    fun onVpnPermissionResult(granted: Boolean) {
        repository.updateVpnPermission(granted)
        if (granted) {
            connect()
        } else {
            repository.setError("VPN permission was denied by the user")
        }
    }

    fun connect() {
        initialize()
        repository.updateVpnPermission(true)
        repository.setError(null)
        repository.updateReconnectionStatus(ReconnectionStatus.IDLE)
        scope.launch {
            repository.connectEmbedded()
            applyWebViewProxyIfReady()
        }
    }

    fun disconnect() {
        reconnectJob?.cancel()
        repository.updateReconnectionStatus(ReconnectionStatus.IDLE)
        clearWebViewProxy()
        repository.disconnectEmbedded()
    }

    fun startInteractiveLogin() {
        initialize()
        scope.launch {
            repository.startInteractiveLogin()
        }
    }

    fun logout() {
        reconnectJob?.cancel()
        disconnect()
        scope.launch {
            repository.logout()
        }
    }

    fun setAutoConnect(enabled: Boolean) {
        repository.updateAutoConnect(enabled)
        if (enabled && repository.state.value.isAuthenticated && !isTailscaleVpnActive() && isVpnPrepared()) {
            connect()
        }
    }

    fun clearError() {
        repository.setError(null)
    }

    fun clearAuthUrl() {
        repository.clearAuthUrl()
    }

    override suspend fun verifyServerReachability(url: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val parsed = java.net.URI(url)
            val host = parsed.host ?: return@withContext false
            val port = if (parsed.port > 0) parsed.port else if (parsed.scheme == "https") 443 else 80
            engine.checkEmbeddedReachable(host, port)
        } catch (e: Exception) {
            Timber.d(e, "HA reachability check failed for %s", url)
            false
        }
    }

    private fun verifyConfiguredServersReachability() {
        scope.launch {
            val servers = runCatching { serverManagerProvider.get().servers() }.getOrDefault(emptyList())
            val externalUrls = servers.mapNotNull { it.connection.externalUrl.takeIf { u -> u.isNotBlank() } }
            if (externalUrls.isEmpty()) {
                repository.updateHaReachable(null)
                return@launch
            }
            val anyReachable = externalUrls.any { verifyServerReachability(it) }
            repository.updateHaReachable(anyReachable)
        }
    }

    private fun observeStateForAutoReconnectAndReachability() {
        scope.launch {
            repository.state
                .map { it.connectionStatus }
                .distinctUntilChanged()
                .collect { status ->
                    when (status) {
                        TailscaleConnectionStatus.CONNECTED -> {
                            reconnectJob?.cancel()
                            repository.updateReconnectionStatus(ReconnectionStatus.IDLE)
                            applyWebViewProxyIfReady()
                            verifyConfiguredServersReachability()
                        }

                        TailscaleConnectionStatus.DISCONNECTED,
                        TailscaleConnectionStatus.ERROR -> {
                            clearWebViewProxy()
                            repository.updateHaReachable(null)
                            if (config.autoConnectEnabled && config.wantRunning && repository.state.value.isAuthenticated) {
                                scheduleAutoReconnect()
                            }
                        }

                        else -> Unit
                    }
                }
        }
    }

    private fun scheduleAutoReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var attempt = 0
            while (config.autoConnectEnabled && config.wantRunning && !isTailscaleVpnActive()) {
                if (activeNonVpnNetworks.isEmpty()) {
                    repository.updateReconnectionStatus(ReconnectionStatus.WAITING_FOR_NETWORK)
                    delay(NETWORK_POLL_DELAY_MS)
                    continue
                }
                if (!isVpnPrepared()) {
                    repository.updateReconnectionStatus(ReconnectionStatus.FAILED)
                    break
                }
                val delayMs = (BASE_RECONNECT_DELAY_MS shl attempt.coerceAtMost(4)).coerceAtMost(MAX_RECONNECT_DELAY_MS)
                repository.updateReconnectionStatus(ReconnectionStatus.BACKOFF)
                delay(delayMs)
                if (!config.autoConnectEnabled || !config.wantRunning || isTailscaleVpnActive()) break
                repository.updateReconnectionStatus(ReconnectionStatus.RECONNECTING)
                connect()
                attempt++
                delay(RECONNECT_VERIFY_DELAY_MS)
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkMonitorRegistered) return
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        runCatching {
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val caps = cm.getNetworkCapabilities(network) ?: return
                        activeNonVpnNetworks[network] = TrackedNetwork(caps, cm.getLinkProperties(network))
                        publishPreferredNetwork()
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        activeNonVpnNetworks.compute(network) { _, existing ->
                            (existing ?: TrackedNetwork(networkCapabilities)).apply {
                                capabilities = networkCapabilities
                            }
                        }
                        publishPreferredNetwork()
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        activeNonVpnNetworks.computeIfPresent(network) { _, existing ->
                            existing.apply { this.linkProperties = linkProperties }
                        }
                        publishPreferredNetwork()
                    }

                    override fun onLost(network: Network) {
                        activeNonVpnNetworks.remove(network)
                        publishPreferredNetwork()
                    }
                },
            )
            networkMonitorRegistered = true
        }.onFailure { Timber.e(it, "Failed to register ConnectivityManager network callback") }
    }

    private fun publishPreferredNetwork() {
        val preferred = pickPreferredNetwork()
        if (preferred == null) {
            engine.updateActiveNetwork(null, "", "", "{}")
            return
        }
        val (network, info) = preferred
        val linkProps = info.linkProperties
        val ifname = linkProps?.interfaceName.orEmpty()
        val gateway = linkProps?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
            ?: linkProps?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress
            ?: ""

        val dnsJson = JSONObject().apply {
            val resolvers = JSONArray()
            linkProps?.dnsServers?.forEach { addr ->
                addr.hostAddress?.let { resolvers.put(it) }
            }
            put("Nameservers", resolvers)
            val domains = JSONArray()
            linkProps?.domains?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach {
                domains.put(it)
            }
            put("SearchDomains", domains)
        }.toString()

        engine.updateActiveNetwork(network, ifname, gateway, dnsJson)

        if (config.autoConnectEnabled && config.wantRunning &&
            repository.state.value.isAuthenticated && !isTailscaleVpnActive() && isVpnPrepared()
        ) {
            scheduleAutoReconnect()
        }
    }

    private fun pickPreferredNetwork(): Pair<Network, TrackedNetwork>? {
        val entries = activeNonVpnNetworks.entries.map { it.key to it.value }
        return entries.firstOrNull { (_, info) ->
            info.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                info.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } ?: entries.firstOrNull { (_, info) ->
            info.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } ?: entries.firstOrNull()
    }

    private fun applyWebViewProxyIfReady() {
        val port = engine.getEmbeddedProxyPort() ?: return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Timber.w("WebView PROXY_OVERRIDE is not supported on this device")
            return
        }
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("127.0.0.1:$port", ProxyConfig.MATCH_ALL_SCHEMES)
            .addBypassRule("localhost")
            .addBypassRule("127.0.0.1")
            .addBypassRule("192.168.*")
            .addBypassRule("10.*")
            .addBypassRule("*.local")
            .build()
        ContextCompat.getMainExecutor(context).execute {
            runCatching {
                ProxyController.getInstance().setProxyOverride(
                    proxyConfig,
                    ContextCompat.getMainExecutor(context),
                ) {
                    Timber.d("WebView ProxyController configured for embedded Tailscale on 127.0.0.1:%d", port)
                }
            }.onFailure { Timber.w(it, "Failed to configure WebView ProxyController") }
        }
    }

    private fun clearWebViewProxy() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        ContextCompat.getMainExecutor(context).execute {
            runCatching {
                ProxyController.getInstance().clearProxyOverride(
                    ContextCompat.getMainExecutor(context),
                ) {
                    Timber.d("Cleared WebView ProxyController override")
                }
            }.onFailure { Timber.w(it, "Failed to clear WebView ProxyController") }
        }
    }

    companion object {
        private const val NETWORK_POLL_DELAY_MS = 2_000L
        private const val BASE_RECONNECT_DELAY_MS = 2_000L
        private const val MAX_RECONNECT_DELAY_MS = 32_000L
        private const val RECONNECT_VERIFY_DELAY_MS = 5_000L
    }
}
