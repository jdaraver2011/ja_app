package com.example.ja

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal object AcoustIdRepository {
    data class Match(val recordingId: String, val title: String, val artist: String)
    private data class LookupResponse(val valid: Boolean, val match: Match?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private val cache = object : LinkedHashMap<String, Pair<Long, Match?>>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Match?>>?) = size > 64
    }

    fun lookup(appKey: String, durationSeconds: Int, fingerprint: String): Match? {
        if (appKey.isBlank() || durationSeconds < 12 || fingerprint.isBlank()) return null
        val cacheKey = MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray())
            .joinToString("") { "%02x".format(it) }
        synchronized(cache) {
            cache[cacheKey]?.let { (at, value) ->
                if (System.currentTimeMillis() - at < 30 * 60 * 1000L) return value
                cache.remove(cacheKey)
            }
        }
        val url = "https://api.acoustid.org/v2/lookup".toHttpUrl().newBuilder()
            .addQueryParameter("duration", durationSeconds.toString())
            .addQueryParameter("fingerprint", fingerprint)
            .addQueryParameter("meta", "recordings+releasegroups+compress")
            .build()
        val request = Request.Builder().url(url)
            // Keep the application key out of URLs, which are more likely to be logged.
            .header("Acoustid-App-Key", appKey)
            .header("Accept", "application/json")
            .build()
        val response = runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use LookupResponse(false, null)
                val root = JSONObject(response.body?.string().orEmpty())
                if (!root.optString("status").equals("ok", true)) return@use LookupResponse(false, null)
                val results = root.optJSONArray("results") ?: return@use LookupResponse(false, null)
                var best: Match? = null
                var bestScore = 0.0
                for (i in 0 until results.length()) {
                    val result = results.optJSONObject(i) ?: continue
                    val score = result.optDouble("score", 0.0)
                    if (score < 0.85 || score <= bestScore) continue
                    val recordings = result.optJSONArray("recordings") ?: continue
                    for (j in 0 until recordings.length()) {
                        val recording = recordings.optJSONObject(j) ?: continue
                        val title = recording.optString("title").trim()
                        val artists = recording.optJSONArray("artists") ?: continue
                        val artist = (0 until artists.length()).asSequence()
                            .mapNotNull { artists.optJSONObject(it)?.optString("name")?.trim() }
                            .firstOrNull { it.isNotBlank() }.orEmpty()
                        val id = recording.optString("id")
                        if (title.isNotBlank() && artist.isNotBlank() && id.isNotBlank()) {
                            best = Match(id, title.take(160), artist.take(160))
                            bestScore = score
                            break
                        }
                    }
                }
                LookupResponse(true, best)
            }
        }.getOrNull() ?: return null
        // Cache only valid HTTP/API responses, including an empty result, so a
        // repeated radio sample cannot hammer AcoustID when no match exists.
        if (response.valid) synchronized(cache) { cache[cacheKey] = System.currentTimeMillis() to response.match }
        return response.match
    }
}
