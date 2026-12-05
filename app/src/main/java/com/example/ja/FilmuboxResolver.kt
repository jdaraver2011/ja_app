package com.example.ja

import android.net.Uri
import android.util.Log
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Fetches the Filmubox source list and selects its highest advertised HLS quality. */
object FilmuboxResolver {
    suspend fun resolve(apiUrl: String): PlaybackSource.Native = withContext(Dispatchers.IO) {
        val api = Uri.parse(apiUrl)
        require(api.scheme == "https" && api.host.equals("vidrack.created.app", true)) {
            "Filmubox API URL is not trusted"
        }
        val connection = URL(apiUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 12_000
        connection.readTimeout = 15_000
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        try {
            val status = connection.responseCode
            require(status in 200..299) { "Filmubox returned HTTP $status" }
            val body = connection.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 1_048_576) { "Filmubox response was too large" }
                    output.write(buffer, 0, count)
                }
                String(output.toByteArray(), Charsets.UTF_8)
            }
            val sources = JSONObject(body).optJSONArray("sources")
                ?: error("Filmubox response did not contain sources")
            require(sources.length() in 1..20) { "Filmubox returned no usable sources" }

            val candidates = (0 until sources.length()).mapNotNull { index ->
                val item = sources.optJSONObject(index) ?: return@mapNotNull null
                val uri = Uri.parse(item.optString("url"))
                val type = item.optString("type").lowercase()
                if (uri.scheme != "https" || uri.host.isNullOrBlank() ||
                    !(type == "hls" || uri.path.orEmpty().endsWith(".m3u8", true))) {
                    return@mapNotNull null
                }
                val headersJson = item.optJSONObject("headers")
                val headers = linkedMapOf<String, String>()
                listOf("User-Agent", "Referer", "Origin").forEach { name ->
                    headersJson?.optString(name)?.takeIf { it.isNotBlank() && it != "null" }
                        ?.let { headers[name] = it }
                }
                Candidate(uri.toString(), item.optString("quality"), headers, index)
            }
            val selected = candidates.minWithOrNull(
                compareByDescending<Candidate> { qualityRank(it.quality) }
                    .thenBy { it.index }
            ) ?: error("Filmubox returned no secure HLS sources")
            Log.i("JA_FILMUBOX", "HLS_SELECTED candidates=${candidates.size} quality=${selected.quality.ifBlank { "unknown" }}")
            PlaybackSource.Native(selected.url, selected.headers, MimeTypes.APPLICATION_M3U8)
        } finally {
            connection.disconnect()
        }
    }

    private data class Candidate(val url: String, val quality: String, val headers: Map<String, String>, val index: Int)

    private fun qualityRank(value: String): Int {
        val text = value.lowercase()
        val height = Regex("(4320|2160|1440|1080|720|576|540|480|360|240)").find(text)
            ?.value?.toIntOrNull() ?: when {
                "8k" in text -> 4320
                "4k" in text || "uhd" in text -> 2160
                else -> 0
            }
        return height
    }
}
