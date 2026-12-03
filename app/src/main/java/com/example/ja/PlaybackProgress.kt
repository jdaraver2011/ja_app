package com.example.ja

import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Process-owned writes survive player composition disposal; no Activity is retained. */
object PlaybackProgress {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val pending = mutableSetOf<Job>()
    /** Finish queued resume/watched writes before the explicit process exit. */
    suspend fun flush() {
        while (true) {
            val jobs = synchronized(pending) { pending.toList() }
            if (jobs.isEmpty()) break
            jobs.joinAll()
        }
        withContext(Dispatchers.IO) { mutex.withLock { } }
    }
    suspend fun setWatched(dao: WatchDao, id: Int, type: String, season: Int, episode: Int, watched: Boolean) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                // Either manual state change starts without stale resume progress.
                dao.updateProgress(id, type, season, episode, 0L, System.currentTimeMillis())
                WatchedStore.set(id, type, season, episode, watched)
            }
        }
    }
    suspend fun clearWatchedResume(dao: WatchDao, watchedKeys: Set<String> = WatchedStore.watched.value) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val now = System.currentTimeMillis()
                dao.all().forEach { row ->
                    if (row.positionMs > 0 && WatchedStore.key(row.mediaId, row.mediaType, row.season, row.episode) in watchedKeys) {
                        dao.updateProgress(row.mediaId, row.mediaType, row.season, row.episode, 0L, now)
                    }
                }
            }
        }
    }
    fun save(dao: WatchDao, request: PlaybackRequest?, positionMs: Long, durationMs: Long = 0L) {
        val r = request ?: return
        if (positionMs < 0) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            mutex.withLock {
                try {
                    val key = WatchedStore.key(r.media.id, r.media.type, r.season, r.episode)
                    val reachedWatchedThreshold = JaWatchRules.isWatched(r.media.type, positionMs, durationMs)
                    val alreadyWatched = key in WatchedStore.watched.value
                    dao.updateProgress(r.media.id, r.media.type, r.season, r.episode,
                        if (reachedWatchedThreshold || alreadyWatched) 0L else positionMs, System.currentTimeMillis())
                    if (reachedWatchedThreshold && !alreadyWatched) {
                        WatchedStore.set(r.media.id, r.media.type, r.season, r.episode, true)
                    }
                } catch (error: Exception) { Log.w("JA_PROGRESS", "SAVE_FAILED", error) }
            }
        }
        synchronized(pending) { pending.add(job) }
        job.invokeOnCompletion { synchronized(pending) { pending.remove(job) } }
        job.start()
    }
}
