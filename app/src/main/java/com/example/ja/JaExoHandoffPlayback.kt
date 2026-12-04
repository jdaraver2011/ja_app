package com.example.ja

import android.content.Context
import android.util.Log
import android.view.WindowManager
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout

private const val JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS = 10_000_000L

enum class JaExoResizeMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    ZOOM("Zoom");

    companion object {
        fun fromStored(value: String?): JaExoResizeMode =
            entries.firstOrNull { it.name == value } ?: FIT
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun JaExoResizeMode.toMedia3ResizeMode(): Int = when (this) {
    JaExoResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    JaExoResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    JaExoResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
}

/** Reusable Gecko-session stream handoff for any JA embedded GeckoView player. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class JaExoHandoffPlayback private constructor(
    val player: ExoPlayer,
    val diagnostics: JaExoHandoffDiagnostics,
    private val qualityLimit: QualityLimit,
    private val adaptiveBandwidthEnabled: Boolean
) {
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class SlowSegmentRetryPolicy : DefaultLoadErrorHandlingPolicy(MAX_RETRIES) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val httpError = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
            val retryDelayMs = if (httpError?.responseCode in NON_RETRYABLE_HTTP_CODES) C.TIME_UNSET
                else super.getRetryDelayMsFor(loadErrorInfo)
            Log.i("JA_EXO_HANDOFF", "EXO_RETRY_DECISION errorCount=${loadErrorInfo.errorCount} " +
                "httpCode=${httpError?.responseCode ?: "na"} retryDelayMs=$retryDelayMs " +
                "decision=${if (retryDelayMs == C.TIME_UNSET) "terminal" else "retry"}")
            return retryDelayMs
        }

        private companion object {
            const val MAX_RETRIES = 6
            val NON_RETRYABLE_HTTP_CODES = setOf(401, 403, 404)
        }
    }

    fun prepareAndPlay() {
        player.playWhenReady = false
        player.prepare()
        Log.i("JA_EXO_HANDOFF", "EXO_START_GATE state=preparing playWhenReady=false " +
            "waitForFixedQuality=${!adaptiveBandwidthEnabled}")
    }

    fun updateQualityLimit(height: Int?) {
        if (adaptiveBandwidthEnabled) qualityLimit.apply(height)
    }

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

    /** Picks one supported video rendition at or just above the display's pixel height. */
    private class FixedDisplayTrackPolicy(
        context: Context,
        private val selector: DefaultTrackSelector
    ) {
        private data class Choice(val group: Tracks.Group, val index: Int, val format: Format)

        private val targetHeight = displayPixelHeight(context)
        val targetHeightForLog: Int get() = targetHeight
        private var requestedFormat: Format? = null
        private var requestedChoice: String? = null
        private var confirmedChoice: String? = null
        private var loggedNoVideoTracks = false

        val expectedWidthForLog: Int get() = requestedFormat?.width ?: 0
        val expectedHeightForLog: Int get() = requestedFormat?.height ?: 0

        fun matchesDecodedFormat(format: Format): Boolean {
            val expected = requestedFormat ?: return false
            return format.width == expected.width && format.height == expected.height
        }

        fun apply(tracks: Tracks): Boolean {
            val candidates = tracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { group ->
                    (0 until group.length).mapNotNull { index ->
                        val format = group.getTrackFormat(index)
                        if (group.isTrackSupported(index) && format.width > 0 && format.height > 0) {
                            Choice(group, index, format)
                        } else null
                    }
                }
            if (candidates.isEmpty()) {
                if (!loggedNoVideoTracks) {
                    loggedNoVideoTracks = true
                    Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY waitingForVideoTracks targetHeight=$targetHeight")
                }
                return false
            }

            // Encoders often label a nominal 1080p stream as 1072/1078 lines.
            // Treat a rendition within 2% below the target as a matching tier.
            val ceilingCandidates = candidates.filter { it.format.height >= targetHeight * 0.98f }
            val choice = if (ceilingCandidates.isNotEmpty()) {
                ceilingCandidates.minWithOrNull(
                    compareBy<Choice> { it.format.height }
                        .thenByDescending { it.format.bitrate }
                        .thenByDescending { it.format.width }
                )
            } else {
                // No rendition reaches the display tier; use the highest available one.
                candidates.maxWithOrNull(
                    compareBy<Choice> { it.format.height }
                        .thenBy { it.format.bitrate }
                        .thenBy { it.format.width }
                )
            } ?: return false

            val signature = "${choice.group.mediaTrackGroup.hashCode()}:${choice.index}"
            val appliedNow = requestedChoice != signature
            if (appliedNow) {
                requestedChoice = signature
                requestedFormat = choice.format
                confirmedChoice = null
                selector.setParameters(selector.buildUponParameters()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .addOverride(TrackSelectionOverride(choice.group.mediaTrackGroup, listOf(choice.index)))
                    .build())
                val f = choice.format
                val tier = if (ceilingCandidates.isNotEmpty()) "display-ceiling" else "highest-below-display"
                Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY targetHeight=$targetHeight selected=${f.width}x${f.height} " +
                    "bitrate=${f.bitrate} trackIndex=${choice.index} policy=$tier adaptive=false applied=true " +
                    "previouslySelected=${choice.group.isTrackSelected(choice.index)}")
            }
            val selectedAfterOverride = choice.group.isTrackSelected(choice.index)
            // If the desired rendition was already selected in this snapshot,
            // applying the matching override cannot require another track
            // change callback. Confirm it now instead of leaving playback
            // paused forever waiting for an event that may never arrive.
            if (appliedNow && !selectedAfterOverride) return false
            if (selectedAfterOverride && confirmedChoice != signature) {
                confirmedChoice = signature
                val f = choice.format
                Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY_TRACK_CONFIRMED selected=${f.width}x${f.height} " +
                    "bitrate=${f.bitrate} trackIndex=${choice.index} overrideApplied=true adaptive=false " +
                    "alreadySelected=$appliedNow")
            }
            return selectedAfterOverride
        }

        companion object {
            @Suppress("DEPRECATION")
            private fun displayPixelHeight(context: Context): Int {
                val metrics = context.resources.displayMetrics
                val fallback = minOf(metrics.widthPixels, metrics.heightPixels)
                val mode = runCatching {
                    (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                        ?.defaultDisplay?.mode
                }.getOrNull()
                return minOf(mode?.physicalWidth ?: fallback, mode?.physicalHeight ?: fallback)
                    .coerceIn(360, 4320)
            }
        }
    }

    companion object {
        fun create(
            context: Context,
            candidate: JaStreamHandoff,
            frameRateMatcher: JaTvFrameRateMatcher?,
            matchStreamQuality: Boolean,
            adaptiveBandwidth: Boolean = false,
            propagateSameOriginMasterQuery: Boolean = true,
            iptvBuffer: JaIptvBuffer? = null,
            liveOffset: JaIptvLiveOffset = JaIptvLiveOffset.EXTRA_BUFFER,
            startPositionMs: Long = 0L,
            startOver: Boolean = false,
            onPlaybackStarted: () -> Unit,
            onFirstFrameRendered: () -> Unit = {},
            onTerminalError: (androidx.media3.common.PlaybackException) -> Unit
        ): JaExoHandoffPlayback {
            val runtime = JaGeckoRuntime.get(context)
            val source = JaGeckoWebExecutorDataSource.Factory(runtime, candidate, propagateSameOriginMasterQuery)
            Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_CONFIG enabled=$propagateSameOriginMasterQuery " +
                "scope=same-origin-hls-only overwrite=false")
            // Adaptive mode starts with a high estimate and then responds to measured throughput.
            val adaptiveBandwidthEnabled = adaptiveBandwidth && !BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP
            if (BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP) {
                Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY_CONFIG requestedAdaptive=$adaptiveBandwidth " +
                    "effectiveAdaptive=false reason=diagnostic-fixed-quality-startup")
            }
            val startupBandwidthMeter = if (adaptiveBandwidthEnabled) {
                DefaultBandwidthMeter.Builder(context)
                    .setInitialBitrateEstimate(JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS)
                    .build()
            } else null
            val selector = DefaultTrackSelector(context)
            val qualityLimit = QualityLimit(selector)
            val fixedDisplayTrackPolicy = if (adaptiveBandwidthEnabled) null else FixedDisplayTrackPolicy(context, selector)
            var fixedTargetDecoded = fixedDisplayTrackPolicy == null
            var firstFrameRendered = false
            var firstFrameReported = false
            fun maybeReportFirstFrame() {
                if (firstFrameReported || !firstFrameRendered || !fixedTargetDecoded) return
                firstFrameReported = true
                Log.i("JA_EXO_HANDOFF", "EXO_STARTUP_OVERLAY_DISMISSED reason=first-frame-and-quality-confirmed")
                onFirstFrameRendered()
            }
            if (adaptiveBandwidthEnabled) {
                val targetHeight = if (matchStreamQuality) frameRateMatcher?.confirmedQualityHeight() else null
                qualityLimit.apply(targetHeight)
            }

            val loadErrorPolicy = SlowSegmentRetryPolicy()
            val builder = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(source)
                    .setLoadErrorHandlingPolicy(loadErrorPolicy))
                .setTrackSelector(selector)
            if (startupBandwidthMeter != null) builder.setBandwidthMeter(startupBandwidthMeter)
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
                    "startupMs=${iptvBuffer.startupMs} rebufferMs=${iptvBuffer.rebufferMs} retryCount=6 " +
                    "retryPolicy=default-backoff failFastHttp=401,403,404")
            } else {
                Log.i("JA_EXO_HANDOFF", "EXO_BUFFER_CONFIG profile=DEFAULT system-default=true " +
                    "retryCount=6 retryPolicy=default-backoff failFastHttp=401,403,404")
            }
            val player = builder.build()
            val diagnostics = JaExoHandoffDiagnostics(
                player = player,
                network = "gecko",
                candidate = candidate,
                onVideoInputFormat = { format ->
                    frameRateMatcher?.observeFormat(format.width, format.height, format.frameRate)
                    fixedDisplayTrackPolicy?.let { policy ->
                        val matches = policy.matchesDecodedFormat(format)
                        Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY_DECODED_MATCH expected=" +
                            "${policy.expectedWidthForLog}x${policy.expectedHeightForLog} actual=" +
                            "${format.width}x${format.height} matches=$matches")
                        fixedTargetDecoded = matches
                        maybeReportFirstFrame()
                    }
                    if (adaptiveBandwidthEnabled && matchStreamQuality) {
                        qualityLimit.apply(frameRateMatcher?.confirmedQualityHeight())
                    }
                },
                onFirstFrameRendered = {
                    firstFrameRendered = true
                    maybeReportFirstFrame()
                }
            )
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
                        .setTargetOffsetMs(liveOffset.targetMs)
                        .setMaxPlaybackSpeed(1.04f)
                        .setMinPlaybackSpeed(0.97f)
                        .build())
                }
            }.build()
            player.addListener(object : Player.Listener {
                private var reportedPlaying = false
                private var fixedQualityConfirmed = fixedDisplayTrackPolicy == null
                private var playRequested = false
                private var waitingForFixedQualityLogged = false

                private fun startWhenReady(trigger: String) {
                    if (playRequested || player.playbackState != Player.STATE_READY || !fixedQualityConfirmed) return
                    playRequested = true
                    Log.i("JA_EXO_HANDOFF", "EXO_START_GATE state=starting trigger=$trigger " +
                        "fixedQualityConfirmed=$fixedQualityConfirmed playWhenReady=true")
                    player.playWhenReady = true
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) startWhenReady("ready")
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && !reportedPlaying) {
                        reportedPlaying = true
                        onPlaybackStarted()
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    fixedDisplayTrackPolicy?.let { policy ->
                        fixedQualityConfirmed = policy.apply(tracks)
                        if (!fixedQualityConfirmed) {
                            if (!waitingForFixedQualityLogged) {
                                waitingForFixedQualityLogged = true
                                Log.i("JA_EXO_HANDOFF", "EXO_START_GATE state=waiting-for-fixed-quality " +
                                    "playWhenReady=false targetHeight=${policy.targetHeightForLog}")
                            }
                        } else {
                            waitingForFixedQualityLogged = false
                            startWhenReady("fixed-track-confirmed")
                        }
                    }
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
            val safeStartPositionMs = startPositionMs.coerceAtLeast(0L)
            player.setMediaItem(mediaItem, safeStartPositionMs)
            Log.i("JA_EXO_HANDOFF", "EXO_CANDIDATE_ACCEPTED kind=${candidate.kind} mime=${mime ?: "inferred"} " +
                "mimeVia=$mimeVia scheme=${candidate.uri.scheme} host=${candidate.uri.host} " +
                "route=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                "headers=${candidate.requestHeaders.size} originContexts=${candidate.headersByOrigin.size} " +
                "method=${candidate.requestMethod} via=${candidate.detectionVia} frameOrigin=${candidate.frameOrigin} " +
                "sessionPrivate=${candidate.sessionPrivateMode} " +
                "executorFetchFlags=${if (candidate.sessionPrivateMode) "PRIVATE" else "NONE"} " +
                "abr=${if (adaptiveBandwidthEnabled) "adaptive" else "fixed-display-resolution"} " +
                "startupBandwidthEstimateBps=${if (adaptiveBandwidthEnabled) JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS else "na"} " +
                "liveTargetMs=${if (candidate.kind.equals("hls", true)) liveOffset.targetMs else "na"} " +
                "liveOffsetProfile=${liveOffset.name} startMode=${if (startOver) "start-over" else if (safeStartPositionMs > 0L) "resume" else "default"} " +
                "startPositionMs=$safeStartPositionMs retryCount=6; values omitted")
            return JaExoHandoffPlayback(player, diagnostics, qualityLimit, adaptiveBandwidthEnabled)
        }
    }
}
