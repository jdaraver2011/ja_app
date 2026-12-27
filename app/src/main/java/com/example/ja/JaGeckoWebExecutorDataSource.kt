package com.example.ja

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class JaPlaylistWindow(
    val request: DataSpec,
    val headers: Map<String, String>,
    val base: Uri,
    val entries: List<JaHlsSnapshotRules.Segment>,
    val snapshotId: String,
    val cache: JaPlaylistCache,
    val capturedAtMs: Long
)

internal data class JaPlaylistCache(val etag: String, val cacheControl: String, val age: Long?)

/** Diagnostic Media3 source that fetches stream bytes through Gecko's network stack. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class JaGeckoWebExecutorDataSource(
    runtime: GeckoRuntime,
    private val candidate: JaStreamHandoff,
    private val propagateSameOriginMasterQuery: Boolean,
    private val queryPropagationRejectedRoutes: MutableSet<String>,
    private val unavailableChildPlaylistRoutes: MutableSet<String>,
    private val exhaustedHlsMediaRoutes: MutableSet<String>,
    private val nonMediaRouteFailures: ConcurrentHashMap<String, Pair<Int, Long>>,
    private val segmentTraceBudget: java.util.concurrent.atomic.AtomicInteger,
    private val normalizedMediaRoutes: MutableSet<String>,
    private val vidSrcHls: Boolean,
    private val daddyLiveHls: Boolean,
    private val hlsDataType: Int
) : BaseDataSource(true) {
    internal class NonMediaResponseException(
        val routeKey: String,
        val rejectionCount: Int,
        val responseStatus: Int,
        val responseContentType: String,
        val responseContentEncoding: String
    ) : IOException("Rejected non-media response on $routeKey: $responseContentType")

    private val executor = GeckoWebExecutor(runtime)
    private var input: InputStream? = null
    private var currentUri: Uri? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false
    private var activeTraceId = "na"
    private var currentReadTimeoutMs = DEFAULT_BODY_READ_TIMEOUT_MS

    override fun open(dataSpec: DataSpec): Long {
        activeTraceId = "${candidate.captureSessionId}-${SystemClock.elapsedRealtimeNanos().toString(16)}"
        val requestUri = queryAdjustedUri(dataSpec.uri)
        // Wrapper detection is response-driven and applies to every HLS media
        // segment. Provider identity is retained for diagnostics only.
        val normalizeMediaSegment = candidate.kind.equals("hls", ignoreCase = true) &&
            hlsDataType == C.DATA_TYPE_MEDIA &&
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            dataSpec.length == C.LENGTH_UNSET.toLong()
        val exhaustedMediaRouteKey = if (normalizeMediaSegment) exhaustedHlsMediaRouteKey(dataSpec.uri) else null
        if (exhaustedMediaRouteKey != null && exhaustedMediaRouteKey in exhaustedHlsMediaRoutes) {
            Log.w("JA_EXO_HANDOFF", "EXO_HLS_MEDIA_ROUTE_SUPPRESSED " +
                "decision=fail-fast reason=propagated-and-queryless-404-already-seen " +
                "pageLoadId=${candidate.captureSessionId} host=${dataSpec.uri.host ?: "unknown"} " +
                "route=${JaStreamHandoffLog.routeId(dataSpec.uri)} " +
                "requestShape=${JaStreamHandoffLog.safeUriShape(dataSpec.uri)}")
            transferInitializing(dataSpec)
            throw HttpDataSource.InvalidResponseCodeException(
                404,
                "HLS media route already returned 404 with and without propagated query parameters",
                null,
                emptyMap(),
                dataSpec,
                byteArrayOf()
            )
        }
        val route = if (normalizeMediaSegment) JaStreamHandoffLog.routeId(requestUri) else ""
        val resourceKey = requestUri.toString()
        val restartNormalizedRead = normalizeMediaSegment && dataSpec.position > 0 && resourceKey in normalizedMediaRoutes
        val baseSpec = if (restartNormalizedRead) dataSpec.buildUpon().setPosition(0L).build() else dataSpec
        var requestSpec = if (requestUri == dataSpec.uri) baseSpec else baseSpec.buildUpon().setUri(requestUri).build()
        Log.i("JA_EXO_HANDOFF", "EXO_REQUEST_START traceId=$activeTraceId pageLoadId=${candidate.captureSessionId} " +
            "role=${JaStreamHandoffLog.requestKind(requestSpec.uri)} scheme=${requestSpec.uri.scheme} " +
            "host=${requestSpec.uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
            "pathTag=${JaStreamHandoffLog.pathTag(candidate, requestSpec.uri)} " +
            "requestShape=${JaStreamHandoffLog.safeUriShape(requestSpec.uri)} " +
            JaStreamHandoffLog.queryProfile(candidate, requestSpec.uri))
        if (requestUri != dataSpec.uri) {
            Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION decision=appended " +
                "candidateRoute=${JaStreamHandoffLog.routeId(candidate.uri)} requestRoute=${JaStreamHandoffLog.routeId(requestUri)} " +
                "host=${requestUri.host} addedKeys=${(requestUri.queryParameterNames - dataSpec.uri.queryParameterNames).sorted()
                    .joinToString(",") { it.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(32) }}")
        }
        transferInitializing(dataSpec)
        var requestHeaders = requestHeadersFor(requestSpec)
        var response = fetchResponse(requestSpec, requestHeaders)
        if (requestUri != dataSpec.uri) {
            Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_ATTEMPT_RESULT status=${response.statusCode} " +
                "candidateRoute=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                "requestRoute=${JaStreamHandoffLog.routeId(requestUri)} host=${requestUri.host ?: "unknown"} " +
                "requestShape=${JaStreamHandoffLog.safeUriShape(requestUri)} " +
                JaStreamHandoffLog.queryProfile(candidate, requestUri))
        }
        var queryFallbackTried = false
        if (response.statusCode == 404 && requestUri != dataSpec.uri) {
            // Master query propagation is useful for sources that require it,
            // but some servers reject child URLs when those parameters are
            // copied. Retry a 404 once with the original playlist URL intact.
            runCatching { response.body?.close() }
            val removedKeys = (requestSpec.uri.queryParameterNames - dataSpec.uri.queryParameterNames)
                .sorted().joinToString(",") { it.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(32) }
            Log.w("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_404_RETRY decision=retry-without-master-query " +
                "candidateRoute=${JaStreamHandoffLog.routeId(candidate.uri)} requestRoute=${JaStreamHandoffLog.routeId(dataSpec.uri)} " +
                "host=${dataSpec.uri.host ?: "unknown"} removedKeys=${removedKeys.ifBlank { "none" }}")
            requestSpec = baseSpec
            requestHeaders = requestHeadersFor(requestSpec)
            queryFallbackTried = true
            response = fetchResponse(requestSpec, requestHeaders)
            if (response.statusCode in 200..299) {
                val route = JaStreamHandoffLog.routeId(dataSpec.uri)
                queryPropagationRejectedRoutes.add(route)
                Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_LEARNED decision=skip-for-route " +
                    "route=$route host=${dataSpec.uri.host ?: "unknown"} evidence=propagated-404-unmodified-success")
            }
            Log.i("JA_EXO_HANDOFF", "EXO_QUERY_PROPAGATION_404_RESULT status=${response.statusCode} " +
                "requestRoute=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                "requestShape=${JaStreamHandoffLog.safeUriShape(requestSpec.uri)} " +
                "host=${requestSpec.uri.host ?: "unknown"} retry=without-master-query")
        }

        var observedRouteRewriteTried = false
        if (response.statusCode == 404) {
            // Change the route only when the page itself confirmed a successful,
            // unambiguous same-origin playlist-entry match. Normal routes never
            // enter this branch, and cross-origin mappings are rejected earlier.
            val observedRoute = candidate.observedRouteFor(dataSpec.uri)
                ?: candidate.observedRouteFor(requestSpec.uri)
            if (observedRoute != null && observedRoute != requestSpec.uri) {
                runCatching { response.body?.close() }
                val failedRoute = requestSpec.uri
                requestSpec = baseSpec.buildUpon().setUri(observedRoute).build()
                requestHeaders = requestHeadersFor(requestSpec)
                observedRouteRewriteTried = true
                Log.w("JA_EXO_HANDOFF", "EXO_OBSERVED_ROUTE_RETRY decision=retry-once " +
                    "reason=${if (observedRoute.host?.equals(requestSpec.uri.host, true) == false) "page-confirmed-cross-origin-redirect" else "gecko-successful-same-origin-basename-match"} " +
                    "referenceRoute=${JaStreamHandoffLog.routeId(failedRoute)} " +
                    "observedRoute=${JaStreamHandoffLog.routeId(observedRoute)} " +
                    "host=${observedRoute.host ?: "unknown"} " +
                    "requestShape=${JaStreamHandoffLog.safeUriShape(observedRoute)}")
                response = fetchResponse(requestSpec, requestHeaders)
                Log.i("JA_EXO_HANDOFF", "EXO_OBSERVED_ROUTE_RESULT status=${response.statusCode} " +
                    "referenceRoute=${JaStreamHandoffLog.routeId(failedRoute)} " +
                    "observedRoute=${JaStreamHandoffLog.routeId(observedRoute)} " +
                    "host=${observedRoute.host ?: "unknown"} retry=one")
            }
        }

        responseHeaders = response.headers.mapValues { (_, value) -> listOf(value) }
        // Media3 resolves relative child playlists and segments against getUri();
        // preserve Gecko's final URI after redirects as the HLS base URI.
        val finalUri = runCatching { Uri.parse(response.uri) }.getOrNull() ?: requestSpec.uri
        currentUri = finalUri
        val contentLocation = response.headers.entries.firstOrNull { it.key.equals("content-location", true) }?.value
        val locationUri = contentLocation?.let { location -> runCatching {
            Uri.parse(java.net.URI(finalUri.toString()).resolve(location).toString())
        }.getOrNull() }?.takeIf { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() }
        if (candidate.diagnosticAttemptSeq > 0) Log.i("JA_EXO_HANDOFF", "DTV_EXECUTOR_RESPONSE handoff_id=${candidate.captureSessionId} " +
            "attempt_seq=${candidate.diagnosticAttemptSeq} status=${response.statusCode} " +
            "requested=${JaStreamHandoffLog.pathTag(candidate, requestSpec.uri)} " +
            "final=${JaStreamHandoffLog.pathTag(candidate, finalUri)} redirected=${response.redirected} " +
            "contentLocation=${locationUri?.let { JaStreamHandoffLog.pathTag(candidate, it) } ?: "none"}")
        Log.i("JA_EXO_HANDOFF", "GECKO_FETCH_CONTEXT sessionPrivate=${candidate.sessionPrivateMode} " +
            "fetchFlags=${if (candidate.sessionPrivateMode) "PRIVATE" else "NONE"} " +
            "kind=${JaStreamHandoffLog.requestKind(requestSpec.uri)} route=${JaStreamHandoffLog.routeId(requestSpec.uri)}")
        val responseBody = response.body
        if (response.statusCode !in 200..299) {
            if (response.statusCode == 404 && hlsDataType == C.DATA_TYPE_MEDIA) {
                probePlaylistWindowOn404(requestSpec, requestHeaders, response.redirected)
            }
            val body = responseBody?.use(::readErrorBody) ?: byteArrayOf()
            val contentType = response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
                ?.substringBefore(';')?.take(100) ?: "missing"
            if (normalizeMediaSegment && response.statusCode == 404 && queryFallbackTried && exhaustedMediaRouteKey != null) {
                val firstFailure = rememberBoundedRoute(exhaustedHlsMediaRoutes, exhaustedMediaRouteKey,
                    MAX_EXHAUSTED_HLS_MEDIA_ROUTES)
                Log.w("JA_EXO_HANDOFF", "EXO_HLS_MEDIA_404_ROUTE_EXHAUSTED " +
                    "decision=stop-repeating-route firstFailure=$firstFailure " +
                    "pageLoadId=${candidate.captureSessionId} host=${requestSpec.uri.host ?: "unknown"} " +
                    "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} queryFallbackTried=true " +
                    "querylessStatus=404 action=fail-fast-on-next-request")
            }
            val isFailedChildPlaylist = response.statusCode == 404 && candidate.kind.equals("hls", true) &&
                hlsDataType == C.DATA_TYPE_MANIFEST &&
                (requestSpec.uri.originKey() != candidate.uri.originKey() ||
                    requestSpec.uri.encodedPath != candidate.uri.encodedPath)
            if (isFailedChildPlaylist) {
                val unavailableKey = "${requestSpec.uri.originKey()}|${JaStreamHandoffLog.routeId(requestSpec.uri)}"
                val firstFailure = synchronized(unavailableChildPlaylistRoutes) {
                    if (unavailableChildPlaylistRoutes.size >= MAX_UNAVAILABLE_CHILD_PLAYLIST_ROUTES &&
                        !unavailableChildPlaylistRoutes.contains(unavailableKey)) {
                        unavailableChildPlaylistRoutes.firstOrNull()?.let(unavailableChildPlaylistRoutes::remove)
                    }
                    unavailableChildPlaylistRoutes.add(unavailableKey)
                }
                Log.w("JA_EXO_HANDOFF", "EXO_CHILD_PLAYLIST_404_UNAVAILABLE " +
                    "decision=exclude-route-for-current-handoff firstFailure=$firstFailure " +
                    "candidateRoute=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                    "childRoute=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                    "host=${requestSpec.uri.host ?: "unknown"} " +
                    "queryFallbackTried=$queryFallbackTried observedRouteRewriteTried=$observedRouteRewriteTried " +
                    "action=track-fallback-or-terminal")
            }
            Log.e("JA_EXO_HANDOFF", "GECKO_EXECUTOR_HTTP_ERROR traceId=$activeTraceId pageLoadId=${candidate.captureSessionId} " +
                "status=${response.statusCode} " +
                "kind=${JaStreamHandoffLog.requestKind(requestSpec.uri)} candidateKind=${candidate.kind} " +
                "candidateHost=${candidate.uri.host ?: "unknown"} " +
                "candidateRoute=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                "pathTag=${JaStreamHandoffLog.pathTag(candidate, requestSpec.uri)} " +
                "host=${requestSpec.uri.host ?: "unknown"} " +
                "sameOriginAsManifest=${requestSpec.uri.originKey() == candidate.uri.originKey()} " +
                "requestShape=${JaStreamHandoffLog.safeUriShape(requestSpec.uri)} " +
                JaStreamHandoffLog.queryProfile(candidate, requestSpec.uri) + " " +
                "finalHost=${finalUri.host ?: "unknown"} finalRoute=${JaStreamHandoffLog.routeId(finalUri)} " +
                "finalShape=${JaStreamHandoffLog.safeUriShape(finalUri)} redirected=${response.redirected} " +
                "queryFallbackTried=$queryFallbackTried " +
                "observedRouteRewriteTried=$observedRouteRewriteTried " +
                "contentType=$contentType " +
                "contentEncoding=${contentEncoding(response.headers) ?: "identity-or-missing"} " +
                "bodyBytes=${body.size} bodySignature=${classifyBody(body, body.size)} " +
                "bodyExcerpt=${safeErrorExcerpt(body)}")
            val message = response.headers.entries.firstOrNull { it.key.equals("status", true) }?.value
            throw HttpDataSource.InvalidResponseCodeException(
                response.statusCode,
                message,
                null,
                responseHeaders,
                requestSpec,
                body
            )
        }
        val bodyReadTimeoutMs = if (normalizeMediaSegment) candidate.mediaReadStallTimeoutMs() else DEFAULT_BODY_READ_TIMEOUT_MS
        currentReadTimeoutMs = bodyReadTimeoutMs
        response.setReadTimeoutMillis(bodyReadTimeoutMs)
        if (normalizeMediaSegment) Log.i("JA_EXO_HANDOFF", "EXO_READ_STALL_GUARD enabled=true " +
            "timeoutMs=$bodyReadTimeoutMs source=${if (candidate.hasObservedHlsTargetDuration()) "hls-target-duration" else "bounded-default"} " +
            "route=${JaStreamHandoffLog.routeId(requestSpec.uri)}")
        val body = responseBody ?: throw IOException("Gecko response body was empty")
        val contentType = response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
            ?.substringBefore(';')?.take(100) ?: "missing"
        val traceVidSrc = vidSrcHls && BuildConfig.BUILD_TYPE == "diagnostic"
        val traceMediaNormalization = normalizeMediaSegment && BuildConfig.BUILD_TYPE == "diagnostic"
        val traceSegment = traceVidSrc && normalizeMediaSegment && requestSpec.position == 0L &&
            requestSpec.length == C.LENGTH_UNSET.toLong() &&
            segmentTraceBudget.getAndDecrement() > 0
        val responseEncodingForProbe = contentEncoding(response.headers)
        // Gecko may expose a decoded body while preserving the server's
        // Content-Encoding metadata. Probe the bytes for every encoding; the
        // wrapper is removed only after JPEG EOI plus five spaced TS sync bytes
        // are verified. Opaque/compressed bodies never match the JPEG gate.
        val verifyJpegTs = normalizeMediaSegment && requestSpec.position == 0L &&
            response.statusCode == 200 && finalUri.originKey() == requestSpec.uri.originKey() &&
            response.headers.keys.none { it.equals("content-range", true) }
        val replayCapacity = when {
            traceSegment || verifyJpegTs -> VIDSRC_SEGMENT_LIMIT
            traceVidSrc -> VIDSRC_PLAYLIST_LIMIT
            else -> MANIFEST_PEEK_LIMIT
        }
        val replayBody = PushbackInputStream(body, replayCapacity)
        val prefix = ByteArray(600)
        var prefixLength = 0
        while (prefixLength < prefix.size) {
            val count = replayBody.read(prefix, prefixLength, prefix.size - prefixLength)
            if (count <= 0) break
            prefixLength += count
        }
        if (prefixLength > 0) replayBody.unread(prefix, 0, prefixLength)
        val signature = classifyBody(prefix, prefixLength)
        val manifestPreview = if (signature == "hls-manifest") peekPrefix(replayBody, MANIFEST_PEEK_LIMIT)
            else prefix.copyOf(prefixLength)
        if (signature == "hls-manifest") {
            val manifestText = manifestPreview.toString(Charsets.UTF_8)
            if (daddyLiveHls) candidate.inspector?.executorManifest(manifestText, manifestPreview.size >= MANIFEST_PEEK_LIMIT)
            if (candidate.traceHlsSnapshots && manifestPreview.size < MANIFEST_PEEK_LIMIT) {
                playlistWindow(requestSpec, requestHeaders, finalUri, manifestText, response.headers)?.let { window ->
                    candidate.rememberPlaylistWindow(window)
                    logPlaylistWindow("loaded", window)
                }
            }
            val targetSeconds = Regex("(?im)^\\s*#EXT-X-TARGETDURATION\\s*:\\s*(\\d+)")
                .find(manifestText)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (targetSeconds != null) {
                candidate.observeHlsTargetDurationMs(targetSeconds * 1_000L)
                Log.i("JA_EXO_HANDOFF", "EXO_HLS_TARGET_DURATION observedMs=${targetSeconds * 1_000L} " +
                    "nextReadTimeoutMs=${candidate.mediaReadStallTimeoutMs()} route=${JaStreamHandoffLog.routeId(requestSpec.uri)}")
            }
        }
        if (traceVidSrc && signature == "hls-manifest") try {
            val playlist = peekPrefix(replayBody, VIDSRC_PLAYLIST_LIMIT, VIDSRC_PEEK_MS)
            val tags = playlist.bytes.toString(Charsets.UTF_8).lineSequence().map(String::trim).toList()
            val keyTags = tags.filter { it.startsWith("#EXT-X-KEY:", true) }
            val methods = keyTags.mapNotNull {
                Regex("(?i)(?:[:,])\\s*METHOD=([A-Z0-9-]{1,32})(?=,|$)").find(it)?.groupValues?.get(1)
            }.distinct()
            Log.i("JA_EXO_HANDOFF", "VIDSRC_KEY_TAGS host=${requestSpec.uri.host} route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                "count=${keyTags.size} methods=${methods.joinToString(",").ifBlank { "none" }} " +
                "explicitIv=${keyTags.any { Regex("(?i),\\s*IV=").containsMatchIn(it) }} " +
                "maps=${tags.count { it.startsWith("#EXT-X-MAP:", true) }} " +
                "byteRanges=${tags.count { it.startsWith("#EXT-X-BYTERANGE:", true) }} " +
                "discontinuities=${tags.count { it.equals("#EXT-X-DISCONTINUITY", true) }} " +
                "bytes=${playlist.bytes.size} complete=${playlist.complete}")
        } catch (_: IOException) {
            Log.w("JA_EXO_HANDOFF", "VIDSRC_KEY_TAGS preview-read-failed")
        }
        var wrapperBytes = 0L
        var jpegBoundaryOffset: Int? = null
        var jpegScanBytes = 0
        var jpegScanStop = "not-run"
        val jpegPrefix = prefixLength >= 3 && prefix[0] == 0xff.toByte() &&
            prefix[1] == 0xd8.toByte() && prefix[2] == 0xff.toByte()
        if (jpegPrefix && (traceSegment || verifyJpegTs)) try {
            val budget = if (verifyJpegTs && jpegPrefix) VIDSRC_UNWRAP_PEEK_MS else VIDSRC_PEEK_MS
            var nextBoundary = 3
            var verifiedBoundary: Int? = null
            val preview = peekPrefix(replayBody, VIDSRC_SEGMENT_LIMIT, budget,
                beforeRead = { response.setReadTimeoutMillis(it) }) { bytes, size ->
                if (verifyJpegTs && jpegPrefix && verifiedBoundary == null) {
                    while (nextBoundary + 4 * 188 < size) {
                        val offset = nextBoundary++
                        if (bytes[offset - 2] == 0xff.toByte() && bytes[offset - 1] == 0xd9.toByte() &&
                            (0..4).all { bytes[offset + it * 188] == 0x47.toByte() }) {
                            verifiedBoundary = offset
                            break
                        }
                    }
                }
                verifiedBoundary != null
            }
            val sample = preview.bytes
            val boundary = verifiedBoundary ?: if (jpegPrefix && !verifyJpegTs) (3 until (sample.size - 4 * 188)).firstOrNull { offset ->
                sample[offset - 2] == 0xff.toByte() && sample[offset - 1] == 0xd9.toByte() &&
                    (0..4).all { sample[offset + it * 188] == 0x47.toByte() }
            } else null
            jpegBoundaryOffset = boundary
            jpegScanBytes = sample.size
            jpegScanStop = preview.stop
            if (verifyJpegTs && boundary != null) wrapperBytes = boundary.toLong()
            val jpegEnd = jpegPrefix && (3 until sample.size - 1).any {
                sample[it] == 0xff.toByte() && sample[it + 1] == 0xd9.toByte()
            }
            if (wrapperBytes == 0L) {
                val gateReason = when {
                    !verifyJpegTs -> "response_ineligible"
                    !jpegPrefix -> "jpeg_header_missing"
                    boundary != null -> "wrapper-not-enabled"
                    !jpegEnd && preview.stop == "byte-limit" -> "scan_cap_reached_before_verify"
                    !jpegEnd && preview.stop == "time-limit" -> "scan_time_limit_before_verify"
                    !jpegEnd -> "jpeg_end_not_found"
                    preview.stop == "byte-limit" -> "scan_cap_reached_before_verify"
                    preview.stop == "time-limit" -> "scan_time_limit_before_verify"
                    else -> "ts_sync_insufficient"
                }
                if (traceVidSrc || (verifyJpegTs && jpegPrefix)) Log.i("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_SKIPPED host=${requestSpec.uri.host} " +
                    "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} eligible=$verifyJpegTs " +
                    "bytes=${sample.size} elapsedMs=${preview.elapsedMs} stop=${preview.stop} " +
                    "jpeg=$jpegPrefix jpegEnd=$jpegEnd verifiedBoundary=${boundary ?: "none"} reason=$gateReason")
                if (traceVidSrc) Log.i("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_GATE decision=reject reason=$gateReason " +
                    "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} scanBytes=${sample.size} " +
                    "elapsedMs=${preview.elapsedMs} scanStop=${preview.stop}")
                if (traceMediaNormalization && jpegPrefix) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_GATE decision=reject " +
                    "wrapper=jpeg-ts reason=$gateReason route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                    "scanBytes=${sample.size} elapsedMs=${preview.elapsedMs} scanStop=${preview.stop} " +
                    "contentEncoding=${responseEncodingForProbe ?: "identity-or-missing"}")
            } else if (traceVidSrc) {
                Log.i("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_GATE decision=verified " +
                    "reason=jpeg-end-and-five-ts-sync-bytes route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                    "wrapperBytes=$wrapperBytes scanBytes=${sample.size} elapsedMs=${preview.elapsedMs} " +
                    "scanStop=${preview.stop} contentEncoding=${responseEncodingForProbe ?: "identity-or-missing"}")
            }
            if (traceMediaNormalization && wrapperBytes > 0L) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_GATE decision=verified " +
                "wrapper=jpeg-ts reason=jpeg-end-and-five-ts-sync-bytes " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} wrapperBytes=$wrapperBytes " +
                "scanBytes=${sample.size} elapsedMs=${preview.elapsedMs} scanStop=${preview.stop} " +
                "contentEncoding=${responseEncodingForProbe ?: "identity-or-missing"}")
            if (traceSegment) {
                val digest = MessageDigest.getInstance("SHA-256").digest(sample)
                    .joinToString("") { "%02x".format(it) }
                Log.i("JA_EXO_HANDOFF", "VIDSRC_EXO_SEGMENT host=${requestSpec.uri.host} route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
                    "status=${response.statusCode} bytes=${sample.size} complete=${preview.complete} " +
                    "sha256=$digest jpeg=$jpegPrefix verifiedBoundary=${boundary ?: "none"} unwrapped=${wrapperBytes > 0}")
            }
        } catch (_: IOException) {
            if (traceVidSrc) Log.w("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_SKIPPED host=${requestSpec.uri.host} " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} stop=read-error")
        } finally {
            response.setReadTimeoutMillis(bodyReadTimeoutMs)
        } else if (normalizeMediaSegment && (traceVidSrc || traceMediaNormalization)) {
            val gateReason = when {
                !jpegPrefix -> "jpeg_header_missing"
                else -> "response_ineligible"
            }
            if (traceVidSrc) {
                Log.i("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_SKIPPED host=${requestSpec.uri.host} route=$route " +
                    "eligible=$verifyJpegTs status=${response.statusCode} position=${requestSpec.position} " +
                    "bytes=$prefixLength jpeg=$jpegPrefix stop=${if (verifyJpegTs) "unmodified-$signature" else "response-ineligible"} " +
                    "reason=$gateReason")
                Log.i("JA_EXO_HANDOFF", "VIDSRC_UNWRAP_GATE decision=reject reason=$gateReason " +
                    "route=$route scanBytes=$prefixLength elapsedMs=0 scanStop=not-started")
            }
            if (traceMediaNormalization) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_GATE decision=not-applied " +
                "wrapper=jpeg-ts reason=$gateReason route=$route bytes=$prefixLength " +
                "bodySignature=$signature contentEncoding=${responseEncodingForProbe ?: "identity-or-missing"}")
        }
        if (normalizeMediaSegment && contentType.startsWith("image/", ignoreCase = true)) {
            if (traceVidSrc) Log.i("JA_EXO_HANDOFF", "VIDSRC_SEGMENT_CONTAINER_CHECK host=${requestSpec.uri.host} " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} status=${response.statusCode} " +
                "contentType=$contentType bodySignature=$signature jpegMagic=$jpegPrefix " +
                "eligible=$verifyJpegTs scanBytes=$jpegScanBytes scanStop=$jpegScanStop " +
                "verifiedTsBoundary=${jpegBoundaryOffset ?: "none"} unwrapped=${wrapperBytes > 0}")
            if (traceMediaNormalization) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_RESPONSE_CHECK host=${requestSpec.uri.host} " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} status=${response.statusCode} " +
                "contentType=$contentType contentEncoding=${responseEncodingForProbe ?: "identity-or-missing"} " +
                "bodySignature=$signature jpegMagic=$jpegPrefix eligible=$verifyJpegTs " +
                "scanBytes=$jpegScanBytes scanStop=$jpegScanStop " +
                "verifiedTsBoundary=${jpegBoundaryOffset ?: "none"} unwrapped=${wrapperBytes > 0}")
        }
        // Some HLS responses place a PNG before the transport stream.
        // Only remove it when the PNG end and five TS packet boundaries agree.
        if (verifyJpegTs && wrapperBytes == 0L && prefixLength >= 8 &&
            prefix.copyOf(8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))) {
            val pngEnd = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
            val probe = peekPrefix(replayBody, 4096)
            val boundary = (8 + pngEnd.size until probe.size - 4 * 188).firstOrNull { offset ->
                pngEnd.indices.all { probe[offset - pngEnd.size + it] == pngEnd[it] } &&
                    (0..4).all { probe[offset + it * 188] == 0x47.toByte() }
            }
            if (boundary != null) wrapperBytes = boundary.toLong()
            Log.i("JA_EXO_HANDOFF", "HLS_PNG_WRAPPER route=$route verified=${boundary != null} wrapperBytes=$wrapperBytes")
        }
        val contentLengthHeader = response.headers.entries.firstOrNull { it.key.equals("content-length", true) }?.value
        val contentRangeHeader = response.headers.entries.firstOrNull { it.key.equals("content-range", true) }?.value
            ?.replace(Regex("[\\r\\n]"), " ")?.take(120)
        val acceptRangesHeader = response.headers.entries.firstOrNull { it.key.equals("accept-ranges", true) }?.value
            ?.replace(Regex("[\\r\\n]"), " ")?.take(40)
        val responseEncoding = contentEncoding(response.headers)
        val rangeRequested = requestSpec.position > 0 || requestSpec.length != C.LENGTH_UNSET.toLong()
        val encodedRangeResponse = responseEncoding?.let { !it.equals("identity", true) } == true &&
            (response.statusCode == 206 || rangeRequested)
        val bodyKind = when (signature) {
            "hls-manifest" -> "hls"
            "dash-manifest" -> "dash"
            else -> null
        }
        val mimeAgreement = when {
            bodyKind == null -> "not-manifest"
            bodyKind == candidate.kind -> "confirms-kind"
            else -> "body-suggests-$bodyKind"
        }
        Log.i("JA_EXO_HANDOFF", "GECKO_EXECUTOR_RESPONSE traceId=$activeTraceId pageLoadId=${candidate.captureSessionId} " +
            "status=${response.statusCode} " +
            "kind=${JaStreamHandoffLog.requestKind(requestSpec.uri)} host=${requestSpec.uri.host ?: "unknown"} " +
            "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} requestShape=${JaStreamHandoffLog.safeUriShape(requestSpec.uri)} " +
            "pathTag=${JaStreamHandoffLog.pathTag(candidate, requestSpec.uri)} " +
            "finalHost=${finalUri.host ?: "unknown"} finalRoute=${JaStreamHandoffLog.routeId(finalUri)} " +
            "finalShape=${JaStreamHandoffLog.safeUriShape(finalUri)} " +
            "contentType=$contentType contentEncoding=${responseEncoding ?: "identity-or-missing"} " +
            "contentLength=${contentLengthHeader ?: "unknown"} contentRange=${contentRangeHeader ?: "unknown"} " +
            "acceptRanges=${acceptRangesHeader ?: "unknown"} " +
            "prefixBytes=$prefixLength bodySignature=$signature mimeAgreement=$mimeAgreement " +
            "rangeRequested=$rangeRequested encodedRangeResponse=$encodedRangeResponse redirected=${response.redirected} " +
            "queryFallbackTried=$queryFallbackTried")
        val requestKind = JaStreamHandoffLog.requestKind(requestSpec.uri)
        val responseTypeLower = contentType.lowercase(Locale.ROOT)
        val isTextErrorPayload = wrapperBytes == 0L && (signature == "html" || signature == "json" ||
            responseTypeLower.startsWith("text/html") || responseTypeLower == "application/json" ||
            responseTypeLower.endsWith("+json"))
        if (wrapperBytes > 0L && responseTypeLower.startsWith("text/html")) {
            if (traceVidSrc) Log.i("JA_EXO_HANDOFF", "VIDSRC_HTML_HEADER_WRAPPER_OVERRIDE decision=allow " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} verification=jpeg-end-and-five-ts-sync-bytes " +
                "wrapperBytes=$wrapperBytes contentEncoding=${responseEncoding ?: "identity-or-missing"}")
            if (traceMediaNormalization) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_HTML_HEADER_OVERRIDE decision=allow " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} verification=jpeg-end-and-five-ts-sync-bytes " +
                "wrapperBytes=$wrapperBytes contentEncoding=${responseEncoding ?: "identity-or-missing"}")
        }
        val isWebpPlaceholder = candidate.kind == "hls" && wrapperBytes == 0L &&
            responseTypeLower.substringBefore(';').trim() == "image/webp" &&
            contentLengthHeader?.toIntOrNull() == prefixLength && prefixLength in 12..128
        if (isTextErrorPayload || isWebpPlaceholder) {
            val reason = if (isWebpPlaceholder) "hls-webp-placeholder" else "non-media-html-or-json-body"
            replayBody.close()
            val rejection = recordNonMediaRouteFailure(requestSpec.uri)
            Log.e("JA_EXO_HANDOFF", "EXO_BODY_VALIDATION decision=reject reason=$reason " +
                "traceId=$activeTraceId status=${response.statusCode} candidateKind=${candidate.kind} " +
                "requestKind=$requestKind host=${requestSpec.uri.host ?: "unknown"} " +
                "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} responseBytes=${contentLengthHeader ?: "unknown"} " +
                "contentType=$contentType contentEncoding=${responseEncoding ?: "identity-or-missing"} " +
                "rejectionCount=${rejection.second} retryThreshold=$JA_NON_MEDIA_REJECTION_LIMIT " +
                "bodySignature=$signature")
            throw NonMediaResponseException(
                routeKey = rejection.first,
                rejectionCount = rejection.second,
                responseStatus = response.statusCode,
                responseContentType = contentType.split(';').first().trim().take(80),
                responseContentEncoding = (responseEncoding ?: "identity-or-missing")
                    .replace(Regex("[\\r\\n\\t ]+"), "_").take(40)
            )
        }
        if (candidate.kind == "progressive" && requestSpec.position == 0L &&
            (requestSpec.uri.lastPathSegment?.let { it.endsWith(".mp4", true) || it.endsWith(".m4v", true) } == true ||
                responseTypeLower == "video/mp4" || candidate.mimeType?.contains("mp4", true) == true)) {
            val validMp4Header = prefixLength >= 8 &&
                listOf("ftyp", "moov", "mdat", "styp").any { box ->
                    signature.startsWith("fmp4-$box@") &&
                        signature.removePrefix("fmp4-$box@").toIntOrNull()?.let { it in 0..32 } == true
                }
            if (!validMp4Header) {
                replayBody.close()
                val reason = "missing-iso-bmff-ftyp-header"
                Log.e("JA_EXO_HANDOFF", "EXO_BODY_VALIDATION decision=reject reason=$reason " +
                    "traceId=$activeTraceId status=${response.statusCode} candidateKind=${candidate.kind} " +
                    "requestKind=$requestKind host=${requestSpec.uri.host ?: "unknown"} " +
                    "route=${JaStreamHandoffLog.routeId(requestSpec.uri)} responseBytes=${contentLengthHeader ?: "unknown"} " +
                    "contentType=$contentType bodySignature=$signature")
                throw IOException("Progressive MP4 response failed container validation: $reason")
            }
        }
        clearNonMediaRouteFailure(requestSpec.uri)
        if (signature == "hls-manifest") JaStreamHandoffLog.logManifestReferences(candidate, finalUri, manifestPreview)
        if (encodedRangeResponse) {
            Log.w("JA_EXO_HANDOFF", "GECKO_ENCODED_RANGE_WARNING status=${response.statusCode} " +
                "kind=${JaStreamHandoffLog.requestKind(requestSpec.uri)} host=${requestSpec.uri.host ?: "unknown"}; " +
                "range offsets may refer to encoded bytes")
        }
        if (restartNormalizedRead && wrapperBytes == 0L) {
            // A decoded GIF is also a normalized resource. It is handled below
            // before applying the physical-prefix restart rule.
            if (!(daddyLiveHls && prefixLength >= 6 && JaDaddyLiveGifDecoder.isGif(prefix, prefixLength))) {
            replayBody.close()
            throw IOException("Previously normalized segment no longer has a verified JPEG/TS boundary")
            }
        }
        if (daddyLiveHls && normalizeMediaSegment && requestSpec.position == 0L &&
            response.statusCode == 200 && response.headers.keys.none { it.equals("content-range", true) } &&
            prefixLength >= 6 && JaDaddyLiveGifDecoder.isGif(prefix, prefixLength)) {
            val decoded = try {
                val bytes = replayBody.use { stream ->
                    val out = ByteArrayOutputStream()
                    val chunk = ByteArray(32 * 1024)
                    while (true) {
                        val n = stream.read(chunk)
                        if (n < 0) break
                        if (n == 0) continue
                        if (out.size() > JaDaddyLiveGifDecoder.MAX_INPUT - n)
                            throw IOException("DaddyLive GIF fragment exceeds size limit")
                        out.write(chunk, 0, n)
                    }
                    out.toByteArray()
                }
                JaDaddyLiveGifDecoder.decode(bytes)
                    ?: throw IOException("DaddyLive GIF has no valid transport-stream payload")
            } catch (error: RuntimeException) {
                throw IOException("Invalid DaddyLive GIF fragment", error)
            }
            val offset = dataSpec.position
            if (offset > decoded.size) throw EOFException("Decoded fragment offset exceeds payload")
            input = ByteArrayInputStream(decoded, offset.toInt(), decoded.size - offset.toInt())
            remaining = (decoded.size - offset).coerceAtLeast(0L)
            responseHeaders = responseHeaders.filterKeys { key ->
                !key.equals("content-length", true) && !key.equals("content-type", true) &&
                    !key.equals("content-encoding", true) && !key.equals("content-range", true)
            } + mapOf("Content-Type" to listOf("video/mp2t"), "Content-Length" to listOf(decoded.size.toString()))
            normalizedMediaRoutes.add(resourceKey)
            Log.i("JA_EXO_HANDOFF", "DADDYLIVE_GIF_UNWRAPPED route=$route decodedBytes=${decoded.size} offset=$offset")
            opened = true
            transferStarted(dataSpec)
            return remaining
        }
        val logicalSkip = if (restartNormalizedRead) dataSpec.position else requestSpec.position
        val physicalSkip = wrapperBytes + logicalSkip
        if (physicalSkip > 0 && response.statusCode == 200) {
            try {
                skipFully(replayBody, physicalSkip)
            } catch (error: IOException) {
                replayBody.close()
                throw error
            }
        }
        if (wrapperBytes > 0L) {
            normalizedMediaRoutes.add(resourceKey)
            if (traceVidSrc) {
                Log.i("JA_EXO_HANDOFF", "VIDSRC_TS_UNWRAPPED route=$route wrapperBytes=$wrapperBytes resumeBytes=$logicalSkip")
                Log.i("JA_EXO_HANDOFF", "VIDSRC_STREAMING_UNWRAP decision=strip-prefix-and-stream-through " +
                    "route=$route wrapperBytes=$wrapperBytes verifiedBoundary=${jpegBoundaryOffset ?: "unknown"} " +
                    "scanStop=$jpegScanStop contentEncoding=${responseEncoding ?: "identity-or-missing"}")
            }
            if (traceMediaNormalization) Log.i("JA_EXO_HANDOFF", "MEDIA_WRAPPER_UNWRAP decision=strip-prefix-and-stream-through " +
                "wrapper=jpeg-ts route=$route wrapperBytes=$wrapperBytes " +
                "verifiedBoundary=${jpegBoundaryOffset ?: "unknown"} scanStop=$jpegScanStop " +
                "contentEncoding=${responseEncoding ?: "identity-or-missing"}")
        }

        input = replayBody
        val encoded = contentEncoding(response.headers)?.let { !it.equals("identity", true) } == true
        val contentLength = if (encoded) null else contentLengthHeader?.toLongOrNull()
        val availableLength = when {
            contentLength == null -> C.LENGTH_UNSET.toLong()
            response.statusCode == 200 -> (contentLength - physicalSkip).coerceAtLeast(0)
            else -> contentLength
        }
        remaining = when {
            requestSpec.length != C.LENGTH_UNSET.toLong() && availableLength != C.LENGTH_UNSET.toLong() ->
                minOf(requestSpec.length, availableLength)
            requestSpec.length != C.LENGTH_UNSET.toLong() -> requestSpec.length
            else -> availableLength
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun queryAdjustedUri(uri: Uri): Uri {
        if (!propagateSameOriginMasterQuery || !candidate.kind.equals("hls", ignoreCase = true) ||
            uri.originKey() != candidate.uri.originKey() ||
            queryPropagationRejectedRoutes.contains(JaStreamHandoffLog.routeId(uri))) return uri
        val builder = uri.buildUpon()
        var changed = false
        candidate.uri.queryParameterNames.take(24).forEach { name ->
            if (uri.getQueryParameter(name) != null) return@forEach
            candidate.uri.getQueryParameters(name).take(4).filter { it.length <= 8192 }.forEach { value ->
                builder.appendQueryParameter(name, value)
                changed = true
            }
        }
        return if (changed) builder.build() else uri
    }

    /**
     * Identity for a media segment proven dead with both propagated and original
     * query shapes. The original segment query is retained; only the master's
     * volatile `_` cache-buster is excluded so a refresh does not retry the same
     * dead segment merely because the playlist URL rotated that value.
     */
    private fun exhaustedHlsMediaRouteKey(mediaUri: Uri): String {
        val stableMasterQuery = candidate.uri.queryParameterNames
            .filterNot { it.equals("_", ignoreCase = true) }
            .sorted()
            .joinToString("&") { name ->
                candidate.uri.getQueryParameters(name).joinToString("&") { value -> "$name=$value" }
            }
        val material = buildString {
            append(mediaUri.scheme.orEmpty().lowercase(Locale.ROOT)).append("://")
            append(mediaUri.encodedAuthority.orEmpty().lowercase(Locale.ROOT))
            append(mediaUri.encodedPath.orEmpty())
            mediaUri.encodedQuery?.let { append('?').append(it) }
            append("\nmaster-context:").append(stableMasterQuery)
        }
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
    }

    private fun rememberBoundedRoute(routes: MutableSet<String>, route: String, limit: Int): Boolean =
        synchronized(routes) {
            if (route in routes) return@synchronized false
            if (routes.size >= limit) routes.firstOrNull()?.let(routes::remove)
            routes.add(route)
        }

    private fun nonMediaRouteKey(uri: Uri): String = buildString {
        append(uri.scheme?.lowercase(Locale.ROOT) ?: "unknown")
        append("://")
        append(uri.host?.lowercase(Locale.ROOT) ?: "unknown")
        if (uri.port != -1) append(':').append(uri.port)
        append('/').append(JaStreamHandoffLog.routeId(uri))
    }

    private fun recordNonMediaRouteFailure(uri: Uri): Pair<String, Int> {
        val key = nonMediaRouteKey(uri)
        val now = SystemClock.elapsedRealtime()
        val state = nonMediaRouteFailures.compute(key) { _, previous ->
            if (previous == null || now - previous.second > NON_MEDIA_FAILURE_WINDOW_MS) {
                1 to now
            } else {
                (previous.first + 1) to now
            }
        } ?: (1 to now)
        if (nonMediaRouteFailures.size > MAX_TRACKED_NON_MEDIA_ROUTES) {
            nonMediaRouteFailures.entries.forEach { entry ->
                if (now - entry.value.second > NON_MEDIA_FAILURE_WINDOW_MS) {
                    nonMediaRouteFailures.remove(entry.key)
                }
            }
            while (nonMediaRouteFailures.size > MAX_TRACKED_NON_MEDIA_ROUTES) {
                val oldestKey = nonMediaRouteFailures.entries.minByOrNull { it.value.second }?.key ?: break
                nonMediaRouteFailures.remove(oldestKey)
            }
        }
        return key to state.first
    }

    private fun clearNonMediaRouteFailure(uri: Uri) {
        nonMediaRouteFailures.remove(nonMediaRouteKey(uri))
    }

    private fun buildWebRequest(requestSpec: DataSpec, requestHeaders: Map<String, String>): WebRequest {
        val request = WebRequest.Builder(requestSpec.uri.toString())
        val replaysPost = candidate.requestMethod == "POST" && requestSpec.uri == candidate.uri
        if (replaysPost) {
            request.method("POST")
            candidate.requestBody?.takeIf { it.isNotEmpty() }?.let { bytes ->
                request.body(ByteBuffer.allocateDirect(bytes.size).apply {
                    put(bytes)
                    flip()
                })
            }
        }
        var referer: String? = null
        requestHeaders.forEach { (name, value) ->
            if (name.equals("Referer", true)) referer = value
            else request.header(name, value)
        }
        // Keep Gecko's own Exo requests from being mistaken for page requests
        // by the diagnostic WebExtension's request observer.
        request.header("X-JA-Handoff", "1")
        referer?.let(request::referrer)
        if (requestSpec.position > 0 || requestSpec.length != C.LENGTH_UNSET.toLong()) {
            val end = if (requestSpec.length == C.LENGTH_UNSET.toLong()) ""
                else (requestSpec.position + requestSpec.length - 1).toString()
            request.header("Range", "bytes=${requestSpec.position}-$end")
        }
        JaStreamHandoffLog.geckoRequest(candidate, requestSpec, requestHeaders, activeTraceId)
        if (replaysPost) Log.i("JA_EXO_HANDOFF", "GECKO_POST_REPLAY route=${JaStreamHandoffLog.routeId(requestSpec.uri)} " +
            "bodyBytes=${candidate.requestBody?.size ?: 0} contentType=${requestHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value?.substringBefore(';') ?: "missing"}; values omitted")
        return request.build()
    }

    private fun fetchResponse(requestSpec: DataSpec, requestHeaders: Map<String, String>, timeoutMs: Long = 20_000L) = try {
        if (Looper.myLooper() != null) {
            throw IOException("Gecko fetch must run on a non-Looper Media3 loader thread")
        }
        val fetchFlags = if (candidate.sessionPrivateMode) {
            GeckoWebExecutor.FETCH_FLAGS_PRIVATE
        } else {
            GeckoWebExecutor.FETCH_FLAGS_NONE
        }
        val response = executor.fetch(buildWebRequest(requestSpec, requestHeaders), fetchFlags).poll(timeoutMs)
            ?: throw IOException("Gecko fetch returned no response")
        if (candidate.tracePhoenixPlaylistWindow) {
            fun has(name: String) = requestHeaders.keys.any { it.equals(name, true) }
            val role = when {
                requestSpec.uri == candidate.uri || requestSpec.uri.path.orEmpty().endsWith(".m3u8", true) -> "playlist"
                hlsDataType == C.DATA_TYPE_MEDIA -> "segment"
                else -> "other"
            }
            Log.i("JA_EXO_HANDOFF", "PHOENIX_EXECUTOR_PRESENCE pageLoadId=${candidate.captureSessionId} " +
                "attempt_seq=${candidate.diagnosticAttemptSeq} role=$role " +
                "route=${JaStreamHandoffLog.pathTag(candidate, requestSpec.uri)} status=${response.statusCode} " +
                "has_cookie=${has("Cookie")} has_origin=${has("Origin")} " +
                "has_referer=${has("Referer")} has_ua=${has("User-Agent")} context=configured-not-wire")
        }
        response
    } catch (error: Throwable) {
        throw IOException("Gecko network request failed", error)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val stream = input ?: throw IOException("Gecko response is not open")
        val requested = if (remaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), remaining).toInt()
        val count = try {
            stream.read(buffer, offset, requested)
        } catch (error: IOException) {
            if (error is SocketTimeoutException) Log.w("JA_EXO_HANDOFF", "EXO_READ_STALL_TIMEOUT " +
                "timeoutMs=$currentReadTimeoutMs route=${JaStreamHandoffLog.routeId(currentUri ?: candidate.uri)} " +
                "bytesRemaining=${if (remaining == C.LENGTH_UNSET.toLong()) "unknown" else remaining}")
            throw error
        }
        if (count == -1) return C.RESULT_END_OF_INPUT
        if (count > 0) {
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= count
            bytesTransferred(count)
        }
        return count
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun close() {
        try {
            input?.close()
        } finally {
            input = null
            currentUri = null
            responseHeaders = emptyMap()
            remaining = C.LENGTH_UNSET.toLong()
            currentReadTimeoutMs = DEFAULT_BODY_READ_TIMEOUT_MS
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun requestHeadersFor(dataSpec: DataSpec): Map<String, String> {
        val host = dataSpec.uri.host?.lowercase(Locale.ROOT)
        val origin = buildString {
            append(dataSpec.uri.scheme?.lowercase(Locale.ROOT)).append("://").append(host.orEmpty())
            val scheme = dataSpec.uri.scheme?.lowercase(Locale.ROOT)
            if (dataSpec.uri.port != -1 && !((scheme == "https" && dataSpec.uri.port == 443) ||
                    (scheme == "http" && dataSpec.uri.port == 80))) append(':').append(dataSpec.uri.port)
        }
        val captured = candidate.headersByOrigin[origin]
            ?: candidate.headersByOrigin[host]
            ?: if (origin == candidate.uri.originKey()) candidate.requestHeaders else emptyMap()
        val result = linkedMapOf<String, String>()
        captured.forEach { (name, value) -> result[name] = value }
        dataSpec.httpRequestHeaders.forEach { (name, value) -> result[name] = value }
        // Prefer the profile actually captured for this resource origin. The
        // manifest UA is only a fallback for hosts Gecko never observed.
        if (result.keys.none { it.equals("User-Agent", true) }) candidate.userAgent?.let { ua ->
            result["User-Agent"] = ua
        }
        return result
    }

    private fun Uri.originKey(): String = buildString {
        append(scheme?.lowercase(Locale.ROOT)).append("://").append(host?.lowercase(Locale.ROOT).orEmpty())
        val normalizedScheme = scheme?.lowercase(Locale.ROOT)
        if (port != -1 && !((normalizedScheme == "https" && port == 443) ||
                (normalizedScheme == "http" && port == 80))) append(':').append(port)
    }

    private fun playlistWindow(
        request: DataSpec, headers: Map<String, String>, base: Uri, text: String,
        responseHeaders: Map<String, String>
    ): JaPlaylistWindow? {
        val entries = JaHlsSnapshotRules.parse(base.toString(), text)
        if (entries.isEmpty()) return null
        fun header(name: String) = responseHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value
        fun tag(name: String) = header(name)?.let { JaStreamHandoffLog.diagnosticDigest(candidate, it) } ?: "absent"
        val cache = JaPlaylistCache(tag("etag"), tag("cache-control"), header("age")?.toLongOrNull()?.takeIf { it >= 0 })
        return JaPlaylistWindow(request, headers.toMap(), base, entries,
            SystemClock.elapsedRealtimeNanos().toString(16), cache, SystemClock.elapsedRealtime())
    }

    private fun logPlaylistWindow(stage: String, window: JaPlaylistWindow) {
        Log.i("JA_EXO_HANDOFF", "HLS_SNAPSHOT handoff_id=${candidate.captureSessionId} " +
            "attempt_seq=${candidate.diagnosticAttemptSeq} snapshot_id=${window.snapshotId} stage=$stage " +
            "sequence=${window.entries.first().sequence} count=${window.entries.size}")
    }

    private fun probePlaylistWindowOn404(failed: DataSpec, headers: Map<String, String>, redirected: Boolean) {
        if (!candidate.traceHlsSnapshots || candidate.diagnosticClosed) return
        candidate.inspector?.compareRoute(candidate.captureSessionId, JaStreamHandoffLog.pathTag(candidate, failed.uri))
        val windows = candidate.recentPlaylistWindows()
        val before = windows.firstOrNull { window ->
            window.entries.any { it.matches(failed.uri.toString(), failed.position, failed.length) }
        } ?: windows.firstOrNull() ?: return
        val exact = before.entries.firstOrNull { it.matches(failed.uri.toString(), failed.position, failed.length) }
        if (exact != null && failed.uri.originKey() == before.base.originKey() &&
            candidate.usesScopedIptvPolicy && candidate.scopedProbe != null &&
            !candidate.scopedProbeStarted.get()) {
            candidate.scopedProbe?.invoke(failed)
            if (candidate.scopedProbeStarted.get()) {
                fun configured(name: String) = headers.keys.any { it.equals(name, true) }
                Log.i("JA_EXO_HANDOFF", "SCOPED_LIVE_BASELINE handoff_id=${candidate.captureSessionId} " +
                    "snapshot_id=${before.snapshotId} status=404 redirected=$redirected " +
                    "has_cookie=unknown has_origin=unknown has_referer=unknown " +
                    "configured_cookie=${configured("Cookie")} configured_origin=${configured("Origin")} " +
                    "configured_referer=${configured("Referer")}")
            }
        }
        val uriMatch = before.entries.any { it.uri.toString() == failed.uri.toString() }
        candidate.inspector?.snapshotMatch(uriMatch, exact != null, exact?.sequence)
        val tag = JaStreamHandoffLog.diagnosticDigest(candidate, failed.uri.toString())
        val failedAt = SystemClock.elapsedRealtime()
        Log.i("JA_EXO_HANDOFF", "HLS_SNAPSHOT_404 handoff_id=${candidate.captureSessionId} " +
            "attempt_seq=${candidate.diagnosticAttemptSeq} snapshot_id=${before.snapshotId} uri_digest=$tag " +
            "uri_match=$uriMatch range_match=${exact != null} sequence=${exact?.sequence ?: "unknown"} " +
            "snapshot_age_ms=${failedAt - before.capturedAtMs}")
        if (before.request.httpMethod != DataSpec.HTTP_METHOD_GET ||
            !candidate.playlistWindowProbeStarted.compareAndSet(false, true)) return
        val handoffId = candidate.captureSessionId
        val attempt = candidate.diagnosticAttemptSeq
        Thread({
            runCatching {
                if (candidate.diagnosticClosed) return@runCatching
                val response = fetchResponse(before.request, before.headers, 3_000L)
                val fresh = response.body?.use { stream ->
                    if (candidate.diagnosticClosed || response.statusCode !in 200..299) return@use null
                    val preview = peekPrefix(PushbackInputStream(stream, MANIFEST_PEEK_LIMIT),
                        MANIFEST_PEEK_LIMIT, 2_000L)
                    if (!preview.complete) return@use null
                    val base = Uri.parse(response.uri)
                    if (base.originKey() != before.base.originKey() ||
                        base.encodedPath != before.base.encodedPath) return@use null
                    playlistWindow(before.request, before.headers, base, preview.bytes.toString(Charsets.UTF_8), response.headers)
                }
                if (candidate.diagnosticClosed) return@runCatching
                val sameSequence = exact?.let { entry -> fresh?.entries?.firstOrNull { it.sequence == entry.sequence } }
                val result = when {
                    fresh == null || exact == null -> "inconclusive"
                    exact.sameEntry(sameSequence) -> "still-listed"
                    exact.sequence < fresh.entries.first().sequence -> "rolled-off"
                    else -> "entry-changed-or-absent"
                }
                candidate.inspector?.snapshot(result)
                if (response.statusCode in 200..299 && exact != null) {
                    candidate.onVerifiedSnapshot?.invoke(result)
                }
                Log.i("JA_EXO_HANDOFF", "HLS_SNAPSHOT_REFRESH handoff_id=$handoffId attempt_seq=$attempt " +
                    "snapshot_id=${before.snapshotId} status=${response.statusCode} " +
                    "elapsed_after_404_ms=${SystemClock.elapsedRealtime() - failedAt} result=$result " +
                    "etag_same=${fresh?.let { it.cache.etag == before.cache.etag } ?: "unknown"} " +
                    "cache_control_same=${fresh?.let { it.cache.cacheControl == before.cache.cacheControl } ?: "unknown"} " +
                    "age_delta_s=${fresh?.cache?.age?.let { age -> before.cache.age?.let { age - it } } ?: "unknown"}")
            }.onFailure {
                Log.w("JA_EXO_HANDOFF", "HLS_SNAPSHOT_REFRESH handoff_id=$handoffId attempt_seq=$attempt " +
                    "snapshot_id=${before.snapshotId} result=probe-failed")
            }
        }, "ja-hls-snapshot-probe").apply { isDaemon = true }.start()
    }

    private fun readErrorBody(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream(1024)
        val buffer = ByteArray(1024)
        while (out.size() < 4096) {
            val count = stream.read(buffer, 0, minOf(buffer.size, 4096 - out.size()))
            if (count <= 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun peekPrefix(stream: PushbackInputStream, limit: Int): ByteArray =
        peekPrefix(stream, limit, Long.MAX_VALUE).bytes

    private data class BodyPreview(val bytes: ByteArray, val complete: Boolean, val elapsedMs: Long, val stop: String)

    private fun peekPrefix(
        stream: PushbackInputStream,
        limit: Int,
        budgetMs: Long,
        beforeRead: ((Long) -> Unit)? = null,
        stopAfterRead: ((ByteArray, Int) -> Boolean)? = null
    ): BodyPreview {
        val bytes = ByteArray(limit)
        var count = 0
        var complete = false
        var matched = false
        val startedAt = SystemClock.elapsedRealtime()
        try {
            while (count < bytes.size) {
                val timeLeft = budgetMs - (SystemClock.elapsedRealtime() - startedAt)
                if (timeLeft <= 0) break
                beforeRead?.invoke(timeLeft)
                val length = if (stopAfterRead == null) bytes.size - count else minOf(32 * 1024, bytes.size - count)
                val read = stream.read(bytes, count, length)
                if (read < 0) complete = true
                if (read <= 0) break
                count += read
                if (stopAfterRead?.invoke(bytes, count) == true) {
                    matched = true
                    break
                }
            }
        } finally {
            if (count > 0) stream.unread(bytes, 0, count)
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val stop = when {
            matched -> "verified-boundary"
            complete -> "eof"
            count == limit -> "byte-limit"
            elapsed >= budgetMs -> "time-limit"
            else -> "no-progress"
        }
        return BodyPreview(bytes.copyOf(count), complete, elapsed, stop)
    }

    internal companion object {
        const val JA_NON_MEDIA_REJECTION_LIMIT = 2
        const val NON_MEDIA_FAILURE_WINDOW_MS = 180_000L
        const val MAX_TRACKED_NON_MEDIA_ROUTES = 128
        const val MAX_UNAVAILABLE_CHILD_PLAYLIST_ROUTES = 128
        const val MAX_EXHAUSTED_HLS_MEDIA_ROUTES = 256
        const val MANIFEST_PEEK_LIMIT = 32 * 1024
        const val VIDSRC_PLAYLIST_LIMIT = 256 * 1024
        const val VIDSRC_SEGMENT_LIMIT = 1024 * 1024
        const val VIDSRC_PEEK_MS = 750L
        const val VIDSRC_UNWRAP_PEEK_MS = 3_000L
        const val DEFAULT_BODY_READ_TIMEOUT_MS = 30_000L
    }

    private fun safeErrorExcerpt(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "empty"
        return bytes.toString(Charsets.UTF_8)
            .replace(Regex("https?://[^\\s\\\"'<>]+", RegexOption.IGNORE_CASE), "<url>")
            .replace(Regex("(?i)\\b(token|auth|authorization|cookie|key|sig|signature|expires?|exp|md5)=([^&\\s\\\"']+)"), "\u00241=<redacted>")
            .replace(Regex("[\\r\\n\\t\\x00-\\x1f\\x7f]+"), " ")
            .filter { it == ' ' || it in ' '..'~' }
            .trim().take(200).ifBlank { "non-text" }
    }

    private fun classifyBody(bytes: ByteArray, length: Int): String {
        if (length <= 0) return "empty"
        val text = bytes.copyOf(length).toString(Charsets.US_ASCII).trimStart('\u0000', '\uFEFF', ' ', '\r', '\n', '\t')
            .lowercase(Locale.ROOT)
        return when {
            text.startsWith("#extm3u") -> "hls-manifest"
            text.startsWith("<?xml") || text.startsWith("<mpd") -> "dash-manifest"
            text.startsWith("<!doctype html") || text.startsWith("<html") -> "html"
            text.startsWith("{") -> "json"
            length >= 4 && bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte() -> "webm-ebml"
            length >= 3 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
                bytes[2] == '3'.code.toByte() -> "mp3-id3"
            length >= 4 && bytes[0] == 0xff.toByte() && ((bytes[1].toInt() and 0xff) and 0xe0) == 0xe0 -> "mp3-frame-sync"
            length >= 7 && bytes[0] == 0xff.toByte() && ((bytes[1].toInt() and 0xff) and 0xf6) == 0xf0 -> "aac-adts"
            else -> segmentSignature(bytes, length)
        }
    }

    private fun segmentSignature(bytes: ByteArray, length: Int): String {
        val syncOffset = (0 until minOf(188, length)).firstOrNull { offset ->
            offset + 376 < length && bytes[offset] == 0x47.toByte() &&
                bytes[offset + 188] == 0x47.toByte() && bytes[offset + 376] == 0x47.toByte()
        }
        if (syncOffset != null) return "mpeg-ts@$syncOffset"
        for (box in listOf("ftyp", "styp", "moof", "moov", "mdat")) {
            val type = box.toByteArray(Charsets.US_ASCII)
            for (offset in 4 until (length - type.size + 1).coerceAtLeast(4)) {
                if (bytes[offset] == type[0] && bytes[offset + 1] == type[1] &&
                    bytes[offset + 2] == type[2] && bytes[offset + 3] == type[3]) {
                    return "fmp4-${box}@${offset - 4}"
                }
            }
        }
        return "unknown"
    }

    private fun contentEncoding(headers: Map<String, String>): String? =
        headers.entries.firstOrNull { it.key.equals("content-encoding", true) }?.value
            ?.take(80)?.takeIf { it.isNotBlank() }

    private fun skipFully(stream: InputStream, count: Long) {
        var remainingToSkip = count
        val discard = ByteArray(8192)
        while (remainingToSkip > 0) {
            val skipped = stream.skip(remainingToSkip)
            if (skipped > 0) {
                remainingToSkip -= skipped
            } else {
                val read = stream.read(discard, 0, minOf(discard.size.toLong(), remainingToSkip).toInt())
                if (read < 0) throw EOFException("Server ignored Range before requested byte offset")
                remainingToSkip -= read
            }
        }
    }

    internal class Factory(
        private val runtime: GeckoRuntime,
        private val candidate: JaStreamHandoff,
        private val propagateSameOriginMasterQuery: Boolean,
        providerId: String?
    ) : DataSource.Factory, androidx.media3.exoplayer.hls.HlsDataSourceFactory {
        // Keep the verified JPEG-to-TS normalization in every build; only its
        // verbose tracing is restricted to diagnostic builds.
        private val vidSrcHls = providerId == "vidsrc" && candidate.kind.equals("hls", true)
        private val daddyLiveHls = providerId.equals("daddylive", ignoreCase = true) && candidate.kind.equals("hls", true)
        private val queryPropagationRejectedRoutes = ConcurrentHashMap.newKeySet<String>()
        private val unavailableChildPlaylistRoutes = ConcurrentHashMap.newKeySet<String>()
        private val exhaustedHlsMediaRoutes = ConcurrentHashMap.newKeySet<String>()
        private val nonMediaRouteFailures = ConcurrentHashMap<String, Pair<Int, Long>>()
        private val segmentTraceBudget = java.util.concurrent.atomic.AtomicInteger(2)
        private val normalizedMediaRoutes = ConcurrentHashMap.newKeySet<String>()

        override fun createDataSource(): DataSource = createDataSource(C.DATA_TYPE_UNKNOWN)

        override fun createDataSource(dataType: Int): DataSource = JaGeckoWebExecutorDataSource(
            runtime, candidate, propagateSameOriginMasterQuery, queryPropagationRejectedRoutes,
            unavailableChildPlaylistRoutes, exhaustedHlsMediaRoutes, nonMediaRouteFailures, segmentTraceBudget,
            normalizedMediaRoutes, vidSrcHls, daddyLiveHls, dataType
        )
    }
}

/** Logs match/presence results only; header values and stream URLs stay private. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object JaStreamHandoffLog {
    fun masterQueryProfile(uri: Uri, key: ByteArray, pageLoadId: String) {
        val names = runCatching { uri.queryParameterNames.take(12).sorted() }.getOrDefault(emptyList())
        val tags = runCatching {
            names.flatMap { name -> uri.getQueryParameters(name).take(2).map { value ->
                "${name.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(32)}:${hmacTag(key, value)}"
            } }.sorted().joinToString(",").ifBlank { "none" }
        }.getOrDefault("unavailable")
        Log.i("JA_EXO_HANDOFF", "EXO_MASTER_QUERY_PROFILE pageLoadId=$pageLoadId " +
            "scheme=${uri.scheme} host=${uri.host} " +
            "route=${routeId(uri)} queryKeys=${names.joinToString(",") { it.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(32) }.ifBlank { "none" }} " +
            "queryTags=$tags; values omitted")
    }

    fun nativeRequest(candidate: JaStreamHandoff, dataSpec: DataSpec, appliedHeaders: Map<String, String>) {
        val host = dataSpec.uri.host?.lowercase(Locale.ROOT) ?: "unknown"
        val origin = buildString {
            append(dataSpec.uri.scheme?.lowercase(Locale.ROOT)).append("://").append(host)
            val scheme = dataSpec.uri.scheme?.lowercase(Locale.ROOT)
            if (dataSpec.uri.port != -1 && !((scheme == "https" && dataSpec.uri.port == 443) ||
                    (scheme == "http" && dataSpec.uri.port == 80))) append(':').append(dataSpec.uri.port)
        }
        val exactProfile = candidate.headersByOrigin[origin]
        val legacyHostProfile = candidate.headersByOrigin[host]
        val manifestProfile = if (origin == originKey(candidate.uri)) candidate.requestHeaders else null
        val capturedHost = exactProfile ?: legacyHostProfile ?: manifestProfile.orEmpty()
        val profileSource = when {
            exactProfile != null -> "origin"
            legacyHostProfile != null -> "legacy-host"
            manifestProfile != null -> "manifest"
            else -> "none"
        }
        fun matches(name: String): String {
            val expected = capturedHost.entries.firstOrNull { it.key.equals(name, true) }?.value
            val applied = appliedHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value
            return when {
                expected == null -> "absent"
                applied == expected -> "match"
                applied == null -> "missing"
                else -> "differs"
            }
        }
        Log.i("JA_EXO_HANDOFF", "HEADER_COMPARE engine=native host=$host scheme=${dataSpec.uri.scheme} " +
            "ua=${matches("User-Agent")} referer=${matches("Referer")} " +
            "origin=${matches("Origin")} cookie=${matches("Cookie")} auth=${matches("Authorization")} " +
            "secFetch=${appliedHeaders.keys.count { it.startsWith("Sec-Fetch-", true) }} " +
            "profile=$profileSource expectedNames=${capturedHost.keys.joinToString(",").take(240)} " +
            "appliedNames=${appliedHeaders.keys.joinToString(",").take(240)} " +
            "candidateMethod=${candidate.requestMethod} candidateType=${candidate.requestType} " +
            "responseEncoding=${candidate.responseContentEncoding ?: "na"} " +
            "acceptRanges=${candidate.responseAcceptRanges ?: "na"} " +
            "contentRange=${candidate.responseContentRange ?: "na"}")
    }

    fun geckoRequest(candidate: JaStreamHandoff, dataSpec: DataSpec, appliedHeaders: Map<String, String>, traceId: String) {
        val host = dataSpec.uri.host?.lowercase(Locale.ROOT) ?: "unknown"
        val origin = originKey(dataSpec.uri)
        val capturedHost = candidate.headersByOrigin[origin]
            ?: candidate.headersByOrigin[host]
            ?: if (origin == originKey(candidate.uri)) candidate.requestHeaders else emptyMap()
        fun compare(name: String): String {
            val expected = capturedHost.entries.firstOrNull { it.key.equals(name, true) }?.value
            val applied = appliedHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value
            return when {
                expected == null -> "not-captured"
                applied == expected -> "match"
                applied == null -> "missing"
                else -> "different"
            }
        }
        val profile = when {
            candidate.headersByOrigin.containsKey(origin) || candidate.headersByOrigin.containsKey(host) -> "origin"
            origin == originKey(candidate.uri) -> "manifest"
            else -> "none"
        }
        val contextNames = listOf("Cookie", "Referer", "Origin", "Authorization", "User-Agent")
        val presence = contextNames.joinToString(",") { name ->
            "${name.lowercase(Locale.ROOT)}:${appliedHeaders.keys.any { it.equals(name, true) }}"
        }
        if (candidate.diagnosticAttemptSeq > 0) Log.i("JA_EXO_HANDOFF", "DTV_EXECUTOR_CONFIG handoff_id=${candidate.captureSessionId} " +
            "attempt_seq=${candidate.diagnosticAttemptSeq} headerPresence=$presence " +
            "headerTags=${sensitiveHeaderTags(candidate, appliedHeaders)} partition=unverified context=configured-not-wire")
        Log.i("JA_EXO_HANDOFF", "GECKO_EXECUTOR_REQUEST traceId=$traceId pageLoadId=${candidate.captureSessionId} " +
            "kind=${requestKind(dataSpec.uri)} " +
            "host=$host scheme=${dataSpec.uri.scheme} route=${routeId(dataSpec.uri)} " +
            "pathTag=${pathTag(candidate, dataSpec.uri)} " +
            "candidateRoute=${routeId(candidate.uri)} candidateKind=${candidate.kind} " +
            "sameOriginAsManifest=${origin == originKey(candidate.uri)} profile=$profile " +
            "ua=${compare("User-Agent")} referer=${compare("Referer")} originHeader=${compare("Origin")} " +
            "cookie=${compare("Cookie")} auth=${compare("Authorization")} " +
            "secFetch=${appliedHeaders.keys.count { it.startsWith("Sec-Fetch-", true) }} " +
            "queryKeys=${queryKeys(dataSpec.uri)} queryTags=${queryTags(candidate, dataSpec.uri)} " +
            "headerTags=${sensitiveHeaderTags(candidate, appliedHeaders)} " +
            "expectedNames=${capturedHost.keys.joinToString(",") { it.take(32) }.take(240)} " +
            "appliedNames=${appliedHeaders.keys.joinToString(",") { it.take(32) }.take(240)}")
    }

    fun queryProfile(candidate: JaStreamHandoff, uri: Uri): String =
        "queryKeys=${queryKeys(uri)} queryTags=${queryTags(candidate, uri)}"

    private fun canonicalRoutePath(path: String): String = buildString {
        val allowedAscii = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._~!$&'()*+,;=:@/-"
        val unreservedAscii = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        var index = 0
        while (index < path.length) {
            val current = path[index]
            if (current == '%' && index + 2 < path.length && path[index + 1].digitToIntOrNull(16) != null &&
                path[index + 2].digitToIntOrNull(16) != null) {
                val byte = path.substring(index + 1, index + 3).toInt(16)
                val decoded = byte.toChar()
                if (decoded in unreservedAscii) append(decoded)
                else append('%').append(byte.toString(16).uppercase(Locale.ROOT).padStart(2, '0'))
                index += 3
                continue
            }
            val codePoint = path.codePointAt(index)
            val character = String(Character.toChars(codePoint))
            if (codePoint < 0x80 && character.single() in allowedAscii) append(character)
            else character.toByteArray(Charsets.UTF_8).forEach { byte ->
                append('%').append((byte.toInt() and 0xFF).toString(16).uppercase(Locale.ROOT).padStart(2, '0'))
            }
            index += Character.charCount(codePoint)
        }
    }
    fun diagnosticDigest(candidate: JaStreamHandoff, value: String): String = hmacTag(candidate, "snapshot:$value")

    fun pathTag(candidate: JaStreamHandoff, uri: Uri): String = runCatching {
        val path = canonicalRoutePath(uri.encodedPath.orEmpty())
        val extension = path.substringAfterLast('/', "").substringAfterLast('.', "")
            .lowercase(Locale.ROOT).takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "noext"
        "$extension-${hmacTag(candidate, "path:$path")}"
    }.getOrDefault("unavailable")

    fun logManifestReferences(candidate: JaStreamHandoff, baseUri: Uri, bytes: ByteArray) {
        val lines = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence()
            .map(String::trim).filter(String::isNotEmpty).toList()
        var nextRole = "segment"
        var count = 0
        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF", true)) { nextRole = "child-playlist"; continue }
            val attributeRole = when {
                line.startsWith("#EXT-X-KEY:", true) -> "key"
                line.startsWith("#EXT-X-MAP:", true) -> "init-map"
                line.startsWith("#EXT-X-MEDIA:", true) -> "alternate-playlist"
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF:", true) -> "iframe-playlist"
                else -> ""
            }
            val raw = when {
                attributeRole.isBlank() && line.startsWith("#") -> continue
                attributeRole.isNotBlank() -> Regex("(?i)URI=\"([^\"]{1,4096})\"")
                    .find(line)?.groupValues?.get(1) ?: continue
                else -> line.takeIf { it.length <= 4096 } ?: continue
            }
            val role = attributeRole.ifBlank { nextRole }
            nextRole = "segment"
            val resolved = runCatching {
                Uri.parse(java.net.URI(baseUri.toString()).resolve(raw).toString())
            }.getOrNull() ?: continue
            if (resolved.scheme !in setOf("http", "https") || resolved.host.isNullOrBlank()) continue
            Log.i("JA_EXO_HANDOFF", "EXO_MANIFEST_REFERENCE pageLoadId=${candidate.captureSessionId} " +
                "attempt_seq=${candidate.diagnosticAttemptSeq} index=$count " +
                "referenceTag=${hmacTag(candidate, "ref:$raw")} base=${pathTag(candidate, baseUri)} " +
                "role=$role host=${resolved.host} route=${routeId(resolved)} " +
                "pathTag=${pathTag(candidate, resolved)} relative=${!raw.startsWith("http", true) && !raw.startsWith("/")} " +
                "queryKeys=${queryKeys(resolved)} queryTags=${queryTags(candidate, resolved)}")
            count++
            if (count >= 12) break
        }
        Log.i("JA_EXO_HANDOFF", "EXO_MANIFEST_REFERENCE_SUMMARY pageLoadId=${candidate.captureSessionId} " +
            "referencesLogged=$count truncated=${bytes.size >= 32 * 1024}")
    }

    private fun queryKeys(uri: Uri): String = runCatching {
        uri.queryParameterNames.take(12).sorted().joinToString(",") { it.take(32) }.ifBlank { "none" }
    }.getOrDefault("unavailable")

    private fun queryTags(candidate: JaStreamHandoff, uri: Uri): String = runCatching {
        uri.queryParameterNames.take(12).sorted().flatMap { name ->
            uri.getQueryParameters(name).take(2).map { value ->
                "${name.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(32)}:${hmacTag(candidate, value)}"
            }
        }.sorted().joinToString(",").ifBlank { "none" }
    }.getOrDefault("unavailable")

    private fun sensitiveHeaderTags(candidate: JaStreamHandoff, headers: Map<String, String>): String = runCatching {
        headers.entries.filter { (name, _) ->
            name.equals("Cookie", true) || name.equals("Authorization", true) ||
                name.equals("Referer", true) || name.equals("Origin", true) ||
                name.equals("User-Agent", true) ||
                name.contains("token", true) || name.contains("auth", true) ||
                name.contains("session", true) || name.contains("signature", true) ||
                name.contains("csrf", true) || name.contains("api-key", true)
        }.take(16).map { (name, value) ->
            "${name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_.-]"), "_").take(32)}:${hmacTag(candidate, value)}"
        }.sorted().joinToString(",").ifBlank { "none" }
    }.getOrDefault("unavailable")

    private fun hmacTag(candidate: JaStreamHandoff, value: String): String = hmacTag(candidate.handoffHmacKey, value)

    private fun hmacTag(key: ByteArray, value: String): String = runCatching {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.doFinal(value.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it) }
    }.getOrDefault("unavailable")

    fun requestKind(uri: Uri): String {
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".mpd") -> "manifest"
            path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".mp4") -> "segment"
            path.endsWith(".key") -> "key"
            else -> "other"
        }
    }

    private fun originKey(uri: Uri): String = buildString {
        append(uri.scheme?.lowercase(Locale.ROOT)).append("://").append(uri.host?.lowercase(Locale.ROOT).orEmpty())
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (uri.port != -1 && !((scheme == "https" && uri.port == 443) ||
                (scheme == "http" && uri.port == 80))) append(':').append(uri.port)
    }

    /** Stable, non-reversible route correlation that never logs URL path/query/token values. */
    fun routeId(uri: Uri): String {
        val path = uri.encodedPath.orEmpty()
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
            .take(5).joinToString("") { "%02x".format(it) }
        val extension = path.substringAfterLast('/', "").substringAfterLast('.', "")
            .lowercase(Locale.ROOT).takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "noext"
        return "$extension-$digest"
    }

    /** Shape-only URL diagnostics: path segments are hashed; query values are never read. */
    fun safeUriShape(uri: Uri): String {
        val segments = uri.encodedPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val shown = segments.takeLast(6).joinToString("/") { segment ->
            val extension = segment.substringAfterLast('.', "").lowercase(Locale.ROOT)
                .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
            val digest = MessageDigest.getInstance("SHA-256").digest(segment.toByteArray(Charsets.UTF_8))
                .take(3).joinToString("") { "%02x".format(it) }
            "~$digest" + (extension?.let { ".$it" } ?: "")
        }
        val omitted = (segments.size - 6).coerceAtLeast(0)
        val queryNames = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            .take(12).joinToString(",") { name ->
                name.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(24)
            }
        return "depth=${segments.size} omitted=$omitted path=/${if (shown.isBlank()) "<root>" else shown}" +
            " queryKeys=${if (queryNames.isBlank()) "none" else queryNames}"
    }
}
