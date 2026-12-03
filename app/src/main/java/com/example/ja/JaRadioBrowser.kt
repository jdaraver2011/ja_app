package com.example.ja

import android.content.Context
import android.location.Location
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class JaRadioStation(
    val stationUuid: String,
    val name: String,
    val url: String,
    val resolvedUrl: String,
    val homepage: String,
    val favicon: String,
    val tags: String,
    val country: String,
    val countryCode: String,
    val state: String,
    val language: String,
    val codec: String,
    val bitrate: Int,
    val hls: Boolean,
    val lastCheckOk: Boolean,
    val latitude: Double?,
    val longitude: Double?,
    val votes: Int
) {
    val streamUrl: String get() = resolvedUrl.ifBlank { url }
}

internal data class JaRadioFacet(val name: String, val code: String, val count: Int)
internal data class JaRadioLocality(val label: String, val state: String, val stateCode: String,
    val latitude: Double, val longitude: Double)

/** Radio Browser directory client. Directory URLs are separate from the station's audio URL. */
internal class JaRadioBrowser(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("ja_radio", Context.MODE_PRIVATE)
    private val weatherPrefs = appContext.getSharedPreferences("ja_weather", Context.MODE_PRIVATE)

    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(16, TimeUnit.SECONDS).build()
    }

    suspend fun localStations(zip: String): Pair<JaRadioLocality, List<JaRadioStation>> = withContext(Dispatchers.IO) {
        require(zip.matches(Regex("[0-9]{5}")))
        val place = resolveZip(zip)
        val byState = queryStations(mapOf("countrycode" to "US", "state" to place.state,
            "has_geo_info" to "true", "order" to "clicktrend", "reverse" to "true", "limit" to "250", "hidebroken" to "true"))
        val rows = if (byState.isNotEmpty()) byState else queryStations(mapOf("countrycode" to "US", "state" to place.stateCode,
            "order" to "clicktrend", "reverse" to "true", "limit" to "250", "hidebroken" to "true"))
        val sorted = rows.sortedBy { station ->
            val lat = station.latitude
            val lon = station.longitude
            if (lat == null || lon == null) Double.MAX_VALUE
            else FloatArray(1).also { Location.distanceBetween(place.latitude, place.longitude, lat, lon, it) }[0].toDouble()
        }
        place to sorted
    }

    suspend fun popular(): List<JaRadioStation> = withContext(Dispatchers.IO) {
        queryStations(mapOf("order" to "clicktrend", "reverse" to "true", "limit" to "60", "hidebroken" to "true"))
    }

    suspend fun search(name: String): List<JaRadioStation> = withContext(Dispatchers.IO) {
        val value = name.trim().take(100)
        if (value.isBlank()) emptyList() else queryStations(mapOf("name" to value, "order" to "clicktrend",
            "reverse" to "true", "limit" to "80", "hidebroken" to "true"))
    }

    suspend fun stationsForCountry(code: String): List<JaRadioStation> = withContext(Dispatchers.IO) {
        val safe = code.uppercase().takeIf { it.matches(Regex("[A-Z]{2}")) } ?: return@withContext emptyList()
        queryStations(mapOf("countrycode" to safe, "order" to "clicktrend", "reverse" to "true", "limit" to "80", "hidebroken" to "true"))
    }

    suspend fun stationsForTag(tag: String): List<JaRadioStation> = withContext(Dispatchers.IO) {
        val value = tag.trim().take(60)
        if (value.isBlank()) emptyList() else queryStations(mapOf("tag" to value, "order" to "clicktrend",
            "reverse" to "true", "limit" to "80", "hidebroken" to "true"))
    }

    suspend fun countries(): List<JaRadioFacet> = withContext(Dispatchers.IO) {
        val json = requestJson("/json/countries", mapOf("order" to "stationcount", "reverse" to "true", "hidebroken" to "true", "limit" to "120"))
        val rows = JSONArray(json)
        (0 until rows.length()).mapNotNull { i -> rows.optJSONObject(i)?.let { row ->
            val name = row.optString("name").trim()
            val code = row.optString("iso_3166_1").ifBlank { row.optString("countrycode") }.uppercase()
            if (name.isBlank() || !code.matches(Regex("[A-Z]{2}"))) null
            else JaRadioFacet(name, code, row.optInt("stationcount"))
        } }
    }

    suspend fun genres(): List<JaRadioFacet> = withContext(Dispatchers.IO) {
        val json = requestJson("/json/tags", mapOf("order" to "stationcount", "reverse" to "true", "limit" to "80"))
        val rows = JSONArray(json)
        (0 until rows.length()).mapNotNull { i -> rows.optJSONObject(i)?.let { row ->
            val name = row.optString("name").trim()
            if (name.isBlank()) null else JaRadioFacet(name, name, row.optInt("stationcount"))
        } }
    }

    /** Counts a real station selection and returns Radio Browser's resolved stream URL when present. */
    suspend fun click(station: JaRadioStation): String = withContext(Dispatchers.IO) {
        val id = station.stationUuid.takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) } ?: return@withContext station.streamUrl
        val obj = JSONObject(requestJson("/json/url/$id"))
        obj.optString("url").takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: station.streamUrl
    }

    fun favorites(): List<JaRadioStation> = readStations("favorites")
    fun recent(): List<JaRadioStation> = readStations("recent")
    fun isFavorite(uuid: String): Boolean = favorites().any { it.stationUuid == uuid }
    fun toggleFavorite(station: JaRadioStation) {
        val rows = favorites().toMutableList()
        val favorited = rows.none { it.stationUuid == station.stationUuid }
        if (!favorited) rows.removeAll { it.stationUuid == station.stationUuid }
        else rows.add(0, station)
        writeStations("favorites", rows.take(300))
        val events = readEvents("favorite_events")
        events[station.stationUuid.lowercase()] = JSONObject().put("stationuuid", station.stationUuid)
            .put("favorite", favorited).put("updated_at", System.currentTimeMillis()).put("station", stationJson(station))
        writeEvents("favorite_events", events)
    }
    fun remember(station: JaRadioStation) {
        writeStations("recent", (listOf(station) + recent().filterNot { it.stationUuid == station.stationUuid }).take(40))
        val events = readEvents("recent_events")
        events.remove(station.stationUuid.lowercase())
        events[station.stationUuid.lowercase()] = JSONObject().put("stationuuid", station.stationUuid)
            .put("played_at", System.currentTimeMillis()).put("station", stationJson(station))
        writeEvents("recent_events", events)
    }

    /** Account-sync payload; station directory/search caches and the weather ZIP cache stay local. */
    fun syncState(): JSONObject {
        val favoriteEvents = readEvents("favorite_events")
        favorites().forEach { station ->
            if (!favoriteEvents.containsKey(station.stationUuid.lowercase())) {
                favoriteEvents[station.stationUuid.lowercase()] = JSONObject()
                    .put("stationuuid", station.stationUuid).put("favorite", true).put("updated_at", 0L)
                    .put("station", stationJson(station))
            }
        }
        val recentEvents = readEvents("recent_events")
        recent().forEach { station ->
            if (!recentEvents.containsKey(station.stationUuid.lowercase())) {
                recentEvents[station.stationUuid.lowercase()] = JSONObject()
                    .put("stationuuid", station.stationUuid).put("played_at", 0L).put("station", stationJson(station))
            }
        }
        return JSONObject()
            .put("favorites", JSONArray().apply { favoriteEvents.values.forEach { put(it) } })
            .put("recent", JSONArray().apply { recentEvents.values.sortedByDescending { it.optLong("played_at") }.take(40).forEach { put(it) } })
    }

    /** Applies the already-merged account state and retains favorite tombstones for cross-device removals. */
    fun applySyncState(state: JSONObject) {
        val favoriteEvents = LinkedHashMap<String, JSONObject>()
        val incomingFavorites = state.optJSONArray("favorites") ?: JSONArray()
        for (index in 0 until incomingFavorites.length()) {
            val event = incomingFavorites.optJSONObject(index) ?: continue
            val station = event.optJSONObject("station")?.let(::station) ?: continue
            favoriteEvents[station.stationUuid.lowercase()] = JSONObject(event.toString())
                .put("stationuuid", station.stationUuid).put("station", stationJson(station))
        }
        writeEvents("favorite_events", favoriteEvents)
        writeStations("favorites", favoriteEvents.values.asSequence()
            .filter { it.optBoolean("favorite") }
            .sortedByDescending { it.optLong("updated_at") }
            .mapNotNull { it.optJSONObject("station")?.let(::station) }
            .take(300).toList())

        val recentEvents = LinkedHashMap<String, JSONObject>()
        val incomingRecent = state.optJSONArray("recent") ?: JSONArray()
        for (index in 0 until incomingRecent.length()) {
            val event = incomingRecent.optJSONObject(index) ?: continue
            val station = event.optJSONObject("station")?.let(::station) ?: continue
            recentEvents[station.stationUuid.lowercase()] = JSONObject(event.toString())
                .put("stationuuid", station.stationUuid).put("station", stationJson(station))
        }
        writeEvents("recent_events", recentEvents)
        writeStations("recent", recentEvents.values.sortedByDescending { it.optLong("played_at") }
            .mapNotNull { it.optJSONObject("station")?.let(::station) }.take(40))
    }

    private fun resolveZip(zip: String): JaRadioLocality {
        val key = "location_$zip"
        val cached = weatherPrefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val result = cached?.takeIf {
            it.optDouble("lat", Double.NaN).isFinite() && it.optDouble("lon", Double.NaN).isFinite() &&
                it.optString("stateCode").isNotBlank()
        }
            ?: run {
                val url = "https://api.zippopotam.us/us/$zip"
                val response = execute(url)
                val first = JSONObject(response).getJSONArray("places").getJSONObject(0)
                JSONObject().put("lat", first.getString("latitude")).put("lon", first.getString("longitude"))
                    .put("place", "${first.getString("place name")}, ${first.getString("state abbreviation")}")
                    .put("city", first.getString("place name")).put("state", first.getString("state"))
                    .put("stateCode", first.getString("state abbreviation"))
                    .also { weatherPrefs.edit().putString(key, it.toString()).apply() }
            }
        val stateCode = result.optString("stateCode")
        val state = result.optString("state").ifBlank { stateCode }
        return JaRadioLocality(result.optString("place", zip), state, stateCode,
            result.optString("lat").toDouble(), result.optString("lon").toDouble())
    }

    private fun queryStations(params: Map<String, String>): List<JaRadioStation> {
        val key = "stations:" + params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        return try {
            val rows = JSONArray(requestJson("/json/stations/search", params))
            val list = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::station) }
                .distinctBy { it.stationUuid }
            prefs.edit().putString(key, rows.toString()).apply()
            list
        } catch (e: Exception) {
            val saved = prefs.getString(key, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: throw e
            (0 until saved.length()).mapNotNull { saved.optJSONObject(it)?.let(::station) }
        }
    }

    private fun requestJson(path: String, params: Map<String, String> = emptyMap()): String {
        val hosts = apiHosts()
        var last: Exception? = null
        for (host in hosts) {
            try {
                val builder = HttpUrl.Builder().scheme("https").host(host).addPathSegments(path.removePrefix("/"))
                params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
                return execute(builder.build().toString())
            } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("Radio Browser servers unavailable")
    }

    private fun execute(url: String): String {
        val request = Request.Builder().url(url)
            .header("User-Agent", "JA-Music/${BuildConfig.VERSION_NAME} (https://github.com/jdaraver2011/ja_app)")
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("Radio directory HTTP ${response.code}")
            return response.body?.string() ?: throw java.io.IOException("Empty radio directory response")
        }
    }

    private fun apiHosts(): List<String> {
        val dns = runCatching {
            InetAddress.getAllByName("all.api.radio-browser.info").mapNotNull { address ->
                runCatching { InetAddress.getByAddress(address.address).canonicalHostName }
                    .getOrNull()?.takeIf { it.endsWith(".api.radio-browser.info") }
            }.distinct().shuffled()
        }.getOrDefault(emptyList())
        if (dns.isNotEmpty()) return dns
        val fallback = runCatching {
            val rows = JSONArray(execute("https://all.api.radio-browser.info/json/servers"))
            (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.optString("name") }
                .filter { it.matches(Regex("[a-z0-9-]+\\.api\\.radio-browser\\.info")) }.distinct().shuffled()
        }.getOrDefault(emptyList())
        return fallback.ifEmpty { listOf("de1.api.radio-browser.info") }
    }

    private fun station(row: JSONObject): JaRadioStation? {
        val uuid = row.optString("stationuuid")
        val name = row.optString("name").trim()
        val url = row.optString("url")
        val resolved = row.optString("url_resolved")
        if (!uuid.matches(Regex("[0-9a-fA-F-]{36}")) || name.isBlank() ||
            !(url.startsWith("http://") || url.startsWith("https://") || resolved.startsWith("http://") || resolved.startsWith("https://"))) return null
        return JaRadioStation(uuid, name, url, resolved, row.optString("homepage"), row.optString("favicon"),
            row.optString("tags"), row.optString("country"), row.optString("countrycode"), row.optString("state"),
            row.optString("language"), row.optString("codec"), row.optInt("bitrate"), row.optInt("hls") == 1,
            row.optInt("lastcheckok") == 1, row.optDouble("geo_lat").takeIf { it.isFinite() },
            row.optDouble("geo_long").takeIf { it.isFinite() }, row.optInt("votes"))
    }

    private fun readStations(key: String): List<JaRadioStation> {
        val rows = runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrElse { JSONArray() }
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::station) }
    }

    private fun readEvents(key: String): LinkedHashMap<String, JSONObject> {
        val rows = runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrElse { JSONArray() }
        return LinkedHashMap<String, JSONObject>().apply {
            for (index in 0 until rows.length()) {
                val event = rows.optJSONObject(index) ?: continue
                val uuid = event.optString("stationuuid").lowercase()
                if (uuid.matches(Regex("[0-9a-f-]{36}")) && event.optJSONObject("station")?.let(::station) != null)
                    put(uuid, JSONObject(event.toString()))
            }
        }
    }

    private fun writeEvents(key: String, events: LinkedHashMap<String, JSONObject>) {
        val json = JSONArray().apply { events.values.forEach { put(it) } }
        prefs.edit().putString(key, json.toString()).apply()
    }

    private fun stationJson(station: JaRadioStation): JSONObject = JSONObject()
        .put("stationuuid", station.stationUuid).put("name", station.name).put("url", station.url)
        .put("url_resolved", station.resolvedUrl).put("homepage", station.homepage).put("favicon", station.favicon)
        .put("tags", station.tags).put("country", station.country).put("countrycode", station.countryCode)
        .put("state", station.state).put("language", station.language).put("codec", station.codec)
        .put("bitrate", station.bitrate).put("hls", if (station.hls) 1 else 0)
        .put("lastcheckok", if (station.lastCheckOk) 1 else 0)
        .put("geo_lat", station.latitude).put("geo_long", station.longitude).put("votes", station.votes)

    private fun writeStations(key: String, rows: List<JaRadioStation>) {
        val json = JSONArray().apply { rows.forEach { put(stationJson(it)) } }
        prefs.edit().putString(key, json.toString()).apply()
    }
}
