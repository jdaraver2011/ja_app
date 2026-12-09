package com.example.ja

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

/** Keeps the EPG Relay bearer feed URL encrypted locally and out of account sync/logs. */
internal class JaEpgRelayStore(context: Context) {
    private val prefs = context.getSharedPreferences("ja_epg_relay_secret", Context.MODE_PRIVATE)
    private val settings = context.getSharedPreferences("ja_epg_relay_settings", Context.MODE_PRIVATE)

    /** Defaults on for an existing saved feed so upgrading preserves current behavior. */
    fun isEnabled(): Boolean = settings.getBoolean(KEY_ENABLED, read() != null)

    fun setEnabled(enabled: Boolean) {
        check(settings.edit().putBoolean(KEY_ENABLED, enabled).commit()) { "Could not save EPG Relay setting." }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    fun read(): String? = runCatching {
        val saved = prefs.getString(KEY_VALUE, null) ?: return null
        val pieces = saved.split(":", limit = 2)
        require(pieces.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(pieces[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(pieces[1], Base64.NO_WRAP)), Charsets.UTF_8)
            .takeIf(::isAllowedUrl)
    }.getOrNull()

    fun save(value: String) {
        val cleaned = value.trim()
        require(isAllowedUrl(cleaned)) { "Enter a valid HTTPS EPG Relay XMLTV feed URL." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(cleaned.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        check(prefs.edit().putString(KEY_VALUE, "$iv:$data").commit()) { "Could not save the private EPG Relay link." }
    }

    fun clear() {
        check(prefs.edit().remove(KEY_VALUE).commit()) { "Could not remove the private EPG Relay link." }
        setEnabled(false)
    }

    companion object {
        private const val KEY_ALIAS = "ja.epg.relay.feed.v1"
        private const val KEY_VALUE = "encrypted_feed_url"
        private const val KEY_ENABLED = "enabled"

        fun isAllowedUrl(value: String): Boolean = runCatching {
            val uri = URI(value)
            val host = uri.host?.lowercase().orEmpty()
            uri.scheme.equals("https", true) && uri.userInfo == null && uri.fragment == null &&
                (host == "epgrelay.com" || host.endsWith(".epgrelay.com"))
        }.getOrDefault(false)
    }
}
