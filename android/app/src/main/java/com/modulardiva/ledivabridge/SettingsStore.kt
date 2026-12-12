package com.modulardiva.ledivabridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Broker connection settings (everything except the password). */
data class MqttSettings(
    /** true = MQTT over secure WebSockets (Cloudflare), false = plain MQTT (LAN / Tailscale). */
    val useWss: Boolean = true,
    val host: String = "",
    val port: Int = 443,
    val path: String = "mqtt",
    val username: String = "",
    val autoConnect: Boolean = false,
) {
    val url: String get() = if (useWss) "wss://$host:$port/${path.trimStart('/')}" else "mqtt://$host:$port"
}

/**
 * App settings. The broker password is encrypted with a key kept in the Android Keystore,
 * so it is never stored as plain text and never appears in the source code.
 */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("lediva_settings", Context.MODE_PRIVATE)

    /** Short random ID made on first launch; used in the MQTT client ID and bridge topics. */
    val phoneId: String = prefs.getString("phone_id", null) ?: UUID.randomUUID().toString()
        .replace("-", "").take(8)
        .also { prefs.edit().putString("phone_id", it).apply() }

    fun loadMqtt(): MqttSettings = MqttSettings(
        useWss = prefs.getBoolean("mqtt_wss", true),
        host = prefs.getString("mqtt_host", null) ?: MqttSettings().host,
        port = prefs.getInt("mqtt_port", MqttSettings().port),
        path = prefs.getString("mqtt_path", null) ?: MqttSettings().path,
        username = prefs.getString("mqtt_user", "") ?: "",
        autoConnect = prefs.getBoolean("mqtt_auto", false),
    )

    /** Saves the settings. password = null keeps the stored one; "" clears it. */
    fun saveMqtt(s: MqttSettings, password: String?) {
        val edit = prefs.edit()
            .putBoolean("mqtt_wss", s.useWss)
            .putString("mqtt_host", s.host.trim())
            .putInt("mqtt_port", s.port)
            .putString("mqtt_path", s.path.trim().trimStart('/'))
            .putString("mqtt_user", s.username.trim())
            .putBoolean("mqtt_auto", s.autoConnect)
        if (password != null) {
            if (password.isEmpty()) edit.remove("mqtt_pass") else edit.putString("mqtt_pass", SecretBox.encrypt(password))
        }
        edit.apply()
    }

    fun hasPassword(): Boolean = prefs.contains("mqtt_pass")

    fun password(): String? = prefs.getString("mqtt_pass", null)?.let { SecretBox.decrypt(it) }

    /** Remembered so the bridge can pick up where it left off if Android restarts the app. */
    var boardsWanted: Boolean
        get() = prefs.getBoolean("boards_wanted", false)
        set(value) = prefs.edit().putBoolean("boards_wanted", value).apply()

    var mqttWanted: Boolean
        get() = prefs.getBoolean("mqtt_wanted", false)
        set(value) = prefs.edit().putBoolean("mqtt_wanted", value).apply()

    var themeMode: ThemeMode
        get() = runCatching { ThemeMode.valueOf(prefs.getString("theme", "SYSTEM")!!) }.getOrDefault(ThemeMode.SYSTEM)
        set(value) = prefs.edit().putString("theme", value.name).apply()
}

/** AES-GCM with a non-exportable key in the Android Keystore. */
private object SecretBox {
    private const val ALIAS = "lediva_mqtt_password_key"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(data, Base64.NO_WRAP)
    }

    /** Returns null if the value can't be decrypted (e.g. restored from a backup on another phone). */
    fun decrypt(stored: String): String? = runCatching {
        val (iv, data) = stored.split(":", limit = 2)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()
}
