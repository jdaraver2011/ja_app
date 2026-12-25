package com.example.ja

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONArray
import java.net.URLEncoder


/** Ordered genre row; a title may appear in multiple matching genre rows. */
data class GenreRow(val name: String, val titles: List<TitleItem>, val genreId: Int = 0,
    val nextPage: Int = 1, val totalPages: Int = 500) {
    val hasMore: Boolean get() = genreId > 0 && nextPage <= minOf(totalPages,500)
}

private data class GenreQuery(val name: String, val genreId: Int)

// Display order is alphabetical. Each genre has independent membership.
private val movieGenres = listOf(
    GenreQuery("Action", 28), GenreQuery("Adventure", 12), GenreQuery("Animation", 16),
    GenreQuery("Comedy", 35), GenreQuery("Crime", 80), GenreQuery("Documentary", 99),
    GenreQuery("Drama", 18), GenreQuery("Family", 10751), GenreQuery("Fantasy", 14),
    GenreQuery("History", 36), GenreQuery("Horror", 27), GenreQuery("Music", 10402),
    GenreQuery("Mystery", 9648), GenreQuery("Romance", 10749), GenreQuery("Science Fiction", 878),
    GenreQuery("TV Movie", 10770), GenreQuery("Thriller", 53), GenreQuery("War", 10752),
    GenreQuery("Western", 37)
)
private val tvGenres = listOf(
    GenreQuery("Action & Adventure", 10759), GenreQuery("Animation", 16),
    GenreQuery("Comedy", 35), GenreQuery("Crime", 80), GenreQuery("Documentary", 99),
    GenreQuery("Drama", 18), GenreQuery("Family", 10751), GenreQuery("Kids", 10762),
    GenreQuery("Mystery", 9648), GenreQuery("News", 10763), GenreQuery("Reality", 10764),
    GenreQuery("Sci-Fi & Fantasy", 10765), GenreQuery("Soap", 10766),
    GenreQuery("Talk", 10767), GenreQuery("War & Politics", 10768), GenreQuery("Western", 37)
)

internal fun navigationGenreNames(type: String): List<String> =
    (if (type == "tv") tvGenres else movieGenres).map { it.name }

class TmdbRepository {
    private var movieGenreDate = java.time.LocalDate.now()
    private val genreCache = mutableMapOf<String, List<GenreRow>>()
    private val freshGenres = JaTimedCache<String, List<GenreRow>>(2, 600_000L)
    private val seasonCache = JaTimedCache<Int, List<Int>>(24, 300_000L)
    private val episodeCache = JaTimedCache<String, List<EpisodeItem>>(32, 300_000L)
    private val animeMembership = JaTimedCache<Pair<String, Int>, Boolean>(512, 86_400_000L)
    fun cachedGenreRows(type: String): List<GenreRow>? = genreCache[type]
    private val client = JaTmdbHttp.client
    private suspend fun fetch(path: String): JSONObject = withContext(Dispatchers.IO) {
        require(BuildConfig.TMDB_API_KEY.isNotBlank()) { "Set TMDB_API_KEY in local.properties" }
        val separator = if ('?' in path) '&' else '?'
        val url = "https://api.themoviedb.org/3/$path${separator}api_key=${BuildConfig.TMDB_API_KEY}"
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) error("TMDB HTTP ${response.code}")
            JSONObject(response.body?.string() ?: error("Empty TMDB response"))
        }
    }
    private fun parse(obj: JSONObject, type: String): TitleItem = TitleItem(
        obj.optInt("id"), obj.optString(if (type == "tv") "name" else "title"),
        obj.optString("overview"), obj.optString("poster_path").takeIf { it.startsWith("/") },
        obj.optString("backdrop_path").takeIf { it.startsWith("/") }, type, obj.optDouble("vote_average", 0.0)
    )
    private fun list(array: JSONArray, fallback: String): List<TitleItem> = (0 until array.length()).mapNotNull { i ->
        val obj = array.optJSONObject(i) ?: return@mapNotNull null
        val type = obj.optString("media_type", fallback)
        if (type == "movie" || type == "tv") parse(obj, type) else null
    }
    /** TMDB's official external identifiers; an IMDb ID is not a TMDB ID. */
    suspend fun imdbId(media: TitleItem): String? {
        val result = when (media.type) {
            "movie" -> fetch("movie/${media.id}/external_ids")
            "tv" -> fetch("tv/${media.id}/external_ids")
            else -> return null
        }
        return result.optString("imdb_id").takeIf { it.matches(Regex("tt[0-9]+")) }
    }

    /** Load each genre independently toward 50 distinct titles, retaining the full final page.
     * A title is never consumed by an earlier genre. Movie discovery keeps
     * the same release cutoff as Popular and Search genre browsing.
     */
    suspend fun genreRows(type: String, onPartial: (List<GenreRow>) -> Unit = {}): List<GenreRow> {
        require(type == "movie" || type == "tv")
        val today = java.time.LocalDate.now()
        if (type == "movie" && movieGenreDate != today) {
            movieGenreDate = today
            genreCache.remove(type)
        }
        val freshKey = if (type == "movie") "$type:$today" else type
        freshGenres.get(freshKey)?.let { onPartial(it); return it }
        val categories = if (type == "movie") movieGenres else tvGenres
        val validIds = categories.map { it.genreId }.toSet()
        val nextPage = categories.associate { it.genreId to 1 }.toMutableMap()
        val lastPage = categories.associate { it.genreId to 9 }.toMutableMap()
        val totalPages = categories.associate { it.genreId to 500 }.toMutableMap()
        val maxPages = 9
        val targetCount = 50
        val catalog = JaGenreCatalog<TitleItem>(categories.map { it.genreId }.toIntArray(), Int.MAX_VALUE)

        suspend fun collect(genreId: Int, pageCount: Int) {
            repeat(pageCount) {
                val page = nextPage.getValue(genreId)
                if (page > minOf(maxPages, lastPage.getValue(genreId))) return
                val releaseFilter = if (type == "movie") "&primary_release_date.lte=${JaMovieReleaseRules.releasedThrough(today)}" else ""
                val response = fetch("discover/$type?sort_by=popularity.desc&include_adult=false&with_genres=$genreId&page=$page$releaseFilter")
                nextPage[genreId] = page + 1
                totalPages[genreId] = response.optInt("total_pages",1).coerceIn(1,500)
                lastPage[genreId] = minOf(maxPages,totalPages.getValue(genreId))
                val results = response.optJSONArray("results") ?: return
                for (i in 0 until results.length()) {
                    val obj = results.optJSONObject(i) ?: continue
                    if (type == "movie" && JaMovieReleaseRules.classify(obj.optString("release_date"), today) !=
                        JaMovieReleaseRules.Bucket.RELEASED) continue
                    val id = obj.optInt("id")
                    if (id <= 0) continue
                    if (type == "movie" && !JaVidSrcCatalog.includeMovie(id)) continue
                    val rawIds = obj.optJSONArray("genre_ids") ?: continue
                    val ids = (0 until rawIds.length())
                        .map { rawIds.optInt(it) }
                        .filter { it in validIds }
                        .toSet()
                    if (genreId !in ids) continue
                    catalog.add(genreId, id, parse(obj, type))
                }
                if (results.length() == 0) return
            }
        }

        fun allocate(): Map<Int, List<TitleItem>> = categories.associate {
            it.genreId to catalog.titles(it.genreId)
        }

        fun row(category: GenreQuery, titles: List<TitleItem>) = GenreRow(category.name,titles,
            category.genreId,nextPage.getValue(category.genreId),totalPages.getValue(category.genreId))

        val limit = Semaphore(3)
        var successes = 0
        var firstError: Exception? = null
        suspend fun collectSafely(category: GenreQuery, pages: Int) {
            try {
                limit.withPermit { collect(category.genreId, pages) }
                successes++
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (firstError == null) firstError = error
                lastPage[category.genreId] = 0
                android.util.Log.w("JA_CATALOG", "GENRE_LOAD_FAILED genre=${category.genreId}", error)
            }
        }
        // Coroutines inherit the caller dispatcher. Response parsing and merges
        // run serially on Main; only blocking HTTP executes on Dispatchers.IO.
        // Keep cached complete rows visible throughout background refresh.
        coroutineScope {
            categories.map { category -> async {
                collectSafely(category, 1)
                if (genreCache[type] == null) {
                    val allocated = allocate()
                    onPartial(categories.map { row(it, allocated.getValue(it.genreId)) })
                }
            } }.awaitAll()
        }
        if (successes == 0) throw (firstError ?: IllegalStateException("No catalogue rows loaded"))
        var assigned = allocate()
        for (round in 1 until maxPages) {
            val shortGenres = categories.filter { category ->
                assigned.getValue(category.genreId).size < targetCount &&
                    nextPage.getValue(category.genreId) <= lastPage.getValue(category.genreId)
            }
            if (shortGenres.isEmpty()) break
            coroutineScope { shortGenres.map { category -> async { collectSafely(category, 1) } }.awaitAll() }
            assigned = allocate()
            if (genreCache[type] == null) onPartial(categories.map {
                row(it, assigned.getValue(it.genreId))
            })
        }
        val rows = categories.map { category ->
            val fresh = assigned.getValue(category.genreId)
            if(fresh.isEmpty()) genreCache[type]?.firstOrNull { it.genreId == category.genreId } ?: row(category,fresh)
            else row(category,fresh)
        }
        genreCache[type] = rows
        // Partial network failures may be displayed, but remain eligible for retry.
        if (firstError == null) freshGenres.put(freshKey, rows)
        onPartial(rows)
        return rows
    }

    /** Continue one row from its last successfully fetched TMDB page. */
    suspend fun moreGenre(type: String, row: GenreRow): GenreRow {
        require(type == "movie" || type == "tv")
        require((if(type == "movie") movieGenres else tvGenres).any { it.genreId == row.genreId })
        if(!row.hasMore)return row
        val batch=JaCatalogBatch(row.nextPage-1,row.totalPages,1)
        val page=batch.nextPage
        val today=java.time.LocalDate.now()
        val releaseFilter=if(type == "movie") "&primary_release_date.lte=${JaMovieReleaseRules.releasedThrough(today)}" else ""
        val response=fetch("discover/$type?sort_by=popularity.desc&include_adult=false&with_genres=${row.genreId}&page=$page$releaseFilter")
        val items=response.optJSONArray("results") ?: error("TMDB returned an invalid genre page")
        val added=mutableListOf<TitleItem>()
        for(i in 0 until items.length()) {
            val obj=items.optJSONObject(i) ?: continue
            if(type == "movie" && JaMovieReleaseRules.classify(obj.optString("release_date"),today) != JaMovieReleaseRules.Bucket.RELEASED)continue
            val id=obj.optInt("id");if(id<=0)continue
            if(type == "movie" && !JaVidSrcCatalog.includeMovie(id))continue
            val ids=obj.optJSONArray("genre_ids") ?: continue
            if((0 until ids.length()).none { ids.optInt(it)==row.genreId })continue
            added.add(parse(obj,type))
        }
        batch.accept(response.optInt("page",page),response.optInt("total_pages",page))
        val next=row.copy(titles=(row.titles+added).distinctBy { it.type to it.id },
            nextPage=batch.nextPage,totalPages=batch.totalPages)
        val rows=genreCache[type].orEmpty().map { if(it.genreId==row.genreId)next else it }
        if(rows.isNotEmpty()) {
            genreCache[type]=rows
            val freshKey=if(type=="movie") "$type:$today" else type
            if(freshGenres.get(freshKey)!=null)freshGenres.put(freshKey,rows)
        }
        if(type=="movie")added.forEach { JaVidSrcCatalog.observe(it) }
        return next
    }

    suspend fun trending(): List<TitleItem> = list(fetch("trending/all/week").getJSONArray("results"), "movie")
    suspend fun movies(): List<TitleItem> = list(fetch("movie/popular").getJSONArray("results"), "movie")
    suspend fun shows(): List<TitleItem> = list(fetch("tv/popular").getJSONArray("results"), "tv")
    /** Featured titles originate in the US and have English as their original language. */
    suspend fun featuredUsEnglish(type: String): List<TitleItem> {
        require(type == "movie" || type == "tv")
        val today = java.time.LocalDate.now()
        val dateField = if (type == "movie") "primary_release_date" else "first_air_date"
        val through = if (type == "movie") JaMovieReleaseRules.releasedThrough(today) else today.toString()
        val results = fetch("discover/$type?sort_by=popularity.desc&include_adult=false&with_origin_country=US&with_original_language=en&language=en-US&${dateField}.lte=$through").getJSONArray("results")
        return (0 until results.length()).mapNotNull { index ->
            val obj = results.optJSONObject(index) ?: return@mapNotNull null
            val releaseDate = obj.optString(if (type == "movie") "release_date" else "first_air_date")
            val release = JaMovieReleaseRules.classify(releaseDate, today)
            if (release != JaMovieReleaseRules.Bucket.RELEASED &&
                !(type == "tv" && release == JaMovieReleaseRules.Bucket.TODAY)) return@mapNotNull null
            if (obj.optString("original_language") != "en") return@mapNotNull null
            val countries = obj.optJSONArray("origin_country")
            if (type == "tv" && (countries == null || (0 until countries.length()).none { countries.optString(it) == "US" }))
                return@mapNotNull null
            parse(obj, type)
        }
    }
    suspend fun anime(type: String, page: Int, newest: Boolean = false): List<TitleItem> {
        require(type == "movie" || type == "tv")
        val sort = if (newest && type == "tv") "first_air_date.desc" else "popularity.desc"
        val aired = if (newest && type == "tv") "&first_air_date.lte=${java.time.LocalDate.now()}" else ""
        val response = fetch(
            "discover/$type?with_genres=16&with_original_language=ja&include_adult=false&sort_by=$sort&page=$page$aired"
        )
        return list(response.getJSONArray("results"), type).also { titles ->
            titles.forEach { animeMembership.put(it.type to it.id, true) }
        }
    }
    suspend fun isAnime(type: String, id: Int): Boolean {
        if (id <= 0 || type !in setOf("movie", "tv")) return false
        val key = type to id
        animeMembership.get(key)?.let { return it }
        val details = fetch("$type/$id")
        val genres = details.optJSONArray("genres")
        val matches = details.optString("original_language") == "ja" && genres != null &&
            (0 until genres.length()).any { genres.optJSONObject(it)?.optInt("id") == 16 }
        animeMembership.put(key, matches)
        return matches
    }
    suspend fun search(query: String): List<TitleItem> = list(fetch("search/multi?query=${URLEncoder.encode(query, "UTF-8")}").getJSONArray("results"), "movie")
    suspend fun seasons(id: Int): List<Int> {
        seasonCache.get(id)?.let { return it }
        val arr = fetch("tv/$id").getJSONArray("seasons")
        return (0 until arr.length()).map { arr.getJSONObject(it).getInt("season_number") }.filter { it > 0 }.also { seasonCache.put(id, it) }
    }
    suspend fun relatedMovies(id: Int): List<TitleItem> =
        list(fetch("movie/$id/recommendations?language=en-US").getJSONArray("results"), "movie")
            .filter { it.type == "movie" && it.id != id && it.posterUrl != null }
            .distinctBy { it.id }.take(12)
    suspend fun relatedTvShows(id: Int): List<TitleItem> =
        list(fetch("tv/$id/recommendations?language=en-US").getJSONArray("results"), "tv")
            .filter { it.type == "tv" && it.id != id && it.posterUrl != null }
            .distinctBy { it.id }.take(12)
    suspend fun episodes(id: Int, season: Int): List<EpisodeItem> {
        val key = "$id:$season"
        episodeCache.get(key)?.let { return it }
        val arr = fetch("tv/$id/season/$season").getJSONArray("episodes")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            EpisodeItem(season, it.getInt("episode_number"), it.optString("name"),
                it.optString("air_date").takeIf { date -> date.isNotBlank() && date != "null" },
                it.optString("still_path").takeIf { path -> path.startsWith("/") })
        }.also { episodeCache.put(key, it) }
    }
}
