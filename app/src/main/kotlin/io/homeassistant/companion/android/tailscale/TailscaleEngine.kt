package io.homeassistant.companion.android.tailscale

import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.net.NetworkInterface
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libtailscale.AppContext
import libtailscale.Application as LibtailscaleApp
import libtailscale.EmbeddedProxy
import libtailscale.InputStream as LibInputStream
import libtailscale.IPNService
import libtailscale.Libtailscale
import libtailscale.NotificationCallback
import libtailscale.NotificationManager
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Result of a Tailscale LocalAPI HTTP call over the in-process Go bridge.
 */
data class LocalApiResult(
    val statusCode: Long,
    val body: String,
) {
    val isSuccess: Boolean get() = statusCode in 200..299
}

/**
 * Isolated bridge to the compiled Tailscale Go networking engine (`libtailscale.aar`).
 * Implements [libtailscale.AppContext] and exposes LocalAPI and notification stream primitives.
 */
@Singleton
class TailscaleEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val config: TailscaleConfig,
) : AppContext {

    private val initLock = Any()

    @Volatile
    private var libApp: LibtailscaleApp? = null

    @Volatile
    private var embeddedProxy: EmbeddedProxy? = null

    @Volatile
    var cachedDefaultNetwork: Network? = null
        private set

    @Volatile
    var cachedDefaultInterfaceName: String? = null
        private set

    private val hardwareKeys = ConcurrentHashMap<String, KeyPair>()

    fun ensureEmbeddedProxy(): EmbeddedProxy {
        embeddedProxy?.let { return it }
        synchronized(initLock) {
            embeddedProxy?.let { return it }
            val app = ensureStarted()
            Timber.d("Starting embedded Tailscale localhost proxy")
            val proxy = Libtailscale.startEmbeddedProxy(app)
            embeddedProxy = proxy
            return proxy
        }
    }

    fun stopEmbeddedProxy() {
        synchronized(initLock) {
            runCatching { embeddedProxy?.close() }
                .onFailure { Timber.w(it, "Error closing embedded Tailscale proxy") }
            embeddedProxy = null
        }
    }

    fun getEmbeddedProxyPort(): Int? =
        embeddedProxy?.proxyPort()?.toInt()?.takeIf { it > 0 }

    suspend fun resolveEmbeddedHost(host: String): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val ip = embeddedProxy?.resolveHost(host)?.takeIf { it.isNotBlank() }
            if (ip != null) listOf(ip) else emptyList()
        }.getOrDefault(emptyList())
    }

    suspend fun checkEmbeddedReachable(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            embeddedProxy?.checkReachable(host, port.toLong()) ?: false
        }.getOrDefault(false)
    }

    fun ensureStarted(): LibtailscaleApp {
        libApp?.let { return it }
        synchronized(initLock) {
            libApp?.let { return it }
            val dataDir = context.filesDir.resolve("tailscale").apply { mkdirs() }.absolutePath
            Timber.d("Starting libtailscale engine in %s", dataDir)
            val started = Libtailscale.start(
                dataDir,
                dataDir,
                hardwareAttestationKeySupported(),
                this,
            )
            libApp = started
            return started
        }
    }

    fun updateActiveNetwork(
        network: Network?,
        interfaceName: String,
        gateway: String,
        dnsConfigJson: String,
    ) {
        cachedDefaultNetwork = network
        cachedDefaultInterfaceName = interfaceName.ifBlank { null }
        val handle = network?.networkHandle ?: 0L
        try {
            Libtailscale.onAndroidNetworkChanged(interfaceName, handle, gateway, dnsConfigJson)
        } catch (e: Exception) {
            Timber.w(e, "Failed to notify libtailscale of network change")
        }
    }

    fun requestVpn(service: IPNService) {
        ensureStarted()
        Libtailscale.requestVPN(service)
    }

    fun serviceDisconnect(service: IPNService) {
        Libtailscale.serviceDisconnect(service)
    }

    fun watchNotifications(mask: Long, onNotify: (ByteArray) -> Unit): NotificationManager {
        val app = ensureStarted()
        return app.watchNotifications(
            mask,
            NotificationCallback { bytes ->
                if (bytes != null) {
                    onNotify(bytes)
                }
            },
        )
    }

    suspend fun callLocalApi(
        method: String,
        endpoint: String,
        body: ByteArray? = null,
        timeoutMillis: Long = DEFAULT_LOCAL_API_TIMEOUT_MS,
    ): Result<LocalApiResult> = withContext(Dispatchers.IO) {
        runCatching {
            val app = ensureStarted()
            val fullEndpoint = if (endpoint.startsWith("/")) endpoint else "/localapi/v0/$endpoint"
            val inputStream = body?.let { ByteArrayLibInputStream(it) }
            val response = app.callLocalAPI(timeoutMillis, method, fullEndpoint, inputStream)
            val bytes = response.bodyBytes() ?: ByteArray(0)
            LocalApiResult(
                statusCode = response.statusCode(),
                body = String(bytes, Charsets.UTF_8),
            )
        }
    }

    // --- libtailscale.AppContext implementation ---

    override fun log(tag: String?, logLine: String?) {
        // Avoid logging sensitive control URLs or tokens from Go logs in release builds.
        if (!logLine.isNullOrBlank()) {
            Timber.tag(tag ?: "libtailscale").d(logLine)
        }
    }

    override fun encryptToPref(key: String?, value: String?) {
        if (key != null) {
            config.encryptToPref(key, value)
        }
    }

    override fun decryptFromPref(key: String?): String =
        if (key != null) config.decryptFromPref(key).orEmpty() else ""

    override fun getStateStoreKeysJSON(): String = config.getStateStoreKeysJson()

    override fun getOSVersion(): String = Build.VERSION.RELEASE ?: "unknown"

    override fun getSDKInt(): Long = Build.VERSION.SDK_INT.toLong()

    override fun getDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return if (model.startsWith(manufacturer, ignoreCase = true)) {
            model.ifBlank { "Android" }
        } else {
            "$manufacturer $model".trim().ifBlank { "Android" }
        }
    }

    override fun getInstallSource(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            }.getOrNull() ?: "unknown"
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                context.packageManager.getInstallerPackageName(context.packageName)
            }.getOrNull() ?: "unknown"
        }

    override fun shouldUseGoogleDNSFallback(): Boolean = true

    override fun isChromeOS(): Boolean =
        context.packageManager.hasSystemFeature("org.chromium.arc") ||
            context.packageManager.hasSystemFeature("org.chromium.arc.device_management")

    override fun isClientLoggingEnabled(): Boolean = false

    override fun getInterfacesAsJson(): String {
        val out = JSONArray()
        val interfaces = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())

        for (nif in interfaces) {
            try {
                val addrs = JSONArray()
                for (ia in nif.interfaceAddresses) {
                    val host = ia.address?.hostAddress ?: continue
                    addrs.put(
                        JSONObject().apply {
                            put("ip", host)
                            put("prefixLen", ia.networkPrefixLength.toInt())
                        },
                    )
                }
                out.put(
                    JSONObject().apply {
                        put("name", nif.name)
                        put("index", nif.index)
                        put("mtu", nif.mtu)
                        put("up", nif.isUp)
                        put("broadcast", nif.supportsMulticast())
                        put("loopback", nif.isLoopback)
                        put("pointToPoint", nif.isPointToPoint)
                        put("multicast", nif.supportsMulticast())
                        put("addrs", addrs)
                    },
                )
            } catch (_: Exception) {
                continue
            }
        }
        return out.toString()
    }

    override fun getSyspolicyStringValue(key: String?): String = ""

    override fun getSyspolicyBooleanValue(key: String?): Boolean = false

    override fun getSyspolicyStringArrayJSONValue(key: String?): String = "[]"

    override fun hardwareAttestationKeySupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    override fun hardwareAttestationKeyCreate(): String {
        if (!hardwareAttestationKeySupported()) {
            throw UnsupportedOperationException("StrongBox hardware attestation is not supported")
        }
        val id = generateKeyId()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            id,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setDigests(KeyProperties.DIGEST_NONE)
            .setIsStrongBoxBacked(true)
            .build()
        kpg.initialize(spec)
        hardwareKeys[id] = kpg.generateKeyPair()
        return id
    }

    override fun hardwareAttestationKeyRelease(id: String?) {
        if (id != null) hardwareKeys.remove(id)
    }

    override fun hardwareAttestationKeyPublic(id: String?): ByteArray {
        val kp = id?.let { hardwareKeys[it] } ?: error("Unknown hardware key id")
        return kp.public.encoded
    }

    override fun hardwareAttestationKeySign(id: String?, data: ByteArray?): ByteArray {
        val kp = id?.let { hardwareKeys[it] } ?: error("Unknown hardware key id")
        return Signature.getInstance("NONEwithECDSA").run {
            initSign(kp.private)
            update(data ?: ByteArray(0))
            sign()
        }
    }

    override fun hardwareAttestationKeyLoad(id: String?) {
        if (id == null) error("Key id is null")
        if (hardwareKeys.containsKey(id)) return
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = ks.getEntry(id, null) as? KeyStore.PrivateKeyEntry
            ?: error("Hardware key not found in AndroidKeyStore")
        hardwareKeys[id] = KeyPair(entry.certificate.publicKey, entry.privateKey)
    }

    override fun bindSocketToNetwork(fd: Int): Boolean {
        val net = cachedDefaultNetwork ?: return false
        return try {
            ParcelFileDescriptor.fromFd(fd).use { pfd ->
                net.bindSocket(pfd.fileDescriptor)
            }
            true
        } catch (e: Exception) {
            Timber.w(e, "bindSocketToNetwork failed for fd=%d", fd)
            false
        }
    }

    override fun getUserCACertsPEM(): ByteArray {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val sb = StringBuilder()
            for (alias in ks.aliases()) {
                if (!alias.startsWith("user:")) continue
                val cert = ks.getCertificate(alias) ?: continue
                val pem = android.util.Base64.encodeToString(cert.encoded, android.util.Base64.NO_WRAP)
                sb.append("-----BEGIN CERTIFICATE-----\n")
                pem.chunked(64).forEach { sb.append(it).append('\n') }
                sb.append("-----END CERTIFICATE-----\n")
            }
            sb.toString().toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            Timber.w(e, "Failed to read user CA certs")
            ByteArray(0)
        }
    }

    private fun generateKeyId(): String {
        var id: String
        do {
            id = Random.nextBytes(4).joinToString("") { "%02x".format(it) }
        } while (hardwareKeys.containsKey(id))
        return id
    }

    private class ByteArrayLibInputStream(bytes: ByteArray) : LibInputStream {
        private val stream = ByteArrayInputStream(bytes)
        override fun read(): ByteArray? {
            val buf = ByteArray(4096)
            val n = stream.read(buf)
            return if (n <= 0) null else buf.copyOf(n)
        }

        override fun close() {
            stream.close()
        }
    }

    companion object {
        private const val DEFAULT_LOCAL_API_TIMEOUT_MS = 10_000L
    }
}
