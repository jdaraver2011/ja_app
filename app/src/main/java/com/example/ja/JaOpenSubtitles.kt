package com.example.ja

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.text.InputType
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

/** Optional OpenSubtitles.com search. The consumer key stays in this device's private preferences. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object JaOpenSubtitles {
    private const val API = "https://api.opensubtitles.com/api/v1"
    private const val PREFS = "ja_opensubtitles"
    private const val KEY = "consumer_key"

    private data class Result(val fileId: Int, val label: String, val language: String)

    fun show(context: Context, player: Player, request: PlaybackRequest, anchor: View) {
        Session(context, player, request, anchor).start()
    }

    private class Session(
        private val context: Context,
        private val player: Player,
        private val request: PlaybackRequest,
        private val anchor: View
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        private var key: String
            get() = prefs.getString(KEY, "").orEmpty().ifBlank { BuildConfig.OPENSUBTITLES_API_KEY }
            set(value) { prefs.edit().putString(KEY, value).apply() }

        private fun finish() {
            scope.cancel()
            if (anchor.isAttachedToWindow) anchor.post { anchor.requestFocus() }
        }

        fun start() {
            if (key.isBlank()) editKey() else searchPrompt()
        }

        private fun editKey() {
            val input = EditText(context).apply {
                hint = "OpenSubtitles API consumer key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine()
                prefs.getString(KEY, null)?.takeIf { it.isNotBlank() }?.let { setText(it) }
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle("OpenSubtitles API key")
                .setMessage("Enter your consumer key. It is saved on this device.")
                .setView(input)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .create()
            dialog.setOnCancelListener { finish() }
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val value = input.text.toString().trim()
                    if (value.isBlank()) input.error = "Enter a consumer key"
                    else {
                        key = value
                        dialog.dismiss()
                        searchPrompt()
                    }
                }
            }
            dialog.show()
        }

        private fun searchPrompt() {
            val input = EditText(context).apply {
                hint = "Language code, e.g. en"
                setSingleLine()
                setText(Locale.getDefault().language.takeIf { it.length in 2..3 } ?: "en")
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle("Find subtitles on OpenSubtitles")
                .setMessage(request.media.title)
                .setView(input)
                .setPositiveButton("Search", null)
                .setNeutralButton("Edit API key") { _, _ -> editKey() }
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
                    if (results.isEmpty()) {
                        error("No subtitles were found for this title and language.")
                    } else {
                        val dialog = AlertDialog.Builder(context)
                            .setTitle("Choose a subtitle")
                            .setItems(results.map { it.label }.toTypedArray()) { _, index -> download(results[index]) }
                            .setNegativeButton("Close") { _, _ -> finish() }
                            .create()
                        dialog.setOnCancelListener { finish() }
                        dialog.show()
                    }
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
                        val target = File(dir, "${result.fileId}.srt")
                        if (!target.isFile || target.length() == 0L) {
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
                                target.writeBytes(bytes)
                            } finally { connection.disconnect() }
                        }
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
            if (status == 401 || status == 403) throw IllegalStateException("Check your OpenSubtitles API key.")
            if (status == 429) throw IllegalStateException("OpenSubtitles rate limit or download quota reached.")
            if (status !in 200..299) throw IllegalStateException("OpenSubtitles returned HTTP $status.")
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally { connection.disconnect() }
    }
}
