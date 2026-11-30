package com.example.ja

import android.content.Context
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** Reusable Gecko-session stream handoff for any JA embedded GeckoView player. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class JaExoHandoffPlayback private constructor(
    val player: ExoPlayer,
    val diagnostics: JaExoHandoffDiagnostics,
    private val qualityLimit: QualityLimit
) {
    fun prepareAndPlay() {
        player.prepare()
        player.playWhenReady = true
    }

    fun updateQualityLimit(height: Int?) = qualityLimit.apply(height)

    fun release() {
        diagnostics.close()
        player.release()
    }

    private class QualityLimit(private val selector: DefaultTrackSelector) {
        private var lastHeight = UNSET

        fun apply(height: Int?) {
            val maxHeight = height?.takeIf { it > 0 } ?: Int.MAX_VALUE
            if (lastHeight == maxHeight) return
            selector.setParameters(selector.buildUponParameters()
                .setMaxVideoSize(Int.MAX_VALUE, maxHeight)
                .build())
            lastHeight = maxHeight
            Log.i("JA_EXO_HANDOFF", "EXO_QUALITY_LIMIT maxHeight=${if (maxHeight == Int.MAX_VALUE) "unlimited" else maxHeight}")
        }

        private companion object { const val UNSET = -2 }
    }

    companion object {
        fun create(
            context: Context,
            candidate: JaStreamHandoff,
            frameRateMatcher: JaTvFrameRateMatcher?,
            matchStreamQuality: Boolean,
            iptvBuffer: JaIptvBuffer? = null,
            onPlaybackStarted: () -> Unit,
            onTerminalError: (androidx.media3.common.PlaybackException) -> Unit
        ): JaExoHandoffPlayback {
            val runtime = JaGeckoRuntime.get(context)
            val source = JaGeckoWebExecutorDataSource.Factory(runtime, candidate)
            val selector = DefaultTrackSelector(context)
            val qualityLimit = QualityLimit(selector)
            val targetHeight = if (matchStreamQuality) frameRateMatcher?.confirmedQualityHeight() else null
            qualityLimit.apply(targetHeight)

            val builder = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(source))
                .setTrackSelector(selector)
            if (iptvBuffer != null && iptvBuffer != JaIptvBuffer.DEFAULT) {
                builder.setLoadControl(DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        iptvBuffer.minMs, iptvBuffer.maxMs,
                        iptvBuffer.startupMs, iptvBuffer.rebufferMs
                    )
                    .setPrioritizeTimeOverSizeThresholdsForStreaming(true)
                    .build())
                Log.i("JA_EXO_HANDOFF", "EXO_BUFFER_CONFIG profile=${iptvBuffer.name} " +
                    "minMs=${iptvBuffer.minMs} maxMs=${iptvBuffer.maxMs} " +
                    "startupMs=${iptvBuffer.startupMs} rebufferMs=${iptvBuffer.rebufferMs}")
            } else {
                Log.i("JA_EXO_HANDOFF", "EXO_BUFFER_CONFIG profile=DEFAULT system-default=true")
            }
            val player = builder.build()
            val diagnostics = JaExoHandoffDiagnostics(player, "gecko") { format ->
                frameRateMatcher?.observeFormat(format.width, format.height, format.frameRate)
                if (matchStreamQuality) qualityLimit.apply(frameRateMatcher?.confirmedQualityHeight())
            }
            val (mime, mimeVia) = resolveExoMime(candidate)
            val mediaItem = MediaItem.Builder().setUri(candidate.uri).apply {
                if (mime != null) setMimeType(mime)
                if (candidate.subtitles.isNotEmpty()) {
                    setSubtitleConfigurations(candidate.subtitles.map { subtitle ->
                        MediaItem.SubtitleConfiguration.Builder(subtitle.uri)
                            .setMimeType(subtitle.mimeType)
                            .apply { subtitle.language?.let { setLanguage(it) }; subtitle.label?.let { setLabel(it) } }
                            .build()
                    })
                }
                if (candidate.kind.equals("hls", true)) {
                    setLiveConfiguration(MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(12_000)
                        .setMaxPlaybackSpeed(1.04f)
                        .build())
                }
            }.build()
            player.addListener(object : Player.Listener {
                private var reportedPlaying = false

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && !reportedPlaying) {
                        reportedPlaying = true
                        onPlaybackStarted()
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    logExoVideoTracks("gecko", tracks)
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (diagnostics.recoverBehindLiveWindow(error)) return
                    val httpError = generateSequence(error.cause) { it.cause }
                        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                        .firstOrNull()
                    if (httpError != null) {
                        Log.e("JA_EXO_HANDOFF", "EXO_HTTP_ERROR network=gecko code=${httpError.responseCode} " +
                            "host=${runCatching { httpError.dataSpec.uri.host }.getOrNull() ?: "unknown"} " +
                            "route=${JaStreamHandoffLog.routeId(httpError.dataSpec.uri)} " +
                            "scheme=${runCatching { httpError.dataSpec.uri.scheme }.getOrNull() ?: "unknown"} " +
                            "bodyBytes=${httpError.responseBody?.size ?: 0}; values omitted")
                    } else {
                        Log.e("JA_EXO_HANDOFF", "EXO_ERROR network=gecko code=${error.errorCodeName} " +
                            "cause=${error.cause?.javaClass?.simpleName ?: "none"}")
                    }
                    onTerminalError(error)
                }
            })
            player.setMediaItem(mediaItem)
            Log.i("JA_EXO_HANDOFF", "EXO_CANDIDATE_ACCEPTED kind=${candidate.kind} mime=${mime ?: "inferred"} " +
                "mimeVia=$mimeVia scheme=${candidate.uri.scheme} host=${candidate.uri.host} " +
                "route=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                "headers=${candidate.requestHeaders.size} hostContexts=${candidate.headersByHost.size} " +
                "sessionPrivate=${candidate.sessionPrivateMode} " +
                "executorFetchFlags=${if (candidate.sessionPrivateMode) "PRIVATE" else "NONE"} " +
                "abr=default-adaptive liveTargetMs=${if (candidate.kind.equals("hls", true)) 12000 else "na"}; values omitted")
            return JaExoHandoffPlayback(player, diagnostics, qualityLimit)
        }
    }
}
