package com.example.ja

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Refreshes the cached XMLTV data without keeping a playback or UI session alive. */
internal class JaEpgRelayRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = JaEpgRelayStore(applicationContext)
        if (!store.isEnabled()) return Result.success()
        val url = store.read() ?: return Result.success()
        return try {
            val repository = JaLiveTvRepository(applicationContext)
            val channels = repository.channels(force = false).channels.filter { it.id != JA_WEATHER_CHANNEL }
            if (channels.isEmpty()) return Result.retry()
            val sources = channels.associate { it.id to url }
            val guide = repository.guide(channels, force = true, guideSources = sources)
            if (guide.saved || guide.programs.isEmpty()) Result.retry() else {
                Log.i(TAG, "EPG_RELAY_REFRESH_READY channels=${guide.byChannel.size} programmes=${guide.programs.size}")
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Log.w(TAG, "EPG_RELAY_REFRESH_FAILED; cached guide retained")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "JA_EPG_RELAY"
        private const val PERIODIC_WORK = "ja_epg_relay_periodic_refresh"

        fun schedule(context: Context) {
            val app = context.applicationContext
            val store = JaEpgRelayStore(app)
            if (!store.isEnabled() || store.read().isNullOrBlank()) {
                cancel(app)
                return
            }
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val periodic = PeriodicWorkRequestBuilder<JaEpgRelayRefreshWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK)
        }
    }
}
