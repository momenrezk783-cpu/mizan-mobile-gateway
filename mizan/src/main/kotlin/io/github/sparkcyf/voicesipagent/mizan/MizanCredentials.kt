package io.github.sparkcyf.voicesipagent.mizan

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A tenant-scoped device identity. The secret is issued once by the Mizan backend
 * at enrollment and is sealed with a non-exportable Android Keystore key.
 */
data class MizanCredentials(
    val serverUrl: String,
    val deviceId: String,
    val secret: String,
    val tenantSlug: String? = null,
) {
    val valid: Boolean get() = serverUrl.isNotBlank() && deviceId.isNotBlank() && secret.isNotBlank()
}

object MizanServer {
    private val DEVICE = Regex("^dv_[0-9a-fA-F-]{36}$")
    private val ID = Regex("^[A-Za-z0-9_-]{8,128}$")

    fun normalize(url: String): String? = try {
        val trimmed = url.trim().trimEnd('/')
        val uri = URI(trimmed)
        // Outbound WSS only: the control plane is never a cleartext endpoint.
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null ||
            uri.query != null || uri.fragment != null) null
        else trimmed
    } catch (_: Exception) { null }

    fun validDeviceId(id: String): Boolean = DEVICE.matches(id.trim())

    fun validSecret(secret: String): Boolean = secret.trim().startsWith("mzd_") && ID.matches(secret.trim().removePrefix("mzd_"))
}

/**
 * Persists the server URL and device id in plain SharedPreferences and the
 * device secret under Android Keystore AES-GCM. Nothing is ever logged.
 */
class MizanCredentialStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("mizan_gateway", Context.MODE_PRIVATE)

    fun load(): MizanCredentials? {
        val server = prefs.getString("server", null) ?: return null
        val deviceId = prefs.getString("device_id", null) ?: return null
        val sealed = prefs.getString("secret_sealed", null) ?: return null
        val secret = unseal(sealed) ?: return null
        return MizanCredentials(server, deviceId, secret, prefs.getString("tenant_slug", null))
    }

    fun save(credentials: MizanCredentials): Boolean {
        val server = MizanServer.normalize(credentials.serverUrl) ?: return false
        if (!MizanServer.validDeviceId(credentials.deviceId)) return false
        if (!MizanServer.validSecret(credentials.secret)) return false
        return runCatching {
            prefs.edit()
                .putString("server", server)
                .putString("device_id", credentials.deviceId.trim())
                .putString("tenant_slug", credentials.tenantSlug)
                .putString("secret_sealed", seal(credentials.secret.trim()))
                .apply()
            true
        }.getOrDefault(false)
    }

    fun clear() {
        prefs.edit().remove("secret_sealed").apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun seal(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun unseal(sealed: String): String? = runCatching {
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val KEY_ALIAS = "mizan-device-secret"
    }
}
