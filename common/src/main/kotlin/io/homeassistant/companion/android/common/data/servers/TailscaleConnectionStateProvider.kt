package io.homeassistant.companion.android.common.data.servers

import kotlinx.coroutines.flow.StateFlow

/**
 * Provides embedded Tailscale VPN state to `:common` networking and URL-selection components
 * without coupling `:common` to `libtailscale.aar`.
 */
interface TailscaleConnectionStateProvider {
    val isTailscaleConnected: StateFlow<Boolean>

    fun isTailscaleVpnActive(): Boolean

    fun getTailnetIps(): List<String>

    suspend fun verifyServerReachability(url: String): Boolean

    fun getEmbeddedProxyPort(): Int? = null

    suspend fun resolveTailscaleHostname(hostname: String): List<String> = emptyList()

    suspend fun checkReachableViaTailscale(hostname: String, port: Int): Boolean = false
}
