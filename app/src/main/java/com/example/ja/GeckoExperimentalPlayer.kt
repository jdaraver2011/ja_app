package com.example.ja

import android.util.Log
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.View
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.os.Handler
import android.os.Looper
import org.mozilla.geckoview.WebExtension
import org.json.JSONObject
import java.util.Locale
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.ui.PlayerView
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference

private const val EXO_GECKO_CLOSE_STABLE_MS = 10_000L
private val iptvHandoffCooldown = JaHandoffCooldown()
private fun iptvCooldownOrigin(candidate: JaStreamHandoff): String =
    "${candidate.uri.scheme?.lowercase(Locale.ROOT)}://${candidate.uri.host?.lowercase(Locale.ROOT)}:${candidate.uri.port}"
private const val EXO_GECKO_CLOSE_RECHECK_MS = 2_000L

/**
 * Built-in extensions are runtime-wide, whereas their native-message delegates
 * are registered on each GeckoSession. Installing the same extension again for
 * every source switch can disable the older copy and interrupt content scripts
 * in sessions that are still being torn down. Cache the *installation result*
 * per runtime and URI; each new session still attaches its own delegate.
 *
 * Install once per runtime, then attach each session's native delegates.
 */
private val sharedExtensionInstalls =
    Collections.synchronizedMap(WeakHashMap<GeckoRuntime, MutableMap<String, GeckoResult<WebExtension>>>())

private fun findHostActivity(context: Context): Activity? {
    var current: Context? = context
    while (current != null) {
        if (current is Activity) return current
        val base = (current as? ContextWrapper)?.baseContext ?: return null
        if (base === current) return null
        current = base
    }
    return null
}

internal fun resolveExoMime(candidate: JaStreamHandoff): Pair<String?, String> {
    val path = candidate.uri.path.orEmpty()
    val contentType = candidate.mimeType.orEmpty()
    return when {
        candidate.kind.equals("hls", true) -> MimeTypes.APPLICATION_M3U8 to "kind"
        candidate.kind.equals("dash", true) -> MimeTypes.APPLICATION_MPD to "kind"
        path.endsWith(".m3u8", true) -> MimeTypes.APPLICATION_M3U8 to "url"
        path.endsWith(".mpd", true) -> MimeTypes.APPLICATION_MPD to "url"
        contentType.contains("mpegurl", true) || contentType.contains("vnd.apple.mpegurl", true) ->
            MimeTypes.APPLICATION_M3U8 to "content-type"
        contentType.contains("dash+xml", true) -> MimeTypes.APPLICATION_MPD to "content-type"
        contentType.startsWith("audio/", true) || contentType.startsWith("video/", true) ->
            contentType to "content-type"
        else -> null to "progressive-sniff"
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun logExoVideoTracks(network: String, tracks: Tracks) {
    val available = mutableListOf<String>()
    val selected = mutableListOf<String>()
    tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.forEach { group ->
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            val description = "${format.width}x${format.height}@${format.bitrate}:" +
                (format.codecs ?: format.sampleMimeType ?: "unknown")
            if (available.size < 16) available += description
            if (group.isTrackSelected(index) && selected.size < 8) selected += description
        }
    }
    Log.i("JA_EXO_HANDOFF", "EXO_TRACKS network=$network selected=${selected.joinToString("|").ifBlank { "none" }} " +
        "available=${available.joinToString("|").ifBlank { "none" }}")
}

internal fun installedOnce(runtime: GeckoRuntime, uri: String): GeckoResult<WebExtension> {
    val install: GeckoResult<WebExtension> = synchronized(sharedExtensionInstalls) {
        val byUri = sharedExtensionInstalls.getOrPut(runtime) { mutableMapOf() }
        byUri.getOrPut(uri) {
            Log.i("JA_GECKO", "SHARED_EXTENSION_INSTALL uri=$uri")
            runtime.webExtensionController.installBuiltIn(uri)
        }
    }
    // A failed installation should be retried on a future player session,
    // not cached permanently as a rejected promise.
    install.accept(
        { },
        { error ->
            synchronized(sharedExtensionInstalls) {
                val byUri = sharedExtensionInstalls[runtime]
                if (byUri?.get(uri) === install) byUri.remove(uri)
            }
            Log.w("JA_GECKO", "SHARED_EXTENSION_INSTALL_FAILED uri=$uri", error)
        }
    )
    return install
}

/** Prewarm and await the same cached installations used by actual playback. */
internal fun prepareJaPlayerExtensions(
    runtime: GeckoRuntime,
    includeExoHandoff: Boolean = false,
    done: (Boolean) -> Unit
) {
    val uris = mutableListOf(
        "resource://android/assets/ja_autoplay/",
        "resource://android/assets/ja_tv_remote/",
        "resource://android/assets/ja_overlay_guard/",
        "resource://android/assets/ja_source_status/"
    )
    if (BuildConfig.JA_EXO_HANDOFF_ENABLED && includeExoHandoff) uris += "resource://android/assets/ja_exo_handoff/"
    val barrier = JaStartupBarrier(object : JaStartupBarrier.Listener {
        override fun onReady() { done(true) }
        override fun onFailure(stage: String, reason: String) {
            Log.w("JA_STARTUP", "EXTENSION_FAILED stage=$stage reason=$reason")
            done(false)
        }
    }, *uris.toTypedArray())
    for (uri in uris) {
        try {
            installedOnce(runtime, uri).accept({ extension ->
                if (extension == null) barrier.fail(uri, "Installation returned no extension")
                else {
                    Log.i("JA_STARTUP", "EXTENSION_READY uri=$uri")
                    barrier.complete(uri)
                }
            }, { error -> barrier.fail(uri, error?.message ?: "Installation failed") })
        } catch (error: Exception) {
            barrier.fail(uri, error.message ?: "Installation failed")
        }
    }
}

/** Diagnostic bridge isolated from the verified v1.0.3 Auto-Start extension. */
private class JaRemoteBridge {
    // Keep Android's key handling synchronized when the web player silently
    // hides its controls and the JS navigation mode expires.
    var onControlModeClosed: (() -> Unit)? = null
    // Read-only reports from the actual video frame (not ad/tracker frames).
    var onVideoStatistics: ((Int, Double, Int, Int) -> Unit)? = null
    private var onPhonePlayerFocusResult: ((Boolean) -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ports = mutableSetOf<WebExtension.Port>()
    private var activePort: WebExtension.Port? = null
    private var hideTitlePending = false
    private var statisticsLogCount = 0
    private val captionTargets = mutableSetOf<WebExtension.Port>()
    private val qualityTargets = mutableMapOf<WebExtension.Port, Int>()
    private val playbackWindows = mutableMapOf<WebExtension.Port, JaPlaybackWindow>()
    private val frameWarmup = JaFrameStatsWarmup()

    fun attach(runtime: GeckoRuntime, session: GeckoSession, onReady: (Boolean) -> Unit) {
        try {
            installedOnce(runtime, "resource://android/assets/ja_tv_remote/")
                .accept({ extension ->
                    if (extension == null) {
                        Log.w("JA_TV_BRIDGE", "BRIDGE_INSTALL_NULL")
                        onReady(false)
                        return@accept
                    }
                    session.webExtensionController.setMessageDelegate(
                        extension,
                        object : WebExtension.MessageDelegate {
                            override fun onConnect(port: WebExtension.Port) {
                                ports.add(port)
                                Log.i("JA_TV_BRIDGE", "FRAME_CONNECTED ports=${ports.size} bridge=${System.identityHashCode(this@JaRemoteBridge)}")
                                if (hideTitlePending) {
                                    try { port.postMessage(JSONObject().put("action", "hideTitleChrome")) }
                                    catch (_: Exception) { }
                                }
                                port.setDelegate(object : WebExtension.PortDelegate {
                                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                        try {
                                            val report = message as? JSONObject
                                            val event = report?.optString("event")
                                            report?.put("androidWallMs", System.currentTimeMillis())
                                            report?.put("androidElapsedMs", android.os.SystemClock.elapsedRealtime())
                                            // Forward every sample, but avoid formatting/writing a JSON log each second.
                                            if (event != "VIDEO_STATS" || ++statisticsLogCount <= 3 || statisticsLogCount % 30 == 0) {
                                                Log.i("JA_TV_BRIDGE", "FRAME_REPORT $message")
                                            }
                                            if (event == "VIDEO_STATS" && report != null &&
                                                report.optInt("width", 0) >= 480 &&
                                                report.optInt("height", 0) >= 270 &&
                                                report.optInt("total", 0) > 0
                                            ) {
                                                val frames = report.optInt("total", 0)
                                                val seconds = report.optDouble("position", 0.0)
                                                if (seconds > 0.0 && seconds.isFinite()) {
                                                    val width = report.optInt("width", 0)
                                                    val height = report.optInt("height", 0)
                                                    val window = playbackWindows.getOrPut(port) { JaPlaybackWindow() }
                                                    window.sample(android.os.SystemClock.elapsedRealtime(), frames,
                                                        report.optInt("dropped", -1), width, height, seconds)?.let { sample ->
                                                        Log.i("JA_PERF", "VIDEO_WINDOW host=${Uri.parse(port.sender.url).host} " +
                                                            "elapsedMs=${sample.elapsedMs} frames=${sample.frames} dropped=${sample.dropped} " +
                                                            "droppedPercent=${String.format(java.util.Locale.US, "%.2f", sample.droppedPercent())} " +
                                                            "resolution=${width}x$height")
                                                    }
                                                    val document = port.sender.url
                                                    val sampledAt = android.os.SystemClock.elapsedRealtime()
                                                    mainHandler.post {
                                                        if (port !in ports) return@post
                                                        frameWarmup.record(port, document, sampledAt, frames, seconds, width, height)
                                                        onVideoStatistics?.invoke(frames, seconds, width, height)
                                                    }
                                                }
                                            }
                                            if (event == "CONTROL_MODE_CLOSED" && activePort === port) {
                                                mainHandler.post { onControlModeClosed?.invoke() }
                                            }
                                            if (event == "PHONE_PLAYER_FOCUS" && activePort === port) {
                                                val focused = report?.optBoolean("focused", false) == true
                                                mainHandler.post {
                                                    if (port in ports) onPhonePlayerFocusResult?.invoke(focused)
                                                }
                                            }
                                            if (event == "ACTION_OK" || event == "CONTROLS_FOUND" || event == "CONTROL_SELECTED" || event == "CONTROL_ACTIVATED" || event == "VIDEO_STATS") {
                                                val confirmedVideoFrame = event != "VIDEO_STATS" ||
                                                    ((report?.optInt("width", 0) ?: 0) >= 480 &&
                                                     (report?.optInt("height", 0) ?: 0) >= 270)
                                                if (confirmedVideoFrame && (event != "CONTROLS_FOUND" ||
                                                        (report?.optInt("count", 0) ?: 0) > 0)) activePort = port
                                            }
                                        } catch (_: Exception) {}
                                    }
                                    override fun onDisconnect(port: WebExtension.Port) {
                                        ports.remove(port)
                                        playbackWindows.remove(port)
                                        qualityTargets.remove(port)
                                        captionTargets.remove(port)
                                        frameWarmup.remove(port)
                                        if (activePort === port) activePort = null
                                        Log.i("JA_TV_BRIDGE", "FRAME_DISCONNECTED ports=${ports.size}")
                                    }
                                })
                            }
                        }, "ja_tv_remote"
                    )
                    Log.i("JA_TV_BRIDGE", "BRIDGE_INSTALLED_DELEGATE_READY")
                    onReady(true)
                }, { error ->
                    Log.e("JA_TV_BRIDGE", "BRIDGE_INSTALL_FAILED", error)
                    onReady(false)
                })
        } catch (e: Exception) {
            Log.e("JA_TV_BRIDGE", "BRIDGE_SETUP_FAILED", e)
            onReady(false)
        }
    }

    fun send(action: String) {
        if (action == "hideTitleChrome") hideTitlePending = true
        if (ports.isEmpty()) {
            Log.w("JA_TV_BRIDGE", "NO_FRAME_PORT action=$action bridge=${System.identityHashCode(this)}")
            return
        }
        // Initial discovery broadcasts once. Subsequent actions target the confirmed video frame.
        val targets = activePort?.let { if (ports.contains(it)) listOf(it) else ports.toList() } ?: ports.toList()
        Log.i("JA_TV_BRIDGE", "REMOTE_COMMAND action=$action ports=${targets.size} targeted=${activePort != null}")
        for (port in targets) {
            try {
                port.postMessage(JSONObject().put("action", action))
            } catch (e: Exception) {
                Log.w("JA_TV_BRIDGE", "PORT_SEND_FAILED", e)
                ports.remove(port)
                if (activePort === port) activePort = null
            }
        }
    }

    /** Ask the active embedded player to fit its actual phone viewport. */
    fun fitPhonePlayer() = send("fitPhonePlayer")

    /** Focus the JW container in its own frame before sending its F shortcut. */
    fun focusPhonePlayer(onResult: (Boolean) -> Unit) {
        onPhonePlayerFocusResult = onResult
        send("focusPhonePlayer")
    }

    fun clearPhonePlayerFocusResult() { onPhonePlayerFocusResult = null }

    fun replayConfirmedStatistics(document: String?) {
        val samples = frameWarmup.matching(document, android.os.SystemClock.elapsedRealtime())
        Log.i("JA_FRAME_RATE", "FRAME_RATE_WARMUP samples=${samples.size} exactDocument=true")
        samples.forEach { onVideoStatistics?.invoke(it.frames, it.position, it.width, it.height) }
    }

    fun initializeCaptions(confirmedDocument: String?) {
        if (confirmedDocument.isNullOrBlank()) return
        for (port in ports.toList()) {
            if (port.sender.url != confirmedDocument || port in captionTargets) continue
            try {
                port.postMessage(JSONObject().put("action", "initializePlaybackPreferences"))
                captionTargets.add(port)
                Log.i("JA_QUALITY", "CAPTIONS_TARGET_SENT exactDocument=true")
            } catch (_: Exception) { }
        }
    }

    fun matchQuality(height: Int, confirmedDocument: String?) {
        if (height !in 360..4320 || confirmedDocument.isNullOrBlank()) return
        // Exact confirmed document only. Never broadcast a quality change to ad/outer frames.
        for (port in ports.toList()) {
            if (port.sender.url != confirmedDocument || qualityTargets[port] == height) continue
            try {
                port.postMessage(JSONObject().put("action", "matchOutputQuality").put("height", height))
                qualityTargets[port] = height
                Log.i("JA_QUALITY", "QUALITY_TARGET_SENT outputHeight=$height exactDocument=true")
            } catch (_: Exception) { }
        }
    }

    fun clear() { captionTargets.clear(); qualityTargets.clear(); ports.clear(); playbackWindows.clear(); frameWarmup.clear(); activePort = null; hideTitlePending = false; onControlModeClosed = null; onVideoStatistics = null; onPhonePlayerFocusResult = null }
}

/**
 * Independent, read-only media status channel. The verified auto-start and TV
 * remote-control extensions are not changed. A confirmed fatal playback error
 * requests the next provider; an ordinary slow load does not.
 */
private class JaSourceStatusBridge {
    var resumePositionMs: Long = 0L
    var restartFromBeginning: Boolean = false
    var onProgress: ((Long, Long) -> Unit)? = null
    var onStalled: (() -> Unit)? = null
    var onStarted: (() -> Unit)? = null
    var onEnded: (() -> Unit)? = null
    var onUnavailable: ((String) -> Unit)? = null
    private var connected = true
    private var started = false
    private var unavailable = false
    private val handler = Handler(Looper.getMainLooper())
    private var startedPort: WebExtension.Port? = null
    var confirmedDocumentUrl: String? = null
        private set
    private var readyNotified = false

    // A cold GeckoRuntime can take time to install an extension. Only load the
    // embed after its status listener is registered, otherwise a fast player
    // can start before its VIDEO_STARTED event can ever be observed.
    // Failed initialization reports recovery instead of loading an unmonitored page.
    private fun notifyReady(onReady: (Boolean) -> Unit, success: Boolean) {
        handler.post {
            if (!connected || readyNotified) return@post
            readyNotified = true
            onReady(success)
        }
    }

    fun attach(runtime: GeckoRuntime, session: GeckoSession, onReady: (Boolean) -> Unit) {
        try {
            installedOnce(runtime, "resource://android/assets/ja_source_status/")
                .accept({ extension ->
                    if (!connected) return@accept
                    var delegateReady = false
                    try {
                        if (extension != null) {
                            session.webExtensionController.setMessageDelegate(
                                extension,
                                object : WebExtension.MessageDelegate {
                                    override fun onConnect(port: WebExtension.Port) {
                                        if (!connected) return
                                        Log.i("JA_SOURCES", "SOURCE_STATUS_PORT_CONNECTED")
                                        try { port.postMessage(JSONObject().put("action", "resume").put("positionMs", resumePositionMs).put("restart", restartFromBeginning)) }
                                        catch (_: Exception) { }
                                        port.setDelegate(object : WebExtension.PortDelegate {
                                            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                                val report = message as? JSONObject ?: return
                                                val event = report.optString("event")
                                                val reason = report.optString("reason")
                                                if (event !in setOf("VIDEO_STARTED", "MEDIA_UNAVAILABLE", "PROGRESS", "STALLED", "VIDEO_ENDED")) return
                                                handler.post {
                                                    if (!connected) return@post
                                                    if (startedPort != null && startedPort !== port) return@post
                                                    when (event) {
                                                        "VIDEO_ENDED" -> if (started && startedPort === port) onEnded?.invoke()
                                                        "PROGRESS" -> {
                                                            val position = report.optLong("positionMs", -1L)
                                                            if (position >= 0L && started) onProgress?.invoke(position, report.optLong("durationMs", 0L))
                                                        }
                                                        "STALLED" -> if (started) onStalled?.invoke()
                                                        "VIDEO_STARTED" -> if (!started) {
                                                            started = true
                                                            startedPort = port
                                                            confirmedDocumentUrl = port.sender.url
                                                            Log.i("JA_SOURCES", "VIDEO_STARTED frame=${report.optString("frame")}")
                                                            onStarted?.invoke()
                                                        }
                                                        "MEDIA_UNAVAILABLE" -> if (!started && !unavailable) {
                                                            unavailable = true
                                                            Log.w("JA_SOURCES", "CONFIRMED_MEDIA_ERROR reason=$reason")
                                                            onUnavailable?.invoke(reason)
                                                        }
                                                    }
                                                }
                                            }
                                        })
                                    }
                                }, "ja_source_status"
                            )
                            Log.i("JA_SOURCES", "SOURCE_MONITOR_READY")
                            delegateReady = true
                        } else {
                            Log.w("JA_SOURCES", "SOURCE_MONITOR_INSTALL_RETURNED_NULL")
                        }
                    } catch (error: Exception) {
                        Log.w("JA_SOURCES", "SOURCE_MONITOR_DELEGATE_FAILED", error)
                    } finally {
                        notifyReady(onReady, delegateReady)
                    }
                }, { error ->
                    Log.w("JA_SOURCES", "SOURCE_MONITOR_UNAVAILABLE", error)
                    notifyReady(onReady, false)
                })
        } catch (error: Exception) {
            Log.w("JA_SOURCES", "SOURCE_MONITOR_FAILED", error)
            notifyReady(onReady, false)
        }
    }

    fun clear() {
        connected = false
        onStarted = null
        onEnded = null
        onUnavailable = null
        onProgress = null
        onStalled = null
    }
}

/**
 * High-confidence visual ad/scam overlays live inside HTML and never invoke
 * GeckoSession.PromptDelegate. Install an isolated WebExtension before loading
 * the embed so that it can dismiss the visible overlay without clicking it.
 * Unlike the autoplay and TV-remote scripts, this script never touches video.
 */
private class JaOverlayGuardBridge {
    var onBlocked: ((String, String) -> Unit)? = null
    var onFrameReady: ((String) -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())
    private var connected = true
    private var readyNotified = false

    private fun ready(onReady: (Boolean) -> Unit, success: Boolean) {
        handler.post {
            if (!connected || readyNotified) return@post
            readyNotified = true
            onReady(success)
        }
    }

    fun attach(runtime: GeckoRuntime, session: GeckoSession, enabled: Boolean,
               diagnosticAdProbe: Boolean = false, onReady: (Boolean) -> Unit) {
        try {
            installedOnce(runtime, "resource://android/assets/ja_overlay_guard/")
                .accept({ extension ->
                    var delegateReady = false
                    try {
                        if (extension != null) {
                            session.webExtensionController.setMessageDelegate(
                                extension,
                                object : WebExtension.MessageDelegate {
                                    override fun onConnect(port: WebExtension.Port) {
                                        if (!connected) return
                                        port.setDelegate(object : WebExtension.PortDelegate {
                                            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                                val data = message as? JSONObject ?: return
                                                val event = data.optString("event")
                                                if (event !in setOf("GUARD_FRAME_READY", "GUARD_PERF", "OVERLAY_BLOCKED", "OVERLAY_BACKDROP_BLOCKED", "AD_FRAME_BLOCKED", "AD_CANDIDATE")) return
                                                val host = data.optString("host").take(100)
                                                handler.post {
                                                    if (!connected) return@post
                                                    when (event) {
                                                        "GUARD_PERF" -> Log.i("JA_PERF", "GUARD_STATS $data")
                                                        "GUARD_FRAME_READY" -> {
                                                            Log.i("JA_AD_GUARD", "$event host=$host")
                                                            onFrameReady?.invoke(host)
                                                        }
                                                        "AD_CANDIDATE" -> {
                                                            val candidate = data.optJSONObject("candidate") ?: return@post
                                                            fun safe(key: String, max: Int = 96) = candidate.optString(key)
                                                                .replace(Regex("[\\r\\n\\t]+"), " ").take(max)
                                                            Log.i("JA_AD_GUARD", "AD_CANDIDATE host=$host " +
                                                                "tag=${safe("tag", 24)} id=${safe("id", 64)} class=${safe("className", 96)} " +
                                                                "role=${safe("role", 32)} position=${safe("position", 16)} z=${candidate.optInt("zIndex")} " +
                                                                "rect=${candidate.optInt("x")},${candidate.optInt("y")}," +
                                                                "${candidate.optInt("width")}x${candidate.optInt("height")} " +
                                                                "imageHost=${safe("imageHost", 120)} actionHost=${safe("actionHost", 120)} " +
                                                                "label=${safe("label", 96)}")
                                                        }
                                                        else -> {
                                                            Log.i("JA_AD_GUARD", "$event host=$host detail=${data.optString("detail").take(64)}")
                                                            onBlocked?.invoke(event, host)
                                                        }
                                                    }
                                                }
                                            }
                                        })
                                        try {
                                            port.postMessage(JSONObject().put("action", "setEnabled")
                                                .put("enabled", enabled)
                                                .put("reportAdCandidates", diagnosticAdProbe))
                                            Log.i("JA_AD_GUARD", "OVERLAY_GUARD_SESSION_CONFIG enabled=$enabled")
                                        } catch (error: Exception) {
                                            Log.w("JA_AD_GUARD", "OVERLAY_GUARD_SESSION_CONFIG_FAILED", error)
                                        }
                                    }
                                }, "ja_overlay_guard"
                            )
                            Log.i("JA_AD_GUARD", "OVERLAY_GUARD_READY")
                            delegateReady = true
                        } else {
                            Log.w("JA_AD_GUARD", "OVERLAY_GUARD_EXTENSION_NULL")
                        }
                    } catch (error: Exception) {
                        Log.w("JA_AD_GUARD", "OVERLAY_GUARD_DELEGATE_FAILED", error)
                    } finally {
                        ready(onReady, delegateReady)
                    }
                }, { error ->
                    Log.w("JA_AD_GUARD", "OVERLAY_GUARD_INSTALL_FAILED", error)
                    ready(onReady, false)
                })
        } catch (error: Exception) {
            Log.w("JA_AD_GUARD", "OVERLAY_GUARD_UNAVAILABLE", error)
            ready(onReady, false)
        }
    }

    fun clear() {
        connected = false
        onBlocked = null
        onFrameReady = null
    }
}

/** JA embedded GeckoView playback. Secondary browser windows are rejected. */
@Composable
@androidx.annotation.OptIn(UnstableApi::class)
internal fun GeckoExperimentalPlayer(
    url: String,
    loadingTitle: TitleItem? = null,
    loadingDetails: TmdbTitleDetails? = null,
    subtitleRequest: PlaybackRequest? = null,
    resumePositionMs: Long = 0L,
    restartFromBeginning: Boolean = false,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
    onPlaybackStalled: () -> Unit = {},
    showRestore: Boolean = false,
    showDiagnostics: Boolean = false,
    adBlockerMode: String = JaGeckoAdBlockers.UBLOCK,
    diagnosticsLabel: String = "Embedded source",
    providerId: String? = null,
    handoffLogSourceId: String? = null,
    // Indicates a source loadUri() is about to begin. Not an assertion of
    // playback, page completion, or video availability.
    onEmbedLoadRequested: () -> Unit = {},
    onMediaStarted: () -> Unit = {},
    onHandoffMediaStarted: (PlaybackSource) -> Unit = { onMediaStarted() },
    onVideoStatistics: (Int, Double, Int, Int) -> Unit = { _, _, _, _ -> },
    frameRateMatcher: JaTvFrameRateMatcher? = null,
    matchStreamQuality: Boolean = false,
    overlayGuardEnabled: Boolean = true,
    exoIptvBuffer: JaIptvBuffer? = null,
    exoLiveOffset: JaIptvLiveOffset = JaIptvLiveOffset.EXTRA_BUFFER,
    onFatalError: (String) -> Unit = {},
    // Independent GeckoView-level signal that media is playing. This only
    // suppresses the *unconfirmed* timeout banner: it must NOT mark the
    // selected title as verified, since an embedded page may play an ad.
    onMediaActivity: () -> Unit = {},
    onTopLevelRedirect: (String) -> Unit = {},
    enableExoHandoff: Boolean = false,
    allowGeckoFallback: Boolean = true,
    propagateSameOriginMasterQuery: Boolean = true,
    parallelProviderDiscovery: Boolean = false,
    exoAdaptiveBandwidth: Boolean = false,
    exoResizeMode: JaExoResizeMode = JaExoResizeMode.FIT,
    onExoResizeModeSelected: (JaExoResizeMode) -> Unit = {},
    exoFullscreenPresentation: Boolean = false,
    discoveryChoices: List<PlaybackChoice> = emptyList(),
    showProviderButton: Boolean = false,
    showGuideButton: Boolean = false,
    isFavorite: Boolean = false,
    onOpenProviders: () -> Unit = {},
    onOpenGuide: () -> Unit = {},
    onPreviousChannel: () -> Unit = {},
    onNextChannel: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onClose: () -> Unit = {},
    onMediaEnded: () -> Unit = {}
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isTelevision = (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
        Configuration.UI_MODE_TYPE_TELEVISION
    // Treat compact non-TV devices as phones. smallestScreenWidthDp remains
    // stable when the activity rotates, unlike screenWidthDp.
    val isPhoneScreen = !isTelevision && configuration.smallestScreenWidthDp < 600
    val latestOnProgress by rememberUpdatedState(onProgress)
    val latestOnMediaEnded by rememberUpdatedState(onMediaEnded)
    val latestOnStalled by rememberUpdatedState(onPlaybackStalled)
    val latestOnMediaStarted by rememberUpdatedState(onMediaStarted)
    val latestOnHandoffMediaStarted by rememberUpdatedState(onHandoffMediaStarted)
    val latestOnEmbedLoadRequested by rememberUpdatedState(onEmbedLoadRequested)
    val latestOnVideoStatistics by rememberUpdatedState(onVideoStatistics)
    // Always use the matcher from the current PlayerScreen generation.
    val latestFrameRateMatcher by rememberUpdatedState(frameRateMatcher)
    val latestMatchStreamQuality by rememberUpdatedState(matchStreamQuality)
    val latestOnFatalError by rememberUpdatedState(onFatalError)
    val latestOnMediaActivity by rememberUpdatedState(onMediaActivity)
    val latestOnTopLevelRedirect by rememberUpdatedState(onTopLevelRedirect)
    // Hide system chrome while the player is visible; restore it on exit.
    val activity = findHostActivity(context)
    DisposableEffect(activity, isPhoneScreen) {
        val previousOrientation = activity?.requestedOrientation
        Log.i("JA_PLAYER_LAYOUT", "PLAYER_DEVICE phone=$isPhoneScreen tv=$isTelevision " +
            "smallestWidthDp=${configuration.smallestScreenWidthDp} activityFound=${activity != null}")
        if (isPhoneScreen && activity != null) {
            activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            Log.i("JA_PLAYER_LAYOUT", "PHONE_LANDSCAPE_REQUESTED")
        }
        onDispose {
            if (isPhoneScreen && activity != null && previousOrientation != null &&
                activity.requestedOrientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
                activity.requestedOrientation = previousOrientation
                Log.i("JA_PLAYER_LAYOUT", "PHONE_ORIENTATION_RESTORED orientation=$previousOrientation")
            }
        }
    }
    DisposableEffect(activity) {
        val decor = activity?.window?.decorView
        val oldFlags = decor?.systemUiVisibility
        if (decor != null) {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        }
        onDispose {
            if (decor != null && oldFlags != null) {
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = oldFlags
            }
        }
    }
    var reload by remember(url) { mutableIntStateOf(0) }
    // Bind the remote bridge to the SAME session generation, including reloads.
    // The AndroidView must be keyed the same way, otherwise its factory-created
    // dispatchKeyEvent handler retains a stale bridge even after Compose updates
    // GeckoView.setSession(). This produced NO_FRAME_PORT despite VIDEO_STATS.
    val remoteBridge = remember(url, reload) { JaRemoteBridge() }
    // A trusted Android key event is required for JW Player's fullscreen
    // shortcut; calling setFullscreen() from page JavaScript is rejected by
    // Gecko because it is outside a user-activation handler.
    val phoneFullscreenKeyDispatcher = remember(url, reload) {
        AtomicReference<(() -> Boolean)?>(null)
    }
    var phonePlaybackCycle by remember(url, reload) { mutableIntStateOf(0) }
    var phoneFullscreenActive by remember(url, reload) { mutableStateOf(false) }
    val latestPhoneFullscreenActive by rememberUpdatedState(phoneFullscreenActive)
    var webControlMode by remember(url, reload) { mutableStateOf(false) }
    remoteBridge.onControlModeClosed = { webControlMode = false }
    val vidFastBridge = remember(url,reload) {
        if (Uri.parse(url).host == "vidfast.vc") JaVidFastBridge(url,resumePositionMs,restartFromBeginning) else null
    }
    val sourceStatusBridge = remember(url, reload) { JaSourceStatusBridge() }
    var exoCandidate by remember(url, reload) { mutableStateOf<JaStreamHandoff?>(null) }
    var exoCandidateSource by remember(url, reload) { mutableStateOf<PlaybackSource?>(null) }
    var exoCandidateBridge by remember(url, reload) { mutableStateOf<JaStreamHandoffBridge?>(null) }
    var discoveryCandidate by remember(url, reload) { mutableStateOf<JaDiscoveredPlaybackCandidate?>(null) }
    var discoveryAttempt by remember(url, reload) { mutableIntStateOf(0) }
    val discoveryFailedProviders = remember(url) { mutableSetOf<String>() }
    var exoPlayback by remember(url, reload) { mutableStateOf<JaExoHandoffPlayback?>(null) }
    var exoMuted by remember(exoPlayback) { mutableStateOf(false) }
    var exoControlsVisible by remember(exoPlayback) { mutableStateOf(false) }
    var exoFirstFrameRendered by remember(url, reload) { mutableStateOf(false) }
    val scopedIptvPolicy = providerId.equals("daddylive", true) || handoffLogSourceId == "Phoenix"
    val deferGeckoHandoff = scopedIptvPolicy && allowGeckoFallback
    val capHandoffAttempts = scopedIptvPolicy
    val traceHandoffResponses = capHandoffAttempts
    val handoffInspector = remember(url, scopedIptvPolicy) {
        if (scopedIptvPolicy) JaHandoffInspector() else null
    }
    val handoffEvidencePolicy = remember(url, scopedIptvPolicy) { JaHandoffEvidencePolicy() }
    var handoffAttemptSeq by remember(url, reload) { mutableIntStateOf(0) }
    var handoffGate by remember(url, reload) { mutableStateOf<java.util.concurrent.atomic.AtomicBoolean?>(null) }
    var exoFailureReported by remember(url, reload) { mutableStateOf(false) }
    var exoCandidateScanExpired by remember(url, reload) { mutableStateOf(false) }
    var exoCandidateScanSlow by remember(url, reload) { mutableStateOf(false) }
    val continueGeckoFocusRequester = remember(url, reload) { FocusRequester() }
    var geckoSessionClosed by remember(url, reload) { mutableStateOf(false) }
    val geckoSessionForHandoff = remember(url, reload) { AtomicReference<GeckoSession?>(null) }
    var exoHandoffStatus by remember(url, reload) { mutableStateOf("") }
    var exoAutoHandoffAttempted by remember(url, reload) { mutableStateOf(false) }
    var lastAutoHandoffSkip by remember(url, reload) { mutableStateOf("") }
    // Preserve the title's selected resume/start-over intent for this Gecko
    // load. Gecko progress callbacks can update resumePositionMs before a
    // manifest candidate arrives; that must not replace the user's choice.
    val exoStartPositionMs = remember(url, reload) { resumePositionMs.coerceAtLeast(0L) }
    val exoStartOver = remember(url, reload) { restartFromBeginning }
    val exoHmacContext = remember(url) { JaHandoffHmacContext() }
    DisposableEffect(url) {
        onDispose { exoHmacContext.clear() }
    }
    // A terminal Exo failure must not immediately re-arm the same captured
    // manifest: live playlist refreshes would otherwise create an Exo/Gecko
    // ping-pong loop. Keep this across the internal Gecko reload used by
    // fallback; opening a different player URL starts a fresh suppression set.
    data class FailedCandidateEvidence(val stableDigest: String, val cacheBustDigest: String)
    val terminallyFailedExoCandidates = remember(url) { linkedMapOf<String, FailedCandidateEvidence>() }
    val refreshedHandoffRetries = remember(url) { mutableSetOf<String>() }
    val handoffAttemptsByPage = remember(url, reload) { mutableMapOf<String, Int>() }
    val latestDiscoveryCandidate by rememberUpdatedState(discoveryCandidate)
    DisposableEffect(url, reload) {
        onDispose { latestDiscoveryCandidate?.close() }
    }
    val exoHandoffBridge = remember(url, reload) {
        if (BuildConfig.JA_EXO_HANDOFF_ENABLED && enableExoHandoff) JaStreamHandoffBridge(exoHmacContext,
            if (traceHandoffResponses) "daddylive" else providerId, JaScopedProbeValidation.isValidated(context),
            handoffInspector) { candidate ->
            Handler(Looper.getMainLooper()).post { exoCandidate = candidate }
        } else null
    }
    fun exoCandidateKey(candidate: JaStreamHandoff): String =
        "${candidate.kind.lowercase()}:${candidate.uri.scheme.orEmpty().lowercase()}:" +
            "${candidate.uri.host.orEmpty().lowercase()}:${JaStreamHandoffLog.routeId(candidate.uri)}"
    fun exoCandidateEvidenceKey(candidate: JaStreamHandoff): String {
        val material = buildString {
            val stableUri = candidate.uri.buildUpon().clearQuery().apply {
                candidate.uri.queryParameterNames
                    .filterNot { it.equals("_", ignoreCase = true) }
                    .sorted()
                    .forEach { name ->
                        candidate.uri.getQueryParameters(name).forEach { value -> appendQueryParameter(name, value) }
                    }
            }.build()
            append(stableUri).append('\n').append(candidate.requestMethod).append('\n')
            candidate.requestHeaders.entries.sortedBy { it.key.lowercase(Locale.ROOT) }.forEach {
                append(it.key.lowercase(Locale.ROOT)).append(':').append(it.value).append('\n')
            }
            candidate.headersByOrigin.toSortedMap().forEach { (origin, headers) ->
                append(origin).append('\n')
                headers.entries.sortedBy { it.key.lowercase(Locale.ROOT) }.forEach {
                    append(it.key.lowercase(Locale.ROOT)).append(':').append(it.value).append('\n')
                }
            }
            append(candidate.hlsRouteEvidence)
            candidate.requestBody?.let { append('\n').append(android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) }
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
    }
    fun exoCandidateCacheBustDigest(candidate: JaStreamHandoff): String {
        val cacheBustValues = candidate.uri.getQueryParameters("_")
        if (cacheBustValues.isEmpty()) return "none"
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(cacheBustValues.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
    }
    fun childEvidenceDigest(candidate: JaStreamHandoff): String {
        if (candidate.hlsRouteEvidence.isBlank()) return ""
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(candidate.hlsRouteEvidence.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
    }
    fun recordTerminalExoCandidate(candidate: JaStreamHandoff) {
        terminallyFailedExoCandidates[exoCandidateKey(candidate)] = FailedCandidateEvidence(
            stableDigest = exoCandidateEvidenceKey(candidate),
            cacheBustDigest = exoCandidateCacheBustDigest(candidate)
        )
        while (terminallyFailedExoCandidates.size > 32) {
            terminallyFailedExoCandidates.remove(terminallyFailedExoCandidates.keys.first())
        }
    }
    fun retryDiscoveryCandidate(candidate: JaStreamHandoff): Boolean {
        val lease = discoveryCandidate?.takeIf { it.handoff === candidate } ?: return false
        discoveryFailedProviders += lease.choice.id
        lease.close()
        discoveryCandidate = null
        exoCandidate = null
        exoCandidateSource = null
        exoCandidateBridge = null
        exoPlayback = null
        exoAutoHandoffAttempted = false
        exoFirstFrameRendered = false
        exoCandidateScanExpired = false
        exoCandidateScanSlow = false
        exoHandoffStatus = "Trying another stream source…"
        discoveryAttempt++
        if (geckoSessionClosed) {
            Log.i("JA_EXO_HANDOFF", "EXO_GECKO_RELOAD_AFTER_CLOSE reason=discovery-candidate-failed")
            reload++
        } else {
            exoHandoffBridge?.resumeGeckoMedia()
        }
        Log.w("JA_DISCOVERY", "POOL_CANDIDATE_REJECTED provider=${lease.choice.id} " +
            "nextAttempt=$discoveryAttempt")
        return true
    }
    fun closeGeckoSessionAfterExoConfirmedPlayback() {
        if (geckoSessionClosed) return
        val activePlayback = exoPlayback ?: run {
            Log.w("JA_EXO_HANDOFF", "EXO_GECKO_CLOSE_SKIPPED reason=playback-not-attached")
            return
        }
        val sessionToClose = geckoSessionForHandoff.get() ?: run {
            Log.w("JA_EXO_HANDOFF", "EXO_GECKO_CLOSE_SKIPPED reason=session-not-attached")
            return
        }
        if (!activePlayback.diagnostics.isStableReadyFor(EXO_GECKO_CLOSE_STABLE_MS)) {
            Log.i("JA_EXO_HANDOFF", "EXO_GECKO_CLOSE_WAIT reason=playback-not-stable " +
                "state=${activePlayback.player.playbackState} isPlaying=${activePlayback.player.isPlaying} " +
                "requiredStableMs=$EXO_GECKO_CLOSE_STABLE_MS retryMs=$EXO_GECKO_CLOSE_RECHECK_MS")
            Handler(Looper.getMainLooper()).postDelayed({
                if (!geckoSessionClosed && exoPlayback === activePlayback) {
                    closeGeckoSessionAfterExoConfirmedPlayback()
                }
            }, EXO_GECKO_CLOSE_RECHECK_MS)
            return
        }
        val privateMode = runCatching { sessionToClose.settings.usePrivateMode }.getOrDefault(false)
        val before = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        Log.i("JA_EXO_HANDOFF", "EXO_GECKO_CLOSE_BEGIN reason=exo-confirmed-playing sessionPrivate=$privateMode " +
            "appPssKb=${before.totalPss} appPrivateDirtyKb=${before.totalPrivateDirty} " +
            "exoState=${activePlayback.player.playbackState} exoPlaying=${activePlayback.player.isPlaying}")
        runCatching { sessionToClose.close() }
            .onSuccess {
                geckoSessionClosed = true
                exoHandoffBridge?.clear()
                Log.i("JA_EXO_HANDOFF", "EXO_GECKO_SESSION_CLOSED reason=exo-confirmed-playing sessionPrivate=$privateMode " +
                    "executorFetchFlags=${if (privateMode) "PRIVATE" else "NONE"} " +
                    "exoState=${activePlayback.player.playbackState} exoPlaying=${activePlayback.player.isPlaying}")
                Handler(Looper.getMainLooper()).postDelayed({
                    val after = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
                    Log.i("JA_EXO_HANDOFF", "EXO_GECKO_CLOSE_SAMPLE appPssKb=${after.totalPss} " +
                        "appPrivateDirtyKb=${after.totalPrivateDirty} " +
                        "exoState=${activePlayback.player.playbackState} exoPlaying=${activePlayback.player.isPlaying}")
                }, 10_000L)
            }
            .onFailure { error ->
                Log.e("JA_EXO_HANDOFF", "EXO_GECKO_SESSION_CLOSE_FAILED type=${error.javaClass.simpleName}", error)
            }
    }
    val exoPlaybackForRelease = exoPlayback
    DisposableEffect(exoPlaybackForRelease) {
        onDispose {
            exoPlaybackForRelease?.release()
        }
    }
    fun resumeGeckoAfterCandidateFailure(candidate: JaStreamHandoff, candidateBridge: JaStreamHandoffBridge?) {
        // DaddyLive's embedded player can pause itself while Exo is preparing.
        // Restore it even when Exo never rendered a frame.
        if (deferGeckoHandoff && !exoFirstFrameRendered && !providerId.equals("daddylive", true)) return
        candidateBridge?.resumeGeckoMedia(candidate.handoffHmacKey)
        if (candidateBridge !== exoHandoffBridge) exoHandoffBridge?.resumeGeckoMedia(candidate.handoffHmacKey)
    }
    fun reportExoFailure(reason: String) {
        if (exoFailureReported) return
        exoFailureReported = true
        Log.w("JA_EXO_HANDOFF", "EXO_SOURCE_FAILURE reason=$reason")
        latestOnFatalError(reason)
    }
    fun startExoHandoff(
        candidate: JaStreamHandoff,
        candidateSource: PlaybackSource? = null,
        candidateBridge: JaStreamHandoffBridge? = exoCandidateBridge ?: exoHandoffBridge
    ) {
        if (exoPlayback != null) return
        exoFirstFrameRendered = false
        exoCandidateScanExpired = false
        if (capHandoffAttempts) {
            handoffAttemptsByPage[candidate.captureSessionId] = (handoffAttemptsByPage[candidate.captureSessionId] ?: 0) + 1
        }
        handoffAttemptSeq++
        candidate.inspector = handoffInspector
        handoffInspector?.attempt(handoffAttemptSeq)
        if (scopedIptvPolicy) {
            val route = exoCandidateKey(candidate)
            val stable = exoCandidateEvidenceKey(candidate)
            val child = childEvidenceDigest(candidate)
            candidate.onVerifiedSnapshot = { result ->
                handoffEvidencePolicy.record(route, stable, child, result, android.os.SystemClock.elapsedRealtime())
            }
        }
        candidate.diagnosticAttemptSeq = if (traceHandoffResponses || providerId.equals("daddylive", true)) handoffAttemptSeq else 0
        candidate.tracePhoenixPlaylistWindow = handoffLogSourceId == "Phoenix"
        candidate.traceDtvPlaylistWindow = providerId.equals("daddylive", true)
        if (candidate.tracePhoenixPlaylistWindow) {
            candidateBridge?.checkPhoenixFrameBridge(candidate)
            if (exoHandoffBridge !== candidateBridge) exoHandoffBridge?.checkPhoenixFrameBridge(candidate)
        }
        val attemptGate = java.util.concurrent.atomic.AtomicBoolean(false)
        val terminalHandled = java.util.concurrent.atomic.AtomicBoolean(false)
        handoffGate = attemptGate
        if (traceHandoffResponses) {
            exoHandoffBridge?.setHandoffAttempt(handoffAttemptSeq, candidate.captureSessionId)
            if (candidateBridge !== exoHandoffBridge) candidateBridge?.setHandoffAttempt(handoffAttemptSeq, candidate.captureSessionId)
        }
        Log.i("JA_EXO_HANDOFF", "HANDOFF_ATTEMPT handoff_id=${candidate.captureSessionId} attempt_seq=$handoffAttemptSeq deferred=$deferGeckoHandoff")
        exoHandoffStatus = "Opening stream in ExoPlayer…"
        Log.i("JA_PLAYER_SWITCH", "HANDOFF_BEGIN kind=${candidate.kind} " +
            "route=${JaStreamHandoffLog.routeId(candidate.uri)} exoViewSelected=${exoPlayback != null} " +
            "capturePhase=${candidate.capturePhase} detectionVia=${candidate.detectionVia} " +
            "hlsSourceMatch=${candidate.hlsSourceMatch} " +
            "exoContainer=${if (exoFullscreenPresentation) "fullscreen-dialog" else "inline"} " +
            "geckoSessionClosed=$geckoSessionClosed elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
        val created = runCatching {
            JaExoHandoffPlayback.create(
                context = context,
                candidate = candidate,
                scopedIptvPolicy = scopedIptvPolicy,
                providerId = if (candidateSource == null) providerId else
                    discoveryCandidate?.takeIf { it.handoff === candidate }?.choice?.id,
                frameRateMatcher = latestFrameRateMatcher,
                matchStreamQuality = latestMatchStreamQuality,
                adaptiveBandwidth = exoAdaptiveBandwidth,
                propagateSameOriginMasterQuery = propagateSameOriginMasterQuery,
                iptvBuffer = exoIptvBuffer,
                liveOffset = exoLiveOffset,
                subtitleRequest = subtitleRequest,
                startPositionMs = if (exoStartOver) 0L else exoStartPositionMs,
                startOver = exoStartOver,
                onPlaybackStarted = {
                    if (candidateSource != null) latestOnHandoffMediaStarted(candidateSource)
                    else latestOnMediaStarted()
                },
                onFirstFrameRendered = firstFrame@{
                    if (deferGeckoHandoff && !attemptGate.compareAndSet(false, true)) return@firstFrame
                    if (deferGeckoHandoff) {
                        exoHandoffBridge?.pauseGeckoMedia()
                        if (candidateBridge !== exoHandoffBridge) candidateBridge?.pauseGeckoMedia()
                        exoPlayback?.player?.volume = if (exoMuted) 0f else 1f
                        Log.i("JA_EXO_HANDOFF", "HANDOFF_OUTCOME handoff_id=${candidate.captureSessionId} attempt_seq=${candidate.diagnosticAttemptSeq} outcome=exo_first_frame")
                    }
                    exoFirstFrameRendered = true
                    exoCandidateScanSlow = false
                    closeGeckoSessionAfterExoConfirmedPlayback()
                    discoveryCandidate?.takeIf { it.handoff === candidate }?.let { lease ->
                        lease.close("exo-confirmed-first-frame")
                        discoveryCandidate = null
                        exoCandidateBridge = null
                        exoCandidateSource = null
                    }
                    Log.i("JA_EXO_HANDOFF", "EXO_STARTUP_OVERLAY_DISMISSED reason=first-frame")
                },
                onTerminalError = terminal@{ error ->
                    if (scopedIptvPolicy && !terminalHandled.compareAndSet(false, true)) return@terminal
                    if (deferGeckoHandoff && !exoFirstFrameRendered && !attemptGate.compareAndSet(false, true)) return@terminal
                    if (deferGeckoHandoff) Log.i("JA_EXO_HANDOFF", "HANDOFF_OUTCOME handoff_id=${candidate.captureSessionId} attempt_seq=${candidate.diagnosticAttemptSeq} outcome=${if (error.errorCodeName.contains("HTTP")) "http_fallback" else "error_fallback"}")
                    if (deferGeckoHandoff && scopedIptvPolicy &&
                        generateSequence<Throwable>(error) { it.cause }.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                            .any { it.responseCode == 404 }) {
                        iptvHandoffCooldown.record(iptvCooldownOrigin(candidate), android.os.SystemClock.elapsedRealtime())
                    }
                    val traceBridge = candidateBridge ?: exoHandoffBridge
                    traceBridge?.flushDiagnosticTrace(candidate, "terminal-error")
                    if (deferGeckoHandoff) Handler(Looper.getMainLooper()).postDelayed({
                        if (exoPlayback == null && !geckoSessionClosed)
                            traceBridge?.flushDiagnosticTrace(candidate, "post-fallback-correlation")
                    }, 12_000L)
                    recordTerminalExoCandidate(candidate)
                    if (retryDiscoveryCandidate(candidate)) {
                        if (candidateBridge !== exoHandoffBridge) exoHandoffBridge?.resumeGeckoMedia()
                        Log.w("JA_EXO_HANDOFF", "EXO_CANDIDATE_FAILED_TRY_NEXT code=${error.errorCodeName}")
                    } else if (!allowGeckoFallback) {
                        exoFirstFrameRendered = true
                        exoHandoffStatus = "ExoPlayer stopped; automatic GeckoView fallback is off"
                        Log.w("JA_EXO_HANDOFF", "EXO_FALLBACK_SUPPRESSED code=${error.errorCodeName} reason=setting-disabled")
                        reportExoFailure("EXO_${error.errorCodeName}")
                    } else {
                        candidate.inspector?.fallback()
                        resumeGeckoAfterCandidateFailure(candidate, candidateBridge)
                        if (geckoSessionClosed) {
                            Log.i("JA_EXO_HANDOFF", "EXO_GECKO_RELOAD_AFTER_CLOSE reason=terminal-error")
                            reload++
                        }
                        exoFirstFrameRendered = true
                        exoHandoffStatus = "ExoPlayer stopped; GeckoView resumed"
                        exoPlayback = null
                        exoAutoHandoffAttempted = false
                        Log.w("JA_EXO_HANDOFF", "EXO_FALLBACK_TO_GECKO code=${error.errorCodeName}")
                        Log.w("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF_BLOCKED reason=terminal-error " +
                            "code=${error.errorCodeName} kind=${candidate.kind} host=${candidate.uri.host} " +
                            "route=${JaStreamHandoffLog.routeId(candidate.uri)} retry=requires-new-playback-evidence")
                    }
                }
            )
        }.onFailure { error ->
            (candidateBridge ?: exoHandoffBridge)?.flushDiagnosticTrace(candidate, "create-failed")
            recordTerminalExoCandidate(candidate)
            if (retryDiscoveryCandidate(candidate)) {
                if (candidateBridge !== exoHandoffBridge) exoHandoffBridge?.resumeGeckoMedia()
                Log.w("JA_EXO_HANDOFF", "EXO_CREATE_FAILED_TRY_NEXT")
            } else if (allowGeckoFallback) {
                resumeGeckoAfterCandidateFailure(candidate, candidateBridge)
                exoHandoffStatus = "ExoPlayer unavailable; GeckoView continues"
                exoAutoHandoffAttempted = false
            } else {
                exoHandoffStatus = "ExoPlayer could not start; automatic GeckoView fallback is off"
                reportExoFailure("EXO_CREATE_FAILED")
            }
            Log.e("JA_EXO_HANDOFF", "EXO_START_FAILED type=${error.javaClass.simpleName}", error)
            Log.w("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF_BLOCKED reason=create-failed " +
                "kind=${candidate.kind} host=${candidate.uri.host} route=${JaStreamHandoffLog.routeId(candidate.uri)}")
        }.getOrNull() ?: return

        if (deferGeckoHandoff) {
            // Keep the web player audible until Exo has rendered a frame.
            created.player.volume = 0f
        } else {
            exoHandoffBridge?.pauseGeckoMedia()
            if (candidateBridge !== exoHandoffBridge) candidateBridge?.pauseGeckoMedia()
        }
        exoPlayback = created
        exoAutoHandoffAttempted = true
        Log.i("JA_PLAYER_SWITCH", "EXO_PLAYER_ATTACHED state=${created.player.playbackState} " +
            "playing=${created.player.isPlaying} geckoSessionClosed=$geckoSessionClosed " +
            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
        runCatching { created.prepareAndPlay() }.onFailure { error ->
            (candidateBridge ?: exoHandoffBridge)?.flushDiagnosticTrace(candidate, "prepare-failed")
            recordTerminalExoCandidate(candidate)
            if (retryDiscoveryCandidate(candidate)) {
                if (candidateBridge !== exoHandoffBridge) exoHandoffBridge?.resumeGeckoMedia()
                exoPlayback = null
            } else if (allowGeckoFallback) {
                resumeGeckoAfterCandidateFailure(candidate, candidateBridge)
                exoPlayback = null
                exoHandoffStatus = "ExoPlayer unavailable; GeckoView continues"
                exoAutoHandoffAttempted = false
            } else {
                exoPlayback = created
                exoHandoffStatus = "ExoPlayer could not start; automatic GeckoView fallback is off"
                reportExoFailure("EXO_PREPARE_FAILED")
            }
            Log.e("JA_EXO_HANDOFF", "EXO_PREPARE_FAILED type=${error.javaClass.simpleName}", error)
            Log.w("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF_BLOCKED reason=prepare-failed " +
                "kind=${candidate.kind} host=${candidate.uri.host} route=${JaStreamHandoffLog.routeId(candidate.uri)}")
        }
        val handoffSourceId = candidateSource?.let { discoveryCandidate?.takeIf { lease -> lease.handoff === candidate }?.choice?.id }
            ?: handoffLogSourceId ?: providerId ?: "unknown"
        Log.i("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF provider=${candidateSource?.let { discoveryCandidate?.choice?.id } ?: diagnosticsLabel} " +
            "sourceId=$handoffSourceId kind=${candidate.kind} " +
            "frameHost=${candidate.frameHost} scheme=${candidate.uri.scheme} host=${candidate.uri.host} " +
            "capturePhase=${candidate.capturePhase} detectionVia=${candidate.detectionVia} " +
            "hlsSourceMatch=${candidate.hlsSourceMatch}; values omitted")
    }
    LaunchedEffect(exoCandidate, enableExoHandoff) {
        val candidate = exoCandidate ?: return@LaunchedEffect
        val candidateKey = exoCandidateKey(candidate)
        val evidenceKey = exoCandidateEvidenceKey(candidate)
        val cacheBustDigest = exoCandidateCacheBustDigest(candidate)
        val failedEvidence = terminallyFailedExoCandidates[candidateKey]
        val inspectionDecision = if (scopedIptvPolicy) handoffEvidencePolicy.decide(
            candidateKey, evidenceKey, childEvidenceDigest(candidate), android.os.SystemClock.elapsedRealtime()
        ) else JaHandoffEvidencePolicy.Decision.NORMAL
        val cacheBusterOnlyWithoutChildEvidence = failedEvidence != null &&
            failedEvidence.stableDigest == evidenceKey &&
            failedEvidence.cacheBustDigest != cacheBustDigest &&
            candidate.hlsRouteEvidence.isBlank()
        val retryRefreshedOnce = deferGeckoHandoff && cacheBusterOnlyWithoutChildEvidence &&
            !exoAutoHandoffAttempted && exoPlayback == null &&
            refreshedHandoffRetries.add("$candidateKey:$evidenceKey")
        val skipReason = when {
            !BuildConfig.JA_EXO_HANDOFF_ENABLED -> "build-disabled"
            !enableExoHandoff -> "setting-disabled"
            scopedIptvPolicy && inspectionDecision == JaHandoffEvidencePolicy.Decision.HOLD_SAME_SNAPSHOT ->
                "verified-snapshot-no-new-evidence"
            scopedIptvPolicy && allowGeckoFallback &&
                inspectionDecision != JaHandoffEvidencePolicy.Decision.ALLOW_FRESH_CHILD &&
                iptvHandoffCooldown.active(iptvCooldownOrigin(candidate), android.os.SystemClock.elapsedRealtime()) -> "iptv-host-cooldown"
            capHandoffAttempts && (handoffAttemptsByPage[candidate.captureSessionId] ?: 0) >= JaIptvHandoffPolicy.MAX_HANDOFF_ATTEMPTS -> "handoff-attempt-limit"
            failedEvidence != null && failedEvidence.stableDigest == evidenceKey && !retryRefreshedOnce ->
                if (cacheBusterOnlyWithoutChildEvidence) "master_retry_suppressed_cache_buster_only_zero_child_evidence"
                else "same-route-terminal-failure-no-new-evidence"
            exoAutoHandoffAttempted -> "attempt-already-active"
            exoPlayback != null -> "exo-player-already-attached"
            else -> null
        }
        if (failedEvidence != null && failedEvidence.stableDigest != evidenceKey) {
            Log.i("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF_RETRY_EVIDENCE decision=allow " +
                "reason=new-stable-route-request-context-or-child-evidence kind=${candidate.kind} " +
                "host=${candidate.uri.host} route=${JaStreamHandoffLog.routeId(candidate.uri)} " +
                "evidenceCount=${if (candidate.hlsRouteEvidence.isBlank()) 0 else candidate.hlsRouteEvidence.count { it == '|' } + 1}")
        }
        if (inspectionDecision == JaHandoffEvidencePolicy.Decision.ALLOW_FRESH_CHILD) {
            Log.i("JA_EXO_HANDOFF", "EXO_INSPECTION_DECISION decision=fresh-child-eligible")
        }
        if (skipReason != null) {
            val identity = "$skipReason:${candidate.kind}:${JaStreamHandoffLog.routeId(candidate.uri)}"
            if (identity != lastAutoHandoffSkip) {
                Log.i("JA_EXO_HANDOFF", "EXO_AUTO_HANDOFF_DECISION decision=skip reason=$skipReason " +
                    "kind=${candidate.kind} host=${candidate.uri.host} route=${JaStreamHandoffLog.routeId(candidate.uri)}")
                lastAutoHandoffSkip = identity
            }
            return@LaunchedEffect
        }
        lastAutoHandoffSkip = ""
        exoAutoHandoffAttempted = true
        startExoHandoff(candidate, exoCandidateSource, exoCandidateBridge ?: exoHandoffBridge)
    }
    LaunchedEffect(exoPlayback, matchStreamQuality, frameRateMatcher) {
        val activePlayback = exoPlayback ?: return@LaunchedEffect
        while (isActive && exoPlayback === activePlayback) {
            activePlayback.updateQualityLimit(
                if (matchStreamQuality) frameRateMatcher?.confirmedQualityHeight() else null
            )
            delay(1000L)
        }
    }
    LaunchedEffect(exoPlayback, geckoSessionClosed) {
        Log.i("JA_PLAYER_SWITCH", "COMPOSE_PLAYER_STATE visible=${if (exoPlayback == null) "gecko" else "exo"} " +
            "exoState=${exoPlayback?.player?.playbackState?.toString() ?: "none"} " +
            "exoPlaying=${exoPlayback?.player?.isPlaying ?: false} geckoSessionClosed=$geckoSessionClosed " +
            "exoContainer=${if (exoFullscreenPresentation) "fullscreen-dialog" else "inline"} " +
            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
    }
    LaunchedEffect(exoPlayback, exoFirstFrameRendered, handoffGate) {
        if (!deferGeckoHandoff || exoFirstFrameRendered) return@LaunchedEffect
        val pending = exoPlayback ?: return@LaunchedEffect
        val gate = handoffGate ?: return@LaunchedEffect
        val candidate = exoCandidate ?: return@LaunchedEffect
        delay(JaIptvHandoffPolicy.FIRST_FRAME_TIMEOUT_MS)
        if (exoPlayback === pending && gate.compareAndSet(false, true)) {
            Log.w("JA_EXO_HANDOFF", "HANDOFF_OUTCOME handoff_id=${candidate.captureSessionId} attempt_seq=${candidate.diagnosticAttemptSeq} outcome=timeout")
            recordTerminalExoCandidate(candidate)
            exoPlayback = null
            exoAutoHandoffAttempted = false
            exoHandoffStatus = "ExoPlayer timed out; GeckoView continues"
        }
    }
    LaunchedEffect(exoPlayback, exoFirstFrameRendered) {
        val activePlayback = exoPlayback ?: return@LaunchedEffect
        if (exoFirstFrameRendered) return@LaunchedEffect
        val startedAt = android.os.SystemClock.elapsedRealtime()
        while (isActive && exoPlayback === activePlayback && !exoFirstFrameRendered) {
            val player = activePlayback.player
            val video = player.videoSize
            val videoTracks = player.currentTracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .sumOf { group -> (0 until group.length).count { group.isTrackSelected(it) } }
            Log.i("JA_EXO_HANDOFF", "EXO_STARTUP_OVERLAY_WAIT elapsedMs=" +
                "${android.os.SystemClock.elapsedRealtime() - startedAt} " +
                "state=${player.playbackState} isPlaying=${player.isPlaying} " +
                "playWhenReady=${player.playWhenReady} videoSize=${video.width}x${video.height} " +
                "selectedVideoTracks=$videoTracks source=${exoCandidateSource?.javaClass?.simpleName ?: "gecko"}")
            delay(5_000L)
        }
    }
    DisposableEffect(exoPlayback) {
        val player = exoPlayback?.player
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_ENDED) latestOnMediaEnded()
            }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    LaunchedEffect(exoPlayback) {
        val activePlayback = exoPlayback ?: return@LaunchedEffect
        while (isActive && exoPlayback === activePlayback) {
            val player = activePlayback.player
            if (player.isPlaying) {
                val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                latestOnProgress(player.currentPosition.coerceAtLeast(0L), duration)
            }
            delay(1000L)
        }
    }
    sourceStatusBridge.resumePositionMs = resumePositionMs
    sourceStatusBridge.restartFromBeginning = restartFromBeginning
    sourceStatusBridge.onProgress = { position, duration ->
        if (vidFastBridge?.ownsProgress() != true) latestOnProgress(position, duration)
    }
    sourceStatusBridge.onEnded = { if (vidFastBridge?.ownsProgress() != true) latestOnMediaEnded() }
    vidFastBridge?.onEnded = { latestOnMediaEnded() }
    vidFastBridge?.onProgress = { position,duration -> latestOnProgress(position,duration) }
    sourceStatusBridge.onStalled = { latestOnStalled() }
    val overlayGuard = remember(url, reload) { JaOverlayGuardBridge() }
    var videoStarted by remember(url, reload) { mutableStateOf(false) }
    val frameStatsDebugCount = remember(url, reload) { intArrayOf(0) }
    remoteBridge.onVideoStatistics = { frames, seconds, width, height ->
        val confirmed = videoStarted
        frameStatsDebugCount[0]++
        if (frameStatsDebugCount[0] <= 3 || frameStatsDebugCount[0] % 24 == 0) {
            Log.i("JA_FRAME_RATE", "FRAME_STATS_HANDOFF sample=${frameStatsDebugCount[0]} " +
                "videoStarted=$confirmed matcherAttached=${latestFrameRateMatcher != null} " +
                "frames=$frames position=$seconds resolution=${width}x$height " +
                "bridge=${System.identityHashCode(remoteBridge)}")
        }
        // The title's VIDEO_STARTED event is an explicit confirmation from
        // the foreground source. Do not change the display for ads/pre-roll.
        if (confirmed) {
            latestFrameRateMatcher?.observe(frames, seconds, width, height)
            if (vidFastBridge == null) remoteBridge.initializeCaptions(sourceStatusBridge.confirmedDocumentUrl)
            if (latestMatchStreamQuality && isTelevision && vidFastBridge == null) {
                latestFrameRateMatcher?.confirmedQualityHeight()?.let { outputHeight ->
                    remoteBridge.matchQuality(outputHeight, sourceStatusBridge.confirmedDocumentUrl)
                }
            }
        }
        // Preserve other optional statistics consumers; no duplicate matcher call.
        latestOnVideoStatistics(frames, seconds, width, height)
    }
    var embedLoadWasRequested by remember(url, reload) { mutableStateOf(false) }
    var geckoMediaActive by remember(url, reload) { mutableStateOf(false) }
    LaunchedEffect(url, reload, enableExoHandoff, embedLoadWasRequested, exoCandidate,
        exoPlayback, videoStarted, geckoMediaActive, discoveryChoices, discoveryAttempt,
        exoCandidateScanExpired) {
        if (!enableExoHandoff || !embedLoadWasRequested || exoCandidate != null ||
            exoPlayback != null || videoStarted || geckoMediaActive || discoveryChoices.isEmpty() ||
            exoCandidateScanExpired) {
            return@LaunchedEffect
        }
        val queuedChoices = discoveryChoices.filterNot { it.id in discoveryFailedProviders }
        if (queuedChoices.isEmpty()) return@LaunchedEffect
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memoryInfo = android.app.ActivityManager.MemoryInfo().also { info ->
            activityManager?.getMemoryInfo(info)
        }
        // Parallel probing is opt-in. Sequential mode uses one detached probe
        // at a time; opt-in parallelism is still capped by device memory.
        val slots = if (parallelProviderDiscovery && memoryInfo.totalMem >= 3_000_000_000L) 2 else 1
        Log.i("JA_DISCOVERY", "POOL_CALLER_BEGIN attempt=$discoveryAttempt activeProvider=$diagnosticsLabel " +
            "queuedProviders=${queuedChoices.joinToString(",") { it.id }} hiddenSlots=$slots " +
            "parallelEnabled=$parallelProviderDiscovery mode=${if (slots > 1) "parallel" else "sequential"} " +
            "totalMemBytes=${memoryInfo.totalMem} foregroundGeckoMediaActive=$geckoMediaActive")
        val pool = JaParallelPlaybackDiscovery(JaGeckoRuntime.get(context), slots)
        var unclaimed: JaDiscoveredPlaybackCandidate? = null
        try {
            unclaimed = pool.findFirstCandidate(queuedChoices)
            val discovered = unclaimed
            if (discovered == null) {
                Log.i("JA_DISCOVERY", "POOL_CALLER_RESULT attempt=$discoveryAttempt result=none " +
                    "activeProvider=$diagnosticsLabel")
            } else {
                val discardReason = when {
                    exoCandidate != null -> "exo-candidate-already-set"
                    exoPlayback != null -> "exo-playback-already-active"
                    videoStarted -> "foreground-video-already-started"
                    geckoMediaActive -> "foreground-gecko-media-active"
                    else -> null
                }
                if (discardReason == null) {
                    Log.i("JA_DISCOVERY", "POOL_SELECT scanId=${discovered.scanId} " +
                        "probeId=${discovered.probeId} provider=${discovered.choice.id} " +
                        "activeProvider=$diagnosticsLabel attempt=$discoveryAttempt " +
                        "strategy=direct-candidate-handoff")
                    discoveryCandidate = discovered
                    exoCandidateSource = discovered.choice.source
                    exoCandidateBridge = discovered.bridge
                    exoCandidate = discovered.handoff
                    unclaimed = null
                } else {
                    Log.i("JA_DISCOVERY", "POOL_CANDIDATE_DISCARDED scanId=${discovered.scanId} " +
                        "probeId=${discovered.probeId} provider=${discovered.choice.id} " +
                        "activeProvider=$diagnosticsLabel attempt=$discoveryAttempt reason=$discardReason")
                    discovered.close(discardReason)
                    unclaimed = null
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            Log.i("JA_DISCOVERY", "POOL_CALLER_CANCELLED attempt=$discoveryAttempt " +
                "activeProvider=$diagnosticsLabel reason=${cancel.message ?: "effect-cancelled"}")
            throw cancel
        } finally {
            unclaimed?.close("pool-returned-unclaimed")
        }
    }
    LaunchedEffect(enableExoHandoff, embedLoadWasRequested, exoFirstFrameRendered, exoCandidateScanExpired) {
        if (!enableExoHandoff || !embedLoadWasRequested || exoFirstFrameRendered || exoCandidateScanExpired)
            return@LaunchedEffect
        delay(15_000L)
        if (!exoFirstFrameRendered && !exoCandidateScanExpired) {
            exoCandidateScanSlow = true
            Log.i("JA_EXO_HANDOFF", "EXO_CANDIDATE_SCAN_SLOW elapsedMs=15000 action=keep-title-loading")
        }
    }
    LaunchedEffect(exoCandidateScanSlow, exoCandidateScanExpired, exoFirstFrameRendered) {
        if (exoCandidateScanSlow && !exoCandidateScanExpired && !exoFirstFrameRendered) {
            // The GeckoView beneath this overlay can retain Android TV D-pad
            // focus. Move focus to the visible fallback action as soon as it
            // enters composition so remote OK works without a touch tap.
            kotlinx.coroutines.yield()
            runCatching { continueGeckoFocusRequester.requestFocus() }
        }
    }
    // Each real Gecko media play/resume requests fullscreen on phones without
    // touch input. Check Gecko's fullscreen callback first because JW's F key
    // toggles fullscreen and would exit it if playback resumed already fitted.
    LaunchedEffect(phonePlaybackCycle, isPhoneScreen, url, reload) {
        val playbackCycle = phonePlaybackCycle
        if (playbackCycle > 0 && isPhoneScreen) {
            kotlinx.coroutines.delay(900)
            var attempts = 0
            while (phoneFullscreenKeyDispatcher.get() == null && attempts < 10) {
                kotlinx.coroutines.delay(100)
                attempts++
            }
            val dispatchShortcut = phoneFullscreenKeyDispatcher.get()
            if (playbackCycle != phonePlaybackCycle) return@LaunchedEffect
            if (dispatchShortcut == null) {
                Log.w("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_SHORTCUT_UNAVAILABLE attempts=$attempts cycle=$playbackCycle")
                return@LaunchedEffect
            }
            if (latestPhoneFullscreenActive) {
                Log.i("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_SHORTCUT_SKIPPED reason=ALREADY_FULLSCREEN cycle=$playbackCycle")
            } else {
                val focusResult = kotlinx.coroutines.CompletableDeferred<Boolean>()
                remoteBridge.focusPhonePlayer { focused -> focusResult.complete(focused) }
                val focused = try {
                    kotlinx.coroutines.withTimeoutOrNull(1200L) { focusResult.await() } ?: false
                } finally {
                    remoteBridge.clearPhonePlayerFocusResult()
                }
                Log.i("JA_PLAYER_LAYOUT", "PHONE_PLAYER_FOCUS_RESULT focused=$focused cycle=$playbackCycle")
                if (!focused) {
                    Log.w("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_SHORTCUT_NOT_SENT reason=PLAYER_FRAME_NOT_FOCUSED cycle=$playbackCycle")
                    remoteBridge.fitPhonePlayer()
                    return@LaunchedEffect
                }
                val handled = try { dispatchShortcut() } catch (_: Exception) { false }
                Log.i("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_SHORTCUT_SENT key=F handled=$handled cycle=$playbackCycle")
                kotlinx.coroutines.delay(500)
                if (!latestPhoneFullscreenActive && playbackCycle == phonePlaybackCycle) {
                    Log.w("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_RETRY_STARTED reason=STATE_STILL_WINDOWED cycle=$playbackCycle")
                    val retryFocusResult = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    remoteBridge.focusPhonePlayer { focused -> retryFocusResult.complete(focused) }
                    val refocused = try {
                        kotlinx.coroutines.withTimeoutOrNull(1200L) { retryFocusResult.await() } ?: false
                    } finally {
                        remoteBridge.clearPhonePlayerFocusResult()
                    }
                    Log.i("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_RETRY_FOCUS_RESULT focused=$refocused cycle=$playbackCycle")
                    if (refocused && playbackCycle == phonePlaybackCycle && !latestPhoneFullscreenActive) {
                        val retryHandled = try { dispatchShortcut() } catch (_: Exception) { false }
                        Log.i("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_RETRY_SENT key=F handled=$retryHandled cycle=$playbackCycle")
                        kotlinx.coroutines.delay(500)
                    } else {
                        val reason = when {
                            playbackCycle != phonePlaybackCycle -> "PLAYBACK_CYCLE_CHANGED"
                            latestPhoneFullscreenActive -> "ALREADY_FULLSCREEN"
                            else -> "PLAYER_FRAME_NOT_FOCUSED"
                        }
                        Log.w("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_RETRY_SKIPPED reason=$reason cycle=$playbackCycle")
                    }
                }
                Log.i("JA_PLAYER_LAYOUT", "PHONE_FULLSCREEN_VERIFY fullscreen=${latestPhoneFullscreenActive} cycle=$playbackCycle")
            }
            kotlinx.coroutines.delay(250)
            remoteBridge.fitPhonePlayer()
        }
    }
    var lastFatalEvent by remember(url, reload) { mutableStateOf<String?>(null) }
    var status by remember(url, reload) { mutableStateOf("Initializing Firefox/Gecko engine…") }
    var adBlockerStatus by remember(url, reload) { mutableStateOf("Checking ${JaGeckoAdBlockers.label(adBlockerMode)}…") }
    var blockedWindows by remember(url, reload) { mutableIntStateOf(0) }
    var blockedPopupRequests by remember(url, reload) { mutableIntStateOf(0) }
    var blockedJsDialogs by remember(url, reload) { mutableIntStateOf(0) }
    var blockedInPageOverlays by remember(url, reload) { mutableIntStateOf(0) }
    var blockedAdFrames by remember(url, reload) { mutableIntStateOf(0) }
    var overlayGuardFrames by remember(url, reload) { mutableIntStateOf(0) }
    var pageStarts by remember(url, reload) { mutableIntStateOf(0) }
    var blockedRedirects by remember(url, reload) { mutableIntStateOf(0) }
    var lastBlockedHost by remember(url, reload) { mutableStateOf("none") }
    var lastPageHost by remember(url, reload) { mutableStateOf(Uri.parse(url).host ?: "unknown") }
    var restoreCount by remember(url, reload) { mutableIntStateOf(0) }
    // Gecko's onLoadError can report the redirected player document rather
    // than the original embed URL. Track the last top-level navigation so a
    // real browser error page is not mistaken for a harmless ad failure.
    var lastTopLevelUrl by remember(url, reload) { mutableStateOf(url) }
    var fatalSent by remember(url, reload) { mutableStateOf(false) }
    // A top-level page can keep loading trackers or other resources even when
    // the embedded media is viable. A PageStop deadline alone must not mark the
    // source as dead. MainActivity already owns a separate 45-second watchdog
    // for genuinely unconfirmed video starts and handles source fallback.
    val loadWatchdogHandler = remember(url, reload) { Handler(Looper.getMainLooper()) }
    val loadWatchdogTask = remember(url, reload) { arrayOfNulls<Runnable>(1) }
    var pageNavigationPending by remember(url, reload) { mutableStateOf(false) }
    fun cancelNavigationWatchdog() {
        loadWatchdogTask[0]?.let { loadWatchdogHandler.removeCallbacks(it) }
        loadWatchdogTask[0] = null
        pageNavigationPending = false
    }
    fun reportFatalOnce(reason: String, detail: String) {
        if (fatalSent || videoStarted) {
            Log.d("JA_SOURCES", "FAILURE_IGNORED reason=$reason started=$videoStarted already=$fatalSent")
            return
        }
        fatalSent = true
        cancelNavigationWatchdog()
        lastFatalEvent = detail
        Log.w("JA_SOURCES", "EMBED_FATAL reason=$reason detail=$detail")
        latestOnFatalError(reason)
    }
    overlayGuard.onFrameReady = { overlayGuardFrames++ }
    overlayGuard.onBlocked = { event, _ ->
        if (event == "AD_FRAME_BLOCKED") blockedAdFrames++ else blockedInPageOverlays++
    }
    val confirmMediaStarted: () -> Unit = {
        if (!videoStarted) {
        cancelNavigationWatchdog()
        videoStarted = true
        // Fallback for page players that do not create a Gecko MediaSession.
        if (isPhoneScreen && phonePlaybackCycle == 0) phonePlaybackCycle++
        // Title banners are separate from JW control bars. Request hiding
        // only after the real player reports VIDEO_STARTED on Android TV.
        if (isTelevision) {
            remoteBridge.send("hideTitleChrome")
            Log.i("JA_TV_BRIDGE", "TITLE_CHROME_HIDE_REQUESTED")
        }
        latestOnMediaStarted()
        }
    }
    sourceStatusBridge.onStarted = {
        confirmMediaStarted()
        if (isTelevision) remoteBridge.replayConfirmedStatistics(sourceStatusBridge.confirmedDocumentUrl)
    }
    vidFastBridge?.onStarted = confirmMediaStarted
    sourceStatusBridge.onUnavailable = { reason ->
        reportFatalOnce(reason, "Media unavailable: ${reason.take(72)}")
    }
    val playerDisposed = remember(url, reload) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val startupHandler = remember(url, reload) { Handler(Looper.getMainLooper()) }
    val startupGate = remember(url, reload) { arrayOfNulls<JaStartupBarrier>(1) }
    val session = remember(url, reload) {
        GeckoSession().apply {
            // GeckoView can observe actual media playback even when the
            // source-status script cannot access a nested iframe's <video>.
            // Treat this as media activity, NOT confirmed title availability.
            // Keep explicit error detection / VidFast fallback unchanged.
            setMediaSessionDelegate(object : MediaSession.Delegate {
                override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                    geckoMediaActive = true
                    phonePlaybackCycle++
                    cancelNavigationWatchdog()
                    Log.i("JA_SOURCES", "GECKO_MEDIA_PLAY host=${Uri.parse(url).host}")
                    latestOnMediaActivity()
                }
                override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                    geckoMediaActive = false
                    Log.i("JA_SOURCES", "GECKO_MEDIA_PAUSE host=${Uri.parse(url).host}")
                }
            })
            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                    phoneFullscreenActive = fullScreen
                    Log.i("JA_PLAYER_LAYOUT", "GECKO_FULLSCREEN_STATE fullScreen=$fullScreen")
                }
            }
            // These are native JavaScript dialogs from embedded iframe content,
            // not new browser windows. The existing onNewSession/new-window
            // guard cannot prevent alert() and confirm() from blocking video.
            promptDelegate = object : GeckoSession.PromptDelegate {
                override fun onAlertPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.AlertPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                    // Playback web pages do not need blocking JavaScript alert,
                    // confirm, or text dialogs. Video controls remain untouched;
                    // permissions, choices, and authentication are separate APIs.
                    blockedJsDialogs++
                    Log.w("JA_GECKO", "PLAYER_JS_ALERT_BLOCKED count=$blockedJsDialogs title=${prompt.title}")
                    // alert() has no negative button. Dismiss releases JS without
                    // granting any permission or clicking an advertisement.
                    return GeckoResult.fromValue(prompt.dismiss())
                }

                override fun onButtonPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.ButtonPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                    // Playback web pages do not need blocking JavaScript alert,
                    // confirm, or text dialogs. Video controls remain untouched;
                    // permissions, choices, and authentication are separate APIs.
                    blockedJsDialogs++
                    Log.w("JA_GECKO", "PLAYER_JS_CONFIRM_BLOCKED count=$blockedJsDialogs title=${prompt.title}")
                    // dismiss() means Cancel/false for confirm(), never OK/true.
                    return GeckoResult.fromValue(prompt.dismiss())
                }

                override fun onTextPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.TextPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                    // Playback web pages do not need blocking JavaScript alert,
                    // confirm, or text dialogs. Video controls remain untouched;
                    // permissions, choices, and authentication are separate APIs.
                    blockedJsDialogs++
                    Log.w("JA_GECKO", "PLAYER_JS_TEXT_PROMPT_BLOCKED count=$blockedJsDialogs title=${prompt.title}")
                    return GeckoResult.fromValue(prompt.dismiss())
                }

                override fun onPopupPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.PopupPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                    // This playback-only GeckoSession intentionally has no child
                    // windows. Reject popup requests explicitly as well as the
                    // already-existing NavigationDelegate.onNewSession guard.
                    blockedPopupRequests++
                    val host = Uri.parse(prompt.targetUri.orEmpty()).host ?: "unknown"
                    Log.w("JA_GECKO", "PLAYER_POPUP_REQUEST_BLOCKED count=$blockedPopupRequests host=$host")
                    return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))
                }
            }
            // GeckoView uses per-site autoplay permissions, not
            // GeckoRuntimeSettings.Builder.autoplayDefault() (removed in v75).
            // Only grant autoplay; do not grant camera, mic or other permissions.
            permissionDelegate = object : GeckoSession.PermissionDelegate {
                override fun onContentPermissionRequest(
                    session: GeckoSession,
                    perm: GeckoSession.PermissionDelegate.ContentPermission
                ): GeckoResult<Int>? {
                    return when (perm.permission) {
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> {
                            Log.i("JA_GECKO", "Autoplay allowed for ${android.net.Uri.parse(perm.uri).host}")
                            GeckoResult.fromValue(
                                GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                            )
                        }
                        else -> null // Leave all other permission requests to GeckoView.
                    }
                }
            }
            navigationDelegate = object : GeckoSession.NavigationDelegate {
                // onLoadRequest handles top-level loads; subframe loads and media
                // requests are NOT blocked by this callback.
                // GeckoView: AllowOrDeny is org.mozilla.geckoview.AllowOrDeny,
                // and LoadRequest does not expose an isTopLevel property.
                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny>? {
                    val originalHost = Uri.parse(url).host?.lowercase()?.trimEnd('.')
                    val targetUri = Uri.parse(request.uri)
                    val targetHost = targetUri.host?.lowercase()?.trimEnd('.')
                    val scheme = targetUri.scheme?.lowercase()
                    val sameHost = originalHost != null && targetHost != null &&
                        (targetHost == originalHost || targetHost.endsWith(".$originalHost"))

                    // Keep the selected episode in the top-level player.
                    // Allow app-originated original-URL loads and same-site paths;
                    // reject navigation to unrelated hosts or unsafe schemes.
                    val allowed = sameHost && (scheme == "https" || scheme == "http")
                    if (!allowed) {
                        blockedRedirects++
                        lastBlockedHost = targetHost ?: (scheme ?: "unknown")
                        if ((request.isRedirect || !request.hasUserGesture) &&
                                targetHost != null && scheme == "https") {
                            // Save only the attempted top-level navigation;
                            // the domain ledger validates path/host before use.
                            latestOnTopLevelRedirect(request.uri)
                        }
                        Log.w("JA_GECKO", "Blocked top-level navigation #$blockedRedirects " +
                            "from=$originalHost to=$lastBlockedHost " +
                            "gesture=${request.hasUserGesture} redirect=${request.isRedirect}")
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    if (request.isRedirect) {
                        Log.i("JA_GECKO", "TOP_LEVEL_REDIRECT_ALLOWED host=$targetHost original=$originalHost")
                    }
                    return null // GeckoView continues normally.
                }
                override fun onLoadError(
                    session: GeckoSession,
                    uri: String?,
                    error: WebRequestError
                ): GeckoResult<String>? {
                    // JA previously compared ONLY with the original embed URL.
                    // When an embed redirects to a secondary player (observed:
                    // vidspark.to), a Gecko neterror for that document was
                    // ignored and the app remained on Secure Connection Failed.
                    // Compare the last actual top-level URL as well. Never
                    // interpret arbitrary tracker/subresource errors as fatal.
                    val failedUrl = uri.orEmpty()
                    val failedHost = Uri.parse(failedUrl).host?.lowercase()?.trimEnd('.')
                    val selectedHost = Uri.parse(url).host?.lowercase()?.trimEnd('.')
                    val activeHost = Uri.parse(lastTopLevelUrl).host?.lowercase()?.trimEnd('.')
                    val selectedDocument = failedUrl.isNotBlank() &&
                        failedUrl.substringBefore('?').substringBefore('#') ==
                        url.substringBefore('?').substringBefore('#')
                    val foregroundDocument = failedUrl.isNotBlank() &&
                        failedUrl.substringBefore('#') == lastTopLevelUrl.substringBefore('#')
                    // The observed host is an embedded *player*, not a random
                    // ad host; only definitive network/TLS failures qualify.
                    val playerConnectionError = failedHost == "vidspark.to" &&
                        (error.category == WebRequestError.ERROR_CATEGORY_NETWORK ||
                            error.category == WebRequestError.ERROR_CATEGORY_SECURITY)
                    val actionable = selectedDocument || foregroundDocument || playerConnectionError
                    Log.w("JA_SOURCES", "GECKO_LOAD_ERROR host=$failedHost selected=$selectedHost " +
                        "foreground=$activeHost code=${error.code} category=${error.category} " +
                        "actionable=$actionable started=$videoStarted")
                    if (actionable) {
                        reportFatalOnce(
                            "GECKO_CONNECTION_ERROR",
                            "Connection failed: ${failedHost ?: "unknown"} (code ${error.code})"
                        )
                    }
                    return null
                }
                override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                    blockedWindows++
                    Log.w("JA_GECKO", "Rejected secondary window #$blockedWindows (uri host=${android.net.Uri.parse(uri).host})")
                    return null // No child session: reject secondary window.
                }
            }
            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    Log.d("JA_SOURCES", "PAGE_LOAD_PROGRESS percent=$progress blocker=$adBlockerMode")
                }
                override fun onPageStart(session: GeckoSession, url: String) {
                    pageStarts++
                    lastTopLevelUrl = url
                    lastPageHost = android.net.Uri.parse(url).host ?: "unknown"
                    status = "Loading: $lastPageHost"
                    Log.i("JA_SOURCES", "TOP_LEVEL_PAGE_START host=$lastPageHost")
                    cancelNavigationWatchdog()
                    if (url.startsWith("https://", ignoreCase = true) ||
                        url.startsWith("http://", ignoreCase = true)) {
                        pageNavigationPending = true
                        val stalledHost = lastPageHost
                        val task = Runnable {
                            loadWatchdogTask[0] = null
                            if (pageNavigationPending && !fatalSent && !videoStarted && !geckoMediaActive) {
                                // Diagnostic only: do NOT discard a working
                                // stream because a page failed to fire PageStop.
                                // The MainActivity video-start watchdog remains
                                // responsible for unconfirmed-playback fallback.
                                Log.w("JA_SOURCES", "EMBED_NAVIGATION_STILL_LOADING host=$stalledHost " +
                                    "elapsedMs=30000 pageStop=false mediaStarted=false " +
                                    "action=WAIT_FOR_VIDEO_START_WATCHDOG")
                            }
                        }
                        loadWatchdogTask[0] = task
                        loadWatchdogHandler.postDelayed(task, 30_000L)
                    }
                }
                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    cancelNavigationWatchdog()
                    status = if (success) "Page loaded (video playback not confirmed)" else "Page load failed"
                    if (!success) {
                        Log.w("JA_SOURCES", "TOP_LEVEL_PAGE_STOP_FAILED host=$lastPageHost")
                        reportFatalOnce("EMBED_PAGE_LOAD_FAILED", "Embed page failed to load: $lastPageHost")
                    }
                }
            }
            try {
                val runtime = JaGeckoRuntime.get(context)
                open(runtime)
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val gateStages = mutableListOf("extensions", "blocker", "monitors")
                if (exoHandoffBridge != null) gateStages += "handoff"
                val gate = JaStartupBarrier(object : JaStartupBarrier.Listener {
                    override fun onReady() {
                        startupHandler.removeCallbacksAndMessages(null)
                        if (playerDisposed.get()) return
                        Log.i("JA_STARTUP", "PLAYER_READY elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                        try {
                            embedLoadWasRequested = true
                            latestOnEmbedLoadRequested()
                            loadUri(url)
                        } catch (error: Exception) {
                            Log.e("JA_STARTUP", "PLAYER_LOAD_FAILED", error)
                            reportFatalOnce("INITIALIZATION_FAILED", "The player page could not open")
                        }
                    }
                    override fun onFailure(stage: String, reason: String) {
                        startupHandler.removeCallbacksAndMessages(null)
                        if (playerDisposed.get()) return
                        Log.w("JA_STARTUP", "PLAYER_SETUP_FAILED stage=$stage reason=$reason " +
                            "elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                        reportFatalOnce("INITIALIZATION_FAILED", "Player setup failed at $stage")
                    }
                }, *gateStages.toTypedArray())
                startupGate[0] = gate
                Log.i("JA_STARTUP", "PLAYER_PREPARING mode=$adBlockerMode")
                // A timeout offers recovery. It NEVER starts the page while a
                // runtime-wide installation is still modifying the engine.
                startupHandler.postDelayed({
                    gate.fail("deadline", "Setup did not finish; pending=${gate.pendingStages()}")
                }, 90_000L)
                prepareJaPlayerExtensions(runtime, exoHandoffBridge != null) { ready ->
                    if (!playerDisposed.get() && !gate.isTerminal()) {
                        if (!ready) gate.fail("extensions", "Built-in extension setup failed")
                        else {
                            gate.complete("extensions")
                            remoteBridge.attach(runtime, this) { remoteReady ->
                                if (!playerDisposed.get() && !gate.isTerminal()) {
                                    if (!remoteReady) gate.fail("remote", "Remote delegate setup failed")
                                    else overlayGuard.attach(runtime, this, overlayGuardEnabled,
                                        BuildConfig.JA_EXO_HANDOFF_ENABLED) { guardReady ->
                                        if (!playerDisposed.get() && !gate.isTerminal()) {
                                            if (!guardReady) gate.fail("overlay", "Overlay delegate setup failed")
                                            else sourceStatusBridge.attach(runtime, this) { statusReady ->
                                                if (!playerDisposed.get() && !gate.isTerminal()) {
                                                    if (statusReady) {
                                                        val completeMonitors: () -> Unit = {
                                                            if (vidFastBridge == null) {
                                                                Log.i("JA_STARTUP", "PLAYER_MONITORS_READY")
                                                                gate.complete("monitors")
                                                            } else vidFastBridge.attach(runtime,this,::installedOnce) { apiReady ->
                                                                if (!playerDisposed.get() && !gate.isTerminal()) {
                                                                    Log.i("JA_VIDFAST","OPTIONAL_API_READY ready=$apiReady")
                                                                    gate.complete("monitors")
                                                                }
                                                            }
                                                        }
                                                        if (exoHandoffBridge == null) completeMonitors()
                                                        else exoHandoffBridge.attach(runtime, this) { handoffReady ->
                                                            if (!playerDisposed.get() && !gate.isTerminal()) {
                                                                Log.i("JA_EXO_HANDOFF", "SESSION_CAPTURE_READY_RESULT ready=$handoffReady")
                                                                // The diagnostic handoff is optional; it must not block Gecko playback.
                                                                gate.complete("handoff")
                                                                completeMonitors()
                                                            }
                                                        }
                                                    } else gate.fail("status", "Status delegate setup failed")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                JaGeckoAdBlockers.prepare(runtime, adBlockerMode) { result ->
                    if (!playerDisposed.get() && !gate.isTerminal()) {
                        adBlockerStatus = result
                        if (result.startsWith("Started:") || result.startsWith("Off:")) {
                            Log.i("JA_STARTUP", "PLAYER_BLOCKER_READY elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                            gate.complete("blocker")
                        } else gate.fail("blocker", result)
                    }
                }
            } catch (e: Exception) {
                status = "GeckoView failed to initialize: ${e.message}"
                reportFatalOnce("INITIALIZATION_FAILED", "The browser engine could not initialize")
                Log.e("JA_GECKO", "GeckoView initialization failure", e)
            }
        }
    }
    geckoSessionForHandoff.set(session)
    DisposableEffect(session) {
        onDispose {
            playerDisposed.set(true)
            startupGate[0]?.cancel()
            startupGate[0] = null
            startupHandler.removeCallbacksAndMessages(null)
            cancelNavigationWatchdog()
            phoneFullscreenKeyDispatcher.set(null)
            remoteBridge.clear()
            sourceStatusBridge.clear()
            exoHandoffBridge?.clear()
            vidFastBridge?.clear()
            overlayGuard.clear()
            try { session.close() } catch (_: Exception) {}
        }
    }
    Box(Modifier.fillMaxSize()) {
        // Recreate the VIEW whenever the GeckoSession changes. AndroidView.update
        // alone can swap sessions but cannot update the remoteBridge captured by
        // factory's anonymous GeckoView key handler.
            if (exoPlayback == null || (deferGeckoHandoff && !exoFirstFrameRendered)) key(session) {
        AndroidView(
            // Use the whole fullscreen area. Reserving a 32dp bottom gutter on
            // phones cropped NTV video and left a black strip on screen.
            modifier = Modifier.fillMaxSize(),
            factory = {
                object : GeckoView(it) {
                    // The web player may auto-hide its toolbar even while native
                    // control mode is still set. Time out *both* sides together
                    // so OK returns to Play/Pause instead of clicking stale Mute.
                    private var controlsIdleTask: Runnable? = null
                    private fun clearControlsIdleTask() {
                        controlsIdleTask?.let { removeCallbacks(it) }
                        controlsIdleTask = null
                    }
                    private fun armControlsIdleTask() {
                        clearControlsIdleTask()
                        val task = Runnable {
                            controlsIdleTask = null
                            if (webControlMode) {
                                webControlMode = false
                                Log.i("JA_TV_REMOTE", "CONTROL_MODE_IDLE_TIMEOUT")
                                remoteBridge.send("controlsClose")
                            }
                        }
                        controlsIdleTask = task
                        postDelayed(task, 20000L)
                    }
                    fun dispatchPhoneFullscreenShortcut(): Boolean {
                        if (!isAttachedToWindow) return false
                        requestFocus()
                        val downTime = android.os.SystemClock.uptimeMillis()
                        val down = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0)
                        val up = KeyEvent(downTime, downTime + 1L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F, 0)
                        val downHandled = dispatchKeyEvent(down)
                        val upHandled = dispatchKeyEvent(up)
                        return downHandled || upHandled
                    }
                    override fun onDetachedFromWindow() {
                        Log.i("JA_PLAYER_SWITCH", "GECKO_VIEW_DETACHED session=${System.identityHashCode(session)} " +
                            "exoAttached=${exoPlayback != null} sessionClosed=$geckoSessionClosed " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        clearControlsIdleTask()
                        phoneFullscreenKeyDispatcher.set(null)
                        super.onDetachedFromWindow()
                    }
                    override fun onAttachedToWindow() {
                        super.onAttachedToWindow()
                        Log.i("JA_PLAYER_SWITCH", "GECKO_VIEW_ATTACHED session=${System.identityHashCode(session)} " +
                            "exoAttached=${exoPlayback != null} sessionClosed=$geckoSessionClosed " +
                            "hasFocus=${hasFocus()} windowFocus=${hasWindowFocus()} " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                    }
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            Log.i("JA_PLAYER_SWITCH", "KEY_TARGET=gecko key=DOWN webControlMode=$webControlMode " +
                                "exoAttached=${exoPlayback != null} sessionClosed=$geckoSessionClosed " +
                                "hasFocus=${hasFocus()} windowFocus=${hasWindowFocus()} " +
                                "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        }
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            // Down enters iframe control-navigation mode. Back first exits that mode.
                            // Normal mode retains the verified v1.0.5 OK and +/-10s actions.
                            val action = if (webControlMode) when (event.keyCode) {
                                KeyEvent.KEYCODE_DPAD_LEFT -> "controlsPrev"
                                KeyEvent.KEYCODE_DPAD_RIGHT -> "controlsNext"
                                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                                KeyEvent.KEYCODE_NUMPAD_ENTER -> "controlsSelect"
                                KeyEvent.KEYCODE_DPAD_UP -> "controlsUp"
                                KeyEvent.KEYCODE_DPAD_DOWN -> "controlsDown"
                                KeyEvent.KEYCODE_BACK -> "controlsClose"
                                else -> null
                            } else when (event.keyCode) {
                                KeyEvent.KEYCODE_DPAD_DOWN -> "controlsOpen"
                                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                                KeyEvent.KEYCODE_NUMPAD_ENTER,
                                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "toggle"
                                KeyEvent.KEYCODE_DPAD_LEFT,
                                KeyEvent.KEYCODE_MEDIA_REWIND -> "back10"
                                KeyEvent.KEYCODE_DPAD_RIGHT,
                                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "forward10"
                                else -> null
                            }
                            if (action != null) {
                                if (action == "controlsOpen") webControlMode = true
                                if (action == "controlsClose") {
                                    webControlMode = false
                                    clearControlsIdleTask()
                                } else if (webControlMode) {
                                    // Refresh on each menu/timeline navigation or selection.
                                    armControlsIdleTask()
                                }
                                Log.i("JA_TV_REMOTE", "keyCode=${event.keyCode} action=$action focus=${hasFocus()}")
                                if (vidFastBridge?.send(action) != true) remoteBridge.send(action)
                                return true
                            }
                        }
                        // Keep Back and other keys under GeckoView/Android control.
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    // Gecko handles its own remote focus. Suppress Android's
                    // automatic whole-view focus rectangle over the video.
                    defaultFocusHighlightEnabled = false
                    setSession(session)
                    phoneFullscreenKeyDispatcher.set { dispatchPhoneFullscreenShortcut() }
                    post { Log.i("JA_PERF", "GeckoView window hardware acceleration: $isHardwareAccelerated") }
                    requestFocus()
                    Log.i("JA_TV_BRIDGE", "REMOTE_VIEW_BOUND bridge=${System.identityHashCode(remoteBridge)} session=${System.identityHashCode(session)}")
                }
            },
            update = { view -> if (view.session !== session) view.setSession(session) }
        )
        }
        if (exoPlayback != null) {
            JaLivePresentation(fullscreen = exoFullscreenPresentation && (!deferGeckoHandoff || exoFirstFrameRendered), onClose = onClose) {
              Box(if (deferGeckoHandoff && !exoFirstFrameRendered) Modifier.fillMaxSize() else Modifier.fillMaxSize().background(Color.Black)) {
               AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext -> withJaMoviePlayerAttributes(viewContext, exoFullscreenPresentation) { attrs -> object : PlayerView(viewContext, attrs) {
                    private val observedSurfaceHolderCallback = object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = logVideoSurface("surface-created")
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            logVideoSurface("surface-changed format=$format size=${width}x$height")
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) = logVideoSurface("surface-destroyed")
                    }

                    private fun videoSurfaceState(): String {
                        val surface = videoSurfaceView
                        return when (surface) {
                            is SurfaceView -> "surfaceType=SurfaceView surfaceValid=${surface.holder.surface.isValid} " +
                                "surfaceSize=${surface.width}x${surface.height} surfaceVisible=${surface.visibility == View.VISIBLE} " +
                                "surfaceShown=${surface.isShown} surfaceAlpha=${surface.alpha}"
                            is TextureView -> "surfaceType=TextureView available=${surface.isAvailable} " +
                                "surfaceSize=${surface.width}x${surface.height} surfaceVisible=${surface.visibility == View.VISIBLE} " +
                                "surfaceShown=${surface.isShown} surfaceAlpha=${surface.alpha}"
                            null -> "surfaceType=none"
                            else -> "surfaceType=${surface.javaClass.simpleName} surfaceSize=${surface.width}x${surface.height} " +
                                "surfaceVisible=${surface.visibility == View.VISIBLE} surfaceShown=${surface.isShown}"
                        }
                    }

                    private fun logVideoSurface(event: String) {
                        Log.i("JA_PLAYER_SWITCH", "EXO_VIDEO_SURFACE event=$event state=${player?.playbackState} " +
                            "playing=${player?.isPlaying} viewSize=${width}x$height " +
                            "windowFocus=${hasWindowFocus()} ${videoSurfaceState()} " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                    }

                    override fun onAttachedToWindow() {
                        super.onAttachedToWindow()
                        Log.i("JA_PLAYER_SWITCH", "EXO_VIEW_ATTACHED state=${player?.playbackState} " +
                            "playing=${player?.isPlaying} hasFocus=${hasFocus()} windowFocus=${hasWindowFocus()} " +
                            "geckoSessionClosed=$geckoSessionClosed viewSize=${width}x$height ${videoSurfaceState()} " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        (videoSurfaceView as? SurfaceView)?.holder?.addCallback(observedSurfaceHolderCallback)
                        post { logVideoSurface("view-attached-post") }
                    }
                    override fun onDetachedFromWindow() {
                        Log.i("JA_PLAYER_SWITCH", "EXO_VIEW_DETACHED state=${player?.playbackState} " +
                            "playing=${player?.isPlaying} hasFocus=${hasFocus()} windowFocus=${hasWindowFocus()} " +
                            "geckoSessionClosed=$geckoSessionClosed viewSize=${width}x$height ${videoSurfaceState()} " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        (videoSurfaceView as? SurfaceView)?.holder?.removeCallback(observedSurfaceHolderCallback)
                        super.onDetachedFromWindow()
                    }
                    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                        super.onWindowFocusChanged(hasWindowFocus)
                        logVideoSurface("window-focus=$hasWindowFocus")
                    }
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) logVideoSurface("touch-down")
                        return super.dispatchTouchEvent(event)
                    }
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        val trackDown = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
                        if (trackDown) Log.i("JA_PLAYER_SWITCH", "KEY_TARGET=exo key=DOWN " +
                            "state=${player?.playbackState} playing=${player?.isPlaying} " +
                            "hasFocus=${hasFocus()} windowFocus=${hasWindowFocus()} " +
                            "geckoSessionClosed=$geckoSessionClosed " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        val handled = super.dispatchKeyEvent(event)
                        if (trackDown) Log.i("JA_PLAYER_SWITCH", "KEY_RESULT=exo key=DOWN handled=$handled " +
                            "controllerConfigured=true " +
                            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
                        return handled
                    }
                }.apply {
                    resizeMode = exoResizeMode.toMedia3ResizeMode()
                    // Use black for letterbox and shutter areas around the source frame.
                    setBackgroundColor(android.graphics.Color.BLACK)
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    exoPlayback?.player?.let { configureJaExoControls(it, subtitleRequest = subtitleRequest) }
                    setJaControllerVisibilityListener { exoControlsVisible = it }
                    hideController()
                } } },
                update = {
                    it.alpha = if (deferGeckoHandoff && !exoFirstFrameRendered) 0f else 1f
                    exoPlayback?.player?.let { activePlayer ->
                        it.configureJaExoControls(activePlayer, subtitleRequest = subtitleRequest)
                        it.resizeMode = exoResizeMode.toMedia3ResizeMode()
                        it.setJaControllerVisibilityListener { exoControlsVisible = it }
                        it.setJaExoAction(R.id.ja_exo_provider, R.drawable.ic_ja_player_provider,
                            "Playback sources", visible = showProviderButton, onClick = onOpenProviders)
                        it.setJaExoAction(R.id.ja_exo_guide, R.drawable.ic_ja_player_guide,
                            "Open guide", visible = showGuideButton, onClick = onOpenGuide)
                        it.setJaExoAction(R.id.ja_exo_channel_previous,R.drawable.ic_ja_player_channel_previous,
                            "Previous channel",visible=showGuideButton,
                            anchorId=R.id.ja_exo_forward,insertAfterAnchor=true,onClick=onPreviousChannel)
                        it.setJaExoAction(R.id.ja_exo_channel_next,R.drawable.ic_ja_player_channel_next,
                            "Next channel",visible=showGuideButton,
                            anchorId=R.id.ja_exo_channel_previous,insertAfterAnchor=true,onClick=onNextChannel)
                        it.setJaExoAction(R.id.ja_exo_audio,R.drawable.ic_ja_player_audio,"Audio tracks") {
                            it.showJaTrackPicker(activePlayer, androidx.media3.common.C.TRACK_TYPE_AUDIO, R.id.ja_exo_audio)
                        }
                        it.setJaExoAction(R.id.ja_exo_mute,
                            if(exoMuted)R.drawable.ic_ja_player_volume_off else R.drawable.ic_ja_player_volume,
                            if(exoMuted)"Unmute" else "Mute") {
                            exoMuted=!exoMuted
                            activePlayer.volume=if(exoMuted)0f else 1f
                        }
                        it.setJaExoAction(R.id.ja_exo_favorite,
                            if (isFavorite) R.drawable.ic_ja_player_favorite_on else R.drawable.ic_ja_player_favorite,
                            if (isFavorite) "Remove from favorites" else "Add to favorites",
                            onClick = onToggleFavorite)
                        it.setJaExoAction(R.id.ja_exo_fullscreen_exit,R.drawable.ic_ja_player_fullscreen_exit,
                            "Exit fullscreen",onClick=onClose)
                        it.setJaExoAction(R.id.ja_exo_resize,R.drawable.ic_ja_player_display,
                            "Picture size: ${exoResizeMode.label}") { it.cycleJaPictureSize(exoResizeMode, onExoResizeModeSelected) }
                        val providerOrGuide = if (showGuideButton) R.id.ja_exo_guide else R.id.ja_exo_provider
                        it.arrangeJaExoActionsInOrder(listOf(
                            R.id.ja_exo_captions,
                            R.id.ja_exo_favorite,
                            R.id.ja_exo_mute,
                            providerOrGuide,
                            R.id.ja_exo_resize,
                            R.id.ja_exo_fullscreen_exit,
                            R.id.ja_exo_audio,
                            androidx.media3.ui.R.id.exo_settings
                        ))
                    }
                },
                onRelease = {
                    it.player = null
                    it.keepScreenOn = false
                }
               )
               if (!exoCandidateScanExpired && !deferGeckoHandoff &&
                   !exoFirstFrameRendered) {
                   JaExoLoadingScreen(
                       media = loadingTitle,
                       details = loadingDetails,
                       player = exoPlayback?.player,
                       modifier = Modifier.fillMaxSize()
                   )
               }
               if (exoControlsVisible) JaExoPlayerHeader(
                   title = loadingTitle?.title ?: diagnosticsLabel.ifBlank { "Live stream" },
                   modifier = Modifier.align(Alignment.TopStart)
               )
              }
            }
        }
        // Keep the title backdrop over the initial Gecko source page while the
        // built-in AutoStart script and Exo candidate capture work underneath.
        // The Exo presentation above owns its own overlay once a candidate is
        // attached because it lives in a separate fullscreen window.
        if (exoPlayback == null && enableExoHandoff && !exoCandidateScanExpired &&
            !exoFirstFrameRendered && !(deferGeckoHandoff && geckoMediaActive)) {
            JaExoLoadingScreen(
                media = loadingTitle,
                details = loadingDetails,
                player = null,
                modifier = Modifier.fillMaxSize()
            )
        }
        // A read-only diagnostics overlay. No WebExtension, touch simulation,
        // input interception or changes to the verified remote control bridge.
        if (showDiagnostics) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 8.dp, top = 58.dp)
                    .widthIn(max = 330.dp)
                    .background(Color.Black.copy(alpha = 0.80f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text("JA Player Diagnostics", color = Color(0xFFE5A43B), fontSize = 12.sp)
                Text("Provider: $diagnosticsLabel", color = Color.White, fontSize = 11.sp, maxLines = 1)
                Text("Ad block: $adBlockerStatus", color = Color.LightGray, fontSize = 11.sp, maxLines = 2)
                Text("Host: $lastPageHost", color = Color.White, fontSize = 11.sp, maxLines = 1)
                Text("Page: $status", color = Color.White, fontSize = 11.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                val media = when {
                    videoStarted -> "Video start detected"
                    geckoMediaActive -> "Gecko media active (not title-confirmed)"
                    else -> "No video-start signal yet"
                }
                Text("Media: $media", color = Color.White, fontSize = 11.sp, maxLines = 2)
                Text("Remote: ${if (webControlMode) "Controls navigation" else "Play/seek mode"}",
                    color = Color.White, fontSize = 11.sp)
                Text("Page loads: $pageStarts | Popups blocked: ${blockedWindows + blockedPopupRequests}",
                    color = Color.LightGray, fontSize = 11.sp)
                Text("JS dialogs blocked: $blockedJsDialogs",
                    color = Color.LightGray, fontSize = 11.sp)
                Text("In-page overlays blocked: $blockedInPageOverlays | Ad frames: $blockedAdFrames",
                    color = Color.LightGray, fontSize = 11.sp, maxLines = 1)
                Text("Overlay guard frames: $overlayGuardFrames", color = Color.LightGray, fontSize = 11.sp)
                Text("Redirects blocked: $blockedRedirects" +
                    (if (blockedRedirects > 0) " (last: $lastBlockedHost)" else ""),
                    color = Color.LightGray, fontSize = 11.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                lastFatalEvent?.let {
                    Text("Error: $it", color = Color(0xFFFFB8B8), fontSize = 11.sp, maxLines = 2)
                }
                handoffInspector?.let { JaHandoffInspectorPanel(it) }
            }
        }
        if (BuildConfig.JA_EXO_HANDOFF_ENABLED && enableExoHandoff &&
            (exoHandoffStatus.isNotBlank() || exoCandidateScanSlow) &&
            (exoPlayback == null || exoHandoffStatus.contains("fallback is off") || exoCandidateScanSlow)) {
            Column(horizontalAlignment = Alignment.End,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
                    .background(Color.Black.copy(alpha = 0.82f), RoundedCornerShape(8.dp)).padding(10.dp)) {
                Text(exoHandoffStatus.ifBlank { "Looking for a playable stream…" }, color = Color.White, fontSize = 12.sp)
                if (exoCandidateScanSlow && !exoFirstFrameRendered && !exoCandidateScanExpired) {
                    JaButton(onClick = {
                        Log.i("JA_EXO_HANDOFF", "EXO_LOADING_SCREEN_BYPASSED reason=user-selected-gecko-fallback")
                        exoCandidateScanExpired = true
                        exoCandidateScanSlow = false
                        exoPlayback = null
                        discoveryCandidate?.close()
                        discoveryCandidate = null
                        exoCandidate = null
                        exoCandidateSource = null
                        exoCandidateBridge = null
                        exoAutoHandoffAttempted = false
                        if (geckoSessionClosed) {
                            reload++
                        } else {
                            exoHandoffBridge?.resumeGeckoMedia()
                        }
                        exoHandoffStatus = "Continuing in GeckoView"
                    }, modifier = Modifier.focusRequester(continueGeckoFocusRequester)) {
                        Text("Continue in GeckoView")
                    }
                }
            }
        }
        // Preserve the optional original episode restore button.
        if (showRestore) Column(
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            horizontalAlignment = Alignment.End
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (showRestore) JaButton(onClick = {
                    restoreCount++
                    Log.i("JA_GECKO", "Restore episode #$restoreCount: $url")
                    status = "Restoring selected episode…"
                    // Reload the original selection inside the SAME GeckoSession.
                    session.loadUri(url)
                }) { Text("Restore Episode", fontSize = 12.sp) }
            }
        }
    }
}

