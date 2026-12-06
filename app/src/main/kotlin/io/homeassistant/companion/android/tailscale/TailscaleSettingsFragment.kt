package io.homeassistant.companion.android.tailscale

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.common.compose.theme.HATheme
import timber.log.Timber

/**
 * Fragment hosting [TailscaleScreen] inside Home Assistant Companion settings,
 * handling Android VPN consent (`VpnService.prepare`) and browser-based OAuth login.
 */
@AndroidEntryPoint
class TailscaleSettingsFragment : Fragment() {

    private val viewModel: TailscaleViewModel by viewModels()

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            viewModel.onVpnPermissionResult(result.resultCode == Activity.RESULT_OK)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return ComposeView(requireContext()).apply {
            setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(state.authUrl) {
                    val url = state.authUrl ?: return@LaunchedEffect
                    openAuthUrlInBrowser(url)
                    viewModel.onAuthUrlOpened()
                }

                HATheme {
                    TailscaleScreen(
                        state = state,
                        onConnectClick = {
                            val prepareIntent = viewModel.prepareVpnIntent()
                            if (prepareIntent != null) {
                                vpnPermissionLauncher.launch(prepareIntent)
                            } else {
                                viewModel.connect()
                            }
                        },
                        onDisconnectClick = viewModel::disconnect,
                        onLoginClick = viewModel::login,
                        onLogoutClick = viewModel::logout,
                        onAutoConnectChanged = viewModel::setAutoConnect,
                        onDismissError = viewModel::clearError,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activity?.title = getString(commonR.string.tailscale_title)
    }

    private fun openAuthUrlInBrowser(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
            startActivity(intent)
        }.onFailure { e ->
            Timber.e(e, "Failed to open Tailscale auth URL in browser")
        }
    }
}
