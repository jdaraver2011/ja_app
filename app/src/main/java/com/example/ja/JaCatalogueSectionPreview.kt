package com.example.ja

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException

/** Use the catalogue's actual rows while browsing the section rail. */
@Composable
internal fun JaCatalogueSectionPreview(
    category: String, section: String, genreRepo: TmdbRepository, networksRepo: TmdbNetworksRepository,
    returnFocus: JaTitleReturnFocus, visibleTitles: (List<TitleItem>) -> List<TitleItem>,
    marked: (TitleItem) -> TitleItem, onOpen: (TitleItem) -> Unit, onEnter: () -> Unit,
    onBackToNavigation: () -> Unit
) {
    val networkState = remember { JaNetworksBrowseState() }
    val listState = remember { LazyListState() }
    val rowStates = remember { mutableMapOf<String, LazyListState>() }
    val jump = remember { JaRowJumpState("$category:Genres") }
    val type = if (category == "Movies") "movie" else "tv"
    var rows by remember(genreRepo, type) { mutableStateOf(genreRepo.cachedGenreRows(type).orEmpty()) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(genreRepo, type, section) {
        if (section == "Genres") {
            loading = rows.isEmpty()
            try { rows = genreRepo.genreRows(type) { rows = it } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
            finally { loading = false }
        }
    }
    JaCompactContent {
        if (section == "Networks") {
            JaNetworksScreen(networksRepo, networkState, returnFocus, marked, onOpen,
                modifier = Modifier.fillMaxSize(), onBackToNavigation = onBackToNavigation)
        } else {
            JaGenreRows(category, rows, loading, listState, rowStates, emptyMap(), emptyMap(),
                returnFocus, jump, visibleTitles, marked, onOpen, { onEnter() },
                modifier = Modifier.fillMaxSize(), onBackToNavigation = onBackToNavigation)
        }
    }
}
