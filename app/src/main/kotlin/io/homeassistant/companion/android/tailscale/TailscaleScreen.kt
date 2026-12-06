package io.homeassistant.companion.android.tailscale

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.homeassistant.companion.android.common.R as commonR

/**
 * Jetpack Compose settings screen for embedded Tailscale VPN management.
 */
@Composable
fun TailscaleScreen(
    state: TailscaleState,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onLoginClick: () -> Unit,
    onLogoutClick: () -> Unit,
    onAutoConnectChanged: (Boolean) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val notAvailable = stringResource(commonR.string.tailscale_not_available)
    val statusText = when (state.connectionStatus) {
        TailscaleConnectionStatus.CONNECTED -> stringResource(commonR.string.tailscale_status_connected)
        TailscaleConnectionStatus.CONNECTING -> stringResource(commonR.string.tailscale_status_connecting)
        TailscaleConnectionStatus.DISCONNECTING -> stringResource(commonR.string.tailscale_status_disconnecting)
        TailscaleConnectionStatus.DISCONNECTED -> stringResource(commonR.string.tailscale_status_disconnected)
        TailscaleConnectionStatus.NEEDS_LOGIN -> stringResource(commonR.string.tailscale_status_needs_login)
        TailscaleConnectionStatus.NEEDS_MACHINE_AUTH -> stringResource(commonR.string.tailscale_status_needs_machine_auth)
        TailscaleConnectionStatus.ERROR -> stringResource(commonR.string.tailscale_status_error)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(commonR.string.tailscale_status_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state.connectionStatus == TailscaleConnectionStatus.CONNECTED) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.connectionStatus == TailscaleConnectionStatus.CONNECTED ||
                        state.connectionStatus == TailscaleConnectionStatus.CONNECTING
                    ) {
                        Button(
                            onClick = onDisconnectClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(commonR.string.tailscale_disconnect))
                        }
                    } else {
                        Button(
                            onClick = onConnectClick,
                            enabled = state.isAuthenticated,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(commonR.string.tailscale_connect))
                        }
                    }

                    if (state.isAuthenticated) {
                        OutlinedButton(
                            onClick = onLogoutClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(commonR.string.tailscale_logout))
                        }
                    } else {
                        OutlinedButton(
                            onClick = onLoginClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(commonR.string.tailscale_login))
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DetailRow(
                    label = stringResource(commonR.string.tailscale_ip_label),
                    value = state.tailnetIp ?: notAvailable,
                )
                DetailRow(
                    label = stringResource(commonR.string.tailscale_device_name_label),
                    value = state.deviceName ?: notAvailable,
                )
                DetailRow(
                    label = stringResource(commonR.string.tailscale_tailnet_label),
                    value = state.tailnetName ?: notAvailable,
                )
                DetailRow(
                    label = stringResource(commonR.string.tailscale_reconnection_label),
                    value = state.reconnectionStatus.name.lowercase().replace('_', ' '),
                )
                state.haReachableOverTailscale?.let { reachable ->
                    DetailRow(
                        label = stringResource(commonR.string.tailscale_ha_reachability_label),
                        value = if (reachable) {
                            stringResource(commonR.string.tailscale_ha_reachable)
                        } else {
                            stringResource(commonR.string.tailscale_ha_unreachable)
                        },
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 16.dp),
                ) {
                    Text(
                        text = stringResource(commonR.string.tailscale_auto_connect_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(commonR.string.tailscale_auto_connect_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.autoConnectEnabled,
                    onCheckedChange = onAutoConnectChanged,
                )
            }
        }

        state.lastError?.let { errorMessage ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(commonR.string.tailscale_last_error_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    TextButton(onClick = onDismissError) {
                        Text(stringResource(commonR.string.ok))
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}
