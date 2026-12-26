package com.example.ja

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Explicit ADB-only, loopback transport fixture. No production URLs are used. */
internal object JaGeckoCrossOriginFixture {
    private const val BASE = "http://127.0.0.1:18765"
    private const val TAG = "JA_CROSS_COOKIE"

    fun launch(activity: Activity, intent: Intent): Boolean {
        if (intent.action != "com.example.ja.TEST_GECKO_CROSS_COOKIE") return false
        val runtime = JaGeckoRuntime.get(activity)
        val nonce = System.currentTimeMillis().toString()
        Thread({
            runCatching {
                val executor = GeckoWebExecutor(runtime)
                fun get(url: String): Pair<Int, String> {
                    val response = executor.fetch(WebRequest.Builder(url).build(),
                        GeckoWebExecutor.FETCH_FLAGS_NONE).poll(5_000)
                        ?: error("No fixture response")
                    val body = response.body?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                    return response.statusCode to body
                }
                fun onMain(block: () -> Unit) {
                    val latch = CountDownLatch(1)
                    var failure: Throwable? = null
                    activity.runOnUiThread {
                        try { block() } catch (e: Throwable) { failure = e } finally { latch.countDown() }
                    }
                    check(latch.await(10, TimeUnit.SECONDS)) { "Main thread timeout" }
                    failure?.let { throw it }
                }
                for (mode in listOf("default", "isolated")) {
                    val run = mode + nonce
                    var session: GeckoSession? = null
                    var view: GeckoView? = null
                    onMain {
                        val settings = GeckoSessionSettings.Builder()
                        if (mode == "isolated") settings.contextId("ja-cross-cookie-fixture")
                        val page = GeckoSession(settings.build())
                        session = page
                        page.open(runtime)
                        val browser = GeckoView(activity)
                        view = browser
                        browser.setSession(page)
                        activity.setContentView(browser)
                        page.loadUri("http://localhost:18765/?run=$run")
                    }
                    try {
                        val deadline = SystemClock.elapsedRealtime() + 30_000
                        var ready = false
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (get("$BASE/ready?run=$run").first == 200) { ready = true; break }
                            Thread.sleep(300)
                        }
                        check(ready) { "Page did not finish" }
                        for ((target, base) in listOf(
                            "parent" to "http://localhost:18766",
                            "frame" to "http://127.0.0.1:18766"
                        )) {
                            val cross = get("$base/hls/$run/$target-executor-segment").first
                            val playlist = get("$base/hls/$run/$target-executor.m3u8").first
                            val segment = get("$base/hls/$run/$target-executor-segment").first
                            Log.i(TAG, "mode=$mode target=$target cross=$cross playlist=$playlist segment=$segment")
                        }
                        val report = get("$BASE/report?run=$run").second
                        Log.i(TAG, "mode=$mode report=$report")
                    } finally {
                        onMain {
                            view?.releaseSession()
                            session?.close()
                        }
                    }
                }
                Log.i(TAG, "finished")
            }.onFailure { Log.w(TAG, "failed type=${it.javaClass.simpleName} message=${it.message}") }
        }, "ja-cross-cookie-fixture").apply { isDaemon = true }.start()
        return true
    }
}