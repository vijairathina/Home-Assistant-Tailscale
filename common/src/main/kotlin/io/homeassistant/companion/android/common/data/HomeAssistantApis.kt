package io.homeassistant.companion.android.common.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.CookieManager
import dagger.hilt.android.qualifiers.ApplicationContext
import io.homeassistant.companion.android.common.BuildConfig
import io.homeassistant.companion.android.common.data.servers.TailscaleConnectionStateProvider
import io.homeassistant.companion.android.common.util.kotlinJsonMapper
import io.homeassistant.companion.android.di.OkHttpConfigurator
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Optional
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * Provides shared HTTP infrastructure for communicating with Home Assistant servers.
 *
 * This class is a singleton to ensure a single [OkHttpClient] and [Retrofit] instance
 * are shared across the app. This enables proper connection pooling, reduces memory usage,
 * and ensures consistent configuration (timeouts, interceptors, TLS) for all API calls.
 */
@Singleton
class HomeAssistantApis @Inject constructor(
    private val tlsHelper: TLSHelper,
    @ApplicationContext private val appContext: Context,
    private val configurators: Set<@JvmSuppressWildcards OkHttpConfigurator>,
    private val tailscaleStateProvider: Optional<TailscaleConnectionStateProvider> = Optional.empty(),
) {
    companion object {
        private const val LOCAL_HOST = "http://localhost/"
        const val USER_AGENT = "User-Agent"
        private val ANDROID_DETAILS = "Android ${Build.VERSION.RELEASE}; ${Build.MODEL}"
        val USER_AGENT_STRING = "Home Assistant/${BuildConfig.VERSION_NAME} ($ANDROID_DETAILS)"

        private const val CALL_TIMEOUT = 30L
        private const val READ_TIMEOUT = 30L
    }

    private val okHttpMutex = Mutex()
    private val retrofitMutex = Mutex()

    @Volatile
    private var okHttpClient: OkHttpClient? = null

    @Volatile
    private var retrofit: Retrofit? = null

    suspend fun getOkHttpClient(): OkHttpClient {
        return okHttpClient ?: okHttpMutex.withLock {
            okHttpClient ?: configureOkHttpClient().build().also { okHttpClient = it }
        }
    }

    suspend fun getRetrofit(): Retrofit {
        return retrofit ?: retrofitMutex.withLock {
            retrofit ?: Retrofit
                .Builder()
                .addConverterFactory(
                    kotlinJsonMapper.asConverterFactory(
                        "application/json; charset=UTF-8".toMediaType(),
                    ),
                )
                .client(getOkHttpClient())
                .baseUrl(LOCAL_HOST)
                .build().also { retrofit = it }
        }
    }

    private suspend fun configureOkHttpClient(): OkHttpClient.Builder = withContext(Dispatchers.Default) {
        val builder = OkHttpClient.Builder()
        if (BuildConfig.DEBUG) {
            builder.addInterceptor(
                HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                },
            )
        }
        builder.addNetworkInterceptor {
            it.proceed(
                it.request()
                    .newBuilder()
                    .header(USER_AGENT, USER_AGENT_STRING)
                    .build(),
            )
        }

        val isWear = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)
        if (!isWear) {
            var cookieManager: CookieManager? = null
            try {
                cookieManager = CookieManager.getInstance()
            } catch (e: Exception) {
                // Noop
            }
            if (cookieManager != null) {
                builder.cookieJar(CookieJarCookieManagerShim())
            }
        }

        builder.callTimeout(CALL_TIMEOUT, TimeUnit.SECONDS)
        builder.readTimeout(READ_TIMEOUT, TimeUnit.SECONDS)

        builder.proxySelector(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                val host = uri?.host?.lowercase() ?: return listOf(Proxy.NO_PROXY)
                val port = tailscaleStateProvider.orElse(null)?.getEmbeddedProxyPort()
                    ?: return listOf(Proxy.NO_PROXY)
                if (isTailnetHostCandidate(host)) {
                    return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
                }
                return listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                // Fallback handled by OkHttp
            }
        })

        tlsHelper.setupOkHttpClientSSLSocketFactory(builder)

        configurators.forEach {
            it(builder)
        }

        return@withContext builder
    }

    private fun isTailnetHostCandidate(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) {
            return false
        }
        if (host.startsWith("192.168.") || host.startsWith("10.")) {
            return false
        }
        if (host.endsWith(".ts.net") || !host.contains('.')) {
            return true
        }
        val parts = host.split('.')
        if (parts.size == 4) {
            val first = parts[0].toIntOrNull()
            val second = parts[1].toIntOrNull()
            if (first == 100 && second != null && second in 64..127) {
                return true
            }
        }
        return false
    }
}
