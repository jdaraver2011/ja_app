package com.example.ja

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Bounded, in-memory inspection. No URLs or credentials are retained. */
internal class JaHandoffInspector {
    data class Event(val atMs: Long, val source: String, val detail: String)
    data class Report(
        val events: List<Event> = emptyList(),
        val playlistEntries: Int = 0,
        val networkResponses: Int = 0,
        val bufferAppends: Int = 0,
        val httpFailures: Int = 0,
        val firstFrame: Boolean = false,
        val snapshotMatch: String = "Not checked",
        val routeComparison: String = "Not checked",
        val snapshotResult: String = "Not checked",
        val manifestStructure: String = "Not observed",
        val executorManifestStructure: String = "Not observed"
    )

    private val started = SystemClock.elapsedRealtime()
    private val mutableReport = MutableStateFlow(Report())
    val report = mutableReport.asStateFlow()
    private val successfulGeckoRoutes = LinkedHashSet<Pair<String, String>>()
    private val routePattern = Regex("[a-z0-9]{1,8}-[a-f0-9]{12,64}")

    @Synchronized
    private fun add(source: String, detail: String, update: (Report) -> Report = { it }) {
        val current = update(mutableReport.value)
        val event = Event((SystemClock.elapsedRealtime() - started).coerceAtLeast(0), source, detail)
        mutableReport.value = current.copy(events = (current.events + event).takeLast(40))
    }

    @Synchronized
    fun gecko(message: JSONObject) {
        when (message.optString("stage")) {
            "DTV_TRACE_MANIFEST" -> {
                val sequence = message.optInt("sequence", -1).takeIf { it >= 0 }?.toString() ?: "unknown"
                val segments = message.optInt("segments", 0).coerceIn(0, 4096)
                val opaque = message.optInt("opaque", 0).coerceIn(0, segments)
                val methods = message.optString("methods").takeIf { it.matches(Regex("[A-Z0-9,-]{1,96}|none")) } ?: "unknown"
                fun count(name: String) = message.optInt(name, 0).coerceIn(0, 4096)
                val detail = "Sequence $sequence · $segments segments · $opaque opaque-shaped · key tags $methods" +
                    " · variants ${count("variants")} · ranges ${count("ranges")} · maps ${count("maps")}" +
                    " · origins ${count("originCount")}" + if (message.optBoolean("truncated")) " · partial" else ""
                add("Gecko manifest", detail) { it.copy(manifestStructure = detail) }
            }
            "DTV_TRACE_PLAYLIST_ENTRY" -> add("Gecko playlist", "Entry observed") {
                it.copy(playlistEntries = it.playlistEntries + 1)
            }
            "DTV_TRACE_XHR_COMPLETE" -> {
                val status = message.optInt("status", 0).coerceIn(0, 599)
                val tag = message.optString("route").takeIf { routePattern.matches(it) }
                val handoff = message.optString("handoffId").take(48)
                if (status in 200..299 && tag != null && handoff.isNotBlank()) {
                    successfulGeckoRoutes.add(handoff to tag)
                    while (successfulGeckoRoutes.size > 100) successfulGeckoRoutes.remove(successfulGeckoRoutes.first())
                }
                val detail = if (status == 0) "Status unavailable" else "HTTP $status"
                add("Gecko network", detail + (tag?.let { " · $it" } ?: "")) {
                    it.copy(networkResponses = it.networkResponses + 1)
                }
            }
            "DTV_TRACE_MSE" -> add("Gecko media", "Buffer appended") {
                it.copy(bufferAppends = it.bufferAppends + 1)
            }
            "DTV_TRACE_DROP" -> add("Gecko trace", "Observation unavailable")
        }
    }

    fun attempt(number: Int) = add("Handoff", "Exo attempt ${number.coerceIn(1, 99)}") {
        it.copy(firstFrame = false, snapshotMatch = "Not checked", routeComparison = "Not checked", snapshotResult = "Not checked")
    }
    fun executorManifest(text: String, partial: Boolean) {
        val lines = text.lineSequence().take(4096).map(String::trim).toList()
        if (lines.firstOrNull()?.removePrefix("\uFEFF") != "#EXTM3U") return
        val sequence = lines.firstNotNullOfOrNull {
            if (it.startsWith("#EXT-X-MEDIA-SEQUENCE:", true)) it.substringAfter(':').toLongOrNull() else null
        }?.takeIf { it >= 0 }?.toString() ?: "unknown"
        var variants = 0
        var segments = 0
        var opaque = 0
        var ranges = 0
        var maps = 0
        var nextVariant = false
        val opaqueShape = Regex("[A-Za-z0-9_-]{96,4096}")
        for (line in lines.drop(1)) {
            when {
                line.isBlank() -> Unit
                line.startsWith("#EXT-X-STREAM-INF:", true) -> nextVariant = true
                line.startsWith("#EXT-X-BYTERANGE:", true) -> ranges++
                line.startsWith("#EXT-X-MAP:", true) -> maps++
                line.startsWith("#") -> Unit
                nextVariant -> { variants++; nextVariant = false }
                else -> { segments++; if (opaqueShape.matches(line)) opaque++ }
            }
        }
        val detail = "Sequence $sequence · $segments segments · $opaque opaque-shaped" +
            " · variants $variants · ranges $ranges · maps $maps" + if (partial) " · partial" else ""
        add("Executor manifest", detail) { it.copy(executorManifestStructure = detail) }
    }
    fun firstFrame() = add("Exo", "First frame rendered") { it.copy(firstFrame = true) }
    fun httpFailure(status: Int) {
        if (status !in 400..599) return
        add("Exo network", "HTTP $status") { it.copy(httpFailures = it.httpFailures + 1) }
    }
    fun snapshotMatch(uriMatches: Boolean, rangeMatches: Boolean, sequence: Long?) {
        val result = when {
            !uriMatches -> "URI not in snapshot"
            !rangeMatches -> "Byte range differs"
            else -> "URI and range match, sequence ${sequence ?: "unknown"}"
        }
        add("Playlist check", result) { it.copy(snapshotMatch = result) }
    }
    @Synchronized
    fun compareRoute(handoffId: String, tag: String) {
        val result = when {
            !routePattern.matches(tag) -> "Route tag unavailable"
            successfulGeckoRoutes.contains(handoffId.take(48) to tag) -> "Same path observed on Gecko 2xx"
            else -> "No matching Gecko 2xx path observed"
        }
        add("Route check", result) { it.copy(routeComparison = result) }
    }
    fun snapshot(result: String) {
        val safe = when (result) {
            "still-listed" -> "Segment still listed"
            "rolled-off" -> "Segment rolled off"
            "entry-changed-or-absent" -> "Entry changed or absent"
            else -> "Inconclusive"
        }
        add("Playlist check", safe) { it.copy(snapshotResult = safe) }
    }
    fun fallback() = add("Handoff", "Gecko fallback selected")

    fun finding(report: Report): String = when {
        report.firstFrame -> "Exo rendered a frame."
        report.snapshotResult == "Segment still listed" ->
            "The failed segment was still advertised. Request context and edge availability remain unverified."
        report.snapshotResult == "Segment rolled off" -> "The refreshed playlist no longer includes the failed sequence."
        report.snapshotMatch == "Byte range differs" -> "The request range differs from the snapshot."
        report.snapshotMatch == "URI not in snapshot" -> "The request URI did not match the captured snapshot."
        report.httpFailures > 0 -> "An HTTP failure was observed. Its cause is unconfirmed."
        else -> "Waiting for handoff evidence."
    }
}
