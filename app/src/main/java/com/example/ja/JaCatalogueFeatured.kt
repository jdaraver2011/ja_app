package com.example.ja

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** A fixed header above the scrolling catalogue, using the Home carousel and controls. */
@Composable
internal fun JaCatalogueFeatured(
    category: String,
    repo: TmdbRepository,
    movies: List<TitleItem>,
    shows: List<TitleItem>,
    filterMovies: (List<TitleItem>) -> List<TitleItem>,
    weatherFocus: FocusRequester,
    onOpenTitle: (TitleItem) -> Unit
) {
    var fetched by remember(category, repo) { mutableStateOf(emptyList<TitleItem>() to emptyList<TitleItem>()) }
    LaunchedEffect(category, repo) {
        suspend fun optional(block: suspend () -> List<TitleItem>): List<TitleItem> = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        fetched = when (category) {
            "Movies" -> optional { repo.movies() } to emptyList()
            "TV" -> emptyList<TitleItem>() to optional { repo.shows() }
            "Anime" -> coroutineScope {
                val films = async { optional { repo.anime("movie", 1) } }
                val series = async { optional { repo.anime("tv", 1) } }
                films.await() to series.await()
            }
            else -> emptyList<TitleItem>() to emptyList()
        }
    }
    val films = when (category) {
        "Movies" -> movies.ifEmpty { filterMovies(fetched.first) }
        "Anime" -> fetched.first
        else -> emptyList()
    }
    val series = when (category) {
        "TV" -> shows.ifEmpty { fetched.second }
        "Anime" -> fetched.second
        else -> emptyList()
    }
    val titles = rememberWeeklyFeatured(films, series)
    if (titles.isNotEmpty()) {
        JaFeaturedCarousel(titles, false, remember { FocusRequester() }, onOpenTitle,
            label = when (category) {
                "Movies" -> "FEATURED MOVIES"
                "TV" -> "FEATURED TV SHOWS"
                else -> "FEATURED ANIME"
            }, weatherFocus = weatherFocus)
        Spacer(Modifier.height(12.dp))
    }
}
