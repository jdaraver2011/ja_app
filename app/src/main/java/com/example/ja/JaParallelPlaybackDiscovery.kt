package com.example.ja

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession

/**
 * Bounded, headless provider discovery. The caller's visible player remains
 * the foreground slot; this class opens at most [parallelism] additional
 * GeckoSessions and always closes probe sessions when a batch finishes.
 */
internal class JaParallelPlaybackDiscovery(
    private val runtime: GeckoRuntime,
    private val parallelism: Int,
    private val timeoutMs: Long = 10_000L
) {
    suspend fun findFirstCandidate(choices: List<PlaybackChoice>): JaDiscoveredPlaybackCandidate? {
        val embeds = choices.filter { it.source is PlaybackSource.Embed }
        if (embeds.isEmpty()) return null
        val slots = parallelism.coerceIn(1, 2)
        Log.i("JA_DISCOVERY", "POOL_BEGIN providers=${embeds.size} slots=$slots timeoutMs=$timeoutMs")

        for ((batchIndex, batch) in embeds.chunked(slots).withIndex()) {
            val winner = coroutineScope {
                val results = Channel<JaDiscoveredPlaybackCandidate?>(batch.size)
                val pending = batch.map { choice ->
                    async { results.send(probe(choice)) }
                }
                try {
                    // Read results as they complete so a failed/slow provider
                    // cannot hold a candidate already found by its peer.
                    repeat(batch.size) {
                        results.receive()?.let { return@coroutineScope it }
                    }
                    null
                } finally {
                    pending.forEach { it.cancel() }
                    pending.joinAll()
                    while (true) {
                        val extra = results.tryReceive().getOrNull() ?: break
                        extra?.close()
                    }
                    results.close()
                }
            }
            if (winner != null) {
                Log.i("JA_DISCOVERY", "POOL_CANDIDATE provider=${winner.choice.id} batch=${batchIndex + 1}")
                return winner
            }
            Log.i("JA_DISCOVERY", "POOL_BATCH_EMPTY batch=${batchIndex + 1} providers=${batch.joinToString(",") { it.id }}")
        }
        Log.i("JA_DISCOVERY", "POOL_END result=none")
        return null
    }

    private suspend fun probe(choice: PlaybackChoice): JaDiscoveredPlaybackCandidate? {
        val source = choice.source as? PlaybackSource.Embed ?: return null
        val session = GeckoSession()
        val hmac = JaHandoffHmacContext()
        val candidate = CompletableDeferred<Boolean>()
        val capturedCandidate = java.util.concurrent.atomic.AtomicReference<JaStreamHandoff?>(null)
        val bridge = JaStreamHandoffBridge(hmac, choice.id) { found ->
            if (found != null && !candidate.isCompleted) {
                Log.i("JA_DISCOVERY", "PROBE_CANDIDATE provider=${choice.id} " +
                    "kind=${found.kind} host=${found.uri.host ?: "unknown"} " +
                    "route=${JaStreamHandoffLog.routeId(found.uri)}")
                capturedCandidate.set(found)
                candidate.complete(true)
            }
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var transferred = false
        try {
            session.open(runtime)
            // Detached sessions have no GeckoView surface; keep them active
            // during discovery so player scripts and request hooks can run.
            session.setActive(true)

            val extensionsReady = CompletableDeferred<Boolean>()
            prepareJaPlayerExtensions(runtime, includeExoHandoff = true) {
                extensionsReady.complete(it)
            }
            if (withTimeoutOrNull(30_000L) { extensionsReady.await() } != true) {
                Log.w("JA_DISCOVERY", "PROBE_SKIP provider=${choice.id} reason=extensions-not-ready")
                return null
            }

            val bridgeReady = CompletableDeferred<Boolean>()
            bridge.attach(runtime, session) { bridgeReady.complete(it) }
            if (withTimeoutOrNull(15_000L) { bridgeReady.await() } != true) {
                Log.w("JA_DISCOVERY", "PROBE_SKIP provider=${choice.id} reason=bridge-not-ready")
                return null
            }

            session.loadUri(source.url)
            val found = withTimeoutOrNull(timeoutMs) { candidate.await() } == true
            Log.i("JA_DISCOVERY", "PROBE_END provider=${choice.id} result=${if (found) "candidate" else "timeout"} " +
                "elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            if (!found) return null
            val handoff = capturedCandidate.get() ?: return null
            transferred = true
            return JaDiscoveredPlaybackCandidate(choice, handoff, session, bridge, hmac)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w("JA_DISCOVERY", "PROBE_FAILED provider=${choice.id} type=${error.javaClass.simpleName}", error)
            return null
        } finally {
            if (!transferred) {
                bridge.clear()
                runCatching { session.stop() }
                runCatching { session.close() }
                hmac.clear()
            }
        }
    }
}

internal class JaDiscoveredPlaybackCandidate internal constructor(
    val choice: PlaybackChoice,
    val handoff: JaStreamHandoff,
    private val session: GeckoSession,
    val bridge: JaStreamHandoffBridge,
    private val hmac: JaHandoffHmacContext
) {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        bridge.clear()
        runCatching { session.stop() }
        runCatching { session.close() }
        hmac.clear()
        Log.i("JA_DISCOVERY", "CANDIDATE_SESSION_CLOSED provider=${choice.id}")
    }
}
