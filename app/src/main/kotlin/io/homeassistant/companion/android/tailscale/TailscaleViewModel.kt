package io.homeassistant.companion.android.tailscale

import android.content.Intent
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel for the embedded Tailscale settings screen.
 */
@HiltViewModel
class TailscaleViewModel @Inject constructor(
    private val tailscaleManager: TailscaleManager,
) : ViewModel() {

    val uiState: StateFlow<TailscaleState> = tailscaleManager.state

    init {
        tailscaleManager.initialize()
    }

    fun prepareVpnIntent(): Intent? = tailscaleManager.prepareVpnIntent()

    fun onVpnPermissionResult(granted: Boolean) {
        tailscaleManager.onVpnPermissionResult(granted)
    }

    fun connect() {
        tailscaleManager.connect()
    }

    fun disconnect() {
        tailscaleManager.disconnect()
    }

    fun login() {
        tailscaleManager.startInteractiveLogin()
    }

    fun logout() {
        tailscaleManager.logout()
    }

    fun setAutoConnect(enabled: Boolean) {
        tailscaleManager.setAutoConnect(enabled)
    }

    fun clearError() {
        tailscaleManager.clearError()
    }

    fun onAuthUrlOpened() {
        tailscaleManager.clearAuthUrl()
    }
}
