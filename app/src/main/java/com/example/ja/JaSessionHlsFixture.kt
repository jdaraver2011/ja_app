package com.example.ja

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.LinearLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequest
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Cooperative, loopback-only HLS prototype. No production URLs or headers are accepted. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object JaSessionHlsFixture {
    private const val TAG = "JA_SESSION_HLS"
    private const val VIRTUAL = "http://fixture.invalid/hls/"
    private val files = Regex("^(index\\.m3u8|seg[0-9]{3}\\.ts)$")

    fun launch(activity: MainActivity, intent: Intent): Boolean {
        if (intent.action != "com.example.ja.TEST_SESSION_HLS") return false
        val runtime = JaGeckoRuntime.get(activity)
        val main = Handler(Looper.getMainLooper())
        val run = System.currentTimeMillis().toString()
        val session = GeckoSession()
        val browser = GeckoView(activity)
        val playerView = PlayerView(activity)
        val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val height = (120 * activity.resources.displayMetrics.density).toInt()
        layout.addView(browser, LinearLayout.LayoutParams(-1, height))
        layout.addView(playerView, LinearLayout.LayoutParams(-1, 0, 1f))
        activity.setContentView(layout)
        val pending = ConcurrentHashMap<Int, CompletableFuture<ByteArray>>()
        val ids = AtomicInteger()
        val directProbeStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        var port: WebExtension.Port? = null
        var player: ExoPlayer? = null
        var closed = false

        fun fetchFile(file: String): ByteArray {
            if (!files.matches(file)) throw IOException("Invalid fixture file")
            val id = ids.incrementAndGet()
            val result = CompletableFuture<ByteArray>()
            pending[id] = result
            main.post {
                val current = port
                if (closed || current == null) result.completeExceptionally(IOException("Fixture bridge closed"))
                else if (pending.containsKey(id)) {
                    try { current.postMessage(JSONObject().put("type", "fetch").put("id", id).put("file", file)) }
                    catch (e: Exception) { result.completeExceptionally(e) }
                }
            }
            return try {
                result.get(12, TimeUnit.SECONDS).also {
                    if (file == "seg000.ts") Log.i(TAG, "handoff_id=$run context=frame status=200 bytes=${it.size}")
                }
            }
            catch (e: Exception) { throw IOException("Fixture bridge failed", e) }
            finally { pending.remove(id) }
        }

        fun startPlayer() {
            if (closed || player != null) return
            val factory = DataSource.Factory { FixtureDataSource(::fetchFile) }
            val source = HlsMediaSource.Factory(factory).createMediaSource(
                MediaItem.Builder().setUri(VIRTUAL + "index.m3u8")
                    .setMimeType(MimeTypes.APPLICATION_M3U8).build()
            )
            val exo = ExoPlayer.Builder(activity).build()
            player = exo
            playerView.player = exo
            exo.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    Log.i(TAG, "handoff_id=$run exo_first_frame=true")
                    if (!directProbeStarted.compareAndSet(false, true)) return
                    main.post { runCatching { port?.postMessage(JSONObject().put("type", "context-probe")) } }
                    Thread({
                        runCatching {
                            val direct = GeckoWebExecutor(runtime).fetch(
                                WebRequest.Builder("http://127.0.0.1:18766/session-hls/$run/seg000.ts").build(),
                                GeckoWebExecutor.FETCH_FLAGS_NONE
                            ).poll(5_000)
                            direct?.body?.close()
                            Log.i(TAG, "handoff_id=$run context=executor status=${direct?.statusCode ?: 0} redirected=${direct?.redirected ?: false}")
                        }.onFailure { Log.w(TAG, "handoff_id=$run context=executor probe_failed=true") }
                    }, "fixture-direct-probe").apply { isDaemon = true }.start()
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) Log.i(TAG, "exo_ended=true")
                }
                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "exo_error=${error.errorCodeName}")
                }
            })
            exo.setMediaSource(source)
            exo.prepare()
            exo.playWhenReady = true
        }

        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                closed = true
                pending.values.forEach { it.completeExceptionally(IOException("Fixture closed")) }
                pending.clear()
                playerView.player = null
                player?.release()
                port?.let { runCatching { it.disconnect() } }
                browser.releaseSession()
                session.close()
            }
        })
        session.open(runtime)
        browser.setSession(session)
        installedOnce(runtime, "resource://android/assets/ja_session_fixture/").accept({ extension ->
            main.post {
                if (closed || extension == null) return@post
                session.webExtensionController.setMessageDelegate(extension, object : WebExtension.MessageDelegate {
                    override fun onConnect(connected: WebExtension.Port) {
                        if (closed) { connected.disconnect(); return }
                        port = connected
                        connected.setDelegate(object : WebExtension.PortDelegate {
                            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                val json = message as? JSONObject ?: return
                                when (json.optString("type")) {
                                    "ready" -> { Log.i(TAG, "frame_ready=true"); startPlayer() }
                                    "context-probe-result" -> {
                                        Log.i(TAG, "handoff_id=$run context=content-fetch " +
                                            "supported=${json.optBoolean("supported")} status=${json.optInt("status")} " +
                                            "redirected=${json.optBoolean("redirected")}")
                                        if (json.optBoolean("supported") && json.optInt("status") == 200)
                                            JaScopedProbeValidation.record(activity)
                                    }
                                    "response" -> {
                                        val future = pending[json.optInt("id")] ?: return
                                        val body = json.optString("body")
                                        val status = json.optInt("status")
                                        if (status != 200 || body.length > 700000) {
                                            future.completeExceptionally(IOException("Fixture HTTP $status"))
                                        } else {
                                            runCatching { Base64.decode(body, Base64.DEFAULT) }
                                                .onSuccess { future.complete(it) }
                                                .onFailure { future.completeExceptionally(it) }
                                        }
                                    }
                                }
                            }
                            override fun onDisconnect(disconnected: WebExtension.Port) {
                                if (port === disconnected) port = null
                                pending.values.forEach { it.completeExceptionally(IOException("Bridge disconnected")) }
                            }
                        })
                    }
                }, "ja_session_fixture")
                session.loadUri("http://localhost:18765/?run=$run")
            }
        }, { error -> Log.w(TAG, "extension_install_failed type=${error?.javaClass?.simpleName ?: "unknown"}") })
        return true
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class FixtureDataSource(private val fetch: (String) -> ByteArray) : BaseDataSource(true) {
        private var currentUri: Uri? = null
        private var bytes = byteArrayOf()
        private var position = 0
        private var end = 0
        private var started = false

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val uri = dataSpec.uri
            val file = uri.lastPathSegment.orEmpty()
            if (uri.toString() != VIRTUAL + file || !files.matches(file)) throw IOException("Invalid fixture URI")
            val data = fetch(file)
            if (dataSpec.position > data.size) throw IOException("Fixture range out of bounds")
            bytes = data
            position = dataSpec.position.toInt()
            end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) data.size
                else minOf(data.size.toLong(), dataSpec.position + dataSpec.length).toInt()
            currentUri = uri
            started = true
            transferStarted(dataSpec)
            return (end - position).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= end) return C.RESULT_END_OF_INPUT
            val count = minOf(length, end - position)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            bytesTransferred(count)
            return count
        }

        override fun getUri(): Uri? = currentUri
        override fun close() {
            currentUri = null
            bytes = byteArrayOf()
            if (started) { started = false; transferEnded() }
        }
    }
}
