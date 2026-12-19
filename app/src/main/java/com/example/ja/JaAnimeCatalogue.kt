package com.example.ja

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val ANIME_LOAD_SIZE = 100

internal class JaAnimeBrowseState {
    val grid = LazyGridState()
    val titlesState = mutableStateOf(emptyList<TitleItem>())
    val nextPageState = mutableIntStateOf(1)
    val limitState = mutableIntStateOf(ANIME_LOAD_SIZE)
    val retryState = mutableIntStateOf(0)
    val loadingState = mutableStateOf(true)
    val errorState = mutableStateOf(false)
    val hasMoreState = mutableStateOf(true)
    val savedKeysState = mutableStateOf(emptySet<Pair<String, Int>>())
}

@Composable
internal fun JaAnimeCatalogue(
    repo: TmdbRepository,
    subRequester: FocusRequester,
    returnFocus: JaTitleReturnFocus,
    view: String,
    onView: (String) -> Unit,
    history: List<WatchItem>,
    movieFavoriteIds: List<Int>,
    tvFavoriteIds: List<Int>,
    onFocusLevel: (Int) -> Unit,
    mark: (TitleItem) -> TitleItem,
    onOpen: (TitleItem) -> Unit,
    onContinue: (TitleItem, WatchItem) -> Unit,
    browseStates: MutableMap<String, JaAnimeBrowseState>
) {
    val state = browseStates.getOrPut(view) { JaAnimeBrowseState() }
    var titles by state.titlesState
    var nextPage by state.nextPageState
    var visibleLimit by state.limitState
    var retry by state.retryState
    var loading by state.loadingState
    var error by state.errorState
    var hasMore by state.hasMoreState
    val savedView = view == "Favorites" || view == "Continue"
    val savedItems = remember(view, history, movieFavoriteIds, tvFavoriteIds) {
        when (view) {
            "Favorites" -> {
                val lookup = history.filter { it.favorite }.associateBy { it.mediaType to it.mediaId }
                movieFavoriteIds.mapNotNull { lookup["movie" to it] } +
                    tvFavoriteIds.mapNotNull { lookup["tv" to it] }
            }
            "Continue" -> history.asSequence()
                .filter { it.positionMs > 0 && (it.mediaType == "movie" || it.mediaType == "tv" && it.episode > 0) }
                .sortedByDescending { it.updatedAt }
                .distinctBy { it.mediaType to it.mediaId }
                .toList()
            else -> emptyList()
        }
    }
    val savedKeys = savedItems.map { it.mediaType to it.mediaId }
    var animeSavedKeys by state.savedKeysState
    LaunchedEffect(repo, view, savedKeys, retry) {
        if (!savedView) return@LaunchedEffect
        loading = true
        error = false
        val confirmed = mutableSetOf<Pair<String, Int>>()
        try {
            for (batch in savedKeys.chunked(4)) {
                val results = coroutineScope {
                    batch.map { key ->
                        async {
                            try {
                                key to repo.isAnime(key.first, key.second)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                key to null
                            }
                        }
                    }.awaitAll()
                }
                results.forEach { (key, matches) ->
                    if (matches == true) confirmed.add(key)
                    if (matches == null) error = true
                }
                animeSavedKeys = confirmed.toSet()
            }
            animeSavedKeys = confirmed.toSet()
        } finally {
            loading = false
        }
    }
    LaunchedEffect(repo, view, visibleLimit, retry) {
        if (savedView || !hasMore || titles.size >= visibleLimit) {
            if (!savedView) loading = false
            return@LaunchedEffect
        }
        loading = true
        error = false
        try {
            val batchEnd = minOf(500, nextPage + 9)
            while (hasMore && titles.size < visibleLimit && nextPage <= batchEnd) {
                val page = nextPage
                val added = when (view) {
                    "Movies" -> repo.anime("movie", page)
                    "TV" -> repo.anime("tv", page)
                    "New Series" -> repo.anime("tv", page, newest = true)
                    else -> coroutineScope {
                        val movies = async { repo.anime("movie", page) }
                        val series = async { repo.anime("tv", page) }
                        val movieTitles = movies.await()
                        val tvTitles = series.await()
                        (0 until maxOf(movieTitles.size, tvTitles.size)).flatMap { index ->
                            listOfNotNull(movieTitles.getOrNull(index), tvTitles.getOrNull(index))
                        }
                    }
                }
                titles = (titles + added).distinctBy { it.type to it.id }
                hasMore = added.isNotEmpty() && page < 500
                nextPage++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    Text("Anime · $view", color = JaDesignColors.mutedText)
    Spacer(Modifier.height(10.dp))
    val gridState = state.grid
    val compact = jaLandscapeCatalogue()
    val catalogueFocus = JaFirstGridTitleFocus(gridState, if (savedView) savedItems.isNotEmpty() else titles.isNotEmpty())
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 152.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize().onFocusChanged { if (it.hasFocus) onFocusLevel(2) }.focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        val visibleSaved = savedItems.filter { (it.mediaType to it.mediaId) in animeSavedKeys }
        items(if (savedView) emptyList() else titles.take(visibleLimit), key = { "${it.type}:${it.id}" }, contentType = { "poster" }) { item ->
            JaSearchTitleCard(mark(item), compact = compact, returnFocus = returnFocus,
                modifier = Modifier.jaGridTitleNavigation(catalogueFocus, gridState,
                    "${item.type}:${item.id}", item == titles.firstOrNull()),
                returnKey = "Anime:$view:${item.type}:${item.id}") { onOpen(item) }
        }
        items(visibleSaved, key = { "saved:${it.mediaType}:${it.mediaId}" }, contentType = { "poster" }) { saved ->
            val title = TitleItem(saved.mediaId, saved.title, "", saved.poster, null, saved.mediaType)
            JaSearchTitleCard(
                mark(title),
                modifier = Modifier.jaGridTitleNavigation(catalogueFocus, gridState,
                    "saved:${saved.mediaType}:${saved.mediaId}", saved == visibleSaved.firstOrNull()),
                compact = compact,
                badge = if (view == "Continue") JaResumeLabels.continueLabel(
                    saved.mediaType, saved.season, saved.episode, saved.positionMs
                ) else null,
                returnFocus = returnFocus,
                returnKey = "Anime:$view:${title.type}:${title.id}"
            ) { if (view == "Continue") onContinue(title, saved) else onOpen(title) }
        }
        if (loading) {
            item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        if (error || !savedView && (hasMore || titles.size > visibleLimit)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TvFocusButton(
                        onClick = {
                            if (!loading) {
                                if (error) retry++ else visibleLimit += ANIME_LOAD_SIZE
                            }
                        },
                        colors = jaButtonColors(true)
                    ) { Text(if (loading) "Loading…" else if (error) "Retry" else "Load More") }
                }
            }
        }
        val showEmptyState = if (savedView) visibleSaved.isEmpty() else titles.isEmpty()
        if (!loading && !error && showEmptyState) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    when (view) {
                        "Favorites" -> "No favorite anime yet."
                        "Continue" -> "No anime to continue yet."
                        else -> "No anime titles found."
                    },
                    color = Color.LightGray
                )
            }
        }
    }
}
