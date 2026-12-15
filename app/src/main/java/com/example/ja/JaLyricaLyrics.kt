package com.example.ja

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Lyrica's public lyrics endpoint needs no Deezer session or credentials. */
internal object JaLyricaLyrics {
    const val DEFAULT_BASE = "https://test-0k.onrender.com"
    private const val MAX_BYTES = 1_048_576L
    private val client = OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()

    data class Line(val milliseconds: Long, val text: String)
    data class Lyrics(val text: String, val lines: List<Line>, val credits: String)

    fun validBase(value: String): HttpUrl? = value.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.query == null && it.fragment == null
    }

    fun base(context: Context): String = context.getSharedPreferences("ja_lyrica", Context.MODE_PRIVATE)
        .getString("base", DEFAULT_BASE).orEmpty().takeIf { validBase(it) != null } ?: DEFAULT_BASE

    fun saveBase(context: Context, value: String): Boolean {
        val url = validBase(value) ?: return false
        context.getSharedPreferences("ja_lyrica", Context.MODE_PRIVATE).edit().putString("base", url.toString()).apply()
        return true
    }

    suspend fun fetch(base: String, artist: String, song: String): Lyrics? {
        val url = validBase(base) ?: throw IOException("Invalid Lyrica address")
        require(artist.isNotBlank() && song.isNotBlank())
        val endpoint = url.newBuilder().addPathSegment("lyrics").addPathSegment("")
            .addQueryParameter("artist", artist.trim().take(200))
            .addQueryParameter("song", song.trim().take(200))
            .addQueryParameter("timestamps", "true").build()
        val call = client.newCall(Request.Builder().url(endpoint).header("Accept", "application/json").build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            if (it.code == 404) return@use null
                            if (!it.isSuccessful) throw IOException("Lyrica HTTP ${it.code}")
                            val body = it.body ?: throw IOException("Empty Lyrica response")
                            val source = body.source()
                            if (source.request(MAX_BYTES + 1)) throw IOException("Lyrica response too large")
                            parse(JSONObject(source.readUtf8()))
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    internal fun parse(root: JSONObject): Lyrics? {
        if (root.optString("status") != "success") return null
        val data = root.optJSONObject("data") ?: return null
        val timed = data.optJSONArray("timed_lyrics")
        val lines = if (timed == null) emptyList() else (0 until timed.length()).mapNotNull { index ->
            val line = timed.optJSONObject(index) ?: return@mapNotNull null
            val start = line.optLong("start_time", -1)
            val text = line.optString("text", "")
            if (start < 0 || text.isBlank()) null else Line(start, text)
        }.sortedBy { it.milliseconds }
        val text = data.optString("lyrics", "").takeUnless { it == "null" }.orEmpty()
        if (text.isBlank() && lines.isEmpty()) return null
        val source = data.optString("source", "").takeUnless { it == "null" || it.isBlank() }
        val copyright = data.optString("copyright", "").takeUnless { it == "null" || it.isBlank() }
        return Lyrics(text, lines, listOfNotNull("Lyrics via Lyrica", source, copyright).joinToString(" · "))
    }
}
