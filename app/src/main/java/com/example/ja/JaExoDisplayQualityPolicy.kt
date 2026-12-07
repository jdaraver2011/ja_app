package com.example.ja

import android.content.Context
import android.util.Log
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector

/** Selects one supported rendition at or just above the display's pixel height. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class JaExoDisplayQualityPolicy(
    context: Context,
    private val selector: DefaultTrackSelector,
    private val logTag: String = "JA_EXO_HANDOFF"
) {
    private data class Choice(val group: Tracks.Group, val index: Int, val format: Format)

    private val displayTargetHeight = displayPixelHeight(context)
    private var activeTargetHeight = displayTargetHeight
    val targetHeightForLog: Int get() = activeTargetHeight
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

    fun apply(tracks: Tracks, targetHeightOverride: Int? = null): Boolean {
        val nextTargetHeight = targetHeightOverride?.takeIf { it > 0 } ?: displayTargetHeight
        if (nextTargetHeight != activeTargetHeight) {
            activeTargetHeight = nextTargetHeight
            requestedChoice = null
            requestedFormat = null
            confirmedChoice = null
        }
        val targetHeight = activeTargetHeight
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
                Log.i(logTag, "EXO_FIXED_QUALITY waitingForVideoTracks targetHeight=$targetHeight")
            }
            return false
        }

        // Encoders often label a nominal 1080p stream a few lines below 1080.
        val ceilingCandidates = candidates.filter { it.format.height >= targetHeight * 0.98f }
        val choice = if (ceilingCandidates.isNotEmpty()) {
            ceilingCandidates.minWithOrNull(
                compareBy<Choice> { it.format.height }
                    .thenByDescending { it.format.bitrate }
                    .thenByDescending { it.format.width }
            )
        } else {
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
            Log.i(logTag, "EXO_FIXED_QUALITY targetHeight=$targetHeight selected=${f.width}x${f.height} " +
                "bitrate=${f.bitrate} trackIndex=${choice.index} policy=$tier adaptive=false applied=true " +
                "previouslySelected=${choice.group.isTrackSelected(choice.index)}")
        }
        val selectedAfterOverride = choice.group.isTrackSelected(choice.index)
        if (appliedNow && !selectedAfterOverride) return false
        if (selectedAfterOverride && confirmedChoice != signature) {
            confirmedChoice = signature
            val f = choice.format
            Log.i(logTag, "EXO_FIXED_QUALITY_TRACK_CONFIRMED selected=${f.width}x${f.height} " +
                "bitrate=${f.bitrate} trackIndex=${choice.index} overrideApplied=true adaptive=false " +
                "alreadySelected=$appliedNow")
        }
        return selectedAfterOverride
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun displayPixelHeight(context: Context): Int {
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
