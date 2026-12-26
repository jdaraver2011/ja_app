package com.example.ja

import android.annotation.SuppressLint
import android.webkit.*
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

internal object JaMusicVisualization { val pcm = JaMusicPcm() }
/** Offline, fixed-origin renderer. Its only bridge exposes a 1024-sample waveform, never account data. */
internal class MusicWaveBridge(
    private val playbackActive: () -> Boolean = { JaMusicLabService.state.value.playing },
    private val compatibility: Boolean = false,
    private val television: Boolean = false,
    private val onGpuUnavailable: () -> Unit = {},
    private val onFrame: (Bitmap, String) -> Unit = { bitmap, _ -> bitmap.recycle() }
) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var closed = false
    @Volatile private var viewport = "0,0"
    @Volatile var active = true
    private var lastBitmapLog = 0L
    private var bitmapCount = 0
    private var lastBitmapCount = 0
    fun attachTo(webView: WebView) {
        webView.addJavascriptInterface(this, "JaWave")
    }
    fun updateViewport(width: Int, height: Int, density: Float) {
        if (width > 1 && height > 1 && density > 0)
            viewport = "${width / density},${height / density}"
    }
    @JavascriptInterface fun viewportSize(): String = viewport

    @JavascriptInterface fun ready(): Boolean = active && !closed && !pending.get()
    fun close() { closed = true; active = false }
    @JavascriptInterface fun present(data: String, preset: String) {
        if (closed || !active || data.length > 1024 * 1024 || !data.startsWith("data:image/jpeg;base64,") || !pending.compareAndSet(false, true)) return
        try {
            val bytes = Base64.decode(data.substringAfter(','), Base64.NO_WRAP)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..1280 || bounds.outHeight !in 1..720) { pending.set(false); return }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
            if (bitmap == null) { pending.set(false); return }
            main.post {
                try {
                    if (closed || !active) bitmap.recycle() else {
                        onFrame(bitmap, preset.take(160))
                        bitmapCount++
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastBitmapLog >= 5000) {
                            val previousBitmapLog = lastBitmapLog
                            lastBitmapLog = now
                            val fps = if (lastBitmapCount == 0) "startup" else java.lang.String.format(java.util.Locale.US, "%.1f", (bitmapCount - lastBitmapCount) * 1000.0 / (now - previousBitmapLog).coerceAtLeast(1))
                            lastBitmapCount = bitmapCount
                            android.util.Log.i("JA_MUSIC_VIS", "NATIVE_BITMAP frames=$bitmapCount fps=$fps width=${bitmap.width} height=${bitmap.height}")
                        }
                    }
                } finally { pending.set(false) }
            }
        } catch (_: Exception) {
            pending.set(false)
            android.util.Log.w("JA_MUSIC_VIS", "NATIVE_BITMAP_DECODE_FAILED")
        }
    }
    private var lastReport = 0L
    @JavascriptInterface fun report(code: String, frames: Int, peak: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastReport < 4000 && code == "FRAME") return
        lastReport = now
        val safe = code.take(60).replace(Regex("[^A-Za-z0-9_:-]"), "_")
        android.util.Log.i("JA_MUSIC_VIS", "WEB_$safe frames=$frames jsPeak=$peak ${JaMusicVisualization.pcm.diagnostic(now)}")
    }
    @JavascriptInterface fun samples(): String = JaMusicVisualization.pcm.snapshotStereo(SystemClock.elapsedRealtime())
    @JavascriptInterface fun samplesPacked(): String = Base64.encodeToString(
        JaMusicVisualization.pcm.snapshotStereoPacked(SystemClock.elapsedRealtime()), Base64.NO_WRAP)
    @JavascriptInterface fun presentationMode(): String = if (compatibility) "compat" else "gpu"
    @JavascriptInterface fun isTelevision(): Boolean = television
    @JavascriptInterface fun webGpuUnavailable() {
        if (!closed) main.post {
            if (!closed) {
                android.util.Log.w("JA_MUSIC_VIS", "WEBGPU_UNAVAILABLE using Butterchurn")
                onGpuUnavailable()
            }
        }
    }
    @JavascriptInterface fun isPlaying(): Boolean = playbackActive()
}
@Composable
internal fun JaMusicVisualizer(onBack: () -> Unit) {
    JaMusicVisualizer(playbackActive = { JaMusicLabService.state.value.playing }, onBack = onBack)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun JaMusicVisualizer(playbackActive: () -> Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val television = (configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) ==
        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by JaMusicLabService.state.collectAsState()
    var nativePreset by remember { mutableStateOf("") }
    val renderPreferences = remember(context) {
        context.getSharedPreferences("ja_music_visualizer", android.content.Context.MODE_PRIVATE)
    }
    var compatibility by remember {
        mutableStateOf(renderPreferences.getBoolean("compatibility_rendering_v2", true))
    }
    var webGpu by remember { mutableStateOf(false) }
    val imageView = remember {
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
            contentDescription = "Music visualizer"
            visibility = android.view.View.INVISIBLE
        }
    }
    val currentPlaybackActive by rememberUpdatedState(playbackActive)
    val bridge: MusicWaveBridge = remember(compatibility, television, webGpu) {
        MusicWaveBridge(playbackActive = { currentPlaybackActive() }, compatibility = compatibility,
            television = television, onGpuUnavailable = {
                webGpu = false
                compatibility = true
                renderPreferences.edit().putBoolean("compatibility_rendering_v2", true).apply()
            }) { bitmap, preset ->
            imageView.setImageBitmap(bitmap)
            imageView.visibility = android.view.View.VISIBLE
            if (nativePreset != preset) nativePreset = preset
        }
    }
    val view = remember(bridge) {
        WebView(context).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false; settings.allowContentAccess = false
            settings.domStorageEnabled = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            tag = "ja-music-visualizer"
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR || message.message().contains("shader", true))
                        android.util.Log.w("JA_MUSIC_VIS", "CONSOLE level=${message.messageLevel()} line=${message.lineNumber()} " + message.message().take(600))
                    return true
                }
            }
            bridge.attachTo(this)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?) = true
                override fun onPageFinished(v: WebView?, url: String?) { android.util.Log.i("JA_MUSIC_VIS", "PAGE_READY hardware=${v?.isHardwareAccelerated}") }
                override fun onRenderProcessGone(v: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    android.util.Log.e("JA_MUSIC_VIS", "WEBVIEW_PROCESS_GONE crash=${detail?.didCrash()}"); return false
                }
                override fun shouldInterceptRequest(v: WebView?, request: WebResourceRequest?): WebResourceResponse {
                    val uri = request?.url
                    val name = uri?.path.orEmpty().removePrefix("/")
                    val module = Regex("md2/(?:[a-z0-9_]+\\.js|eel/(?:eel|runtime|trig)\\.mjs)")
                    val allowed = uri?.scheme == "https" && uri.host == "music.ja.invalid" && (
                        name in setOf("index.html", "visualizer.js", "butterchurn.min.js", "presets.min.js",
                            "milkdrop-webgpu.html", "milkdrop-webgpu.mjs") || module.matches(name))
                    if (!allowed) return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), java.io.ByteArrayInputStream(byteArrayOf()))
                    return try { WebResourceResponse(if (name.endsWith("html")) "text/html" else "application/javascript", "UTF-8", context.assets.open("music-visualizer/$name")) }
                    catch (_: Exception) { WebResourceResponse("text/plain", "UTF-8", 404, "Unavailable", emptyMap(), java.io.ByteArrayInputStream("Visualizer unavailable".toByteArray())) }
                }
            }
        }
    }
    DisposableEffect(view, lifecycle) {
        android.util.Log.i("JA_MUSIC_VIS", "OPEN"); JaMusicVisualization.pcm.enable(true)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { bridge.active = false; JaMusicVisualization.pcm.enable(false); view.onPause() }
            if (event == Lifecycle.Event.ON_RESUME) { bridge.active = true; JaMusicVisualization.pcm.enable(true); view.onResume() }
        }
        lifecycle.addObserver(observer)
        onDispose { bridge.close(); imageView.setImageDrawable(null); android.util.Log.i("JA_MUSIC_VIS", "CLOSE"); lifecycle.removeObserver(observer); JaMusicVisualization.pcm.enable(false); view.removeJavascriptInterface("JaWave"); view.stopLoading(); view.destroy() }
    }
    BackHandler(onBack = onBack)
    Box(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        key(view) { AndroidView(factory = {
            // WebGL must initialize after the WebView has a real viewport and
            // belongs to the hardware-accelerated window.
            fun startRenderer() {
                if (view.isAttachedToWindow && view.width > 1 && view.height > 1 && view.url == null) {
                    bridge.updateViewport(view.width, view.height, view.resources.displayMetrics.density)
                    android.util.Log.i("JA_MUSIC_VIS",
                        "VIEW_READY width=${view.width} height=${view.height} hardware=${view.isHardwareAccelerated}")
                        view.loadUrl("https://music.ja.invalid/" + if (webGpu) "milkdrop-webgpu.html" else "index.html")
                }
            }
            view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                bridge.updateViewport(v.width, v.height, v.resources.displayMetrics.density)
                startRenderer()
            }
            view.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) { v.post { startRenderer() } }
                override fun onViewDetachedFromWindow(v: android.view.View) = Unit
            })
            view.post { startRenderer() }
            view
        }, modifier = Modifier.fillMaxSize().padding(bottom = 64.dp)) }
        if (compatibility) AndroidView(factory = { imageView }, modifier = Modifier.fillMaxSize().padding(bottom = 64.dp))
        if (compatibility && nativePreset.isNotBlank()) Text(nativePreset, color = Color.White, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp))
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0xDD101923)).padding(8.dp).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            VisualizerIconButton(R.drawable.ja_music_back, "Back to player", onBack)
            VisualizerIconButton(R.drawable.ja_music_previous, "Previous track", { JaMusicLabService.previous() })
            VisualizerIconButton(if (state.playing) R.drawable.ja_music_pause else R.drawable.ja_music_play,
                if (state.playing) "Pause" else "Play", { JaMusicLabService.playPause() })
            VisualizerIconButton(R.drawable.ja_music_stop, "Stop music", { JaMusicLabService.stop(context) })
            VisualizerIconButton(R.drawable.ja_music_next, "Next track", { JaMusicLabService.next() })
            VisualizerIconButton(R.drawable.ja_music_visual_presets, "Next visual preset",
                { view.evaluateJavascript("window.nextPreset && window.nextPreset()", null) })
            TextButton(onClick = {
                imageView.visibility = android.view.View.INVISIBLE
                imageView.setImageDrawable(null)
                nativePreset = ""
                webGpu = false
                compatibility = !compatibility
                renderPreferences.edit().putBoolean("compatibility_rendering_v2", compatibility).apply()
            }) { Text(if (compatibility) "Use GPU rendering" else "Compatibility rendering") }
            TextButton(onClick = {
                imageView.visibility = android.view.View.INVISIBLE
                imageView.setImageDrawable(null)
                nativePreset = ""
                compatibility = webGpu
                if (!webGpu) webGpu = true else webGpu = false
                if (compatibility)
                    renderPreferences.edit().putBoolean("compatibility_rendering_v2", true).apply()
            }) { Text(if (webGpu) "Use Butterchurn" else "Try MilkDrop WebGPU") }
        }
    }
}

@Composable private fun VisualizerIconButton(icon: Int, description: String, onClick: () -> Unit) {
    TvFocusButton(onClick = onClick) {
        Image(painter = painterResource(icon), contentDescription = description, modifier = Modifier.size(24.dp))
    }
}
