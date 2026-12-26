package com.example.ja

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** User-entered searches from the main JA Search tab. */
internal class JaSearchHistory(context: Context) {
    data class Entry(val query: String, val mode: JaSearchMode, val savedAt: Long)

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(): List<Entry> {
        val stored = prefs.getString(KEY_ENTRIES, "[]").orEmpty()
        val parsed = runCatching {
            val rows = JSONArray(stored)
            (0 until rows.length()).mapNotNull { index ->
                runCatching {
                    val row = rows.getJSONObject(index)
                    val storedMode = row.getString("mode")
                    val mode = if (storedMode == "ACTORS" || storedMode == "DIRECTORS") JaSearchMode.PEOPLE
                        else JaSearchMode.valueOf(storedMode)
                    val query = normalizeQuery(row.getString("query"))
                    if (query.isBlank()) null else Entry(query, mode, row.optLong("savedAt"))
                }.getOrNull()
            }
        }.getOrDefault(emptyList())

        // Keep the newest/first occurrence for each mode + normalized query. This
        // also repairs legacy or cloud-synced data that predates record()'s dedupe.
        val normalized = parsed.distinctBy { identity(it.mode, it.query) }.take(MAX_ENTRIES)
        if (normalized != parsed || stored != encode(normalized).toString()) {
            prefs.edit().putString(KEY_ENTRIES, encode(normalized).toString()).apply()
        }
        return normalized
    }

    fun record(rawQuery: String, mode: JaSearchMode): List<Entry> {
        val query = normalizeQuery(rawQuery)
        if (query.isBlank()) return all()
        val now = System.currentTimeMillis()
        val entries = (listOf(Entry(query, mode, now)) + all().filterNot {
            it.mode == mode && it.query.equals(query, ignoreCase = true)
        }).take(MAX_ENTRIES)
        prefs.edit().putString(KEY_ENTRIES, encode(entries).toString()).apply()
        return entries
    }

    private fun normalizeQuery(query: String): String = query.trim().replace(Regex("\\s+"), " ").take(200)

    private fun identity(mode: JaSearchMode, query: String): String = "${mode.name}:${normalizeQuery(query).lowercase()}"

    private fun encode(entries: List<Entry>) = JSONArray().apply {
        entries.forEach { put(JSONObject().put("query", it.query).put("mode", it.mode.name).put("savedAt", it.savedAt)) }
    }

    fun clear(): List<Entry> {
        prefs.edit().remove(KEY_ENTRIES).apply()
        return emptyList()
    }

    companion object {
        const val PREFS = "ja_search_history_v1"
        private const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 20
    }
}
