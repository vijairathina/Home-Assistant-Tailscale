package io.homeassistant.companion.android.tailscale

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TailscaleIntegrationInstrumentedTest {

    @Test
    fun tailscaleConfigEncryptsAndDecryptsWithAndroidKeyStore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = TailscaleConfig(context)
        val key = "test_statestore_key"
        val secret = "tailscale-secret-value-123"

        config.encryptToPref(key, secret)
        val decrypted = config.decryptFromPref(key)
        assertEquals(secret, decrypted)

        config.encryptToPref(key, null)
    }

    @Test
    fun libtailscaleNativeEngineStartsAndRespondsToLocalApi() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = TailscaleConfig(context)
        val engine = TailscaleEngine(context, config)

        val proxy = engine.ensureEmbeddedProxy()
        assertNotNull(proxy)
        assertTrue(proxy.proxyPort() > 0)

        val statusResult = engine.callLocalApi("GET", "status")
        assertTrue(statusResult.isSuccess)
        assertTrue(statusResult.getOrThrow().isSuccess)
    }
}
