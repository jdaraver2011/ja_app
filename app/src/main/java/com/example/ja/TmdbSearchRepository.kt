package com.example.ja

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** TMDB search and paged browsing adapter. */
enum class JaSearchMode(val label: String) {
    ALL("All"), TITLES("Titles"), PEOPLE("People"), GENRES("Genres")
}

enum class JaPersonCategory { CAST, CREW, DIRECTOR }

data class JaSearchPerson(
    val credit: TmdbPersonCredit,
    val department: String?,
    val knownFor: String?,
    val categories: Set<JaPersonCategory> = emptySet()
)

data class JaSearchGenre(val id: Int, val name: String, val type: String) {
    val displayType: String get() = when (type) { "movie" -> "Movies"; "tv" -> "TV"; else -> "All titles" }
}

data class JaSearchResponse(
    val titles: List<TitleItem> = emptyList(),
    val people: List<JaSearchPerson> = emptyList(),
    val genres: List<JaSearchGenre> = emptyList(),
    val peoplePage: Int = 0,
    val peopleTotalPages: Int = 0
)

data class JaPersonPage(val people: List<JaSearchPerson>, val page: Int, val totalPages: Int)

/** One TMDB page (normally 20 titles) and pagination metadata. */
data class JaTitlePage(
    val titles: List<TitleItem>,
    val page: Int,
    val totalPages: Int
) {
    val hasMore: Boolean get() = page < totalPages
}

class TmdbSearchRepository {
    private val http = JaTmdbHttp.client
    private var genreCache: List<JaSearchGenre>? = null
    private val personCategories = ConcurrentHashMap<Int, Set<JaPersonCategory>>()
    private val creditRequests = Semaphore(4)
    private suspend fun fetch(path: String, params: Map<String, String> = emptyMap()): JSONObject =
        withContext(Dispatchers.IO) {
            val apiKey = BuildConfig.TMDB_API_KEY
            require(apiKey.isNotBlank()) { "TMDB API key is not configured" }
            val builder = HttpUrl.Builder().scheme("https").host("api.themoviedb.org")
                .addPathSegment("3")
            path.split('/').forEach { builder.addPathSegment(it) }
            builder.addQueryParameter("api_key", apiKey)
                .addQueryParameter("language", "en-US")
            params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
            http.newCall(Request.Builder().url(builder.build()).get().build()).execute().use { response ->
                if (!response.isSuccessful) error("TMDB search HTTP ${response.code}")
                JSONObject(response.body?.string() ?: error("TMDB returned an empty response"))
            }
        }

    private fun clean(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun asTitle(json: JSONObject, type: String): TitleItem? {
        if (type != "movie" && type != "tv") return null
        if (json.optBoolean("adult", false)) return null
        val id = json.optInt("id")
        val title = clean(json.optString(if (type == "tv") "name" else "title"))
        if (id <= 0 || title == null) return null
        return TitleItem(
            id = id, title = title, overview = clean(json.optString("overview")).orEmpty(),
            poster = clean(json.optString("poster_path"))?.takeIf { it.startsWith('/') },
            backdrop = clean(json.optString("backdrop_path"))?.takeIf { it.startsWith('/') },
            type = type,
            rating = json.optDouble("vote_average", 0.0).takeIf { it.isFinite() } ?: 0.0
        )
    }

    private fun asPerson(json: JSONObject): JaSearchPerson? {
        if (json.optBoolean("adult", false)) return null
        val id = json.optInt("id")
        val name = clean(json.optString("name"))
        if (id <= 0 || name == null) return null
        val works = json.optJSONArray("known_for")
        val knownFor = (0 until (works?.length() ?: 0)).mapNotNull { i ->
            works?.optJSONObject(i)?.let { it.optString("title", it.optString("name")) }?.let(::clean)
        }.take(3).joinToString(" • ").ifBlank { null }
        return JaSearchPerson(
            TmdbPersonCredit(
                id = id, name = name, role = "",
                profilePath = clean(json.optString("profile_path"))?.takeIf { it.startsWith('/') }
            ),
            department = clean(json.optString("known_for_department")),
            knownFor = knownFor
        )
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList()
        else (0 until length()).mapNotNull { this.optJSONObject(it) }

    private suspend fun genres(): List<JaSearchGenre> {
        genreCache?.let { return it }
        val all = mutableListOf<JaSearchGenre>()
        for (type in listOf("movie", "tv")) {
            val root = fetch("genre/$type/list")
            for (item in root.optJSONArray("genres").objects()) {
                val id = item.optInt("id")
                val name = clean(item.optString("name"))
                if (id > 0 && name != null) all.add(JaSearchGenre(id, name, type))
            }
        }
        val sorted = all.distinctBy { it.type to it.id }
            .sortedWith(compareBy<JaSearchGenre> { it.name }.thenBy { it.type })
        genreCache = sorted
        return sorted
    }

    private suspend fun categorizePeople(people: List<JaSearchPerson>): List<JaSearchPerson> = coroutineScope {
        people.map { person -> async {
            val id = person.credit.id
            val categories = personCategories[id] ?: try {
                val credits = creditRequests.withPermit { fetch("person/$id/combined_credits") }
                val cast = credits.optJSONArray("cast").objects().any { credit ->
                    val character = credit.optString("character").trim().lowercase()
                    val selfAppearance = Regex("""\b(self|himself|herself|themselves|archive footage)\b""").containsMatchIn(character)
                    !selfAppearance && (character.isNotBlank() || person.department.equals("Acting", ignoreCase = true))
                }
                val jobs = credits.optJSONArray("crew").objects().map { it.optString("job").trim().lowercase() }
                val directors = setOf("director", "co-director", "series director", "episode director", "supervising director")
                buildSet {
                    if (cast && (person.department.equals("Acting", ignoreCase = true) || jobs.none { it in directors })) {
                        add(JaPersonCategory.CAST)
                    }
                    if (jobs.any { it in directors }) add(JaPersonCategory.DIRECTOR)
                    if (jobs.any { it.isNotBlank() && it !in directors }) add(JaPersonCategory.CREW)
                }.ifEmpty { setOf(JaPersonCategory.CREW) }.also { personCategories[id] = it }
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) {
                // Keep the person visible if credit lookup fails, without caching an unverified classification.
                when (person.department?.lowercase()) {
                    "acting" -> setOf(JaPersonCategory.CAST)
                    else -> setOf(JaPersonCategory.CREW)
                }
            }
            person.copy(categories = categories)
        } }.awaitAll()
    }

    /** TMDB person search includes cast and every crew department. */
    suspend fun searchPeople(rawQuery: String, page: Int = 1): JaPersonPage {
        require(page in 1..500)
        val query = rawQuery.trim()
        if (query.isEmpty()) return JaPersonPage(emptyList(), 0, 0)
        val json = fetch("search/person", mapOf("query" to query, "include_adult" to "false", "page" to page.toString()))
        val people = json.optJSONArray("results").objects().mapNotNull(::asPerson).distinctBy { it.credit.id }
        return JaPersonPage(categorizePeople(people), json.optInt("page", page).coerceIn(1, 500),
            json.optInt("total_pages", page).coerceIn(1, 500))
    }

    suspend fun search(rawQuery: String, mode: JaSearchMode): JaSearchResponse {
        val query = rawQuery.trim()
        if (mode == JaSearchMode.GENRES) {
            return JaSearchResponse(genres = genres().filter {
                query.isBlank() || it.name.contains(query, ignoreCase = true)
            })
        }
        if (query.isBlank()) return JaSearchResponse()
        if (mode == JaSearchMode.PEOPLE) {
            val page = searchPeople(query)
            return JaSearchResponse(people = page.people, peoplePage = page.page, peopleTotalPages = page.totalPages)
        }
        val entries = fetch("search/multi", mapOf("query" to query, "include_adult" to "false"))
            .optJSONArray("results").objects()
        val titles = entries.mapNotNull { asTitle(it, it.optString("media_type")) }
            .distinctBy { it.type to it.id }
        if (mode == JaSearchMode.TITLES) return JaSearchResponse(titles = titles)
        val multiPeople = entries.asSequence().filter { it.optString("media_type") == "person" }
            .mapNotNull(::asPerson).distinctBy { it.credit.id }.toList()
        // Person search includes all departments, including people omitted by multi-search.
        val page = try { searchPeople(query) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            Log.w("JA_SEARCH", "People search unavailable", error)
            JaPersonPage(emptyList(), 0, 0)
        }
        val people = (page.people + categorizePeople(multiPeople.filter { candidate -> page.people.none { it.credit.id == candidate.credit.id } })).distinctBy { it.credit.id }
        val matchedGenres = try {
            genres().filter { it.name.contains(query, ignoreCase = true) }
                .distinctBy { it.name.lowercase() }.map { it.copy(type = "all") }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { emptyList() }
        return JaSearchResponse(titles, people, matchedGenres, page.page, page.totalPages)
    }

    private fun titlePage(json: JSONObject, type: String, requestedPage: Int,
        bucket: JaMovieReleaseRules.Bucket? = null, today: LocalDate = LocalDate.now()): JaTitlePage {
        val results = json.optJSONArray("results") ?: error("TMDB returned an invalid title page")
        val titles = results.objects().filter {
            type != "movie" || bucket == null || (JaMovieReleaseRules.classify(it.optString("release_date"), today) == bucket &&
                (bucket != JaMovieReleaseRules.Bucket.RELEASED || JaVidSrcCatalog.includeMovie(it.optInt("id"))))
        }.mapNotNull { asTitle(it, type) }
            .distinctBy { it.type to it.id }
        // TMDB limits listing/discover pagination; don't request beyond page 500.
        val total = json.optInt("total_pages", requestedPage).coerceIn(1, 500)
        return JaTitlePage(titles, json.optInt("page", requestedPage).coerceIn(1, 500), total)
    }

    /** Popularity-sorted movies with a primary release date by yesterday. */
    suspend fun popularMoviesPage(page: Int): JaTitlePage {
        require(page in 1..500) { "Invalid TMDB movie page" }
        val today = LocalDate.now()
        val json = fetch("discover/movie", movieReleaseParams(today) + mapOf(
            "page" to page.toString(), "include_adult" to "false", "sort_by" to "popularity.desc"
        ))
        return titlePage(json, "movie", page, JaMovieReleaseRules.Bucket.RELEASED, today)
    }

    /** Only confirmed future primary releases. Never infer upcoming from missing metadata. */
    suspend fun otherMoviesPage(page: Int): JaTitlePage {
        require(page in 1..500) { "Invalid TMDB upcoming page" }
        val today = LocalDate.now()
        val json = fetch("discover/movie", movieUpcomingParams(today) + mapOf(
            "page" to page.toString(), "include_adult" to "false", "sort_by" to "popularity.desc"
        ))
        return titlePage(json, "movie", page, JaMovieReleaseRules.Bucket.UPCOMING, today)
    }

    /** TMDB's standard TV/popular list: numeric TMDB IDs and 20-result pages. */
    suspend fun popularShowsPage(page: Int): JaTitlePage {
        require(page in 1..500) { "Invalid TMDB TV page" }
        val json = fetch("tv/popular", mapOf("page" to page.toString(), "include_adult" to "false"))
        return titlePage(json, "tv", page)
    }

    /** Browse the chosen TMDB movie or TV genre, preserving pagination metadata. */
    suspend fun genreTitlesPage(genre: JaSearchGenre, page: Int): JaTitlePage {
        if (genre.type == "all") {
            val matches = genres().filter { it.name.equals(genre.name, ignoreCase = true) }
            val pages = coroutineScope { matches.map { match -> async {
                try { genreTitlesPage(match, page) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            } }.awaitAll().filterNotNull() }
            return JaTitlePage(pages.flatMap { it.titles }.distinctBy { it.type to it.id }, page,
                pages.maxOfOrNull { it.totalPages } ?: page)
        }
        require(genre.type == "movie" || genre.type == "tv")
        require(page in 1..500) { "Invalid TMDB genre page" }
        val today = LocalDate.now()
        val json = fetch("discover/${genre.type}", (if (genre.type == "movie") movieReleaseParams(today) else emptyMap()) + mapOf(
            "with_genres" to genre.id.toString(),
            "sort_by" to "popularity.desc", "include_adult" to "false", "page" to page.toString()
        ))
        return titlePage(json, genre.type, page,
            if (genre.type == "movie") JaMovieReleaseRules.Bucket.RELEASED else null, today)
    }

    // Retain the old entry point for other consumers of the search repository.
    suspend fun genreTitles(genre: JaSearchGenre): List<TitleItem> = genreTitlesPage(genre, 1).titles
}
