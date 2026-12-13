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
    private val timeoutMs: Long = 15_000L
) {
    private companion object {
        val nextScanId = java.util.concurrent.atomic.AtomicLong(0L)
    }

    suspend fun findFirstCandidate(choices: List<PlaybackChoice>): JaDiscoveredPlaybackCandidate? {
        val embeds = choices.filter { it.source is PlaybackSource.Embed }
        if (embeds.isEmpty()) return null
        val scanId = nextScanId.incrementAndGet()
        val scanStartedAt = android.os.SystemClock.elapsedRealtime()
        val slots = parallelism.coerceIn(1, 2)
        Log.i("JA_DISCOVERY", "POOL_BEGIN scanId=$scanId providers=${embeds.size} slots=$slots " +
            "timeoutMs=$timeoutMs providerOrder=${embeds.joinToString(",") { it.id }}")

        try {
            for ((batchIndex, batch) in embeds.chunked(slots).withIndex()) {
                val batchStartedAt = android.os.SystemClock.elapsedRealtime()
                var peerCandidateWon = false
                Log.i("JA_DISCOVERY", "POOL_BATCH_BEGIN scanId=$scanId batch=${batchIndex + 1} " +
                    "providers=${batch.joinToString(",") { it.id }}")
                val winner = coroutineScope {
                    val results = Channel<JaDiscoveredPlaybackCandidate?>(batch.size)
                    val pending = batch.mapIndexed { localIndex, choice ->
                        val providerOrdinal = batchIndex * slots + localIndex + 1
                        async { results.send(probe(scanId, batchIndex + 1, providerOrdinal, choice)) }
                    }
                    try {
                        // Read results as they complete so a failed/slow provider
                        // cannot hold a candidate already found by its peer.
                        repeat(batch.size) {
                            results.receive()?.let {
                                peerCandidateWon = true
                                return@coroutineScope it
                            }
                        }
                        null
                    } finally {
                        val cancelReason = if (peerCandidateWon) "peer-candidate-won" else "batch-finished"
                        pending.forEach {
                            it.cancel(kotlinx.coroutines.CancellationException(cancelReason))
                        }
                        pending.joinAll()
                        while (true) {
                            val extra = results.tryReceive().getOrNull() ?: break
                            extra?.close("parallel-candidate-not-selected")
                        }
                        results.close()
                    }
                }
                if (winner != null) {
                    Log.i("JA_DISCOVERY", "POOL_BATCH_RESULT scanId=$scanId batch=${batchIndex + 1} " +
                        "result=candidate provider=${winner.choice.id} elapsedMs=" +
                        "${android.os.SystemClock.elapsedRealtime() - batchStartedAt}")
                    Log.i("JA_DISCOVERY", "POOL_CANDIDATE scanId=$scanId provider=${winner.choice.id} " +
                        "batch=${batchIndex + 1} elapsedMs=${android.os.SystemClock.elapsedRealtime() - scanStartedAt}")
                    return winner
                }
                Log.i("JA_DISCOVERY", "POOL_BATCH_RESULT scanId=$scanId batch=${batchIndex + 1} " +
                    "result=empty providers=${batch.joinToString(",") { it.id }} " +
                    "elapsedMs=${android.os.SystemClock.elapsedRealtime() - batchStartedAt}")
            }
            Log.i("JA_DISCOVERY", "POOL_END scanId=$scanId result=none elapsedMs=" +
                "${android.os.SystemClock.elapsedRealtime() - scanStartedAt}")
            return null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            Log.i("JA_DISCOVERY", "POOL_CANCELLED scanId=$scanId reason=${cancel.message ?: "caller-cancelled"} " +
                "elapsedMs=${android.os.SystemClock.elapsedRealtime() - scanStartedAt}")
            throw cancel
        }
    }

    private suspend fun probe(
        scanId: Long,
        batch: Int,
        providerOrdinal: Int,
        choice: PlaybackChoice
    ): JaDiscoveredPlaybackCandidate? {
        val source = choice.source as? PlaybackSource.Embed ?: return null
        val probeId = "$scanId-$providerOrdinal"
        val probeStartedAt = android.os.SystemClock.elapsedRealtime()
        val session = GeckoSession()
        val hmac = JaHandoffHmacContext()
        val candidate = CompletableDeferred<Boolean>()
        val capturedCandidate = java.util.concurrent.atomic.AtomicReference<JaStreamHandoff?>(null)
        var stage = "created"
        var cleanupReason = "not-transferred"
        Log.i("JA_DISCOVERY", "PROBE_BEGIN scanId=$scanId probeId=$probeId batch=$batch " +
            "providerOrdinal=$providerOrdinal provider=${choice.id} timeoutMs=$timeoutMs")
        val bridge = JaStreamHandoffBridge(hmac, choice.id) { found ->
            if (found != null && !candidate.isCompleted) {
                Log.i("JA_DISCOVERY", "PROBE_CANDIDATE scanId=$scanId probeId=$probeId " +
                    "provider=${choice.id} elapsedMs=${android.os.SystemClock.elapsedRealtime() - probeStartedAt} " +
                    "kind=${found.kind} host=${found.uri.host ?: "unknown"} " +
                    "route=${JaStreamHandoffLog.routeId(found.uri)}")
                capturedCandidate.set(found)
                candidate.complete(true)
            }
        }
        var transferred = false
        try {
            session.open(runtime)
            stage = "session-open"
            Log.i("JA_DISCOVERY", "PROBE_STAGE scanId=$scanId probeId=$probeId provider=${choice.id} stage=$stage")
            // Detached sessions have no GeckoView surface; keep them active
            // during discovery so player scripts and request hooks can run.
            session.setActive(true)

            val extensionsReady = CompletableDeferred<Boolean>()
            val extensionsStartedAt = android.os.SystemClock.elapsedRealtime()
            prepareJaPlayerExtensions(runtime, includeExoHandoff = true) {
                extensionsReady.complete(it)
            }
            if (withTimeoutOrNull(30_000L) { extensionsReady.await() } != true) {
                cleanupReason = "extensions-not-ready"
                Log.w("JA_DISCOVERY", "PROBE_SKIP scanId=$scanId probeId=$probeId provider=${choice.id} " +
                    "stage=extensions reason=$cleanupReason elapsedMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - probeStartedAt} waitMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - extensionsStartedAt}")
                return null
            }
            stage = "extensions-ready"
            Log.i("JA_DISCOVERY", "PROBE_STAGE scanId=$scanId probeId=$probeId provider=${choice.id} " +
                "stage=$stage waitMs=${android.os.SystemClock.elapsedRealtime() - extensionsStartedAt}")

            val bridgeReady = CompletableDeferred<Boolean>()
            val bridgeStartedAt = android.os.SystemClock.elapsedRealtime()
            bridge.attach(runtime, session) { bridgeReady.complete(it) }
            if (withTimeoutOrNull(15_000L) { bridgeReady.await() } != true) {
                cleanupReason = "bridge-not-ready"
                Log.w("JA_DISCOVERY", "PROBE_SKIP scanId=$scanId probeId=$probeId provider=${choice.id} " +
                    "stage=bridge reason=$cleanupReason elapsedMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - probeStartedAt} waitMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - bridgeStartedAt}")
                return null
            }

            stage = "bridge-ready"
            Log.i("JA_DISCOVERY", "PROBE_STAGE scanId=$scanId probeId=$probeId provider=${choice.id} " +
                "stage=$stage waitMs=${android.os.SystemClock.elapsedRealtime() - bridgeStartedAt}")
            stage = "navigation"
            Log.i("JA_DISCOVERY", "PROBE_NAVIGATION_START scanId=$scanId probeId=$probeId provider=${choice.id}")
            session.loadUri(source.url)
            val candidateWaitStartedAt = android.os.SystemClock.elapsedRealtime()
            val found = withTimeoutOrNull(timeoutMs) { candidate.await() } == true
            val candidateWaitMs = android.os.SystemClock.elapsedRealtime() - candidateWaitStartedAt
            cleanupReason = if (found) "candidate-found" else "candidate-timeout"
            Log.i("JA_DISCOVERY", "PROBE_END scanId=$scanId probeId=$probeId provider=${choice.id} " +
                "result=${if (found) "candidate" else "timeout"} stage=$stage reason=$cleanupReason " +
                "candidateWaitMs=$candidateWaitMs timeoutMs=$timeoutMs " +
                "elapsedMs=${android.os.SystemClock.elapsedRealtime() - probeStartedAt}")
            if (!found) return null
            val handoff = capturedCandidate.get() ?: run {
                cleanupReason = "candidate-reference-missing"
                Log.w("JA_DISCOVERY", "PROBE_END scanId=$scanId probeId=$probeId provider=${choice.id} " +
                    "result=missing-reference stage=$stage elapsedMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - probeStartedAt}")
                return null
            }
            transferred = true
            cleanupReason = "candidate-transferred"
            return JaDiscoveredPlaybackCandidate(scanId, probeId, choice, handoff, session, bridge, hmac)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            cleanupReason = cancel.message ?: "parent-cancelled"
            Log.i("JA_DISCOVERY", "PROBE_CANCELLED scanId=$scanId probeId=$probeId provider=${choice.id} " +
                "stage=$stage reason=$cleanupReason elapsedMs=${android.os.SystemClock.elapsedRealtime() - probeStartedAt}")
            throw cancel
        } catch (error: Exception) {
            cleanupReason = "exception-${error.javaClass.simpleName}"
            Log.w("JA_DISCOVERY", "PROBE_FAILED scanId=$scanId probeId=$probeId provider=${choice.id} " +
                "stage=$stage reason=$cleanupReason elapsedMs=${android.os.SystemClock.elapsedRealtime() - probeStartedAt}", error)
            return null
        } finally {
            if (!transferred) {
                bridge.clear()
                runCatching { session.stop() }
                runCatching { session.close() }
                hmac.clear()
                Log.i("JA_DISCOVERY", "PROBE_SESSION_CLOSED scanId=$scanId probeId=$probeId " +
                    "provider=${choice.id} reason=$cleanupReason stage=$stage elapsedMs=" +
                    "${android.os.SystemClock.elapsedRealtime() - probeStartedAt}")
            }
        }
    }
}

internal class JaDiscoveredPlaybackCandidate internal constructor(
    val scanId: Long,
    val probeId: String,
    val choice: PlaybackChoice,
    val handoff: JaStreamHandoff,
    private val session: GeckoSession,
    val bridge: JaStreamHandoffBridge,
    private val hmac: JaHandoffHmacContext
) {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun close(reason: String = "handoff-owner-closed") {
        if (!closed.compareAndSet(false, true)) return
        bridge.clear()
        runCatching { session.stop() }
        runCatching { session.close() }
        hmac.clear()
        if (reason != "exo-confirmed-first-frame") handoff.clearHandoffHmacKey()
        Log.i("JA_DISCOVERY", "CANDIDATE_SESSION_CLOSED scanId=$scanId probeId=$probeId " +
            "provider=${choice.id} reason=$reason")
    }
}
