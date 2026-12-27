package com.example.ja

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.EditText
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Optional OpenSubtitles.com search using the build-provided consumer key. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object JaOpenSubtitles {
    private const val API = "https://api.opensubtitles.com/api/v1"

    private data class Result(val fileId: Int, val label: String, val language: String)

    private fun cacheFile(context: Context, request: PlaybackRequest): File {
        val identity = if (request.media.type == "movie") "movie-${request.media.id}" else "tv-${request.media.id}-s${request.season}e${request.episode}"
        return File(File(context.cacheDir, "opensubtitles"), "$identity.srt")
    }

    fun cachedConfiguration(context: Context, request: PlaybackRequest): MediaItem.SubtitleConfiguration? {
        val file = cacheFile(context, request)
        if (!file.isFile || file.length() == 0L) return null
        val language = runCatching { File(file.parentFile, file.nameWithoutExtension + ".lang").readText().trim() }.getOrDefault("")
        return MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
            .setId("ja-opensubtitles-cache-${file.nameWithoutExtension}")
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(language.ifBlank { "und" })
            .setLabel("OpenSubtitles · ${language.ifBlank { "Unknown" }}")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
    }
    fun isAvailable(): Boolean = BuildConfig.OPENSUBTITLES_API_KEY.isNotBlank()

    fun show(context: Context, player: Player, request: PlaybackRequest, anchor: View, onLoadedTracks: () -> Unit) {
        Session(context, player, request, anchor, onLoadedTracks).start()
    }

    private class Session(
        private val context: Context,
        private val player: Player,
        private val request: PlaybackRequest,
        private val anchor: View,
        private val onLoadedTracks: () -> Unit
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val key = BuildConfig.OPENSUBTITLES_API_KEY

        private fun finish() {
            scope.cancel()
            if (anchor.isAttachedToWindow) anchor.post { anchor.requestFocus() }
        }

        fun start() {
            if (key.isNotBlank()) {
                search("en")
            } else {
                val dialog = AlertDialog.Builder(context)
                    .setTitle("OpenSubtitles")
                    .setMessage("Online subtitles are unavailable in this build.")
                    .setPositiveButton("Close") { _, _ -> finish() }
                    .create()
                dialog.setOnCancelListener { finish() }
                dialog.show()
            }
        }

        private fun searchPrompt() {
            val input = EditText(context).apply {
                hint = "Language code, e.g. en"
                setSingleLine()
                setText("en")
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle("Find subtitles on OpenSubtitles")
                .setMessage(request.media.title)
                .setView(input)
                .setPositiveButton("Search", null)
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .create()
            dialog.setOnCancelListener { finish() }
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val language = input.text.toString().trim().lowercase(Locale.ROOT)
                    if (!language.matches(Regex("[a-z]{2,3}"))) input.error = "Use a language code such as en"
                    else {
                        dialog.dismiss()
                        search(language)
                    }
                }
            }
            dialog.show()
        }

        private fun progress(message: String): AlertDialog =
            AlertDialog.Builder(context).setMessage(message)
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .create().also { it.setOnCancelListener { finish() }; it.show() }

        private fun error(message: String) {
            val dialog = AlertDialog.Builder(context).setTitle("OpenSubtitles")
                .setMessage(message)
                .setPositiveButton("Try again") { _, _ -> start() }
                .setNeutralButton("Loaded tracks") { _, _ -> finish(); onLoadedTracks() }
                .setNegativeButton("Close") { _, _ -> finish() }
                .create()
            dialog.setOnCancelListener { finish() }
            dialog.show()
        }

        private fun search(language: String) {
            val progress = progress("Searching OpenSubtitles…")
            scope.launch {
                try {
                    val results = withContext(Dispatchers.IO) {
                        val params = sortedMapOf("languages" to language)
                        if (request.media.type == "movie") {
                            params["tmdb_id"] = request.media.id.toString()
                            params["type"] = "movie"
                        } else {
                            require(request.season > 0 && request.episode > 0) { "Choose an episode first." }
                            params["parent_tmdb_id"] = request.media.id.toString()
                            params["season_number"] = request.season.toString()
                            params["episode_number"] = request.episode.toString()
                            params["type"] = "episode"
                        }
                        val query = params.entries.joinToString("&") {
                            "${Uri.encode(it.key)}=${Uri.encode(it.value)}"
                        }
                        val data = api("/subtitles?$query", key)
                        val entries = data.optJSONArray("data")
                        buildList {
                            if (entries != null) for (i in 0 until entries.length()) {
                                val attrs = entries.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                                val files = attrs.optJSONArray("files") ?: continue
                                val file = files.optJSONObject(0) ?: continue
                                val id = file.optInt("file_id")
                                if (id <= 0) continue
                                val lang = attrs.optString("language", language)
                                val release = attrs.optString("release").takeIf { it.isNotBlank() }
                                    ?: file.optString("file_name", "Subtitle")
                                val hi = if (attrs.optBoolean("hearing_impaired")) " · HI" else ""
                                add(Result(id, "$lang$hi · ${release.take(100)}", lang))
                            }
                        }
                    }
                    progress.dismiss()
                    val labels = listOf("Off", "Loaded subtitle tracks…") + results.map { it.label }
                    val dialog = AlertDialog.Builder(context)
                        .setTitle(if (results.isEmpty()) "No online subtitles found" else if (language == "en") "English subtitles" else "Subtitles · $language")
                        .setItems(labels.toTypedArray()) { _, index ->
                            when (index) {
                                0 -> {
                                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                                    finish()
                                }
                                1 -> { finish(); onLoadedTracks() }
                                else -> download(results[index - 2])
                            }
                        }
                        .setNeutralButton("Language…") { _, _ -> searchPrompt() }
                        .setNegativeButton("Close") { _, _ -> finish() }
                        .create()
                    dialog.setOnCancelListener { finish() }
                    dialog.show()
                } catch (cancel: CancellationException) {
                    progress.dismiss()
                    throw cancel
                } catch (failure: Exception) {
                    progress.dismiss()
                    error(failure.message ?: "Search failed.")
                }
            }
        }

        private fun download(result: Result) {
            val progress = progress("Downloading subtitle…")
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "opensubtitles").apply { mkdirs() }
                        val target = cacheFile(context, request)
                        val body = JSONObject().put("file_id", result.fileId).put("sub_format", "srt")
                        val link = api("/download", key, body).optString("link")
                        val url = URL(link)
                        require(url.protocol == "https") { "Invalid download link." }
                        val connection = url.openConnection() as HttpURLConnection
                        connection.connectTimeout = 15000
                        connection.readTimeout = 20000
                        try {
                            require(connection.responseCode in 200..299) { "Subtitle download failed." }
                            val bytes = connection.inputStream.use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    require(out.size() + count <= 5 * 1024 * 1024) { "Subtitle file is too large." }
                                    out.write(buffer, 0, count)
                                }
                                out.toByteArray()
                            }
                            require(bytes.isNotEmpty()) { "Empty subtitle file." }
                            val temp = File(dir, target.name + ".tmp")
                            temp.writeBytes(bytes)
                            try {
                                java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                            } catch (_: Exception) {
                                java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                            }
                            File(dir, target.nameWithoutExtension + ".lang").writeText(result.language)
                        } finally { connection.disconnect() }
                        target
                    }
                    val item = player.currentMediaItem ?: throw IllegalStateException("Playback has ended.")
                    val local = item.localConfiguration ?: throw IllegalStateException("Playback has ended.")
                    val config = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
                        .setId("ja-opensubtitles-${result.fileId}")
                        .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage(result.language)
                        .setLabel("OpenSubtitles · ${result.language}")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                    val updated = item.buildUpon().setSubtitleConfigurations(
                        local.subtitleConfigurations.filterNot { it.id?.startsWith("ja-opensubtitles-") == true } + config
                    ).build()
                    val position = player.currentPosition.coerceAtLeast(0L)
                    val playing = player.playWhenReady
                    val live = player.isCurrentMediaItemLive
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                    if (live) player.setMediaItem(updated) else player.setMediaItem(updated, position)
                    player.prepare()
                    player.playWhenReady = playing
                    progress.dismiss()
                    finish()
                } catch (cancel: CancellationException) {
                    progress.dismiss()
                    throw cancel
                } catch (failure: Exception) {
                    progress.dismiss()
                    error(failure.message ?: "Download failed.")
                }
            }
        }
    }

    private fun api(path: String, key: String, body: JSONObject? = null): JSONObject {
        val connection = URL(API + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.setRequestProperty("Api-Key", key)
        connection.setRequestProperty("User-Agent", "JA v3.9.4")
        connection.setRequestProperty("Accept", "application/json")
        try {
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status == 401 || status == 403) throw IllegalStateException("OpenSubtitles is unavailable. Check the app configuration.")
            if (status == 429) throw IllegalStateException("OpenSubtitles rate limit or download quota reached.")
            if (status !in 200..299) throw IllegalStateException("OpenSubtitles returned HTTP $status.")
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally { connection.disconnect() }
    }
}
