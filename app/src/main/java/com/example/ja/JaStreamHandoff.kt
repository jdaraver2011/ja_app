package com.example.ja

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.util.Locale
import java.security.SecureRandom
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/** A short-lived, in-memory handoff from the current adjusted Gecko player frame. */
internal data class JaStreamHandoff(
    val uri: Uri,
    val mimeType: String?,
    val userAgent: String?,
    val requestHeaders: Map<String, String>,
    val headersByOrigin: ConcurrentHashMap<String, Map<String, String>>,
    val redirectCount: Int,
    val responseStatus: Int,
    val requestMethod: String,
    val requestType: String,
    val responseContentEncoding: String?,
    val responseAcceptRanges: String?,
    val responseContentRange: String?,
    val detectionVia: String,
    val frameOrigin: String,
    val frameHost: String,
    val kind: String,
    val sessionPrivateMode: Boolean,
    val captureSessionId: String,
    val handoffHmacKey: ByteArray,
    val requestBody: ByteArray? = null,
    val subtitles: List<JaStreamSubtitle> = emptyList(),
    val capturePhase: String = "unknown",
    val hlsSourceMatch: String = "none"
) {
    /** Page-confirmed same-origin path rewrites; values stay in memory and are never logged. */
    internal val observedRouteMappings = ConcurrentHashMap<String, String>()
    private val headerProfileRetryOrigins = ConcurrentHashMap.newKeySet<String>()
    private val headerProfileWaitOrigins = ConcurrentHashMap.newKeySet<String>()

    /** Merge only a profile Gecko observed on a successful request to this exact origin. */
    internal fun mergeHeaderProfile(originValue: String, profile: Map<String, String>): Boolean {
        val parsed = runCatching { Uri.parse(originValue) }.getOrNull() ?: return false
        if (parsed.scheme !in setOf("http", "https") || parsed.host.isNullOrBlank() ||
            !parsed.encodedPath.isNullOrEmpty() || !parsed.encodedQuery.isNullOrEmpty() ||
            !parsed.encodedFragment.isNullOrEmpty()) return false
        val origin = originKey(parsed)
        if (origin != originValue.lowercase(Locale.ROOT) || profile.isEmpty()) return false
        val current = headersByOrigin[origin].orEmpty()
        val merged = current + profile
        if (merged == current) return false
        headersByOrigin[origin] = merged
        return true
    }

    /** Wait briefly for a newer Gecko profile after a failed Exo request, off the UI thread. */
    internal fun awaitUpdatedHeaderProfile(
        origin: String,
        usedHeaders: Map<String, String>,
        timeoutMs: Long
    ): Map<String, String>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(0L, 1_500L)
        while (SystemClock.elapsedRealtime() < deadline) {
            val latest = headersByOrigin[origin]
            if (latest != null && latest.any { (name, value) ->
                    usedHeaders.entries.none { it.key.equals(name, true) && it.value == value }
                }) return latest
            try { Thread.sleep(40L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    internal fun claimHeaderProfileRetry(origin: String): Boolean = headerProfileRetryOrigins.add(origin)
    internal fun claimHeaderProfileWait(origin: String): Boolean = headerProfileWaitOrigins.add(origin)

    internal fun learnObservedRoute(expectedUrl: String, actualUrl: String, role: String, status: Int): Boolean {
        if (status !in 200..299 || role !in setOf("media-segment", "partial-segment", "child-playlist",
                "alternate-playlist", "iframe-playlist", "key", "init-segment")) return false
        val expected = runCatching { Uri.parse(expectedUrl) }.getOrNull() ?: return false
        val actual = runCatching { Uri.parse(actualUrl) }.getOrNull() ?: return false
        if (expected.scheme !in setOf("http", "https") || actual.scheme !in setOf("http", "https") ||
            expected.host.isNullOrBlank() || actual.host.isNullOrBlank() ||
            !expected.userInfo.isNullOrEmpty() || !actual.userInfo.isNullOrEmpty() ||
            originKey(expected) != originKey(actual) || expected.encodedPath.isNullOrBlank() ||
            expected.encodedPath == actual.encodedPath ||
            expected.encodedPath!!.substringAfterLast('/') != actual.encodedPath!!.substringAfterLast('/')) return false
        val key = routeKey(expected)
        if (observedRouteMappings.size >= MAX_OBSERVED_ROUTE_MAPPINGS && !observedRouteMappings.containsKey(key)) return false
        observedRouteMappings[key] = actual.buildUpon().fragment(null).build().toString()
        return true
    }

    internal fun observedRouteFor(uri: Uri): Uri? {
        val mapped = observedRouteMappings[routeKey(uri)] ?: return null
        val target = runCatching { Uri.parse(mapped) }.getOrNull() ?: return null
        return target.takeIf { originKey(it) == originKey(uri) }
    }

    private fun routeKey(uri: Uri): String = originKey(uri) + uri.encodedPath.orEmpty()

    private fun originKey(uri: Uri): String = buildString {
        val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
        append(scheme).append("://").append(uri.host.orEmpty().lowercase(Locale.ROOT))
        if (uri.port != -1 && !((scheme == "https" && uri.port == 443) ||
                (scheme == "http" && uri.port == 80))) append(':').append(uri.port)
    }

    private companion object { const val MAX_OBSERVED_ROUTE_MAPPINGS = 32 }
}

/** Per-player comparison key; it survives GeckoSession replacement and is rotated when comparison ends. */
internal class JaHandoffHmacContext {
    @Volatile private var activeKey: ByteArray = randomKey()
    val key: ByteArray get() = activeKey
    @Volatile private var compareUntilElapsedMs: Long = 0L
    @Volatile private var comparisonPending: Boolean = false

    @Synchronized fun beginFallbackComparison(): Long {
        compareUntilElapsedMs = 0L
        comparisonPending = true
        return FALLBACK_COMPARISON_MAX_MS
    }

    @Synchronized fun startFallbackComparisonWindow(): Boolean {
        if (!comparisonPending) return false
        comparisonPending = false
        compareUntilElapsedMs = SystemClock.elapsedRealtime() + FALLBACK_COMPARISON_MAX_MS
        return true
    }

    fun comparisonRemainingMs(): Long = if (comparisonPending) FALLBACK_COMPARISON_MAX_MS
        else (compareUntilElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    fun isComparisonActive(): Boolean = comparisonPending || comparisonRemainingMs() > 0L

    @Synchronized fun clear() {
        activeKey.fill(0)
        activeKey = randomKey()
        compareUntilElapsedMs = 0L
        comparisonPending = false
    }

    private companion object {
        const val FALLBACK_COMPARISON_MAX_MS = 180_000L
        fun randomKey() = ByteArray(32).also(SecureRandom()::nextBytes)
    }
}

internal data class JaStreamSubtitle(
    val uri: Uri,
    val mimeType: String,
    val language: String?,
    val label: String?
)

/** Collects only stream requests reported by content scripts in this GeckoSession. */
internal class JaStreamHandoffBridge(
    private val hmacContext: JaHandoffHmacContext,
    private val providerId: String? = null,
    private val onCandidate: (JaStreamHandoff?) -> Unit
) {
    private var installedExtension: WebExtension? = null
    private var currentSession: GeckoSession? = null
    private val ports = mutableSetOf<WebExtension.Port>()
    private val handler = Handler(Looper.getMainLooper())
    private val candidatesByCaptureId = LinkedHashMap<String, JaStreamHandoff>()
    private val pendingRouteObservations = LinkedHashMap<String, MutableList<JSONObject>>()

    fun attach(runtime: GeckoRuntime, session: GeckoSession, onReady: (Boolean) -> Unit) {
        try {
            installedOnce(runtime, "resource://android/assets/ja_exo_handoff/")
                .accept({ extension ->
                    if (extension == null) {
                        onReady(false)
                        return@accept
                    }
                    installedExtension = extension
                    currentSession = session
                    session.webExtensionController.setMessageDelegate(
                        extension,
                        object : WebExtension.MessageDelegate {
                            override fun onConnect(port: WebExtension.Port) {
                                if (currentSession !== session) {
                                    port.disconnect()
                                    return
                                }
                                ports.add(port)
                                sendHmacKey(port)
                                port.setDelegate(object : WebExtension.PortDelegate {
                                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                        if (currentSession !== session) return
                                        val json = message as? JSONObject ?: return
                                        when (json.optString("type")) {
                                            "HANDOFF_DIAGNOSTIC" -> logDiagnostic(json)
                                            "HLS_ROUTE_OBSERVATION" -> learnObservedRoute(json)
                                            "GECKO_HEADER_PROFILE" -> learnHeaderProfile(json)
                                            "STREAM_CANDIDATE" -> parseCandidate(
                                                json, json.optString("frameUrl"), session.settings.usePrivateMode,
                                                System.identityHashCode(session)
                                            )?.let { candidate ->
                                                candidatesByCaptureId[candidate.captureSessionId] = candidate
                                                while (candidatesByCaptureId.size > 8)
                                                    candidatesByCaptureId.remove(candidatesByCaptureId.keys.first())
                                                pendingRouteObservations.remove(candidate.captureSessionId)?.forEach {
                                                    learnObservedRoute(it, candidate)
                                                }
                                                sendHmacKey(port)
                                                onCandidate(candidate)
                                            }
                                            "FRAME_CAPTURE_READY" -> Log.i(
                                                "JA_EXO_HANDOFF", "FRAME_READY session=${System.identityHashCode(session)}"
                                            )
                                            "WEB_MEDIA_PAUSED" -> Log.i(
                                                "JA_EXO_HANDOFF", "GECKO_MEDIA_PAUSED videos=${json.optInt("videoCount", 0)} " +
                                                    "playingBefore=${json.optInt("playingCount", 0)}"
                                            )
                                            "WEB_MEDIA_RESUMED" -> Log.i(
                                                "JA_EXO_HANDOFF", "GECKO_MEDIA_RESUMED videos=${json.optInt("videoCount", 0)} " +
                                                    "resumed=${json.optInt("resumedCount", 0)}"
                                            )
                                        }
                                    }

                                    override fun onDisconnect(port: WebExtension.Port) {
                                        ports.remove(port)
                                    }
                                })
                            }
                        },
                        "ja_exo_handoff"
                    )
                    Log.i("JA_EXO_HANDOFF", "SESSION_CAPTURE_READY session=${System.identityHashCode(session)}")
                    onReady(true)
                }, { error ->
                    Log.w("JA_EXO_HANDOFF", "EXTENSION_INSTALL_FAILED", error)
                    onReady(false)
                })
        } catch (error: Exception) {
            Log.w("JA_EXO_HANDOFF", "BRIDGE_ATTACH_FAILED", error)
            onReady(false)
        }
    }

    fun clear() {
        clearHmacKeyInExtension()
        ports.toList().forEach { runCatching { it.disconnect() } }
        ports.clear()
        candidatesByCaptureId.clear()
        pendingRouteObservations.clear()
        currentSession = null
        installedExtension = null
        onCandidate(null)
    }

    private fun learnHeaderProfile(message: JSONObject) {
        val pageLoadId = message.optString("pageLoadId").take(48)
        val candidate = candidatesByCaptureId[pageLoadId] ?: return
        val rawHeaders = runCatching { org.json.JSONArray(message.optString("headersJson", "[]")) }.getOrNull()
            ?: return
        val excluded = setOf(
            "host", "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "content-length",
            "accept-encoding", "range", "if-range", "if-modified-since", "if-none-match"
        )
        val allowedSec = setOf(
            "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user",
            "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform"
        )
        val profile = linkedMapOf<String, String>()
        for (index in 0 until minOf(rawHeaders.length(), 40)) {
            val item = rawHeaders.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val value = item.optString("value")
            val lower = name.lowercase(Locale.ROOT)
            if (name.isBlank() || value.isBlank() || value.length > 8192 || lower in excluded ||
                (lower.startsWith("sec-") && lower !in allowedSec) || lower.startsWith("proxy-")) continue
            profile[name] = value
        }
        if (candidate.mergeHeaderProfile(message.optString("origin"), profile)) {
            Log.i("JA_EXO_HANDOFF", "GECKO_HEADER_PROFILE_UPDATED pageLoadId=$pageLoadId " +
                "origin=${runCatching { Uri.parse(message.optString("origin")).host }.getOrNull() ?: "unknown"} " +
                "headerNames=${profile.keys.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(",").take(240)}")
        }
    }

    fun pauseGeckoMedia() {
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "PAUSE_WEB_MEDIA")) }
        }
    }

    fun resumeGeckoMedia(hmacKey: ByteArray? = null) {
        hmacKey?.let { key ->
            val windowMs = hmacContext.beginFallbackComparison()
            val encoded = android.util.Base64.encodeToString(hmacContext.key, android.util.Base64.NO_WRAP)
            ports.toList().forEach { port ->
                runCatching { port.postMessage(JSONObject().put("type", "RESUME_WEB_MEDIA")
                    .put("hmacKeyBase64", encoded).put("hmacComparisonActive", true)
                    .put("hmacComparisonWindowMs", windowMs).put("providerId", providerId.orEmpty())
                    .put("vidsrcEndpointDiagnostics", BuildConfig.BUILD_TYPE == "diagnostic")) }
            }
            return
        }
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "RESUME_WEB_MEDIA")) }
        }
    }

    private fun sendHmacKey(port: WebExtension.Port) {
        runCatching { port.postMessage(JSONObject().put("type", "HANDOFF_HMAC_KEY")
            .put("keyBase64", android.util.Base64.encodeToString(hmacContext.key, android.util.Base64.NO_WRAP))
            .put("vidsrcSegmentTrace", BuildConfig.BUILD_TYPE == "diagnostic")
            .put("providerId", providerId.orEmpty())
            .put("vidsrcEndpointDiagnostics", BuildConfig.BUILD_TYPE == "diagnostic")
            .put("hmacComparisonActive", hmacContext.isComparisonActive())
            .put("hmacComparisonWindowMs", hmacContext.comparisonRemainingMs())) }
    }

    private fun clearHmacKeyInExtension() {
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "CLEAR_HANDOFF_HMAC_KEY")) }
        }
    }

    private fun learnObservedRoute(message: JSONObject) {
        val captureId = message.optString("pageLoadId").take(48)
        if (captureId.isBlank()) return
        val candidate = candidatesByCaptureId[captureId]
        if (candidate != null) {
            learnObservedRoute(message, candidate)
            return
        }
        val pending = pendingRouteObservations.getOrPut(captureId) { mutableListOf() }
        if (pending.size < 16) pending += JSONObject(message.toString())
        while (pendingRouteObservations.size > 8)
            pendingRouteObservations.remove(pendingRouteObservations.keys.first())
    }

    private fun learnObservedRoute(message: JSONObject, candidate: JaStreamHandoff) {
        val expectedUrl = message.optString("expectedUrl").take(4096)
        val actualUrl = message.optString("actualUrl").take(4096)
        val role = message.optString("role").take(24)
        val status = message.optInt("status", 0)
        if (!candidate.learnObservedRoute(expectedUrl, actualUrl, role, status)) return
        val expected = runCatching { Uri.parse(expectedUrl) }.getOrNull() ?: return
        val actual = runCatching { Uri.parse(actualUrl) }.getOrNull() ?: return
        Log.i("JA_EXO_HANDOFF", "HLS_ROUTE_MAPPING_LEARNED pageLoadId=${candidate.captureSessionId} role=$role " +
            "referenceRoute=${JaStreamHandoffLog.routeId(expected)} actualRoute=${JaStreamHandoffLog.routeId(actual)} " +
            "host=${actual.host ?: "unknown"} status=$status evidence=unique-same-origin-basename-page-2xx")
    }

    private fun logDiagnostic(message: JSONObject) {
        fun value(key: String, limit: Int = 100): String = message.optString(key)
            .replace(Regex("[\\r\\n\\t ]+"), "_").take(limit).ifBlank { "na" }
        Log.i("JA_EXO_HANDOFF", "NATIVE_RECEIVED session=${currentSession?.let { System.identityHashCode(it) } ?: "closed"} " +
            "stage=${value("stage", 32)} " +
            "eventAtMs=${message.optLong("eventAtMs", 0L)} requestId=${value("requestId", 80)} " +
            "pageLoadId=${value("pageLoadId", 48)} " +
            "tab=${message.optInt("tabId", -1)} frame=${message.optInt("frameId", -1)} " +
            "decision=${value("decision", 32)} reason=${value("reason", 80)} " +
            "rule=${value("rule", 48)} kind=${value("kind", 20)} " +
            "host=${value("host", 180)} pathSuffix=${value("pathSuffix", 24)} " +
            "resourceType=${value("resourceType", 24)} status=${value("status", 12)} " +
            "contentType=${value("contentType", 80)} fromCache=${value("fromCache", 12)} " +
            "origin=${value("origin", 200)} frameHost=${value("frameHost", 180)} " +
            "active=${value("active", 8)} videoCount=${value("videoCount", 8)} " +
            "serviceWorkerControlled=${value("serviceWorkerControlled", 8)} " +
            "requestTabId=${value("requestTabId", 8)} contextOrigin=${value("contextOrigin", 200)} " +
            "via=${value("via", 16)} referenceCount=${value("referenceCount", 8)} " +
            "bodyBytesInspected=${value("bodyBytesInspected", 12)} bodyTruncated=${value("bodyTruncated", 8)} " +
            "playerPriority=${value("playerPriority", 8)} " +
            "scheme=${value("scheme", 16)} srcObjectType=${value("srcObjectType", 32)} " +
            "mime=${value("mime", 120)} width=${value("width", 8)} height=${value("height", 8)} " +
            "role=${value("role", 32)} method=${value("method", 8)} redirects=${value("redirects", 8)} " +
            "portState=${value("portState", 16)} initDataType=${value("initDataType", 48)} " +
            "route=${value("route", 40)} requestedRoute=${value("requestedRoute", 40)} " +
            "candidateRoute=${value("candidateRoute", 40)} candidateRouteMatch=${value("candidateRouteMatch", 8)} " +
            "queryKeys=${value("queryKeys", 240)} " +
            "field=${value("field", 96)} jsonKeys=${value("jsonKeys", 360)} " +
            "responseHost=${value("responseHost", 180)} responseStatus=${value("responseStatus", 12)} " +
            "responseContentType=${value("responseContentType", 80)} " +
            "appendIndex=${value("appendIndex", 8)} appendBytes=${value("appendBytes", 12)} " +
            "cumulativeBytes=${value("cumulativeBytes", 16)} prefixHex=${value("prefixHex", 24)} " +
            "maxResponses=${value("maxResponses", 8)} maxBytes=${value("maxBytes", 12)} " +
            "queryTags=${value("queryTags", 360)} headerTags=${value("headerTags", 480)} " +
            "profiles=${value("profiles", 8)} " +
            "wireHeaderNames=${value("wireHeaderNames", 360)} wireOrigin=${value("wireOrigin", 200)} " +
            "wireRefererOrigin=${value("wireRefererOrigin", 200)} " +
            "wireSecFetchSite=${value("wireSecFetchSite", 24)} wireSecFetchMode=${value("wireSecFetchMode", 24)} " +
            "wireSecFetchDest=${value("wireSecFetchDest", 24)} redirectHost=${value("redirectHost", 180)} " +
            "candidateHost=${value("candidateHost", 180)} " +
            "provider=${value("provider", 32)} acaoStatus=${value("acaoStatus", 32)} " +
            "cfRayPresent=${value("cfRayPresent", 8)} retryAfterPresent=${value("retryAfterPresent", 8)} " +
            "responseBytesTotal=${value("responseBytesTotal", 16)}")
        if (message.optString("stage") == "HMAC_COMPARE_STARTED" && hmacContext.startFallbackComparisonWindow()) {
            scheduleHmacComparisonCleanup()
        }
        if (message.optString("stage") == "HMAC_COMPARE_COMPLETE") {
            hmacContext.clear()
            clearHmacKeyInExtension()
        }
    }

    private fun scheduleHmacComparisonCleanup() {
        if (!hmacContext.isComparisonActive()) return
        val remainingMs = hmacContext.comparisonRemainingMs()
        if (remainingMs <= 0L) {
            hmacContext.clear()
            clearHmacKeyInExtension()
            return
        }
        handler.postDelayed({ scheduleHmacComparisonCleanup() }, remainingMs + 50L)
    }

    private fun parseCandidate(message: JSONObject, senderUrl: String, sessionPrivateMode: Boolean,
        sessionId: Int): JaStreamHandoff? {
        val rawUrl = message.optString("url")
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        val kind = message.optString("kind")
        val captureSessionId = message.optString("pageLoadId").ifBlank { "session-$sessionId" }.take(48)
        if (kind !in setOf("hls", "dash", "progressive")) return null
        val requestMethod = message.optString("requestMethod", "GET").uppercase(Locale.ROOT).take(8)
        if (requestMethod !in setOf("GET", "POST")) {
            Log.w("JA_EXO_HANDOFF", "HANDOFF_INELIGIBLE reason=request-method-not-supported method=$requestMethod " +
                "kind=$kind host=${uri.host} route=${JaStreamHandoffLog.routeId(uri)}")
            return null
        }
        val requestBodyMode = message.optString("requestBodyMode", "none")
        val encodedRequestBody = message.optString("requestBodyBase64")
        val requestBody = when (requestBodyMode) {
            "base64" -> if (encodedRequestBody.length <= 44 * 1024) runCatching {
                android.util.Base64.decode(encodedRequestBody, android.util.Base64.DEFAULT)
            }.getOrNull() else null
            "form-urlencoded" -> message.optString("requestBodyText").toByteArray(Charsets.UTF_8)
            "empty" -> byteArrayOf()
            else -> null
        }
        if (requestMethod == "POST" && (requestBody == null || requestBody.size > 32 * 1024)) {
            Log.w("JA_EXO_HANDOFF", "HANDOFF_INELIGIBLE reason=post-body-unavailable-or-too-large " +
                "bodyMode=$requestBodyMode bodyBytes=${requestBody?.size ?: message.optInt("requestBodyBytes", 0)} " +
                "kind=$kind host=${uri.host} route=${JaStreamHandoffLog.routeId(uri)}")
            return null
        }
        val mime = message.optString("mimeType").takeIf { it.isNotBlank() }
        val excluded = setOf(
            "host", "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "content-length",
            "accept-encoding", "range", "if-range", "if-modified-since", "if-none-match"
        )
        val safeBrowserHeaders = setOf(
            "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user",
            "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform"
        )
        fun parseHeaders(array: org.json.JSONArray?): Map<String, String> {
            val result = linkedMapOf<String, String>()
            if (array == null) return result
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                val value = item.optString("value")
                val lower = name.lowercase(Locale.ROOT)
                if (name.isBlank() || value.isBlank() || value.length > 8192 || lower in excluded ||
                    (lower.startsWith("sec-") && lower !in safeBrowserHeaders) || lower.startsWith("proxy-")) continue
                result[name] = value
                if (result.size >= 40) break
            }
            return result
        }
        fun arrayFromJsonString(jsonKey: String, legacyKey: String): org.json.JSONArray? {
            val encoded = message.optString(jsonKey)
            if (encoded.isNotBlank()) return runCatching { org.json.JSONArray(encoded) }.getOrNull()
            return message.optJSONArray(legacyKey)
        }
        val headersJson = arrayFromJsonString("headersJson", "headers")
        val headers = parseHeaders(headersJson).toMutableMap()
        val uriHost = uri.host?.lowercase(Locale.ROOT) ?: return null
        val pageOriginReferer = runCatching {
            val page = Uri.parse(senderUrl)
            val scheme = page.scheme?.lowercase(Locale.ROOT)
            val pageHost = page.host?.takeIf { it.isNotBlank() }
            if (scheme !in setOf("http", "https") || pageHost == null) null
            else buildString {
                append(scheme).append("://").append(pageHost)
                if (page.port != -1) append(":").append(page.port)
                append('/')
            }
        }.getOrNull()
        val fallbackReferer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            ?: pageOriginReferer
        if (fallbackReferer != null && headers.keys.none { it.equals("Referer", true) }) {
            headers["Referer"] = fallbackReferer
        }
        val hostHeaders = ConcurrentHashMap<String, Map<String, String>>()
        val hostHeadersJson = arrayFromJsonString("hostHeadersJson", "hostHeaders")
        if (hostHeadersJson != null) for (index in 0 until minOf(hostHeadersJson.length(), 16)) {
            val entry = hostHeadersJson.optJSONObject(index) ?: continue
            val hostKey = entry.optString("host").trim().lowercase(Locale.ROOT)
            if (hostKey.isBlank() || hostKey.length > 253) continue
            val originKey = entry.optString("origin").trim().lowercase(Locale.ROOT)
                .takeIf { candidateOrigin ->
                    runCatching {
                        val parsed = Uri.parse(candidateOrigin)
                        parsed.scheme in setOf("http", "https") && !parsed.host.isNullOrBlank() &&
                            parsed.encodedPath.isNullOrEmpty()
                    }.getOrDefault(false)
                } ?: hostKey // Accept v3.0.9 host-only profiles during migration.
            val parsed = parseHeaders(entry.optJSONArray("headers")).toMutableMap()
            if (fallbackReferer != null && parsed.keys.none { it.equals("Referer", true) }) {
                parsed["Referer"] = fallbackReferer
            }
            if (parsed.isNotEmpty()) hostHeaders[originKey] = parsed
        }
        // The manifest request is authoritative for its own origin; merge it
        // over any earlier segment-host context collected for that origin.
        val uriOrigin = buildString {
            append(uri.scheme?.lowercase(Locale.ROOT)).append("://").append(uriHost)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (uri.port != -1 && !((scheme == "https" && uri.port == 443) ||
                    (scheme == "http" && uri.port == 80))) append(':').append(uri.port)
        }
        if (headers.isNotEmpty()) hostHeaders[uriOrigin] = hostHeaders[uriOrigin].orEmpty() + headers
        val userAgent = headersJson?.let { list ->
            (0 until list.length()).asSequence().mapNotNull { list.optJSONObject(it) }
                .firstOrNull { it.optString("name").equals("User-Agent", true) }
                ?.optString("value")?.takeIf { it.length in 8..512 }
        }
        val redirectCount = message.optInt("redirectCount", 0).coerceIn(0, 12)
        val responseStatus = message.optInt("responseStatus", 0).coerceIn(0, 599)
        val subtitles = mutableListOf<JaStreamSubtitle>()
        val subtitlesJson = message.optString("subtitlesJson")
        if (subtitlesJson.isNotBlank()) runCatching { org.json.JSONArray(subtitlesJson) }.getOrNull()?.let { tracks ->
            for (index in 0 until minOf(tracks.length(), 8)) {
                val track = tracks.optJSONObject(index) ?: continue
                val rawUrl = track.optString("url").takeIf { it.isNotBlank() } ?: continue
                val subtitleUri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: continue
                if (subtitleUri.scheme !in setOf("http", "https")) continue
                val path = subtitleUri.path.orEmpty().lowercase(Locale.ROOT)
                val mimeType = when {
                    path.endsWith(".vtt") -> "text/vtt"
                    path.endsWith(".srt") -> "application/x-subrip"
                    path.endsWith(".ttml") || path.endsWith(".dfxp") -> "application/ttml+xml"
                    path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
                    else -> continue
                }
                subtitles += JaStreamSubtitle(subtitleUri, mimeType,
                    track.optString("language").takeIf { it.isNotBlank() && it != "null" }?.take(32),
                    track.optString("label").takeIf { it.isNotBlank() && it != "null" }?.take(64))
            }
        }
        val senderUri = Uri.parse(senderUrl)
        val host = senderUri.host?.take(180) ?: "player frame"
        val frameOrigin = if (senderUri.scheme in setOf("http", "https") && !senderUri.host.isNullOrBlank()) {
            buildString {
                append(senderUri.scheme?.lowercase(Locale.ROOT)).append("://")
                    .append(senderUri.host?.lowercase(Locale.ROOT))
                val scheme = senderUri.scheme?.lowercase(Locale.ROOT)
                if (senderUri.port != -1 && !((scheme == "https" && senderUri.port == 443) ||
                        (scheme == "http" && senderUri.port == 80))) append(':').append(senderUri.port)
            }
        } else "unknown"
        // Never log the URL, cookie, authorization or request header values.
        val names = headers.keys.joinToString(",") { it.take(32) }.take(240)
        val contextNames = hostHeaders.entries.joinToString(";") { (origin, profile) ->
            "$origin=${profile.keys.joinToString(",") { it.take(24) }.take(180)}"
        }.take(900)
        Log.i("JA_EXO_HANDOFF", "CANDIDATE captureSession=$captureSessionId tab=${message.optInt("tabId", -1)} " +
            "frameId=${message.optInt("frameId", -1)} " +
            "kind=$kind scheme=${uri.scheme} host=$uriHost frame=$host " +
            "status=$responseStatus redirects=$redirectCount method=${message.optString("requestMethod", "GET").take(8)} " +
            "requestBodyMode=$requestBodyMode requestBodyBytes=${requestBody?.size ?: 0} " +
            "requestType=${message.optString("requestType", "unknown").take(20)} headers=${headers.size} " +
            "headerNames=$names contextOrigins=${hostHeaders.size} contextHeaderNames=$contextNames frameOrigin=$frameOrigin " +
            "via=${message.optString("detectionVia", "request").take(20)} " +
            "capturePhase=${message.optString("capturePhase", "unknown").take(24)} " +
            "hlsSourceMatch=${message.optString("hlsSourceMatch", "none").take(40)} mime=${mime ?: "unknown"} " +
            "subtitleCount=${subtitles.size} subtitleTypes=${subtitles.map { it.mimeType }.distinct().joinToString(",").ifBlank { "none" }} " +
            "sessionPrivate=$sessionPrivateMode " +
            "executorFetchFlags=${if (sessionPrivateMode) "PRIVATE" else "NONE"}")
        val hmacKey = hmacContext.key
        JaStreamHandoffLog.masterQueryProfile(uri, hmacKey, captureSessionId)
        return JaStreamHandoff(uri, mime, userAgent, headers, hostHeaders, redirectCount,
            responseStatus, requestMethod,
            message.optString("requestType", "unknown").take(20),
            message.optString("responseContentEncoding").takeIf { it.isNotBlank() },
            message.optString("responseAcceptRanges").takeIf { it.isNotBlank() },
            message.optString("responseContentRange").takeIf { it.isNotBlank() },
            message.optString("detectionVia", "request").take(20), frameOrigin,
            host, kind, sessionPrivateMode, captureSessionId, hmacKey, requestBody,
            subtitles.distinctBy { it.uri.toString() },
            message.optString("capturePhase", "unknown").take(24),
            message.optString("hlsSourceMatch", "none").take(40))
    }

}
