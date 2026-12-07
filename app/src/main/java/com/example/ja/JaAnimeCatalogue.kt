package com.example.ja

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

@Composable
internal fun JaAnimeCatalogue(
    repo: TmdbRepository,
    subRequester: FocusRequester,
    returnFocus: JaTitleReturnFocus,
    view: String,
    onView: (String) -> Unit,
    onFocusLevel: (Int) -> Unit,
    mark: (TitleItem) -> TitleItem,
    onOpen: (TitleItem) -> Unit
) {
    var titles by remember(repo, view) { mutableStateOf(emptyList<TitleItem>()) }
    var page by remember(repo, view) { mutableIntStateOf(1) }
    var loadedPage by remember(repo, view) { mutableIntStateOf(0) }
    var retry by remember(repo, view) { mutableIntStateOf(0) }
    var loading by remember(repo, view) { mutableStateOf(true) }
    var error by remember(repo, view) { mutableStateOf(false) }
    var hasMore by remember(repo, view) { mutableStateOf(true) }
    LaunchedEffect(repo, view, page, retry) {
        if (page <= loadedPage) return@LaunchedEffect
        loading = true
        error = false
        try {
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
            loadedPage = page
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    JaUnscaledTopBar {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Movies", "TV", "Popular", "New Series").forEach { option ->
                TvSecondaryButton(
                    text = option,
                    modifier = Modifier.then(if (view == option) Modifier.focusRequester(subRequester) else Modifier)
                        .onFocusChanged { if (it.isFocused) onFocusLevel(1) },
                    selected = view == option,
                    onClick = { onView(option) }
                )
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    val gridState = key(view) { rememberLazyGridState() }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 152.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize().onFocusChanged { if (it.hasFocus) onFocusLevel(2) }.focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        items(titles, key = { "${it.type}:${it.id}" }, contentType = { "poster" }) { item ->
            JaSearchTitleCard(mark(item), returnFocus = returnFocus,
                returnKey = "Anime:$view:${item.type}:${item.id}") { onOpen(item) }
        }
        item {
            when {
                loading -> Text("Loading anime…", color = Color.LightGray)
                error -> TvSecondaryButton(text = "Retry", selected = false, onClick = { retry++ })
                titles.isEmpty() -> Text("No anime titles found.", color = Color.LightGray)
                hasMore -> TvSecondaryButton(text = "Load more", selected = false, onClick = { if (page == loadedPage) page++ })
            }
        }
    }
}
