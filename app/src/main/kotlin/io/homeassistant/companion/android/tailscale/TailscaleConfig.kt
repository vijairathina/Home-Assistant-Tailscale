package io.homeassistant.companion.android.tailscale

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import timber.log.Timber

/**
 * Persists Tailscale configuration and encrypts sensitive Go `statestore-*` keys
 * using an Android KeyStore AES-256-GCM key. Never logs credentials or key material.
 */
@Singleton
class TailscaleConfig @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    var autoConnectEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        set(value) {
            prefs.edit { putBoolean(KEY_AUTO_CONNECT, value) }
        }

    var wantRunning: Boolean
        get() = prefs.getBoolean(KEY_WANT_RUNNING, false)
        set(value) {
            prefs.edit { putBoolean(KEY_WANT_RUNNING, value) }
        }

    var customControlUrl: String?
        get() = prefs.getString(KEY_CONTROL_URL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit {
                if (value.isNullOrBlank()) remove(KEY_CONTROL_URL)
                else putString(KEY_CONTROL_URL, value.trim())
            }
        }

    fun encryptToPref(key: String, plaintext: String?) {
        synchronized(lock) {
            if (plaintext == null) {
                prefs.edit { remove(ENCRYPTED_PREFIX + key) }
                return
            }
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            prefs.edit(commit = true) { putString(ENCRYPTED_PREFIX + key, encoded) }
        }
    }

    fun decryptFromPref(key: String): String? {
        synchronized(lock) {
            val encoded = prefs.getString(ENCRYPTED_PREFIX + key, null) ?: return null
            return try {
                val combined = Base64.decode(encoded, Base64.NO_WRAP)
                if (combined.size < 2) return null
                val ivLength = combined[0].toInt() and 0xFF
                if (combined.size <= 1 + ivLength) return null
                val iv = combined.copyOfRange(1, 1 + ivLength)
                val ciphertext = combined.copyOfRange(1 + ivLength, combined.size)
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                Timber.e(e, "Failed to decrypt Tailscale preference")
                null
            }
        }
    }

    fun getStateStoreKeysJson(): String {
        val stateStorePrefix = ENCRYPTED_PREFIX + STATE_STORE_KEY_PREFIX
        val keys = prefs.all.keys
            .filter { it.startsWith(stateStorePrefix) }
            .map { it.removePrefix(stateStorePrefix) }
        return JSONArray(keys).toString()
    }

    fun clearAllEncryptedState() {
        synchronized(lock) {
            prefs.edit(commit = true) {
                prefs.all.keys
                    .filter { it.startsWith(ENCRYPTED_PREFIX) }
                    .forEach { remove(it) }
                putBoolean(KEY_WANT_RUNNING, false)
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) {
            return existing.secretKey
        }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "tailscale_secure_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ha_tailscale_aes_key"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val ENCRYPTED_PREFIX = "enc_"
        private const val STATE_STORE_KEY_PREFIX = "statestore-"
        private const val KEY_AUTO_CONNECT = "auto_connect_enabled"
        private const val KEY_WANT_RUNNING = "want_running"
        private const val KEY_CONTROL_URL = "custom_control_url"
    }
}
