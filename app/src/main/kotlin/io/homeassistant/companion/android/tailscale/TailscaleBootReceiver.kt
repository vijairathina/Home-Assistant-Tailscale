package io.homeassistant.companion.android.tailscale

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import timber.log.Timber

/**
 * Restores the embedded Tailscale VPN connection after device boot or app update
 * when auto-connect is enabled and VPN consent was previously granted.
 */
@AndroidEntryPoint
class TailscaleBootReceiver : BroadcastReceiver() {

    @Inject
    lateinit var tailscaleManager: TailscaleManager

    @Inject
    lateinit var tailscaleConfig: TailscaleConfig

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        Timber.d("TailscaleBootReceiver received %s", action)
        tailscaleManager.initialize()
        if (tailscaleConfig.autoConnectEnabled && tailscaleConfig.wantRunning && tailscaleManager.isVpnPrepared()) {
            tailscaleManager.connect()
        }
    }
}
