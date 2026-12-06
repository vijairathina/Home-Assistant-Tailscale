package io.homeassistant.companion.android.tailscale

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.R
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.launch.LaunchActivity
import java.net.InetAddress
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import libtailscale.IPNService
import libtailscale.ParcelFileDescriptor as LibParcelFileDescriptor
import libtailscale.VPNServiceBuilder
import timber.log.Timber

/**
 * Android [VpnService] hosting the embedded Tailscale TUN interface via [libtailscale.IPNService].
 * Declared with `foregroundServiceType="systemExempted"` and `BIND_VPN_SERVICE` permission.
 */
@AndroidEntryPoint
class TailscaleVpnService : VpnService(), IPNService {

    @Inject
    lateinit var engine: TailscaleEngine

    @Inject
    lateinit var repository: TailscaleRepository

    @Inject
    lateinit var config: TailscaleConfig

    private val instanceId: String = UUID.randomUUID().toString()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var closed = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        engine.ensureStarted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP_VPN -> {
                config.wantRunning = false
                serviceScope.launch { repository.setWantRunning(false) }
                close()
                START_NOT_STICKY
            }

            ACTION_RESTART_VPN -> {
                closed = false
                startForegroundCompat(isConnecting = true)
                config.wantRunning = true
                serviceScope.launch {
                    repository.setWantRunning(true)
                    engine.requestVpn(this@TailscaleVpnService)
                }
                START_STICKY
            }

            ACTION_START_FOREGROUND_ONLY -> {
                // Keep process alive during interactive browser login.
                startForegroundCompat(isConnecting = true)
                START_NOT_STICKY
            }

            ACTION_START_VPN, SERVICE_INTERFACE -> {
                closed = false
                startForegroundCompat(isConnecting = true)
                config.wantRunning = true
                serviceScope.launch {
                    repository.setWantRunning(true)
                    engine.requestVpn(this@TailscaleVpnService)
                }
                START_STICKY
            }

            else -> {
                if (config.wantRunning && repository.state.value.isAuthenticated) {
                    closed = false
                    startForegroundCompat(isConnecting = true)
                    engine.requestVpn(this)
                    START_STICKY
                } else {
                    START_NOT_STICKY
                }
            }
        }
    }

    override fun onDestroy() {
        close()
        repository.updateVpnActive(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onRevoke() {
        Timber.i("Tailscale VPN permission revoked by system or another VPN app")
        config.wantRunning = false
        repository.updateVpnPermission(false)
        repository.updateVpnActive(false)
        serviceScope.launch { repository.setWantRunning(false) }
        close()
        super.onRevoke()
    }

    fun updateUnderlyingNetwork(network: Network?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val networks = network?.let { arrayOf(it) } ?: emptyArray()
            if (!setUnderlyingNetworks(networks)) {
                Timber.w("Failed to set underlying network on TailscaleVpnService")
            }
        }
    }

    // --- libtailscale.IPNService implementation ---

    override fun id(): String = instanceId

    override fun protect(fd: Int): Boolean = super.protect(fd)

    override fun newBuilder(): VPNServiceBuilder {
        val builder = Builder()
            .setSession("Home Assistant Tailscale")
            .setBlocking(true)
        // Per-app split tunneling: route only Home Assistant's own traffic through
        // the embedded Tailscale VPN so other apps on the device bypass the tunnel.
        runCatching { builder.addAllowedApplication(packageName) }
            .onFailure { Timber.w(it, "Failed to restrict Tailscale VPN to %s", packageName) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        return AndroidVpnServiceBuilder(builder)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { engine.serviceDisconnect(this) }
            .onFailure { Timber.w(it, "Error disconnecting Tailscale service") }
        disconnectVPN()
    }

    override fun disconnectVPN() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun updateVpnStatus(active: Boolean) {
        repository.updateVpnActive(active)
        if (active) {
            startForegroundCompat(isConnecting = false)
        }
    }

    private fun startForegroundCompat(isConnecting: Boolean) {
        val notification = buildNotification(isConnecting)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to start TailscaleVpnService in foreground")
        }
    }

    private fun buildNotification(isConnecting: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LaunchActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TailscaleVpnService::class.java).setAction(ACTION_STOP_VPN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val title = getString(commonR.string.tailscale_notification_title)
        val text = if (isConnecting) {
            getString(commonR.string.tailscale_notification_connecting)
        } else {
            val ip = repository.state.value.tailnetIp
            if (ip != null) {
                getString(commonR.string.tailscale_notification_connected_ip, ip)
            } else {
                getString(commonR.string.tailscale_notification_connected)
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(commonR.drawable.ic_stat_ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(
                0,
                getString(commonR.string.tailscale_disconnect),
                disconnectIntent,
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService<NotificationManager>() ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(commonR.string.tailscale_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(commonR.string.tailscale_notification_channel_description)
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private class AndroidVpnServiceBuilder(
        private val builder: VpnService.Builder,
    ) : VPNServiceBuilder {

        override fun addAddress(address: String, prefixLength: Int) {
            builder.addAddress(address, prefixLength)
        }

        override fun addDNSServer(address: String) {
            builder.addDnsServer(address)
        }

        override fun addRoute(address: String, prefixLength: Int) {
            builder.addRoute(address, prefixLength)
        }

        override fun excludeRoute(address: String, prefixLength: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val prefix = IpPrefix(InetAddress.getByName(address), prefixLength)
                builder.excludeRoute(prefix)
            }
        }

        override fun addSearchDomain(domain: String) {
            builder.addSearchDomain(domain)
        }

        override fun setMTU(mtu: Int) {
            builder.setMtu(mtu)
        }

        override fun establish(): LibParcelFileDescriptor? {
            val pfd: ParcelFileDescriptor = builder.establish() ?: return null
            return LibParcelFileDescriptor { pfd.detachFd() }
        }
    }

    companion object {
        const val ACTION_START_VPN = "io.homeassistant.companion.android.tailscale.START_VPN"
        const val ACTION_STOP_VPN = "io.homeassistant.companion.android.tailscale.STOP_VPN"
        const val ACTION_RESTART_VPN = "io.homeassistant.companion.android.tailscale.RESTART_VPN"
        const val ACTION_START_FOREGROUND_ONLY = "io.homeassistant.companion.android.tailscale.START_FOREGROUND_ONLY"

        private const val CHANNEL_ID = "tailscale_vpn_status"
        private const val NOTIFICATION_ID = 42420
    }
}
