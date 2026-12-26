package com.example.ja

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** GitHub's catalog is indexed locally. Only enabled presets are downloaded. */
internal object JaCreamPresets {
    val rotationOptions = listOf(0, 15, 30, 60, 120, 300)
    private const val REPO = "projectM-visualizer/presets-cream-of-the-crop"
    private const val MAX_PRESET = 1024 * 1024
    private const val MAX_CATALOG = 12 * 1024 * 1024
    data class Entry(val path: String, val sha: String, val size: Int, val revision: String) {
        val folder get() = path.substringBeforeLast('/', "")
        val name get() = path.substringAfterLast('/').removeSuffix(".milk")
        fun json() = JSONObject().put("path", path).put("sha", sha).put("size", size).put("revision", revision)
    }
    data class Catalog(val revision: String, val entries: List<Entry>)
    private fun prefs(context: Context) = context.getSharedPreferences("ja_cream_presets", Context.MODE_PRIVATE)
    fun rotationSeconds(context: Context): Int =
        prefs(context).getInt("rotation_seconds", 30).takeIf { it in rotationOptions } ?: 30
    fun setRotationSeconds(context: Context, seconds: Int) {
        require(seconds in rotationOptions)
        prefs(context).edit().putInt("rotation_seconds", seconds).apply()
    }
    fun rotationLabel(seconds: Int) = when (seconds) {
        0 -> "Manual Only"
        60 -> "1 minute"
        120 -> "2 minutes"
        300 -> "5 minutes"
        else -> "$seconds seconds"
    }
    private fun dir(context: Context) = File(context.filesDir, "cream-presets").apply { mkdirs() }
    private fun valid(e: Entry) = e.path.length in 6..1000 && e.path.endsWith(".milk", true) &&
        !e.path.startsWith("/") && !e.path.contains('\\') && e.path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
        e.sha.matches(Regex("[0-9a-f]{40}")) && e.revision.matches(Regex("[0-9a-f]{40}")) && e.size in 1..MAX_PRESET
    private fun parseCatalog(text: String): Catalog {
        val obj = JSONObject(text)
        val revision = obj.getString("revision")
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val array = obj.getJSONArray("entries")
        val entries = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            val row = array.getJSONArray(i)
            val entry = Entry(row.getString(0), row.getString(1), row.getInt(2), revision)
            if (valid(entry)) entries.add(entry)
        }
        return Catalog(revision, entries)
    }
    fun catalog(context: Context): Catalog {
        val cached = File(dir(context), "catalog.json")
        if (cached.isFile) runCatching { return parseCatalog(cached.readText()) }
        return context.assets.open("music-visualizer/cream-catalog.json").bufferedReader().use { parseCatalog(it.readText()) }
    }
    @Synchronized fun enabled(context: Context): Map<String, Entry> {
        val array = runCatching { JSONArray(prefs(context).getString("enabled", "[]")) }.getOrElse { JSONArray() }
        val result = linkedMapOf<String, Entry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val entry = Entry(obj.optString("path"), obj.optString("sha"), obj.optInt("size"), obj.optString("revision"))
            if (valid(entry) && File(dir(context), entry.sha + ".milk").isFile) result[entry.path] = entry
        }
        return result
    }
    private fun get(url: String, limit: Int): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.setRequestProperty("User-Agent", "JA-Presets/1.0")
        connection.instanceFollowRedirects = false
        try {
            check(connection.responseCode == 200) { "GitHub returned HTTP ${connection.responseCode}" }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(out.size() + n <= limit) { "Download exceeds size limit" }
                    out.write(buffer, 0, n)
                }
            }
            return out.toByteArray()
        } finally { connection.disconnect() }
    }
    private fun encodePath(path: String) = path.split('/').joinToString("/") {
        URLEncoder.encode(it, "UTF-8").replace("+", "%20")
    }
    private fun blobSha(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8))
        return digest.digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun writeEnabled(context: Context, entries: Collection<Entry>) {
        val array = JSONArray()
        entries.forEach { array.put(it.json()) }
        check(prefs(context).edit().putString("enabled", array.toString()).commit())
    }
    fun enable(context: Context, entry: Entry) {
        require(valid(entry))
        val file = File(dir(context), entry.sha + ".milk")
        if (!file.isFile) {
            val bytes = get("https://raw.githubusercontent.com/$REPO/${entry.revision}/${encodePath(entry.path)}", MAX_PRESET)
            check(bytes.size == entry.size && blobSha(bytes) == entry.sha) { "Preset verification failed" }
            val temporary = File.createTempFile("download-", ".tmp", dir(context))
            try {
                temporary.writeBytes(bytes)
                check(temporary.renameTo(file)) { "Could not save preset" }
            } finally { temporary.delete() }
        }
        synchronized(this) {
            val entries = enabled(context).toMutableMap()
            entries[entry.path] = entry
            writeEnabled(context, entries.values)
        }
    }
    @Synchronized fun disable(context: Context, path: String) {
        val entries = enabled(context).toMutableMap()
        val removed = entries.remove(path) ?: return
        writeEnabled(context, entries.values)
        if (entries.values.none { it.sha == removed.sha }) File(dir(context), removed.sha + ".milk").delete()
    }
    fun read(context: Context, path: String): String {
        val entry = enabled(context)[path] ?: return ""
        return read(context, entry)
    }
    fun read(context: Context, entry: Entry): String {
        if (!valid(entry)) return ""
        return runCatching {
            val bytes = File(dir(context), entry.sha + ".milk").readBytes()
            check(bytes.size <= MAX_PRESET && blobSha(bytes) == entry.sha)
            val decoder = Charsets.UTF_8.newDecoder()
            try { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
            catch (_: java.nio.charset.CharacterCodingException) { bytes.toString(Charsets.ISO_8859_1) }
        }.getOrDefault("")
    }
    fun refresh(context: Context): Catalog {
        val commit = JSONObject(get("https://api.github.com/repos/$REPO/commits/master", MAX_CATALOG).toString(Charsets.UTF_8))
            .getString("sha")
        require(commit.matches(Regex("[0-9a-f]{40}")))
        val tree = JSONObject(get("https://api.github.com/repos/$REPO/git/trees/$commit?recursive=1", MAX_CATALOG).toString(Charsets.UTF_8))
        check(!tree.optBoolean("truncated")) { "GitHub catalog is incomplete" }
        val rows = tree.getJSONArray("tree")
        val entries = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.optString("type") == "blob" && row.optString("path").endsWith(".milk", true)) {
                val e = Entry(row.getString("path"), row.getString("sha"), row.optInt("size"), commit)
                if (valid(e)) entries.put(JSONArray().put(e.path).put(e.sha).put(e.size))
            }
        }
        check(entries.length() > 0)
        val text = JSONObject().put("revision", commit).put("entries", entries).toString()
        val catalog = parseCatalog(text)
        val temp = File(dir(context), "catalog.tmp")
        temp.writeText(text)
        check(temp.renameTo(File(dir(context), "catalog.json"))) { "Could not save catalog" }
        return catalog
    }
}
