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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A short-lived, in-memory handoff from the current adjusted Gecko player frame. */
internal data class JaStreamHandoff(
    val uri: Uri,
    val mimeType: String?,
    val userAgent: String?,
    val requestHeaders: Map<String, String>,
    val headersByOrigin: Map<String, Map<String, String>>,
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
    val hlsSourceMatch: String = "none",
    // Per-playlist HMAC route tags let native playback distinguish a refreshed
    // master that now exposes different children without retaining raw paths.
    val hlsRouteEvidence: String = "",
    val captureTabId: Int = -1,
    val captureFrameId: Int = -1,
    val captureStartedAtElapsedMs: Long = SystemClock.elapsedRealtime()
) {
    @Volatile internal var pendingManifestInspection: JSONObject? = null
    @Volatile internal var inspector: JaHandoffInspector? = null
        set(value) {
            field = value
            if (value != null) {
                pendingManifestInspection?.let(value::gecko)
                pendingManifestInspection = null
            }
        }
    @Volatile internal var onVerifiedSnapshot: ((String) -> Unit)? = null
    @Volatile
    internal var diagnosticAttemptSeq: Int = 0

    internal var tracePhoenixPlaylistWindow: Boolean = false
    internal var traceDtvPlaylistWindow: Boolean = false
    internal val playlistWindowProbeStarted = AtomicBoolean(false)
    internal val traceHlsSnapshots: Boolean get() = tracePhoenixPlaylistWindow || traceDtvPlaylistWindow
    internal val usesScopedIptvPolicy: Boolean get() = traceHlsSnapshots
    @Volatile internal var scopedProbe: ((androidx.media3.datasource.DataSpec) -> Unit)? = null
    @Volatile internal var cancelScopedProbe: (() -> Unit)? = null
    internal val scopedProbeStarted = AtomicBoolean(false)
    @Volatile internal var diagnosticClosed: Boolean = false
    private val playlistWindows = ArrayDeque<JaPlaylistWindow>()
    @Synchronized internal fun rememberPlaylistWindow(window: JaPlaylistWindow) {
        if (diagnosticClosed) return
        playlistWindows.addLast(window)
        while (playlistWindows.size > 4) playlistWindows.removeFirst()
    }
    @Synchronized internal fun recentPlaylistWindows(): List<JaPlaylistWindow> = playlistWindows.toList().asReversed()

    @Volatile
    private var hlsTargetDurationMs: Long = 0L

    /** Use the playlist's target duration to bound idle reads on HLS media bodies. */
    internal fun observeHlsTargetDurationMs(value: Long) {
        if (kind.equals("hls", ignoreCase = true) && value in 1_000L..120_000L) {
            hlsTargetDurationMs = value
        }
    }

    internal fun mediaReadStallTimeoutMs(): Long {
        val targetMs = hlsTargetDurationMs
        return if (targetMs > 0L) (targetMs * 3L / 2L).coerceIn(3_000L, 15_000L) else 8_000L
    }

    internal fun hasObservedHlsTargetDuration(): Boolean = hlsTargetDurationMs > 0L

    /** Drop this candidate copy when its Exo handoff is torn down. */
    internal fun clearHandoffHmacKey() {
        onVerifiedSnapshot = null
        cancelScopedProbe?.invoke()
        scopedProbe = null
        cancelScopedProbe = null
        if (traceHlsSnapshots) {
            diagnosticClosed = true
            synchronized(this) { playlistWindows.clear() }
        }
        handoffHmacKey.fill(0)
    }

    /** Page-confirmed same-origin path rewrites; values stay in memory and are never logged. */
    internal val observedRouteMappings = ConcurrentHashMap<String, String>()

    internal fun learnObservedRoute(
        expectedUrl: String,
        actualUrl: String,
        role: String,
        status: Int,
        redirects: Int
    ): Boolean {
        if (status !in 200..299 || role !in setOf("media-segment", "partial-segment", "child-playlist",
                "alternate-playlist", "iframe-playlist", "key", "init-segment")) return false
        val expected = runCatching { Uri.parse(expectedUrl) }.getOrNull() ?: return false
        val actual = runCatching { Uri.parse(actualUrl) }.getOrNull() ?: return false
        if (expected.scheme !in setOf("http", "https") || actual.scheme !in setOf("http", "https") ||
            expected.host.isNullOrBlank() || actual.host.isNullOrBlank() ||
            !expected.userInfo.isNullOrEmpty() || !actual.userInfo.isNullOrEmpty() ||
            expected.encodedPath.isNullOrBlank() || actual.encodedPath.isNullOrBlank()) return false
        val sameOrigin = originKey(expected) == originKey(actual)
        // Cross-origin targets are accepted only when Gecko followed an actual
        // redirect from an exact playlist reference. This avoids guessing CDN
        // URLs from unrelated requests or matching only a common basename.
        if (!sameOrigin && redirects <= 0) return false
        if (sameOrigin && (expected.encodedPath == actual.encodedPath ||
                expected.encodedPath!!.substringAfterLast('/') != actual.encodedPath!!.substringAfterLast('/'))) return false
        val key = routeKey(expected)
        if (observedRouteMappings.size >= MAX_OBSERVED_ROUTE_MAPPINGS && !observedRouteMappings.containsKey(key)) return false
        observedRouteMappings[key] = actual.buildUpon().fragment(null).build().toString()
        return true
    }

    internal fun observedRouteFor(uri: Uri): Uri? {
        val mapped = observedRouteMappings[routeKey(uri)] ?: return null
        val target = runCatching { Uri.parse(mapped) }.getOrNull() ?: return null
        return target.takeIf { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() &&
            it.userInfo.isNullOrEmpty() }
    }

    internal fun sameOrigin(first: Uri, second: Uri): Boolean = originKey(first) == originKey(second)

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

    @Synchronized fun beginFallbackComparison(handoffKey: ByteArray? = null): Long {
        if (handoffKey != null && handoffKey.size == 32 && !activeKey.contentEquals(handoffKey)) {
            activeKey.fill(0)
            activeKey = handoffKey.copyOf()
        }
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

private const val MAX_HANDOFF_TRACE_PAGES = 16
private const val MAX_HANDOFF_TRACE_EVENTS_PER_PAGE = 64
private const val MAX_UNATTRIBUTED_TRACE_EVENTS = 32
private const val HANDOFF_TRACE_TTL_MS = 180_000L
private val HANDOFF_TRACE_STAGES = setOf("DTV_TRACE_STATE", "DTV_TRACE_DROP", "DTV_TRACE_PROGRESS", "DTV_TRACE_PAGE_REQUEST", "DTV_TRACE_PAGE_RESPONSE", "DTV_TRACE_PAGE_PREFIX", "DTV_TRACE_MSE", "RAW_NET_REQUEST", "RAW_NET_RESPONSE", "RAW_NET_REDIRECT", "RAW_NET_ERROR",
    "EXO_WIRE_REQUEST", "EXO_WIRE_RESPONSE", "EXO_WIRE_REDIRECT", "MSE_SOURCE_BUFFER", "MSE_APPEND_BUFFER",
    "MSE_APPEND_LIMIT", "MSE_HOOK")
private val HANDOFF_TRACE_FIELDS = listOf("eventAtMs", "pageLoadId", "capturePageLoadId", "tabId", "frameId",
    "requestTabId", "requestFrameId", "captureTabId",
    "activeFrameCandidates", "captureSide", "attribution", "fingerprintType",
    "host", "route", "requestedRoute", "redirectRoute", "candidateRoute", "redirectHost", "status",
    "contentType", "responseContentEncoding", "responseContentLength", "responseBytesTotal", "resourceType",
    "method", "redirects", "decision", "reason", "queryKeys", "headerNames", "cookiePresent",
    "authorizationPresent", "pathSuffix", "mime", "byteLength", "prefixSignature", "sourceBufferIndex",
    "appendIndex", "limit", "handoffId", "attemptSeq", "prefixTag", "prefixBytes", "headerPresence", "locationRoute", "context", "currentTimeMs", "paused", "droppedNoDigest")
private val HANDOFF_TRACE_FIELD_LIMITS = mapOf("host" to 180, "captureSide" to 24, "attribution" to 40, "fingerprintType" to 32,
    "route" to 40, "requestedRoute" to 40, "redirectRoute" to 40, "candidateRoute" to 40,
    "redirectHost" to 180, "contentType" to 80, "responseContentEncoding" to 40, "resourceType" to 24,
    "method" to 8, "decision" to 32, "reason" to 80, "queryKeys" to 240, "headerNames" to 360,
    "mime" to 120, "prefixSignature" to 20, "pathSuffix" to 24)

/** Collects only stream requests reported by content scripts in this GeckoSession. */
internal class JaStreamHandoffBridge(
    private val hmacContext: JaHandoffHmacContext,
    private val providerId: String? = null,
    private val liveProbeValidated: Boolean = false,
    private val inspector: JaHandoffInspector? = null,
    private val onCandidate: (JaStreamHandoff?) -> Unit
) {
    private var installedExtension: WebExtension? = null
    private var currentSession: GeckoSession? = null
    private val ports = mutableSetOf<WebExtension.Port>()
    private val pendingFrameChecks = mutableSetOf<String>()
    private val pendingScopedProbes = mutableMapOf<String, WebExtension.Port>()
    private val handler = Handler(Looper.getMainLooper())
    private val candidatesByCaptureId = LinkedHashMap<String, JaStreamHandoff>()
    private val pendingManifestInspections = LinkedHashMap<String, JSONObject>()
    private val pendingRouteObservations = LinkedHashMap<String, MutableList<JSONObject>>()
    private val diagnosticTraceByPage = LinkedHashMap<String, MutableList<JSONObject>>()
    private val diagnosticTraceDroppedByPage = LinkedHashMap<String, Int>()
    private val unattributedDiagnosticTraceByTab = LinkedHashMap<Int, MutableList<JSONObject>>()
    private val unattributedDiagnosticTraceDroppedByTab = LinkedHashMap<Int, Int>()
    private val traceWriter = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ja-exo-trace-writer").apply { isDaemon = true }
    }
    private val traceFlushPending = AtomicBoolean(false)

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
                                            "STREAM_CANDIDATE" -> parseCandidate(
                                                json, json.optString("frameUrl"), session.settings.usePrivateMode,
                                                System.identityHashCode(session)
                                            )?.let { candidate ->
                                                bindScopedProbe(candidate, port, session)
                                                candidate.pendingManifestInspection = pendingManifestInspections.remove(candidate.captureSessionId)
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
                                            "FRAME_BRIDGE_CHECK_REPLY" -> {
                                                val id = json.optString("pageLoadId")
                                                if (pendingFrameChecks.remove(id)) {
                                                    Log.i("JA_EXO_HANDOFF", "PHOENIX_FRAME_BRIDGE_CHECK pageLoadId=$id " +
                                                        "roundTrip=true contentFetchAvailable=${json.optBoolean("contentFetchAvailable")} " +
                                                        "pageFetchAvailable=${json.optBoolean("pageFetchAvailable")} networkProbe=false")
                                                }
                                            }
                                            "SCOPED_PROBE_RESULT" -> {
                                                val id = json.optString("handoffId")
                                                if (pendingScopedProbes[id] === port) {
                                                    pendingScopedProbes.remove(id)
                                                    val outcome = json.optString("outcome").takeIf {
                                                        it in setOf("response", "unsupported", "invalid-request", "aborted", "fetch-rejected")
                                                    } ?: "unknown"
                                                    val redirected = if (json.isNull("redirected")) "unknown" else json.optBoolean("redirected").toString()
                                                    Log.i("JA_EXO_HANDOFF", "SCOPED_LIVE_RESULT handoff_id=$id " +
                                                        "supported=${json.optBoolean("supported")} status=${json.optInt("status")} " +
                                                        "redirected=$redirected outcome=$outcome " +
                                                        "has_cookie=unknown has_origin=unknown has_referer=unknown")
                                                }
                                            }
                                            "WEB_MEDIA_PAUSED" -> Log.i(
                                                "JA_EXO_HANDOFF", "GECKO_MEDIA_MUTED videos=${json.optInt("videoCount", 0)} " +
                                                    "audio=${json.optInt("audioCount", 0)} media=${json.optInt("mediaCount", 0)} " +
                                                    "muted=${json.optInt("mutedCount", 0)} " +
                                                    "playingBefore=${json.optInt("playingCount", 0)}"
                                            )
                                            "WEB_MEDIA_RESUMED" -> Log.i(
                                                "JA_EXO_HANDOFF", "GECKO_MEDIA_RESUMED videos=${json.optInt("videoCount", 0)} " +
                                                    "audio=${json.optInt("audioCount", 0)} media=${json.optInt("mediaCount", 0)} " +
                                                    "resumed=${json.optInt("resumedCount", 0)} " +
                                                    "restored=${json.optInt("restoredCount", 0)}"
                                            )
                                        }
                                    }

                                    override fun onDisconnect(port: WebExtension.Port) {
                                        ports.remove(port)
                                        pendingScopedProbes.entries.removeAll { it.value === port }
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
        pendingScopedProbes.toMap().forEach { (id, port) ->
            runCatching { port.postMessage(JSONObject().put("type", "SCOPED_PROBE_CANCEL").put("handoffId", id)) }
        }
        pendingScopedProbes.clear()
        pendingFrameChecks.clear()
        clearHmacKeyInExtension()
        ports.toList().forEach { runCatching { it.disconnect() } }
        ports.clear()
        candidatesByCaptureId.clear()
        pendingManifestInspections.clear()
        pendingRouteObservations.clear()
        diagnosticTraceByPage.clear()
        diagnosticTraceDroppedByPage.clear()
        unattributedDiagnosticTraceByTab.clear()
        unattributedDiagnosticTraceDroppedByTab.clear()
        traceWriter.shutdown()
        currentSession = null
        installedExtension = null
        onCandidate(null)
    }

    private fun bindScopedProbe(candidate: JaStreamHandoff, port: WebExtension.Port, session: GeckoSession) {
        if (!liveProbeValidated || BuildConfig.BUILD_TYPE != "diagnostic" ||
            !providerId.equals("daddylive", true)) return
        val sender = port.sender
        if (sender.session !== session || sender.environmentType != WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT) return
        val frame = runCatching { Uri.parse(sender.url) }.getOrNull() ?: return
        val scheme = frame.scheme?.lowercase(Locale.ROOT) ?: return
        if (scheme !in setOf("http", "https") || frame.host.isNullOrBlank()) return
        val origin = buildString {
            append(scheme).append("://").append(frame.host!!.lowercase(Locale.ROOT))
            if (frame.port != -1 && !((scheme == "https" && frame.port == 443) ||
                    (scheme == "http" && frame.port == 80))) append(':').append(frame.port)
        }
        if (origin != candidate.frameOrigin) return
        val id = candidate.captureSessionId
        if (!id.matches(Regex("[a-f0-9]{16}"))) return
        candidate.scopedProbe = { spec ->
            val target = spec.uri
            if (target.scheme in setOf("http", "https") && !target.host.isNullOrBlank() &&
                target.userInfo.isNullOrEmpty() && spec.position >= 0 &&
                (spec.length == -1L || spec.length in 1..1_048_576L) &&
                candidate.scopedProbeStarted.compareAndSet(false, true)) {
                handler.post {
                    if (!candidate.diagnosticClosed && currentSession === session && port in ports &&
                        pendingScopedProbes.isEmpty()) {
                        pendingScopedProbes[id] = port
                        candidate.cancelScopedProbe = {
                            handler.post {
                                if (pendingScopedProbes[id] === port) {
                                    pendingScopedProbes.remove(id)
                                    runCatching { port.postMessage(JSONObject().put("type", "SCOPED_PROBE_CANCEL").put("handoffId", id)) }
                                }
                            }
                        }
                        runCatching {
                            port.postMessage(JSONObject().put("type", "SCOPED_PROBE").put("handoffId", id)
                                .put("frameOrigin", origin).put("url", target.toString())
                                .put("position", spec.position).put("length", spec.length))
                        }.onFailure { pendingScopedProbes.remove(id) }
                        handler.postDelayed({
                            if (pendingScopedProbes[id] === port) {
                                pendingScopedProbes.remove(id)
                                runCatching { port.postMessage(JSONObject().put("type", "SCOPED_PROBE_CANCEL").put("handoffId", id)) }
                                Log.i("JA_EXO_HANDOFF", "SCOPED_LIVE_RESULT handoff_id=$id outcome=timeout")
                            }
                        }, 4_000L)
                    }
                }
            }
        }
    }

    fun setHandoffAttempt(sequence: Int, handoffId: String) {
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "HANDOFF_ATTEMPT").put("sequence", sequence).put("handoffId", handoffId).put("providerId", "daddylive")) }
        }
    }

    fun checkPhoenixFrameBridge(candidate: JaStreamHandoff) {
        val id = candidate.captureSessionId
        if (!id.matches(Regex("[a-f0-9]{16}")) || !pendingFrameChecks.add(id)) return
        Log.i("JA_EXO_HANDOFF", "PHOENIX_FRAME_BRIDGE_CHECK_START pageLoadId=$id frameHost=${candidate.frameHost}")
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "FRAME_BRIDGE_CHECK").put("pageLoadId", id)) }
        }
        handler.postDelayed({
            if (pendingFrameChecks.remove(id)) {
                Log.i("JA_EXO_HANDOFF", "PHOENIX_FRAME_BRIDGE_CHECK pageLoadId=$id roundTrip=false networkProbe=false")
            }
        }, 3000)
    }

    fun pauseGeckoMedia() {
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "PAUSE_WEB_MEDIA")) }
        }
    }

    fun resumeGeckoMedia(hmacKey: ByteArray? = null) {
        hmacKey?.let { key ->
            val windowMs = hmacContext.beginFallbackComparison(hmacKey)
            val encoded = android.util.Base64.encodeToString(hmacContext.key, android.util.Base64.NO_WRAP)
            ports.toList().forEach { port ->
                runCatching { port.postMessage(JSONObject().put("type", "RESUME_WEB_MEDIA")
                    .put("hmacKeyBase64", encoded).put("hmacComparisonActive", true)
                    .put("hmacComparisonWindowMs", windowMs).put("providerId", providerId.orEmpty())
                    .put("vidsrcEndpointDiagnostics", BuildConfig.BUILD_TYPE == "diagnostic")
                    .put("diagnosticsEnabled", BuildConfig.BUILD_TYPE == "diagnostic" || providerId == "vidrock")) }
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
            .put("diagnosticsEnabled", BuildConfig.BUILD_TYPE == "diagnostic" || providerId == "vidrock")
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
        val redirects = message.optInt("redirects", 0).coerceIn(0, 12)
        if (!candidate.learnObservedRoute(expectedUrl, actualUrl, role, status, redirects)) return
        val expected = runCatching { Uri.parse(expectedUrl) }.getOrNull() ?: return
        val actual = runCatching { Uri.parse(actualUrl) }.getOrNull() ?: return
        Log.i("JA_EXO_HANDOFF", "HLS_ROUTE_MAPPING_LEARNED pageLoadId=${candidate.captureSessionId} role=$role " +
            "referenceRoute=${JaStreamHandoffLog.routeId(expected)} actualRoute=${JaStreamHandoffLog.routeId(actual)} " +
            "host=${actual.host ?: "unknown"} status=$status redirects=$redirects " +
            "evidence=${if (!candidate.sameOrigin(expected, actual)) "exact-playlist-entry-followed-cross-origin-redirect-2xx" else "unique-same-origin-basename-page-2xx"}")
    }

    private fun logDiagnostic(message: JSONObject) {
        if (message.optString("stage") == "DTV_TRACE_MANIFEST") {
            val id = message.optString("pageLoadId").take(48)
            if (id.isNotBlank()) {
                val candidate = candidatesByCaptureId[id]
                if (candidate == null) {
                    pendingManifestInspections[id] = JSONObject(message.toString())
                    while (pendingManifestInspections.size > 8)
                        pendingManifestInspections.remove(pendingManifestInspections.keys.first())
                } else if (candidate.inspector == null) {
                    candidate.pendingManifestInspection = JSONObject(message.toString())
                }
            }
        }
        if (message.optString("stage") in setOf("DTV_TRACE_XHR_COMPLETE", "DTV_TRACE_FRAGMENT_BUFFER", "DTV_TRACE_PLAYLIST_ENTRY")) {
            val path = message.optString("encodedRoutePath")
            message.remove("encodedRoutePath")
            val candidate = candidatesByCaptureId[message.optString("handoffId")]
            val route = if (candidate != null && path.startsWith("/") && path.length < 4096) {
                JaStreamHandoffLog.pathTag(candidate, Uri.Builder().encodedPath(path).build())
            } else "unavailable"
            message.put("route", route)
        }
        if (message.optString("stage") == "DTV_TRACE_MSE") {
            // Only the keyed tag is logged and persisted.
            val digest = message.optString("prefixDigest")
            message.remove("prefixDigest")
            val tag = if (digest.matches(Regex("[a-f0-9]{64}"))) runCatching {
                val mac = javax.crypto.Mac.getInstance("HmacSHA256")
                mac.init(javax.crypto.spec.SecretKeySpec(hmacContext.key, "HmacSHA256"))
                mac.doFinal(digest.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it) }
            }.getOrDefault("unavailable") else "unavailable"
            message.put("prefixTag", tag)
        }
        if (message.optString("stage").startsWith("DTV_TRACE_")) {
            if (message.optString("handoffId").isNotBlank()) {
                if (message.optString("stage") == "DTV_TRACE_MANIFEST") {
                    candidatesByCaptureId[message.optString("pageLoadId")]?.inspector?.gecko(message)
                } else inspector?.gecko(message)
            }
            val fields = listOf("handoffId", "pageLoadId", "attemptSeq", "requestId", "route", "host", "status", "contentType",
                "sequence", "segments", "variants", "relative", "opaque", "ranges", "maps", "keys", "methods", "originCount", "discontinuities", "truncated",
                "headerPresence", "headerTags", "prefixTag", "prefixBytes", "mime", "appendIndex",
                "locationRoute", "resourceType", "redirected", "context", "currentTimeMs", "paused", "reason", "droppedNoDigest")
            val safe = fields.mapNotNull { key -> if (!message.has(key)) null else
                "$key=${message.optString(key).replace(Regex("[\\r\\n\\t ]+"), "_").take(240)}" }.joinToString(" ")
            Log.i("JA_EXO_HANDOFF", "${message.optString("stage").take(32)} $safe")
            rememberDiagnosticTrace(message)
            return
        }
        fun value(key: String, limit: Int = 100): String = message.optString(key)
            .replace(Regex("[\\r\\n\\t ]+"), "_").take(limit).ifBlank { "na" }
        if (value("stage") in setOf("EXO_WIRE_REQUEST", "EXO_WIRE_RESPONSE")) {
            val presence = message.optString("headerPresence").takeIf {
                it.matches(Regex("cookie:(true|false),origin:(true|false),referer:(true|false),user-agent:(true|false)"))
            } ?: "unavailable"
            Log.i("JA_EXO_HANDOFF", "${value("stage", 32)} pageLoadId=${value("pageLoadId", 48)} " +
                "requestId=${value("requestId", 80)} route=${value("route", 40)} " +
                "status=${value("status", 12)} observedPresence=$presence")
            rememberDiagnosticTrace(message)
            return
        }
        if (value("stage") == "MSE_APPEND_BUFFER") {
            Log.i("JA_EXO_HANDOFF", "GECKO_MEDIA_BUFFER pageLoadId=${value("pageLoadId", 48)} " +
                "frame=${message.optInt("frameId", -1)} index=${message.optInt("appendIndex", -1)} " +
                "sourceBuffer=${message.optInt("sourceBufferIndex", -1)} " +
                "mime=${value("mime", 120)} bytes=${message.optLong("byteLength", -1L)} " +
                "signature=${value("prefixSignature", 32)}")
        }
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
            "via=${value("via", 16)} referenceCount=${value("referenceCount", 8)} " +
            "bodyBytesInspected=${value("bodyBytesInspected", 12)} bodyTruncated=${value("bodyTruncated", 8)} " +
            "scheme=${value("scheme", 16)} srcObjectType=${value("srcObjectType", 32)} " +
            "mime=${value("mime", 120)} width=${value("width", 8)} height=${value("height", 8)} " +
            "role=${value("role", 32)} method=${value("method", 8)} redirects=${value("redirects", 8)} " +
            "captureSide=${value("captureSide", 24)} fingerprintType=${value("fingerprintType", 32)} " +
            "attribution=${value("attribution", 40)} activeFrameCandidates=${value("activeFrameCandidates", 8)} " +
            "cookiePresent=${value("cookiePresent", 8)} authorizationPresent=${value("authorizationPresent", 8)} " +
            "cookieTag=${value("cookieTag", 24)} authorizationTag=${value("authorizationTag", 24)} " +
            "responseContentEncoding=${value("responseContentEncoding", 40)} " +
            "responseContentLength=${value("responseContentLength", 16)} " +
            "portState=${value("portState", 16)} initDataType=${value("initDataType", 48)} " +
            "route=${value("route", 40)} requestedRoute=${value("requestedRoute", 40)} " +
            "candidateRoute=${value("candidateRoute", 40)} candidateRouteMatch=${value("candidateRouteMatch", 8)} " +
            "queryKeys=${value("queryKeys", 240)} " +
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
        rememberDiagnosticTrace(message)
        if (message.optString("stage") == "HMAC_COMPARE_STARTED" && hmacContext.startFallbackComparisonWindow()) {
            scheduleHmacComparisonCleanup()
        }
        if (message.optString("stage") == "HMAC_COMPARE_COMPLETE") {
            hmacContext.clear()
            clearHmacKeyInExtension()
        }
    }

    private fun rememberDiagnosticTrace(message: JSONObject) {
        val stage = message.optString("stage")
        if (stage !in HANDOFF_TRACE_STAGES) return
        val pageLoadId = message.optString("pageLoadId").take(48)
        val now = SystemClock.elapsedRealtime()
        diagnosticTraceByPage.entries.removeAll { entry ->
            val firstAt = entry.value.firstOrNull()?.optLong("_at") ?: now
            val expired = now - firstAt > HANDOFF_TRACE_TTL_MS
            if (expired) diagnosticTraceDroppedByPage.remove(entry.key)
            expired
        }
        unattributedDiagnosticTraceByTab.entries.removeAll { entry ->
            entry.value.removeAll { now - it.optLong("_at", now) > HANDOFF_TRACE_TTL_MS }
            if (entry.value.isEmpty()) {
                unattributedDiagnosticTraceDroppedByTab.remove(entry.key)
                true
            } else false
        }
        if (pageLoadId == "unattributed" || pageLoadId == "ambiguous") {
            val captureTabId = message.optInt("captureTabId", message.optInt("requestTabId", message.optInt("tabId", -1)))
            if (captureTabId < 0) return
            val trace = unattributedDiagnosticTraceByTab.getOrPut(captureTabId) { mutableListOf() }
            if (trace.size >= MAX_UNATTRIBUTED_TRACE_EVENTS) {
                trace.removeAt(0)
                unattributedDiagnosticTraceDroppedByTab[captureTabId] =
                    (unattributedDiagnosticTraceDroppedByTab[captureTabId] ?: 0) + 1
            }
            val safe = JSONObject().put("_at", now).put("stage", stage).put("pageLoadId", pageLoadId)
            HANDOFF_TRACE_FIELDS.forEach { key ->
                if (!message.has(key)) return@forEach
                val value = message.opt(key)
                if (value is String || value is Number || value is Boolean) {
                    safe.put(key, value.toString().take(HANDOFF_TRACE_FIELD_LIMITS[key] ?: 120))
                }
            }
            trace += safe
            while (unattributedDiagnosticTraceByTab.size > MAX_HANDOFF_TRACE_PAGES) {
                val oldestTabId = unattributedDiagnosticTraceByTab.keys.first()
                unattributedDiagnosticTraceByTab.remove(oldestTabId)
                unattributedDiagnosticTraceDroppedByTab.remove(oldestTabId)
            }
            return
        }
        if (pageLoadId.isBlank()) return
        val events = diagnosticTraceByPage.getOrPut(pageLoadId) { mutableListOf() }
        if (events.size >= MAX_HANDOFF_TRACE_EVENTS_PER_PAGE) {
            events.removeAt(0)
            diagnosticTraceDroppedByPage[pageLoadId] = (diagnosticTraceDroppedByPage[pageLoadId] ?: 0) + 1
        }
        val safe = JSONObject().put("_at", now).put("stage", stage).put("pageLoadId", pageLoadId)
        val knownCandidate = candidatesByCaptureId[pageLoadId]
        if (knownCandidate != null && !message.has("captureTabId")) {
            safe.put("captureTabId", knownCandidate.captureTabId)
            safe.put("capturePageLoadId", knownCandidate.captureSessionId)
        }
        HANDOFF_TRACE_FIELDS.forEach { key ->
            if (!message.has(key)) return@forEach
            val value = message.opt(key)
            if (value is String || value is Number || value is Boolean) {
                safe.put(key, value.toString().take(HANDOFF_TRACE_FIELD_LIMITS[key] ?: 120))
            }
        }
        events += safe
        while (diagnosticTraceByPage.size > MAX_HANDOFF_TRACE_PAGES) {
            val oldest = diagnosticTraceByPage.keys.first()
            diagnosticTraceByPage.remove(oldest)
            diagnosticTraceDroppedByPage.remove(oldest)
        }
    }

    fun flushDiagnosticTrace(candidate: JaStreamHandoff, reason: String) {
        if (!traceFlushPending.compareAndSet(false, true)) return
        val pageLoadId = candidate.captureSessionId.take(48)
        val candidateTabId = candidate.captureTabId
        val captureStartedAt = candidate.captureStartedAtElapsedMs
        val captureWindowStart = captureStartedAt - 15_000L
        val captureWindowEnd = captureStartedAt + HANDOFF_TRACE_TTL_MS
        val events = mutableListOf<JSONObject>()
        var dropped = 0
        val pageIdsToPrune = mutableListOf<String>()
        diagnosticTraceByPage.forEach { (tracePageId, pageEvents) ->
            val matching = pageEvents.filter { event ->
                val at = event.optLong("_at", 0L)
                val inCaptureWindow = at in captureWindowStart..captureWindowEnd
                inCaptureWindow && (tracePageId == pageLoadId ||
                    event.optString("capturePageLoadId") == pageLoadId || (candidateTabId >= 0 &&
                        (event.optInt("tabId", -1) == candidateTabId || event.optInt("requestTabId", -1) == candidateTabId ||
                            event.optInt("captureTabId", -1) == candidateTabId)))
            }
            if (matching.isNotEmpty()) {
                events += matching
                pageEvents.removeAll(matching.toSet())
                dropped += diagnosticTraceDroppedByPage.remove(tracePageId) ?: 0
            }
            if (pageEvents.isEmpty()) pageIdsToPrune += tracePageId
        }
        pageIdsToPrune.forEach(diagnosticTraceByPage::remove)
        val unmatchedEvents = if (candidateTabId >= 0)
            unattributedDiagnosticTraceByTab[candidateTabId].orEmpty().filter { event ->
                val at = event.optLong("_at", 0L)
                at in captureWindowStart..captureWindowEnd &&
                    (event.optString("capturePageLoadId") == pageLoadId || event.optString("pageLoadId") == pageLoadId)
            } else emptyList()
        val unmatchedDropped = if (candidateTabId >= 0 && unmatchedEvents.isNotEmpty())
            unattributedDiagnosticTraceDroppedByTab.remove(candidateTabId) ?: 0 else 0
        if (candidateTabId >= 0) {
            unattributedDiagnosticTraceByTab[candidateTabId]?.removeAll(unmatchedEvents.toSet())
            if (unattributedDiagnosticTraceByTab[candidateTabId].isNullOrEmpty()) {
                unattributedDiagnosticTraceByTab.remove(candidateTabId)
                unattributedDiagnosticTraceDroppedByTab.remove(candidateTabId)
            }
        }
        events.sortBy { it.optLong("_at") }
        val candidateHost = candidate.uri.host ?: "unknown"
        val candidateRoute = JaStreamHandoffLog.pathTag(candidate, candidate.uri)
        runCatching {
            traceWriter.execute {
                try {
                    Log.i("JA_EXO_HANDOFF", "RAW_TRACE_FLUSH pageLoadId=$pageLoadId tabId=$candidateTabId " +
                        "frameId=${candidate.captureFrameId} host=$candidateHost candidateRoute=$candidateRoute " +
                        "reason=${reason.take(36)} captureWindowMs=${HANDOFF_TRACE_TTL_MS} " +
                        "eventCount=${events.size} dropped=$dropped")
                    events.forEachIndexed { index, event ->
                        val fields = HANDOFF_TRACE_FIELDS.mapNotNull { key ->
                            if (!event.has(key)) null else "$key=${event.optString(key).replace(Regex("[\\r\\n\\t ]+"), "_")
                                .take(HANDOFF_TRACE_FIELD_LIMITS[key] ?: 120)}"
                        }.joinToString(" ")
                        Log.i("JA_EXO_HANDOFF", "RAW_TRACE_EVENT pageLoadId=$pageLoadId index=$index $fields")
                    }
                    Log.i("JA_EXO_HANDOFF", "RAW_TRACE_UNATTRIBUTED pageLoadId=$pageLoadId tabId=$candidateTabId " +
                        "eventCount=${unmatchedEvents.size} dropped=$unmatchedDropped")
                    unmatchedEvents.forEachIndexed { index, event ->
                        val fields = (HANDOFF_TRACE_FIELDS + "pageLoadId").mapNotNull { key ->
                            if (!event.has(key)) null else "$key=${event.optString(key).replace(Regex("[\\r\\n\\t ]+"), "_")
                                .take(HANDOFF_TRACE_FIELD_LIMITS[key] ?: 120)}"
                        }.joinToString(" ")
                        Log.i("JA_EXO_HANDOFF", "RAW_TRACE_UNATTRIBUTED_EVENT pageLoadId=$pageLoadId index=$index $fields")
                    }
                } finally {
                    traceFlushPending.set(false)
                }
            }
        }.onFailure { traceFlushPending.set(false) }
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
        val hostHeaders = linkedMapOf<String, Map<String, String>>()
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
        val hlsRouteEvidence = message.optString("hlsRouteEvidence").take(4096)
        Log.i("JA_EXO_HANDOFF", "CANDIDATE captureSession=$captureSessionId tab=${message.optInt("tabId", -1)} " +
            "frameId=${message.optInt("frameId", -1)} " +
            "kind=$kind scheme=${uri.scheme} host=$uriHost frame=$host " +
            "status=$responseStatus redirects=$redirectCount method=${message.optString("requestMethod", "GET").take(8)} " +
            "requestBodyMode=$requestBodyMode requestBodyBytes=${requestBody?.size ?: 0} " +
            "requestType=${message.optString("requestType", "unknown").take(20)} headers=${headers.size} " +
            "headerNames=$names contextOrigins=${hostHeaders.size} contextHeaderNames=$contextNames frameOrigin=$frameOrigin " +
            "via=${message.optString("detectionVia", "request").take(20)} " +
            "capturePhase=${message.optString("capturePhase", "unknown").take(24)} " +
            "hlsSourceMatch=${message.optString("hlsSourceMatch", "none").take(40)} " +
            "hlsEvidenceCount=${if (hlsRouteEvidence.isBlank()) 0 else hlsRouteEvidence.count { it == '|' } + 1} " +
            "mime=${mime ?: "unknown"} " +
            "sessionPrivate=$sessionPrivateMode " +
            "executorFetchFlags=${if (sessionPrivateMode) "PRIVATE" else "NONE"}")
        val hmacKey = hmacContext.key.copyOf()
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
            message.optString("hlsSourceMatch", "none").take(40), hlsRouteEvidence,
            message.optInt("tabId", -1), message.optInt("frameId", -1))
    }

}
