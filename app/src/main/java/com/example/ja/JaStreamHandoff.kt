package com.example.ja

import android.net.Uri
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.util.Locale

/** A short-lived, in-memory handoff from the current adjusted Gecko player frame. */
internal data class JaStreamHandoff(
    val uri: Uri,
    val mimeType: String?,
    val userAgent: String?,
    val requestHeaders: Map<String, String>,
    val frameHost: String,
    val kind: String
)

/** Collects only stream requests reported by content scripts in this GeckoSession. */
internal class JaStreamHandoffBridge(
    private val onCandidate: (JaStreamHandoff?) -> Unit
) {
    private var installedExtension: WebExtension? = null
    private var currentSession: GeckoSession? = null
    private val ports = mutableSetOf<WebExtension.Port>()

    fun attach(runtime: GeckoRuntime, session: GeckoSession, onReady: (Boolean) -> Unit) {
        try {
            installedOnce(runtime, "resource://android/assets/ja_exo_handoff/")
                .accept({ extension ->
                    if (extension == null) {
                        onReady(false)
                        return@accept
                    }
                    installedExtension = extension
                    currentSession = session
                    session.webExtensionController.setMessageDelegate(
                        extension,
                        object : WebExtension.MessageDelegate {
                            override fun onConnect(port: WebExtension.Port) {
                                if (currentSession !== session) {
                                    port.disconnect()
                                    return
                                }
                                ports.add(port)
                                port.setDelegate(object : WebExtension.PortDelegate {
                                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                        if (currentSession !== session) return
                                        val json = message as? JSONObject ?: return
                                        when (json.optString("type")) {
                                            "STREAM_CANDIDATE" -> parseCandidate(json, json.optString("frameUrl"))
                                                ?.let(onCandidate)
                                            "FRAME_CAPTURE_READY" -> Log.i(
                                                "JA_EXO_HANDOFF", "FRAME_READY session=${System.identityHashCode(session)}"
                                            )
                                        }
                                    }

                                    override fun onDisconnect(port: WebExtension.Port) {
                                        ports.remove(port)
                                    }
                                })
                            }
                        },
                        "ja_exo_handoff"
                    )
                    Log.i("JA_EXO_HANDOFF", "SESSION_CAPTURE_READY session=${System.identityHashCode(session)}")
                    onReady(true)
                }, { error ->
                    Log.w("JA_EXO_HANDOFF", "EXTENSION_INSTALL_FAILED", error)
                    onReady(false)
                })
        } catch (error: Exception) {
            Log.w("JA_EXO_HANDOFF", "BRIDGE_ATTACH_FAILED", error)
            onReady(false)
        }
    }

    fun clear() {
        ports.toList().forEach { runCatching { it.disconnect() } }
        ports.clear()
        currentSession = null
        installedExtension = null
        onCandidate(null)
    }

    fun pauseGeckoMedia() {
        ports.toList().forEach { port ->
            runCatching { port.postMessage(JSONObject().put("type", "PAUSE_WEB_MEDIA")) }
        }
    }

    private fun parseCandidate(message: JSONObject, senderUrl: String): JaStreamHandoff? {
        val rawUrl = message.optString("url")
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        val kind = message.optString("kind")
        if (kind !in setOf("hls", "dash", "progressive")) return null
        val mime = message.optString("mimeType").takeIf { it.isNotBlank() }
        val headersJson = message.optJSONArray("headers")
        val headers = linkedMapOf<String, String>()
        val excluded = setOf(
            "host", "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "content-length",
            "accept-encoding", "range", "if-range", "if-modified-since", "if-none-match"
        )
        if (headersJson != null) for (index in 0 until headersJson.length()) {
            val item = headersJson.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val value = item.optString("value")
            val lower = name.lowercase(Locale.ROOT)
            if (name.isBlank() || value.isBlank() || lower in excluded || lower.startsWith("sec-") ||
                lower.startsWith("proxy-") || value.length > 8192) continue
            if (name.equals("User-Agent", true)) continue
            headers[name] = value
        }
        if (headers.size > 40) return null
        val userAgent = headersJson?.let { list ->
            (0 until list.length()).asSequence().mapNotNull { list.optJSONObject(it) }
                .firstOrNull { it.optString("name").equals("User-Agent", true) }
                ?.optString("value")?.takeIf { it.length in 8..512 }
        }
        val host = Uri.parse(senderUrl).host?.take(180) ?: "player frame"
        // Never log the URL, cookie, authorization or request header values.
        Log.i("JA_EXO_HANDOFF", "CANDIDATE kind=$kind host=${uri.host} frame=$host headers=${headers.size}")
        return JaStreamHandoff(uri, mime, userAgent, headers, host, kind)
    }
}
