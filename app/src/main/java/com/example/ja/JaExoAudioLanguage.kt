package com.example.ja

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.util.Locale

internal object JaExoAudioLanguage {
    const val DEFAULT_TAG = "en"

    fun normalize(value: String?): String {
        val input = value?.trim()?.replace('_', '-')?.takeIf(String::isNotEmpty) ?: DEFAULT_TAG
        val locale = Locale.forLanguageTag(input)
        return locale.toLanguageTag().takeUnless { it == "und" || locale.language.isBlank() } ?: DEFAULT_TAG
    }

    @OptIn(UnstableApi::class)
    fun apply(selector: DefaultTrackSelector, preferredTag: String?, logTag: String, player: String): String {
        val language = normalize(preferredTag)
        selector.setParameters(selector.buildUponParameters().setPreferredAudioLanguage(language))
        Log.i(logTag, "EXO_AUDIO_PREFERENCE player=$player language=$language")
        return language
    }

    fun logTracks(tracks: Tracks, preferredTag: String, logTag: String, player: String) {
        val descriptions = mutableListOf<String>()
        tracks.groups.asSequence().filter { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }
            .forEach { group ->
                for (index in 0 until group.length) {
                    if (descriptions.size >= 16) break
                    val format = group.getTrackFormat(index)
                    val language = format.language?.takeIf(String::isNotBlank) ?: "und"
                    val label = format.label?.let(::safeLogValue) ?: ""
                    val codec = format.codecs ?: format.sampleMimeType ?: "unknown"
                    val id = format.id?.let(::safeLogValue) ?: "na"
                    val supported = group.isTrackSupported(index)
                    descriptions += "$language${if (label.isNotEmpty()) "[$label]" else ""}:$codec:" +
                        "id=$id:${format.channelCount}ch:${format.sampleRate}Hz:" +
                        "${if (supported) "supported" else "unsupported"}:" +
                        "${if (group.isTrackSelected(index)) "selected" else "available"}"
                }
            }
        Log.i(logTag, "EXO_AUDIO_TRACKS player=$player preferred=${normalize(preferredTag)} " +
            "available=${descriptions.joinToString("|").ifBlank { "none" }}")
    }

    private fun safeLogValue(value: String): String = value
        .replace(Regex("[^A-Za-z0-9 _.-]"), "_")
        .take(48)
}
