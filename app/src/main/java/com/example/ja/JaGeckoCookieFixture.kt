package com.example.ja

import android.app.Activity
import android.content.Intent
import android.util.Log
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest

/** Local-only transport diagnostic launched explicitly over ADB. */
internal object JaGeckoCookieFixture {
    private const val ACTION = "com.example.ja.TEST_GECKO_COOKIE"
    private const val BASE = "http://127.0.0.1:18765"

    fun launch(activity: Activity, intent: Intent): Boolean {
        if (intent.action != ACTION) return false
        val runtime = JaGeckoRuntime.get(activity)
        val view = GeckoView(activity)
        val session = GeckoSession()
        session.open(runtime)
        view.setSession(session)
        activity.setContentView(view)
        session.loadUri(BASE)
        Thread({
            runCatching {
                val executor = GeckoWebExecutor(runtime)
                fun get(path: String): Int {
                    val response = executor.fetch(WebRequest.Builder(BASE + path).build(),
                        GeckoWebExecutor.FETCH_FLAGS_NONE).poll(5_000)
                        ?: error("No fixture response")
                    response.body?.use { it.readBytes() }
                    return response.statusCode
                }
                var ready = false
                for (attempt in 0 until 20) {
                    if (get("/ready") == 200) {
                        ready = true
                        break
                    }
                    Thread.sleep(250)
                }
                check(ready) { "Page fixture did not complete" }
                val cross = get("/cross-segment.ts")
                val playlist = get("/executor.m3u8")
                val segment = get("/executor-segment.ts")
                Log.i("JA_COOKIE_FIXTURE", "finished cross=$cross playlist=$playlist segment=$segment")
            }.onFailure { Log.w("JA_COOKIE_FIXTURE", "failed type=${it.javaClass.simpleName}") }
        }, "ja-gecko-cookie-fixture").apply { isDaemon = true }.start()
        return true
    }
}
