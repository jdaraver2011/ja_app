package com.example.ja

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.net.URLEncoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class JaAccountSession(val email: String, val accessToken: String, val refreshToken: String, val userId: String)

/** Supabase Auth and one RLS-protected JSON row per JA account. The publishable key is not a secret. */
internal class JaAccountSync(private val context: Context, private val dao: WatchDao) {
    companion object {
        const val AUTH_REDIRECT = "ja://auth/callback"
        internal val cloudAppliedGeneration = MutableStateFlow(0)
        private val syncMutex = Mutex()
        @Volatile private var applyingCloudSnapshot = false
        @Volatile private var suppressLocalEventsUntilMs = 0L
        internal fun shouldSuppressAutoSync(): Boolean = applyingCloudSnapshot ||
            android.os.SystemClock.elapsedRealtime() < suppressLocalEventsUntilMs
        private val weatherSettingKeys = setOf("weatherstar", "weatherstar-sound", "weatherstar-volume",
            "music-choice", "custom-music", "zip")
    }
    private val prefs = context.getSharedPreferences("ja_account_session", Context.MODE_PRIVATE)
    private val http = OkHttpClient()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val baseUrl get() = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val apiKey get() = BuildConfig.SUPABASE_PUBLISHABLE_KEY
    private val authPrefs = context.getSharedPreferences("ja_account_sync_meta", Context.MODE_PRIVATE)

    fun session(): JaAccountSession? = runCatching {
        val encrypted = prefs.getString("session", null) ?: return null
        val pieces = Base64.decode(encrypted, Base64.NO_WRAP)
        val iv = pieces.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val data = JSONObject(String(cipher.doFinal(pieces.copyOfRange(12, pieces.size)), Charsets.UTF_8))
        JaAccountSession(data.getString("email"), data.getString("access_token"), data.getString("refresh_token"), data.getString("user_id"))
    }.getOrNull()

    private fun saveSession(value: JaAccountSession) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(JSONObject().put("email", value.email).put("access_token", value.accessToken)
            .put("refresh_token", value.refreshToken).put("user_id", value.userId).toString().toByteArray(Charsets.UTF_8))
        prefs.edit().putString("session", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("ja_supabase_session", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("ja_supabase_session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    suspend fun signUp(email: String, password: String): String = withContext(Dispatchers.IO) {
        val redirect = URLEncoder.encode(AUTH_REDIRECT, "UTF-8")
        val response = request("POST", "$baseUrl/auth/v1/signup?redirect_to=$redirect", body = JSONObject().put("email", email).put("password", password))
        if (response.optString("access_token").isBlank()) {
            "Account created. Verify your email, then wait for a JA administrator to approve the account before signing in."
        } else {
            val created = authSession(response, email)
            if (!isApproved(created)) "Account created. A JA administrator must approve it before you can continue."
            else { saveSession(created); "Account created and approved." }
        }
    }

    suspend fun sendPasswordReset(email: String): String = withContext(Dispatchers.IO) {
        check(email.contains("@")) { "Enter the account email first." }
        check(baseUrl.startsWith("https://") && apiKey.isNotBlank()) { "Supabase settings are not configured in this test build." }
        val redirect = URLEncoder.encode(AUTH_REDIRECT, "UTF-8")
        request("POST", "$baseUrl/auth/v1/recover?redirect_to=$redirect", body = JSONObject().put("email", email))
        prefs.edit().putString("recovery_email", email).apply()
        "If that email has a JA account, Supabase will send a password reset link. Open it on this device with JA installed."
    }

    suspend fun completePasswordReset(accessToken: String, refreshToken: String, newPassword: String): String = withContext(Dispatchers.IO) {
        check(newPassword.length >= 6) { "Use a password with at least 6 characters." }
        val claims = jwtClaims(accessToken)
        val updated = request("PUT", "$baseUrl/auth/v1/user", token = accessToken, body = JSONObject().put("password", newPassword))
        val userId = updated.optString("id").ifBlank { claims.optString("sub") }
        val email = updated.optString("email").ifBlank { claims.optString("email").ifBlank { prefs.getString("recovery_email", "").orEmpty() } }
        check(userId.isNotBlank() && email.isNotBlank()) { "Password changed, but JA could not read the account details. Sign in again." }
        val next = JaAccountSession(email, accessToken, refreshToken, userId)
        prefs.edit().remove("recovery_email").apply()
        if (!isApproved(next)) {
            prefs.edit().remove("session").apply()
            return@withContext "Password updated. Your JA account still needs administrator approval before you can enter."
        }
        saveSession(next)
        "Password updated. You can continue into JA."
    }

    suspend fun acceptEmailConfirmation(accessToken: String, refreshToken: String): String = withContext(Dispatchers.IO) {
        val claims = jwtClaims(accessToken)
        val email = claims.optString("email").ifBlank { prefs.getString("recovery_email", "").orEmpty() }
        val userId = claims.optString("sub")
        check(email.isNotBlank() && userId.isNotBlank()) { "The confirmation link is incomplete. Return to JA and sign in." }
        val next = JaAccountSession(email, accessToken, refreshToken, userId)
        if (!isApproved(next)) return@withContext "Email verified. A JA administrator must approve your account before you can continue."
        saveSession(next)
        prefs.edit().remove("recovery_email").apply()
        "Email verified. You can continue into JA."
    }

    private fun jwtClaims(accessToken: String): JSONObject = runCatching {
        val part = accessToken.split('.')[1]
        JSONObject(String(Base64.decode(part, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8))
    }.getOrElse { error("Supabase returned an invalid recovery token.") }

    suspend fun signIn(email: String, password: String) = withContext(Dispatchers.IO) {
        val response = request("POST", "$baseUrl/auth/v1/token?grant_type=password", body = JSONObject().put("email", email).put("password", password))
        val result = authSession(response, email)
        if (!isApproved(result)) error("Your JA account is waiting for administrator approval.")
        saveSession(result)
        result
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        session()?.let { runCatching { request("POST", "$baseUrl/auth/v1/logout", token = it.accessToken) } }
        prefs.edit().remove("session").apply()
        authPrefs.edit().clear().apply()
    }

    private fun authSession(response: JSONObject, email: String): JaAccountSession {
        val user = response.optJSONObject("user") ?: error("Supabase returned an incomplete account response.")
        return JaAccountSession(email, response.getString("access_token"), response.getString("refresh_token"), user.getString("id"))
    }

    private suspend fun validSession(): JaAccountSession = withContext(Dispatchers.IO) {
        val current = session() ?: error("Sign in to your JA account first.")
        // Refresh on demand to keep the access token valid without storing the password.
        val valid = try { request("GET", "$baseUrl/auth/v1/user", token = current.accessToken); current }
        catch (_: Exception) {
            val refreshed = request("POST", "$baseUrl/auth/v1/token?grant_type=refresh_token", body = JSONObject().put("refresh_token", current.refreshToken))
            val user = refreshed.optJSONObject("user")
            val next = JaAccountSession(current.email, refreshed.getString("access_token"), refreshed.getString("refresh_token"), user?.optString("id")?.ifBlank { null } ?: current.userId)
            next
        }
        if (!isApproved(valid)) {
            prefs.edit().remove("session").apply()
            error("Your JA account is awaiting administrator approval.")
        }
        saveSession(valid)
        valid
    }

    private suspend fun isApproved(value: JaAccountSession): Boolean {
        val rows = request("GET", "$baseUrl/rest/v1/ja_user_access?select=approved&user_id=eq.${value.userId}",
            token = value.accessToken, acceptArray = true).optJSONArray("data")
        return rows?.optJSONObject(0)?.optBoolean("approved", false) == true
    }

    suspend fun sync(): String = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            check(baseUrl.startsWith("https://") && apiKey.isNotBlank()) {
                "Supabase settings are not configured in this test build."
            }
            val account = validSession()
            val local = snapshot()
            val localHash = stateHash(local)
            val fetched = request(
                "GET",
                "$baseUrl/rest/v1/ja_user_state?select=state&user_id=eq.${account.userId}",
                token = account.accessToken,
                acceptArray = true
            )
            val remote = fetched.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("state")
            if (remote == null) {
                upload(account, local)
                authPrefs.edit().putString("last_local_hash", localHash)
                    .putString("last_remote_hash", localHash).apply()
                return@withContext "This device's JA data was uploaded to your account."
            }

            // Keep data from both places on first sign-in and on every later sync.
            // The merge is additive for collections and uses this device's value for
            // scalar preference conflicts, so account sign-in cannot erase local data.
            val merged = mergeSnapshots(local, remote)
            if (stateHash(merged) != localHash) applySnapshot(merged)
            val applied = snapshot()
            val appliedHash = stateHash(applied)
            val remoteHash = stateHash(remote)
            if (remoteHash != appliedHash) upload(account, applied)
            authPrefs.edit().putString("last_local_hash", appliedHash)
                .putString("last_remote_hash", appliedHash).apply()

            if (appliedHash != localHash || remoteHash != appliedHash) {
                "Merged this device's saved data with your JA account; existing data was kept."
            } else {
                "JA data is synced with your account."
            }
        }
    }

    suspend fun chooseSync(direction: String): String = syncMutex.withLock {
        withContext(Dispatchers.IO) {
        val account = validSession()
        if (direction == "upload") {
            val local = snapshot(); upload(account, local); val hash = stateHash(local)
            authPrefs.edit().putString("last_local_hash", hash).putString("last_remote_hash", hash).apply()
            "This device's data replaced the cloud copy."
        } else {
            val fetched = request("GET", "$baseUrl/rest/v1/ja_user_state?select=state&user_id=eq.${account.userId}", token = account.accessToken, acceptArray = true)
            val remote = fetched.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("state") ?: error("There is no cloud copy to download yet.")
            applySnapshot(remote)
            val normalized = snapshot()
            upload(account, normalized)
            val hash = stateHash(normalized)
            authPrefs.edit().putString("last_local_hash", hash).putString("last_remote_hash", hash).apply()
            "Cloud data was downloaded to this device."
        }
        }
    }

    private suspend fun upload(account: JaAccountSession, state: JSONObject) {
        request("POST", "$baseUrl/rest/v1/ja_user_state?on_conflict=user_id", token = account.accessToken,
            body = JSONObject().put("user_id", account.userId).put("state", state)
                .put("updated_at", java.time.Instant.now().toString()), prefer = "resolution=merge-duplicates,return=minimal")
    }

    private suspend fun request(method: String, url: String, token: String? = null, body: JSONObject? = null,
                                prefer: String? = null, acceptArray: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url).header("apikey", apiKey).header("Accept", if (acceptArray) "application/json" else "application/json")
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (prefer != null) builder.header("Prefer", prefer)
        if (body != null) builder.method(method, body.toString().toRequestBody(jsonType)) else builder.method(method, null)
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(JSONObject(text.ifBlank { "{}" }).optString("msg").ifBlank {
                JSONObject(text.ifBlank { "{}" }).optString("message").ifBlank { "Supabase request failed (${response.code})." }
            })
            if (text.isBlank()) JSONObject() else if (acceptArray) JSONObject().put("data", JSONArray(text)) else JSONObject(text)
        }
    }

    private suspend fun snapshot(): JSONObject {
        val watched = context.getSharedPreferences("ja_watched_v1", Context.MODE_PRIVATE).getStringSet("watched", emptySet()).orEmpty()
        PlaybackProgress.clearWatchedResume(dao, watched)
        val watchRows = dao.all().filter { it.favorite || it.positionMs > 0L }
        val media = JSONObject().put("watch_items", JSONArray().apply { watchRows.forEach { row -> put(JSONObject()
            .put("mediaId", row.mediaId).put("mediaType", row.mediaType).put("season", row.season).put("episode", row.episode)
            .put("title", row.title).put("poster", row.poster).put("favorite", row.favorite).put("positionMs", row.positionMs).put("updatedAt", row.updatedAt)) } })
        media.put("watched", JSONArray(watched.sorted()))
        media.put("favorite_order", JSONObject().apply { val p = context.getSharedPreferences("ja_favorite_display_order_v1", Context.MODE_PRIVATE)
            put("movie", p.getString("movie-ids", "").orEmpty()); put("tv", p.getString("tv-ids", "").orEmpty()) })
        val musicPrefs = context.getSharedPreferences("ja_music_library", Context.MODE_PRIVATE)
        val music = JSONObject().put("values", prefsJson(musicPrefs.all))
        val iptvPrefs = context.getSharedPreferences("ja_live_favorites", Context.MODE_PRIVATE)
        val iptv = JSONObject().put("values", prefsJson(iptvPrefs.all.filterKeys { it == "ids" || it == "favorite-events" || it == "order" || it.startsWith("group-order:") || it.startsWith("source-group-order:") || it.startsWith("epg-source:") || it.startsWith("epg-offset:") }))
        val search = JSONObject().put("values", prefsJson(context.getSharedPreferences(JaSearchHistory.PREFS, Context.MODE_PRIVATE).all))
        val playerControls = prefsJson(context.getSharedPreferences("ja_player_controls", Context.MODE_PRIVATE).all)
        val weather = prefsJson(context.getSharedPreferences("ja_weather", Context.MODE_PRIVATE).all.filterKeys { it in weatherSettingKeys })
        val playbackSources = prefsJson(context.getSharedPreferences("ja_playback_server_history_v1", Context.MODE_PRIVATE).all)
        val sourcePreferences = prefsJson(context.getSharedPreferences("ja_source_preferences_reset", Context.MODE_PRIVATE).all)
        val settings = JSONObject().put("player_controls", playerControls).put("weather", weather)
            .put("playback_sources", playbackSources).put("source_preferences", sourcePreferences)
            .put("iptv_security", JaIptvPinStore(context).syncState())
        val credentials = JSONObject().put("deezer_arl", JaMusicLabVault(context).read() ?: JSONObject.NULL)
        val radio = JaRadioBrowser(context).syncState()
        return JSONObject().put("schema", 4).put("media", media).put("music", music).put("radio", radio).put("iptv", iptv)
            .put("search", search).put("settings", settings).put("credentials", credentials)
    }

    private fun prefsJson(values: Map<String, *>): JSONObject = JSONObject().apply {
        values.forEach { (name, value) -> when (value) {
            is Set<*> -> put(name, JSONArray(value.filterIsInstance<String>().sorted()))
            is String -> put(name, value)
            is Boolean -> put(name, value)
            is Number -> put(name, value)
        } }
    }

    private fun mergeSnapshots(local: JSONObject, cloud: JSONObject): JSONObject {
        val merged = mergeJsonObjects(local, cloud)
        val localIptv = local.optJSONObject("iptv")?.optJSONObject("values") ?: JSONObject()
        val cloudIptv = cloud.optJSONObject("iptv")?.optJSONObject("values") ?: JSONObject()
        val iptvValues = merged.optJSONObject("iptv")?.optJSONObject("values") ?: JSONObject()
        fun ids(values: JSONObject): Set<String> {
            val array = values.optJSONArray("ids") ?: return emptySet()
            return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }.toSet()
        }
        val changes = JaIptvFavoriteChanges.merge(
            JaIptvFavoriteChanges.decode(localIptv.optString("favorite-events", "{}")),
            JaIptvFavoriteChanges.decode(cloudIptv.optString("favorite-events", "{}")))
        val favorites = JaIptvFavoriteChanges.membership(ids(localIptv) + ids(cloudIptv), changes)
        if (localIptv.has("ids") || cloudIptv.has("ids") || changes.isNotEmpty()) {
            iptvValues.put("ids", JSONArray(favorites.sorted()))
            iptvValues.put("favorite-events", JaIptvFavoriteChanges.encode(changes))
        }
        // IPTV orders are JSON arrays stored as strings. Merge their entries as arrays.
        val orderKeys = (localIptv.keys().asSequence().toSet() + cloudIptv.keys().asSequence().toSet())
            .filter { it == "order" || it.startsWith("group-order:") || it.startsWith("source-group-order:") }
        for (key in orderKeys) {
            fun order(values: JSONObject): List<String> = runCatching {
                val a = JSONArray(values.optString(key, "[]"))
                (0 until a.length()).map { a.getString(it) }
            }.getOrDefault(emptyList())
            val mergedOrder = (order(localIptv) + order(cloudIptv)).distinct().filter {
                (key != "order" && key != "group-order:All Favorites" && key != "group-order:Favorites") || it in favorites
            }
            iptvValues.put(key, JSONArray(mergedOrder).toString())
        }
        if (merged.optJSONObject("iptv") == null) merged.put("iptv", JSONObject())
        merged.getJSONObject("iptv").put("values", iptvValues)
        val localSettings = local.optJSONObject("settings") ?: JSONObject()
        val cloudSettings = cloud.optJSONObject("settings") ?: JSONObject()
        val localSourcePreferences = localSettings.optJSONObject("source_preferences")
        val cloudSourcePreferences = cloudSettings.optJSONObject("source_preferences")
        val localResetEpoch = localSourcePreferences?.optLong(JaSourcePreferenceSyncRules.RESET_EPOCH_KEY, 0L) ?: 0L
        val cloudResetEpoch = cloudSourcePreferences?.optLong(JaSourcePreferenceSyncRules.RESET_EPOCH_KEY, 0L) ?: 0L
        val winningSourcePreferences = when {
            JaSourcePreferenceSyncRules.resetSnapshotWins(localResetEpoch, cloudResetEpoch) -> localSourcePreferences
            JaSourcePreferenceSyncRules.resetSnapshotWins(cloudResetEpoch, localResetEpoch) -> cloudSourcePreferences
            else -> null // Equal epochs keep the ordinary per-key merge for new preferences.
        }
        if (winningSourcePreferences != null) {
            val settings = merged.optJSONObject("settings") ?: JSONObject()
            settings.put("source_preferences", JSONObject(winningSourcePreferences.toString()))
            merged.put("settings", settings)
        }
        val localMedia = local.optJSONObject("media") ?: JSONObject()
        val cloudMedia = cloud.optJSONObject("media") ?: JSONObject()
        val media = mergeJsonObjects(localMedia, cloudMedia)
        val mergedWatched = unionArrays(
            localMedia.optJSONArray("watched") ?: JSONArray(),
            cloudMedia.optJSONArray("watched") ?: JSONArray()
        )
        val watchedKeys = (0 until mergedWatched.length())
            .mapNotNull { mergedWatched.optString(it).takeIf(String::isNotBlank) }.toSet()
        media.put("watch_items", mergeWatchItems(
            localMedia.optJSONArray("watch_items") ?: JSONArray(),
            cloudMedia.optJSONArray("watch_items") ?: JSONArray(),
            watchedKeys
        ))
        media.put("watched", mergedWatched)
        val localOrder = localMedia.optJSONObject("favorite_order") ?: JSONObject()
        val cloudOrder = cloudMedia.optJSONObject("favorite_order") ?: JSONObject()
        media.put("favorite_order", JSONObject()
            .put("movie", mergeOrderedValues(localOrder.optString("movie"), cloudOrder.optString("movie")))
            .put("tv", mergeOrderedValues(localOrder.optString("tv"), cloudOrder.optString("tv"))))
        merged.put("media", media)
        val localRadio = local.optJSONObject("radio")
        val cloudRadio = cloud.optJSONObject("radio")
        if (localRadio != null || cloudRadio != null) {
            merged.put("radio", mergeRadioState(localRadio ?: JSONObject(), cloudRadio ?: JSONObject()))
        }
        val localSecurity = local.optJSONObject("settings")?.optJSONObject("iptv_security")
        val cloudSecurity = cloud.optJSONObject("settings")?.optJSONObject("iptv_security")
        if (localSecurity != null || cloudSecurity != null) {
            val selectedSecurity = when {
                localSecurity == null -> cloudSecurity
                cloudSecurity == null -> localSecurity
                cloudSecurity.optLong("updated_at") > localSecurity.optLong("updated_at") -> cloudSecurity
                else -> localSecurity
            }
            merged.optJSONObject("settings")?.put("iptv_security", JSONObject(selectedSecurity.toString()))
        }
        return merged
    }

    /** Merge station changes per UUID so an un-favorite on one device isn't resurrected by another. */
    private fun mergeRadioState(local: JSONObject, cloud: JSONObject): JSONObject {
        fun mergeEvents(localRows: JSONArray, cloudRows: JSONArray, timeKey: String, limit: Int? = null): JSONArray {
            val byUuid = linkedMapOf<String, JSONObject>()
            fun add(rows: JSONArray, localWinsTies: Boolean) {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val uuid = row.optString("stationuuid").lowercase()
                    if (uuid.isBlank() || row.optJSONObject("station") == null) continue
                    val previous = byUuid[uuid]
                    val timestamp = row.optLong(timeKey)
                    val previousTimestamp = previous?.optLong(timeKey) ?: Long.MIN_VALUE
                    if (previous == null || timestamp > previousTimestamp || (localWinsTies && timestamp == previousTimestamp))
                        byUuid[uuid] = JSONObject(row.toString())
                }
            }
            add(cloudRows, localWinsTies = false)
            add(localRows, localWinsTies = true)
            val ordered = byUuid.values.sortedByDescending { it.optLong(timeKey) }
            return JSONArray().apply { ordered.take(limit ?: ordered.size).forEach { put(it) } }
        }

        return JSONObject()
            .put("favorites", mergeEvents(local.optJSONArray("favorites") ?: JSONArray(),
                cloud.optJSONArray("favorites") ?: JSONArray(), "updated_at"))
            .put("recent", mergeEvents(local.optJSONArray("recent") ?: JSONArray(),
                cloud.optJSONArray("recent") ?: JSONArray(), "played_at", limit = 40))
    }

    private fun mergeJsonObjects(local: JSONObject, cloud: JSONObject): JSONObject {
        val merged = JSONObject(cloud.toString())
        val keys = local.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val localValue = local.opt(key)
            if (!cloud.has(key)) {
                merged.put(key, localValue)
                continue
            }
            val cloudValue = cloud.opt(key)
            val value = when {
                localValue is JSONObject && cloudValue is JSONObject ->
                    mergeJsonObjects(localValue, cloudValue)
                localValue is JSONArray && cloudValue is JSONArray ->
                    if (key == "watch_items") mergeWatchItems(localValue, cloudValue)
                    else unionArrays(localValue, cloudValue)
                localValue is String && cloudValue is String ->
                    mergeStoredStrings(key, localValue, cloudValue)
                localValue == JSONObject.NULL || localValue == null -> cloudValue
                else -> localValue
            }
            merged.put(key, value)
        }
        return merged
    }

    private fun mergeStoredStrings(key: String, local: String, cloud: String): String {
        if (local.isBlank()) return cloud
        if (cloud.isBlank()) return local
        if (key == "order" || key.startsWith("group-order:") || key.startsWith("source-group-order:")) return mergeOrderedValues(local, cloud)
        val localArray = runCatching { JSONArray(local) }.getOrNull()
        val cloudArray = runCatching { JSONArray(cloud) }.getOrNull()
        if (localArray != null && cloudArray != null) return unionArrays(localArray, cloudArray).toString()
        val localObject = runCatching { JSONObject(local) }.getOrNull()
        val cloudObject = runCatching { JSONObject(cloud) }.getOrNull()
        if (localObject != null && cloudObject != null) return mergeJsonObjects(localObject, cloudObject).toString()
        return local
    }

    private fun mergeOrderedValues(local: String, cloud: String): String {
        val values = linkedSetOf<String>()
        (local.split(',') + cloud.split(',')).map(String::trim).filter(String::isNotEmpty).forEach(values::add)
        return values.joinToString(",")
    }

    private fun unionArrays(local: JSONArray, cloud: JSONArray): JSONArray {
        val seen = linkedSetOf<String>()
        val result = JSONArray()
        for (array in listOf(local, cloud)) for (index in 0 until array.length()) {
            val value = array.opt(index) ?: continue
            val identity = canonical(value)
            if (seen.add(identity)) result.put(value)
        }
        return result
    }

    private fun mergeWatchItems(local: JSONArray, cloud: JSONArray, watchedKeys: Set<String> = emptySet()): JSONArray {
        val rows = linkedMapOf<String, JSONObject>()
        fun add(array: JSONArray) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val key = listOf("mediaId", "mediaType", "season", "episode")
                    .joinToString(":") { item.optString(it, "0") }
                val previous = rows[key]
                rows[key] = if (previous == null) JSONObject(item.toString()) else mergeWatchItem(previous, item)
            }
        }
        add(local)
        add(cloud)
        return JSONArray().apply {
            rows.values.forEach { row ->
                val key = WatchedStore.key(row.optInt("mediaId"), row.optString("mediaType"),
                    row.optInt("season"), row.optInt("episode"))
                if (key in watchedKeys) row.put("positionMs", 0L)
                // Resume rows and favorites are sufficient; ordinary zero-progress
                // history does not need to live in the Supabase JSON payload.
                if (row.optBoolean("favorite") || row.optLong("positionMs") > 0L) put(row)
            }
        }
    }

    private fun mergeWatchItem(local: JSONObject, cloud: JSONObject): JSONObject {
        val merged = mergeJsonObjects(local, cloud)
        val localUpdated = local.optLong("updatedAt")
        val cloudUpdated = cloud.optLong("updatedAt")
        val latest = if (cloudUpdated > localUpdated) cloud else local
        merged.put("positionMs", latest.optLong("positionMs"))
        merged.put("updatedAt", maxOf(localUpdated, cloudUpdated))
        merged.put("favorite", local.optBoolean("favorite") || cloud.optBoolean("favorite"))
        val title = local.optString("title").takeIf(String::isNotBlank)
            ?: cloud.optString("title")
        if (title.isNotBlank()) merged.put("title", title)
        val poster = local.optString("poster").takeIf { it.isNotBlank() && it != "null" }
            ?: cloud.optString("poster").takeIf { it.isNotBlank() && it != "null" }
        if (poster != null) merged.put("poster", poster)
        return merged
    }

    private suspend fun applySnapshot(state: JSONObject) {
        applyingCloudSnapshot = true
        suppressLocalEventsUntilMs = android.os.SystemClock.elapsedRealtime() + 3000L
        try {
            val media = state.optJSONObject("media") ?: JSONObject()
            val watchedRows = media.optJSONArray("watched") ?: JSONArray()
            val watched = (0 until watchedRows.length()).map { watchedRows.getString(it) }.toSet()
            dao.clearAll()
            val rows = media.optJSONArray("watch_items") ?: JSONArray()
            for (i in 0 until rows.length()) runCatching {
                val row = rows.getJSONObject(i)
                val mediaId = row.getInt("mediaId")
                val mediaType = row.getString("mediaType")
                val season = row.optInt("season")
                val episode = row.optInt("episode")
                val favorite = row.optBoolean("favorite")
                val position = if (WatchedStore.key(mediaId, mediaType, season, episode) in watched) 0L else row.optLong("positionMs")
                if (favorite || position > 0L) dao.save(WatchItem(mediaId, mediaType, season, episode,
                    row.optString("title"), row.optString("poster").takeIf { it != "null" }, favorite, position, row.optLong("updatedAt")))
            }
            context.getSharedPreferences("ja_watched_v1", Context.MODE_PRIVATE).edit().putStringSet("watched", watched).commit()
            WatchedStore.replaceAll(context, watched)
            val orders = media.optJSONObject("favorite_order") ?: JSONObject()
            context.getSharedPreferences("ja_favorite_display_order_v1", Context.MODE_PRIVATE).edit()
                .putString("movie-ids", orders.optString("movie", "")).putString("tv-ids", orders.optString("tv", "")).commit()
            applyPrefs("ja_music_library", state.optJSONObject("music")?.optJSONObject("values"), stringSets = false)
            applyPrefs("ja_live_favorites", state.optJSONObject("iptv")?.optJSONObject("values"), stringSets = true)
            state.optJSONObject("radio")?.let { JaRadioBrowser(context).applySyncState(it) }
            state.optJSONObject("search")?.optJSONObject("values")?.let {
                applyPrefs(JaSearchHistory.PREFS, it, stringSets = false)
                // Cloud snapshots can contain duplicate or malformed legacy history.
                // Normalize it immediately so the local preference store is repaired.
                JaSearchHistory(context).all()
            }
            state.optJSONObject("settings")?.let { settings ->
                settings.optJSONObject("player_controls")?.let {
                    applyPrefs("ja_player_controls", it, stringSets = false)
                }
                settings.optJSONObject("weather")?.let {
                    applyPrefs("ja_weather", it, stringSets = false, keyFilter = { key -> key in weatherSettingKeys })
                }
                settings.optJSONObject("playback_sources")?.let {
                    applyPrefs("ja_playback_server_history_v1", it, stringSets = false)
                }
                settings.optJSONObject("source_preferences")?.let {
                    applyPrefs("ja_source_preferences_reset", it, stringSets = false)
                }
                settings.optJSONObject("iptv_security")?.let {
                    JaIptvPinStore(context).applySyncState(it)
                }
            }
            val credentials = state.optJSONObject("credentials")
            if (credentials?.has("deezer_arl") == true && !credentials.isNull("deezer_arl")) {
                val arl = credentials.optString("deezer_arl").takeIf { it.isNotBlank() && it != "null" }
                if (arl == null) JaMusicLabVault(context).clear() else JaMusicLabVault(context).save(arl)
            }
            cloudAppliedGeneration.value++

        } finally {
            applyingCloudSnapshot = false
        }
    }

    private fun applyPrefs(name: String, values: JSONObject?, stringSets: Boolean, keyFilter: (String) -> Boolean = { true }) {
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val syncedKey = { key: String -> keyFilter(key) && (!stringSets || key == "ids" || key == "favorite-events" || key == "order" || key.startsWith("group-order:") || key.startsWith("source-group-order:")) }
        val edit = prefs.edit()
        prefs.all.keys.filter(syncedKey).forEach(edit::remove)
        if (values != null) for (i in 0 until values.length()) {
            val key = values.names()?.optString(i) ?: continue
            if (!syncedKey(key)) continue
            when (val v = values.get(key)) {
                is JSONArray -> if (stringSets && key == "ids") edit.putStringSet(key, (0 until v.length()).map { v.getString(it) }.toSet()) else edit.putString(key, v.toString())
                is String -> edit.putString(key, v)
                is Boolean -> edit.putBoolean(key, v)
                is Int -> edit.putInt(key, v)
                is Long -> edit.putLong(key, v)
                is Double -> edit.putFloat(key, v.toFloat())
            }
        }
        edit.commit()
    }

    private fun stateHash(value: JSONObject): String = MessageDigest.getInstance("SHA-256")
        .digest(canonical(value).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(prefix = "{", postfix = "}") { key ->
            JSONObject.quote(key) + ":" + canonical(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        else -> value?.toString() ?: "null"
    }

    private fun isPristineLocal(state: JSONObject): Boolean {
        val media = state.optJSONObject("media") ?: JSONObject()
        if ((media.optJSONArray("watch_items")?.length() ?: 0) > 0 ||
            (media.optJSONArray("watched")?.length() ?: 0) > 0) return false
        val order = media.optJSONObject("favorite_order") ?: JSONObject()
        if (order.optString("movie").isNotBlank() || order.optString("tv").isNotBlank()) return false
        if ((state.optJSONObject("music")?.optJSONObject("values")?.length() ?: 0) > 0) return false
        if ((state.optJSONObject("search")?.optJSONObject("values")?.length() ?: 0) > 0) return false
        val settings = state.optJSONObject("settings") ?: JSONObject()
        if (listOf("player_controls", "weather", "playback_sources", "source_preferences").any { (settings.optJSONObject(it)?.length() ?: 0) > 0 }) return false
        val iptvSecurity = settings.optJSONObject("iptv_security")
        if (iptvSecurity != null && (iptvSecurity.optLong("updated_at") > 0L ||
                iptvSecurity.optString("pin_hash").let { it.isNotBlank() && it != "null" } ||
                iptvSecurity.optBoolean("adult_group_enabled"))) return false
        val iptv = state.optJSONObject("iptv")?.optJSONObject("values") ?: JSONObject()
        for (key in iptv.keys()) {
            val value = iptv.get(key)
            if (value is JSONArray) {
                if ((0 until value.length()).any { value.optString(it) != JA_WEATHER_CHANNEL }) return false
            } else if (value is String && value.isNotBlank()) {
                val rows = runCatching { JSONArray(value) }.getOrNull()
                if (rows == null || (0 until rows.length()).any { rows.optString(it) != JA_WEATHER_CHANNEL }) return false
            } else if (value !is Boolean) return false
        }
        val radio = state.optJSONObject("radio") ?: JSONObject()
        if ((radio.optJSONArray("favorites")?.length() ?: 0) > 0 ||
            (radio.optJSONArray("recent")?.length() ?: 0) > 0) return false
        val arl = state.optJSONObject("credentials")?.optString("deezer_arl").orEmpty()
        return arl.isBlank() || arl == "null"
    }

    private fun emptySnapshot() = JSONObject().put("schema", 4)
        .put("media", JSONObject().put("watch_items", JSONArray()).put("watched", JSONArray())
            .put("favorite_order", JSONObject().put("movie", "").put("tv", "")))
        .put("music", JSONObject().put("values", JSONObject()))
        .put("radio", JSONObject().put("favorites", JSONArray()).put("recent", JSONArray()))
        .put("iptv", JSONObject().put("values", JSONObject()))
        .put("search", JSONObject().put("values", JSONObject()))
        .put("settings", JSONObject().put("player_controls", JSONObject()).put("weather", JSONObject())
            .put("playback_sources", JSONObject()).put("source_preferences", JSONObject())
            .put("iptv_security", JSONObject().put("pin_salt", JSONObject.NULL).put("pin_hash", JSONObject.NULL)
                .put("adult_group_enabled", false).put("updated_at", 0L)))
        .put("credentials", JSONObject().put("deezer_arl", JSONObject.NULL))
}
