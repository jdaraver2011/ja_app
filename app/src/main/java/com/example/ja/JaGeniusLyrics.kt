package com.example.ja

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The Genius developer API returns song metadata and links to the lyrics page. */
internal object JaGeniusLyrics {
    data class Song(val title: String, val artist: String, val url: String)
    class ApiError(val reason: String) : IOException(reason)
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()

    fun validToken(token: String) = Regex("[A-Za-z0-9_.-]{20,1024}").matches(token.trim())

    suspend fun search(token: String, artist: String, title: String): List<Song> = withContext(Dispatchers.IO) {
        require(validToken(token) && artist.isNotBlank() && title.isNotBlank())
        val url = "https://api.genius.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", "${title.trim()} ${artist.trim()}".take(250)).build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiError(when (response.code) {
                401, 403 -> "Genius rejected the access token."
                429 -> "Genius rate limit reached. Try again later."
                else -> "Genius returned HTTP ${response.code}."
            })
            val source = response.body?.source() ?: throw ApiError("Genius returned an empty response.")
            if (source.request(1_048_577)) throw ApiError("Genius response was too large.")
            val hits = JSONObject(source.readUtf8()).optJSONObject("response")?.optJSONArray("hits")
                ?: throw ApiError("Unexpected Genius response.")
            (0 until hits.length()).mapNotNull { index ->
                val hit = hits.optJSONObject(index) ?: return@mapNotNull null
                if (hit.optString("type") != "song") return@mapNotNull null
                val song = hit.optJSONObject("result") ?: return@mapNotNull null
                val link = song.optString("url").toHttpUrlOrNull() ?: return@mapNotNull null
                if (!link.isHttps || link.host !in setOf("genius.com", "www.genius.com") ||
                    link.username.isNotEmpty() || link.password.isNotEmpty()) return@mapNotNull null
                val name = song.optString("full_title").ifBlank { song.optString("title") }
                val performer = song.optJSONObject("primary_artist")?.optString("name").orEmpty()
                if (name.isBlank() || performer.isBlank()) null else Song(name, performer, link.toString())
            }.distinctBy { it.url }.take(8)
        }
    }
}

/** Keeps the client access token on this device, encrypted with Android Keystore. */
internal class JaGeniusTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("ja_genius_token", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("ja.genius.token", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("ja.genius.token", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun read(): String? = runCatching {
        val saved = prefs.getString("token", null) ?: return@runCatching null
        val parts = saved.split(":")
        require(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    fun save(token: String) {
        require(JaGeniusLyrics.validToken(token))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(token.trim().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        check(prefs.edit().putString("token", "$iv:$data").commit())
    }
    fun clear() { prefs.edit().remove("token").apply() }
}
