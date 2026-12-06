package io.homeassistant.companion.android.tailscale

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import libtailscale.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TailscaleRepositoryTest {

    private lateinit var engine: TailscaleEngine
    private lateinit var config: TailscaleConfig
    private lateinit var repository: TailscaleRepository
    private var notifyCallback: ((ByteArray) -> Unit)? = null

    @Before
    fun setUp() {
        engine = mockk(relaxed = true)
        val context = ApplicationProvider.getApplicationContext<Context>()
        config = TailscaleConfig(context)

        every { engine.watchNotifications(any(), any()) } answers {
            notifyCallback = secondArg()
            mockk<NotificationManager>(relaxed = true)
        }
        coEvery { engine.callLocalApi(any(), any(), any(), any()) } returns Result.success(
            LocalApiResult(200L, "{}"),
        )

        repository = TailscaleRepository(engine, config)
    }

    @Test
    fun `initial state reflects disconnected and unauthenticated`() {
        val state = repository.state.value
        assertEquals(TailscaleConnectionStatus.DISCONNECTED, state.connectionStatus)
        assertFalse(state.isAuthenticated)
        assertFalse(state.isVpnActive)
        assertNull(state.tailnetIp)
    }

    @Test
    fun `notify NeedsLogin with BrowseToURL updates state and authUrl`() {
        repository.initialize()
        val payload = """
            {
              "State": 2,
              "BrowseToURL": "https://login.tailscale.com/a/test-auth-token"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        notifyCallback?.invoke(payload)

        val state = repository.state.value
        assertEquals(TailscaleConnectionStatus.NEEDS_LOGIN, state.connectionStatus)
        assertEquals(IpnBackendState.NEEDS_LOGIN, state.backendState)
        assertFalse(state.isAuthenticated)
        assertEquals("https://login.tailscale.com/a/test-auth-token", state.authUrl)
    }

    @Test
    fun `notify Running with InitialStatus populates IP, device name, and clears authUrl`() {
        repository.initialize()
        val payload = """
            {
              "State": 6,
              "LoginFinished": {},
              "InitialStatus": {
                "CurrentTailnet": { "Name": "example.ts.net" },
                "Self": {
                  "DNSName": "pixel-8.example.ts.net.",
                  "HostName": "pixel-8",
                  "TailscaleIPs": ["100.64.12.34", "fd7a:115c:a1e0::1"]
                }
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        notifyCallback?.invoke(payload)

        val state = repository.state.value
        assertEquals(TailscaleConnectionStatus.CONNECTED, state.connectionStatus)
        assertTrue(state.isAuthenticated)
        assertNull(state.authUrl)
        assertEquals("100.64.12.34", state.tailnetIp)
        assertEquals(listOf("100.64.12.34", "fd7a:115c:a1e0::1"), state.tailnetIps)
        assertEquals("pixel-8", state.deviceName)
        assertEquals("example.ts.net", state.tailnetName)
    }

    @Test
    fun `logout clears authentication and tailnet metadata`() = runTest {
        repository.initialize()
        notifyCallback?.invoke(
            """{"State": 6, "InitialStatus": {"Self": {"TailscaleIPs": ["100.64.1.2"]}}}"""
                .toByteArray(Charsets.UTF_8),
        )

        val result = repository.logout()
        assertTrue(result.isSuccess)

        val state = repository.state.value
        assertEquals(TailscaleConnectionStatus.NEEDS_LOGIN, state.connectionStatus)
        assertFalse(state.isAuthenticated)
        assertNull(state.tailnetIp)
        assertTrue(state.tailnetIps.isEmpty())
    }
}
