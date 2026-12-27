package com.example.ja

import android.content.Context
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout

private const val JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS = 10_000_000L

enum class JaExoResizeMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    ZOOM("Zoom");

    fun next(): JaExoResizeMode = entries[(ordinal + 1) % entries.size]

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
    private val adaptiveBandwidthEnabled: Boolean,
    private val fixedQualityGateEnabled: Boolean
) {
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class SlowSegmentRetryPolicy(private val hlsCandidate: Boolean, private val scopedIptvPolicy: Boolean) : DefaultLoadErrorHandlingPolicy(MAX_RETRIES) {
        @Volatile var currentItemIsLive: Boolean = false

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val httpError = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
            val nonMediaError = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                .filterIsInstance<JaGeckoWebExecutorDataSource.NonMediaResponseException>()
                .firstOrNull()
            val liveSegment404 = hlsCandidate && currentItemIsLive &&
                httpError?.responseCode == 404 && loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MEDIA
            val liveSegment404Retry = liveSegment404 && if (scopedIptvPolicy)
                JaIptvHandoffPolicy.retryLive404(loadErrorInfo.errorCount) else loadErrorInfo.errorCount == 1
            val retryDelayMs = when {
                nonMediaError != null && nonMediaError.rejectionCount >= JaGeckoWebExecutorDataSource.JA_NON_MEDIA_REJECTION_LIMIT -> C.TIME_UNSET
                nonMediaError != null -> NON_MEDIA_CONFIRMATION_RETRY_MS
                liveSegment404Retry -> if (scopedIptvPolicy) JaIptvHandoffPolicy.LIVE_404_RETRY_MS else LIVE_SEGMENT_404_RETRY_MS
                liveSegment404 -> C.TIME_UNSET
                httpError?.responseCode in NON_RETRYABLE_HTTP_CODES -> C.TIME_UNSET
                else -> super.getRetryDelayMsFor(loadErrorInfo)
            }
            Log.i("JA_EXO_HANDOFF", "EXO_RETRY_DECISION errorCount=${loadErrorInfo.errorCount} " +
                "httpCode=${httpError?.responseCode ?: "na"} retryDelayMs=$retryDelayMs " +
                "liveHls=$currentItemIsLive media404Retry=${if (liveSegment404Retry) "one-quick-retry" else "no"} " +
                "route=${nonMediaError?.routeKey ?: "na"} " +
                "nonMediaRejections=${nonMediaError?.rejectionCount ?: 0} " +
                "nonMediaStatus=${nonMediaError?.responseStatus ?: "na"} " +
                "nonMediaType=${nonMediaError?.responseContentType ?: "na"} " +
                "nonMediaEncoding=${nonMediaError?.responseContentEncoding ?: "na"} " +
                "nonMediaLimit=${if (nonMediaError != null) JaGeckoWebExecutorDataSource.JA_NON_MEDIA_REJECTION_LIMIT else "na"} " +
                "decision=${if (retryDelayMs == C.TIME_UNSET) "terminal" else "retry"}")
            return retryDelayMs
        }

        override fun getFallbackSelectionFor(
            fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
        ): LoadErrorHandlingPolicy.FallbackSelection? {
            val httpError = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
            val childPlaylist404 = hlsCandidate && httpError?.responseCode == 404 &&
                loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MANIFEST
            if (childPlaylist404) {
                val canSwitchVariant = fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK)
                if (canSwitchVariant) {
                    Log.w("JA_EXO_HANDOFF", "EXO_CHILD_PLAYLIST_404_FALLBACK decision=exclude-failed-variant " +
                        "exclusionDurationMs=$CHILD_PLAYLIST_VARIANT_EXCLUSION_MS " +
                        "errorCount=${loadErrorInfo.errorCount} fallbackAvailable=true")
                    return LoadErrorHandlingPolicy.FallbackSelection(
                        LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK,
                        CHILD_PLAYLIST_VARIANT_EXCLUSION_MS
                    )
                }
                Log.w("JA_EXO_HANDOFF", "EXO_CHILD_PLAYLIST_404_FALLBACK decision=terminal-no-alternate-variant " +
                    "errorCount=${loadErrorInfo.errorCount} fallbackAvailable=false")
            }
            return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
        }

        private companion object {
            const val MAX_RETRIES = 6
            const val NON_MEDIA_CONFIRMATION_RETRY_MS = 250L
            const val LIVE_SEGMENT_404_RETRY_MS = 500L
            const val CHILD_PLAYLIST_VARIANT_EXCLUSION_MS = 60_000L
            val NON_RETRYABLE_HTTP_CODES = setOf(401, 403, 404)
        }
    }

    fun prepareAndPlay() {
        player.playWhenReady = false
        player.prepare()
        Log.i("JA_EXO_HANDOFF", "EXO_START_GATE state=preparing playWhenReady=false " +
            "waitForFixedQuality=$fixedQualityGateEnabled")
    }

    fun updateQualityLimit(height: Int?) {
        if (adaptiveBandwidthEnabled) qualityLimit.apply(height)
    }

    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    fun release() {
        if (!released.compareAndSet(false, true)) return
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
    companion object {
        fun create(
            context: Context,
            candidate: JaStreamHandoff,
            providerId: String?,
            scopedIptvPolicy: Boolean = false,
            frameRateMatcher: JaTvFrameRateMatcher?,
            matchStreamQuality: Boolean,
            adaptiveBandwidth: Boolean = false,
            propagateSameOriginMasterQuery: Boolean = true,
            iptvBuffer: JaIptvBuffer? = null,
            liveOffset: JaIptvLiveOffset = JaIptvLiveOffset.EXTRA_BUFFER,
            subtitleRequest: PlaybackRequest? = null,
            startPositionMs: Long = 0L,
            startOver: Boolean = false,
            onPlaybackStarted: () -> Unit,
            onFirstFrameRendered: () -> Unit = {},
            onTerminalError: (androidx.media3.common.PlaybackException) -> Unit
        ): JaExoHandoffPlayback {
            val runtime = JaGeckoRuntime.get(context)
            val source = JaGeckoWebExecutorDataSource.Factory(runtime, candidate, propagateSameOriginMasterQuery, providerId)
            Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_CONFIG enabled=$propagateSameOriginMasterQuery " +
                "scope=same-origin-hls-only overwrite=false")
            // Adaptive mode starts with a high estimate and then responds to measured throughput.
            val adaptiveBandwidthEnabled = adaptiveBandwidth && !BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP
            val iptvSingleStream = iptvBuffer != null
            val qualityMatchingEnabled = matchStreamQuality && !iptvSingleStream
            val fixedQualityGateEnabled = !adaptiveBandwidthEnabled && !iptvSingleStream
            if (BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP) {
                Log.i("JA_EXO_HANDOFF", "EXO_FIXED_QUALITY_CONFIG requestedAdaptive=$adaptiveBandwidth " +
                    "effectiveAdaptive=false reason=diagnostic-fixed-quality-startup " +
                    "iptvQualityGate=${if (iptvSingleStream) "bypassed-single-stream" else "enabled"}")
            }
            val startupBandwidthMeter = if (adaptiveBandwidthEnabled) {
                DefaultBandwidthMeter.Builder(context)
                    .setInitialBitrateEstimate(JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS)
                    .build()
            } else null
            val preferredAudioLanguage = PlayerControlSettings(context).exoPreferredAudioLanguage
            val selector = DefaultTrackSelector(context)
            JaExoAudioLanguage.apply(selector, preferredAudioLanguage, "JA_EXO_HANDOFF", "gecko-handoff")
            val qualityLimit = QualityLimit(selector)
            val fixedDisplayTrackPolicy = if (fixedQualityGateEnabled) JaExoDisplayQualityPolicy(context, selector) else null
            var fixedTargetDecoded = fixedDisplayTrackPolicy == null
            var firstFrameRendered = false
            var firstFrameReported = false
            var firstFrameGateWaitLogged = false
            var firstFramePlaybackWaitLogged = false
            if (adaptiveBandwidthEnabled) {
                val targetHeight = if (qualityMatchingEnabled) frameRateMatcher?.confirmedQualityHeight() else null
                qualityLimit.apply(targetHeight)
            }

            val loadErrorPolicy = SlowSegmentRetryPolicy(candidate.kind.equals("hls", ignoreCase = true), scopedIptvPolicy)
            val mediaSourceFactory = JaExoMediaSourceFactory.create(
                dataSourceFactory = source,
                uri = candidate.uri.toString(),
                mimeType = if (candidate.kind.equals("hls", true)) MimeTypes.APPLICATION_M3U8 else null,
                loadErrorPolicy = loadErrorPolicy,
                hlsDataSourceFactory = source
            )
            val builder = ExoPlayer.Builder(context)
                .setMediaSourceFactory(mediaSourceFactory)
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
            fun maybeReportFirstFrame() {
                if (firstFrameReported || !firstFrameRendered) return
                if (!fixedTargetDecoded) {
                    if (!firstFrameGateWaitLogged) {
                        firstFrameGateWaitLogged = true
                        Log.w("JA_EXO_HANDOFF", "EXO_STARTUP_OVERLAY_WAIT reason=fixed-quality-not-decoded " +
                            "expected=${fixedDisplayTrackPolicy?.expectedWidthForLog ?: 0}x" +
                            "${fixedDisplayTrackPolicy?.expectedHeightForLog ?: 0} " +
                            "selectedHeight=${fixedDisplayTrackPolicy?.targetHeightForLog ?: 0}")
                    }
                    return
                }
                if (player.playbackState != Player.STATE_READY || !player.isPlaying) {
                    if (!firstFramePlaybackWaitLogged) {
                        firstFramePlaybackWaitLogged = true
                        Log.i("JA_EXO_HANDOFF", "EXO_FIRST_FRAME_WAIT reason=playback-not-confirmed " +
                            "state=${player.playbackState} isPlaying=${player.isPlaying}")
                    }
                    return
                }
                firstFrameReported = true
                Log.i("JA_EXO_HANDOFF", "EXO_STARTUP_OVERLAY_DISMISSED reason=first-frame " +
                    "qualityGate=${if (fixedDisplayTrackPolicy == null) "not-required" else "confirmed"} " +
                    "state=${player.playbackState} isPlaying=${player.isPlaying}")
                onFirstFrameRendered()
            }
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
                    if (adaptiveBandwidthEnabled && qualityMatchingEnabled) {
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
                val subtitleConfigurations = candidate.subtitles.map { subtitle ->
                    MediaItem.SubtitleConfiguration.Builder(subtitle.uri)
                        .setMimeType(subtitle.mimeType)
                        .apply { subtitle.language?.let { setLanguage(it) }; subtitle.label?.let { setLabel(it) } }
                        .build()
                }.toMutableList()
                if (subtitleRequest != null) {
                    val cached = JaOpenSubtitles.cachedConfiguration(context, subtitleRequest)
                    if (cached != null) subtitleConfigurations.add(cached)
                }
                if (subtitleConfigurations.isNotEmpty()) setSubtitleConfigurations(subtitleConfigurations)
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

                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    loadErrorPolicy.currentItemIsLive = player.isCurrentMediaItemLive
                }

                private fun startWhenReady(trigger: String) {
                    if (playRequested || player.playbackState != Player.STATE_READY || !fixedQualityConfirmed) return
                    playRequested = true
                    Log.i("JA_EXO_HANDOFF", "EXO_START_GATE state=starting trigger=$trigger " +
                        "fixedQualityConfirmed=$fixedQualityConfirmed playWhenReady=true")
                    player.playWhenReady = true
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) startWhenReady("ready")
                    maybeReportFirstFrame()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && !reportedPlaying) {
                        reportedPlaying = true
                        onPlaybackStarted()
                    }
                    maybeReportFirstFrame()
                }

                override fun onTracksChanged(tracks: Tracks) {
                    JaExoAudioLanguage.logTracks(tracks, preferredAudioLanguage, "JA_EXO_HANDOFF", "gecko-handoff")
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
                "qualityMode=${when { adaptiveBandwidthEnabled -> "adaptive"; iptvSingleStream -> "iptv-default"; else -> "fixed-display-resolution" }} " +
                "startupBandwidthEstimateBps=${if (adaptiveBandwidthEnabled) JA_EXO_STARTUP_BANDWIDTH_ESTIMATE_BPS else "na"} " +
                "liveTargetMs=${if (candidate.kind.equals("hls", true)) liveOffset.targetMs else "na"} " +
                "liveOffsetProfile=${liveOffset.name} startMode=${if (startOver) "start-over" else if (safeStartPositionMs > 0L) "resume" else "default"} " +
                "startPositionMs=$safeStartPositionMs retryCount=6; values omitted")
            return JaExoHandoffPlayback(player, diagnostics, qualityLimit, adaptiveBandwidthEnabled, fixedQualityGateEnabled)
        }
    }
}
