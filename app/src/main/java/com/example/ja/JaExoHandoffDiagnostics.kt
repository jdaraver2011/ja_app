package com.example.ja

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException
import java.util.Locale

/** Bounded playback telemetry and one-shot live-window recovery for the diagnostic Exo handoff. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class JaExoHandoffDiagnostics(
    private val player: ExoPlayer,
    private val network: String,
    private val candidate: JaStreamHandoff,
    private val onVideoInputFormat: (Format) -> Unit = {},
    private val onFirstFrameRendered: () -> Unit = {}
) : Player.Listener, AnalyticsListener {
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var recoveryAttempts = 0
    private var stableReadySinceMs = 0L
    private var bufferingSinceMs = 0L
    private var droppedFramesTotal = 0L
    private var firstFrameReported = false
    private val completedStabilityThresholds = mutableSetOf<Long>()

    private val sample = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.elapsedRealtime()
            val liveOffset = player.currentLiveOffset
            val timeline = player.currentTimeline
            val windowDurationMs = runCatching {
                if (timeline.isEmpty) C.TIME_UNSET
                else timeline.getWindow(player.currentMediaItemIndex, Timeline.Window()).durationMs
            }.getOrDefault(C.TIME_UNSET)
            Log.i("JA_EXO_HANDOFF", "EXO_LIVE_SAMPLE network=$network state=${stateName(player.playbackState)} " +
                "positionMs=${player.currentPosition.coerceAtLeast(0)} " +
                "liveOffsetMs=${if (liveOffset == C.TIME_UNSET) "unknown" else liveOffset} " +
                "bufferedMs=${player.totalBufferedDuration.coerceAtLeast(0)} " +
                "liveWindowMs=${if (windowDurationMs == C.TIME_UNSET) "unknown" else windowDurationMs} " +
                "bufferingMs=${if (bufferingSinceMs == 0L) 0 else now - bufferingSinceMs}")
            handler.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    init {
        player.addListener(this)
        player.addAnalyticsListener(this)
        handler.postDelayed(sample, SAMPLE_INTERVAL_MS)
    }

    fun isStableReadyFor(durationMs: Long): Boolean {
        val since = stableReadySinceMs
        val elapsedMs = SystemClock.elapsedRealtime() - since
        val stable = !closed && since > 0L && player.isPlaying && player.playbackState == Player.STATE_READY &&
            elapsedMs >= durationMs
        if (stable && completedStabilityThresholds.add(durationMs)) {
            Log.i("JA_EXO_HANDOFF", "EXO_STABILITY_TIMER action=complete requiredMs=$durationMs elapsedMs=$elapsedMs " +
                "state=${stateName(player.playbackState)} isPlaying=${player.isPlaying}")
        }
        return stable
    }

    private fun beginStableWindow(now: Long, reason: String) {
        if (stableReadySinceMs != 0L) return
        stableReadySinceMs = now
        completedStabilityThresholds.clear()
        Log.i("JA_EXO_HANDOFF", "EXO_STABILITY_TIMER action=start thresholdMs=$STABILITY_LOG_THRESHOLD_MS reason=$reason")
    }

    private fun resetStableWindow(now: Long, reason: String) {
        val since = stableReadySinceMs
        if (since == 0L) return
        val elapsedMs = (now - since).coerceAtLeast(0L)
        Log.i("JA_EXO_HANDOFF", "EXO_STABILITY_TIMER action=reset thresholdMs=$STABILITY_LOG_THRESHOLD_MS " +
            "elapsedMs=$elapsedMs reason=$reason")
        stableReadySinceMs = 0L
        completedStabilityThresholds.clear()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!isPlaying) {
            // Stability means uninterrupted actual playback, not merely READY.
            resetStableWindow(now, "not-playing")
        } else if (player.playbackState == Player.STATE_READY && stableReadySinceMs == 0L) {
            beginStableWindow(now, "is-playing")
        }
        Log.i("JA_EXO_HANDOFF", "EXO_PLAYING_STATE network=$network isPlaying=$isPlaying " +
            "state=${stateName(player.playbackState)}")
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val now = SystemClock.elapsedRealtime()
        when (playbackState) {
            Player.STATE_BUFFERING -> {
                if (bufferingSinceMs == 0L) bufferingSinceMs = now
                // Recovery budget resets only after a full minute of uninterrupted READY playback.
                resetStableWindow(now, "buffering")
            }
            Player.STATE_READY -> {
                if (bufferingSinceMs != 0L) {
                    Log.i("JA_EXO_HANDOFF", "EXO_BUFFERING_END network=$network durationMs=${now - bufferingSinceMs}")
                    bufferingSinceMs = 0L
                }
                if (player.isPlaying && stableReadySinceMs == 0L) beginStableWindow(now, "ready-playing")
            }
            Player.STATE_IDLE, Player.STATE_ENDED -> {
                resetStableWindow(now, if (playbackState == Player.STATE_IDLE) "idle" else "ended")
                if (playbackState == Player.STATE_IDLE) bufferingSinceMs = 0L
            }
        }
        Log.i("JA_EXO_HANDOFF", "EXO_STATE network=$network state=${stateName(playbackState)}")
    }

    /** Reinitialize at the current live default once; other/repeated failures use the normal fallback. */
    fun recoverBehindLiveWindow(error: androidx.media3.common.PlaybackException): Boolean {
        if (error.errorCode != androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) return false
        val now = SystemClock.elapsedRealtime()
        if (stableReadySinceMs != 0L && now - stableReadySinceMs >= STABLE_RESET_MS) {
            recoveryAttempts = 0
        }
        if (recoveryAttempts >= MAX_LIVE_RECOVERIES) {
            Log.e("JA_EXO_HANDOFF", "EXO_LIVE_RECOVERY_EXHAUSTED network=$network attempts=$recoveryAttempts")
            return false
        }
        recoveryAttempts++
        stableReadySinceMs = 0L
        completedStabilityThresholds.clear()
        Log.w("JA_EXO_HANDOFF", "EXO_LIVE_RECOVERY network=$network attempt=$recoveryAttempts " +
            "action=seek-default-and-prepare")
        return runCatching {
            player.seekToDefaultPosition()
            player.prepare()
            player.playWhenReady = true
            true
        }.getOrElse { failure ->
            Log.e("JA_EXO_HANDOFF", "EXO_LIVE_RECOVERY_FAILED network=$network type=${failure.javaClass.simpleName}")
            false
        }
    }

    override fun onVideoInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        Log.i("JA_EXO_HANDOFF", "EXO_VIDEO_FORMAT network=$network ${formatSummary(format)} " +
            "decoderReuse=${decoderReuseEvaluation?.result ?: "unknown"}")
        runCatching { onVideoInputFormat(format) }
            .onFailure { Log.w("JA_EXO_HANDOFF", "EXO_VIDEO_FORMAT_CALLBACK_FAILED", it) }
    }

    override fun onRenderedFirstFrame(
        eventTime: AnalyticsListener.EventTime,
        output: Any,
        renderTimeMs: Long
    ) {
        Log.i("JA_EXO_HANDOFF", "EXO_FIRST_FRAME network=$network positionMs=${player.currentPosition.coerceAtLeast(0)} " +
            "state=${stateName(player.playbackState)} isPlaying=${player.isPlaying} " +
            "output=${output.javaClass.simpleName} renderTimeMs=$renderTimeMs " +
            "eventRealtimeMs=${eventTime.realtimeMs}")
        if (!firstFrameReported) {
            firstFrameReported = true
            candidate.inspector?.firstFrame()
            handler.post { runCatching { onFirstFrameRendered() } }
        }
    }

    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
        Log.i("JA_EXO_HANDOFF", "EXO_VIDEO_SIZE network=$network ${videoSize.width}x${videoSize.height} " +
            "pixelRatio=${videoSize.pixelWidthHeightRatio} rotation=${videoSize.unappliedRotationDegrees} " +
            "positionMs=${player.currentPosition.coerceAtLeast(0)}")
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        Log.i("JA_EXO_HANDOFF", "EXO_AUDIO_FORMAT network=$network language=${format.language ?: "und"} " +
            "label=${format.label?.replace(Regex("[^A-Za-z0-9 _.-]"), "_")?.take(48) ?: "none"} " +
            "mime=${format.sampleMimeType ?: "unknown"} " +
            "codecs=${format.codecs ?: "unknown"} channels=${format.channelCount} sampleRate=${format.sampleRate} " +
            "bitrate=${format.bitrate}")
    }

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        droppedFramesTotal += droppedFrames
        Log.w("JA_EXO_HANDOFF", "EXO_DROPPED_FRAMES network=$network count=$droppedFrames " +
            "total=$droppedFramesTotal elapsedMs=$elapsedMs")
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        val uri = loadEventInfo.dataSpec.uri
        val start = mediaLoadData.mediaStartTimeMs
        val end = mediaLoadData.mediaEndTimeMs
        val mediaDurationMs = if (start != C.TIME_UNSET && end != C.TIME_UNSET && end >= start) end - start else -1L
        val elapsedMs = loadEventInfo.loadDurationMs.coerceAtLeast(0)
        val mbps = if (elapsedMs > 0) loadEventInfo.bytesLoaded * 8.0 / elapsedMs / 1000.0 else 0.0
        val requestKind = if (mediaDurationMs >= 0) "media-segment" else JaStreamHandoffLog.requestKind(uri)
        Log.i("JA_EXO_HANDOFF", "EXO_LOAD pageLoadId=${candidate.captureSessionId} network=$network kind=$requestKind " +
            "host=${uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(uri)} " +
            "pathTag=${JaStreamHandoffLog.pathTag(candidate, uri)} " +
            "elapsedMs=$elapsedMs bytes=${loadEventInfo.bytesLoaded} " +
            "mediaDurationMs=$mediaDurationMs throughputMbps=${String.format(Locale.US, "%.2f", mbps)}")
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean
    ) {
        val uri = loadEventInfo.dataSpec.uri
        val httpCode = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode ?: -1
        if (!wasCanceled) candidate.inspector?.httpFailure(httpCode)
        Log.e("JA_EXO_HANDOFF", "EXO_LOAD_ERROR pageLoadId=${candidate.captureSessionId} network=$network dataType=${mediaLoadData.dataType} " +
            "trackType=${mediaLoadData.trackType} kind=${JaStreamHandoffLog.requestKind(uri)} " +
            "host=${uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(uri)} " +
            "pathTag=${JaStreamHandoffLog.pathTag(candidate, uri)} " +
            "requestShape=${JaStreamHandoffLog.safeUriShape(uri)} httpCode=$httpCode " +
            "cancelled=$wasCanceled error=${error.javaClass.simpleName}:" +
            error.message.orEmpty().replace(Regex("[\\r\\n\\t ]+"), "_").take(120))
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(sample)
        player.removeListener(this)
        player.removeAnalyticsListener(this)
        candidate.clearHandoffHmacKey()
    }

    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "unknown-$state"
    }

    private fun formatSummary(format: Format): String =
        "${format.width}x${format.height}@${format.bitrate} codecs=${format.codecs ?: format.sampleMimeType ?: "unknown"}"

    private companion object {
        const val SAMPLE_INTERVAL_MS = 5_000L
        const val STABLE_RESET_MS = 60_000L
        const val STABILITY_LOG_THRESHOLD_MS = 10_000L
        const val MAX_LIVE_RECOVERIES = 1
    }
}
