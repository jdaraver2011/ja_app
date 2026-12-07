package com.example.ja

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

@OptIn(UnstableApi::class)
internal object JaFilmuboxAudioProbe {
    private const val TAG = "JA_FILMUBOX"
    private const val SCAN_TIMEOUT_MS = 8_000L
    private const val RENDITION_TIMEOUT_MS = 2_500L

    suspend fun select(
        context: Context,
        renditions: List<FilmuboxResolver.Rendition>,
        preferredLanguage: String
    ): Int = withContext(Dispatchers.Main.immediate) {
        require(renditions.isNotEmpty())
        if (renditions.size == 1) return@withContext 0
        val displayHeight = JaExoDisplayQualityPolicy.displayPixelHeight(context)
        val known = renditions.indices.filter { renditions[it].height > 0 }
        val fitting = known.filter { renditions[it].height <= displayHeight }
            .sortedByDescending { renditions[it].height }
        val larger = known.filter { renditions[it].height > displayHeight }
            .sortedBy { renditions[it].height }
        val order = fitting + larger + renditions.indices.filter { renditions[it].height == 0 }
        val fallback = order.first()
        val preferred = JaExoAudioLanguage.normalize(preferredLanguage)
        val match = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            order.firstOrNull { index ->
                val rendition = renditions[index]
                val found = try {
                    withTimeoutOrNull(RENDITION_TIMEOUT_MS) {
                        preparesWithPreferredAudio(context, rendition.source, preferred)
                    } ?: false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "AUDIO_PROBE_ERROR index=$index error=${error.javaClass.simpleName}")
                    false
                }
                Log.i(TAG, "AUDIO_PROBE index=$index height=${rendition.height} preferred=$preferred matched=$found")
                found
            }
        }
        Log.i(TAG, "AUDIO_PROBE_SELECTED index=${match ?: fallback} displayHeight=$displayHeight matched=${match != null}")
        match ?: fallback
    }

    private suspend fun preparesWithPreferredAudio(
        context: Context,
        source: PlaybackSource.Native,
        preferred: String
    ): Boolean {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(source.headers)
            .setConnectTimeoutMs(2_000)
            .setReadTimeoutMs(2_000)
        val selector = DefaultTrackSelector(context)
        JaExoAudioLanguage.apply(selector, preferred, TAG, "filmubox-probe")
        val factory = JaExoMediaSourceFactory.create(
            dataSourceFactory = httpFactory,
            uri = source.url,
            mimeType = source.mimeType,
            allowChunklessPreparation = false,
            pidAwareTsTracks = true,
            preferredTsAudioLanguage = preferred
        )
        val player = ExoPlayer.Builder(context)
            .setTrackSelector(selector)
            .setMediaSourceFactory(factory)
            .build()
        try {
            player.volume = 0f
            player.playWhenReady = false
            player.setMediaItem(MediaItem.Builder().setUri(source.url).setMimeType(source.mimeType).build())
            player.prepare()
            while (player.playerError == null) {
                if (player.playbackState == Player.STATE_READY) {
                    val wanted = primaryLanguage(preferred)
                    return player.currentTracks.groups.any { group ->
                        group.type == C.TRACK_TYPE_AUDIO && (0 until group.length).any { index ->
                            val format = group.getTrackFormat(index)
                            val language = primaryLanguage(format.language.orEmpty())
                            group.isTrackSelected(index) && group.isTrackSupported(index) &&
                                language == wanted && format.sampleRate > 0 && format.channelCount > 0
                        }
                    }
                }
                if (player.playbackState == Player.STATE_ENDED) return false
                delay(75)
            }
            return false
        } finally {
            player.release()
        }
    }

    private fun primaryLanguage(tag: String): String =
        Locale.forLanguageTag(tag.replace('_', '-')).language.let { if (it == "eng") "en" else it }
}
