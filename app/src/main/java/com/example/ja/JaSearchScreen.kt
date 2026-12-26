package com.example.ja

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

private val searchAmber get() = JaDesignColors.primary
private val searchPanel = Color(0xFF202832)
private val searchMuted = Color(0xFFB5BEC6)

/** Search results are hoisted by MainActivity so returning from a title/person retains the query. */
@Composable
internal fun JaSearchScreen(
    returnFocus: JaTitleReturnFocus? = null,
    subRowFocus: FocusRequester? = null,
    query: String,
    recentSearches: List<JaSearchHistory.Entry> = emptyList(),
    onRunRecentSearch: (JaSearchHistory.Entry) -> Unit = {},
    onClearRecentSearches: () -> Unit = {},
    gridState: LazyGridState,
    onQueryChange: (String) -> Unit,
    mode: JaSearchMode,
    onModeChange: (JaSearchMode) -> Unit,
    peopleLoadingMore: Boolean = false,
    peoplePageError: String? = null,
    onLoadMorePeople: () -> Unit = {},
    onSearch: () -> Unit,
    loading: Boolean,
    hasSearched: Boolean,
    error: String?,
    results: JaSearchResponse,
    selectedGenre: JaSearchGenre?,
    genreTitles: List<TitleItem>,
    genreLoading: Boolean,
    genreLoadingMore: Boolean = false,
    genreHasMore: Boolean = false,
    genrePageError: String? = null,
    onLoadMoreGenre: () -> Unit = {},
    onOpenGenre: (JaSearchGenre) -> Unit,
    onCloseGenre: () -> Unit,
    onOpenTitle: (TitleItem) -> Unit,
    onOpenPerson: (TmdbPersonCredit) -> Unit,
    restorePosition: Pair<Int, Int>? = null,
    onPositionRestored: () -> Unit = {}
) {
    var genreFocusId by remember(selectedGenre) { mutableStateOf<Int?>(null) }
    var genreFocusIndex by remember(selectedGenre) { mutableIntStateOf(0) }
    val searchInputFocus = remember { FocusRequester() }
    LaunchedEffect(genreFocusId) {
        val id = genreFocusId ?: return@LaunchedEffect
        gridState.scrollToItem(genreFocusIndex)
    }
    // The grid is removed while showing title/person details. Once it is laid
    // out again, restore both the item index and its pixel offset.
    LaunchedEffect(restorePosition) {
        if (restorePosition != null) {
            withFrameNanos { }
            gridState.scrollToItem(restorePosition.first, restorePosition.second)
            onPositionRestored()
        }
    }
    // A single vertically scrolling grid avoids nested scrolling containers. On phones
    // it normally shows two posters per row; on TVs it expands to use the wider screen.
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 152.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(start = 2.dp, end = 2.dp, bottom = 24.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "search-heading") {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Search", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Movies, TV Shows, Cast, Crew, Directors and Genres", color = searchMuted, fontSize = 13.sp)
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }, key = "search-form") {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                JaEntryField(
                    value = query, onValueChange = onQueryChange,
                    modifier = Modifier.fillMaxWidth().focusRequester(searchInputFocus)
                        .then(if (subRowFocus != null) Modifier.focusRequester(subRowFocus) else Modifier),
                    label = { Text("Title, Person or Genre") },
                    navigationFocusColor = searchAmber,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSearch() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = searchAmber,
                        unfocusedBorderColor = Color(0xFF39424D),
                        unfocusedLabelColor = searchMuted,
                        focusedLabelColor = searchAmber
                    )
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    JaSearchMode.entries.forEach { option ->
                        JaSearchButton(option.label, highlighted = mode == option, onClick = { onModeChange(option) }, compact = true)
                    }
                }
                JaSearchButton(
                    text = "Search",
                    highlighted = true,
                    onClick = onSearch
                )
            }
        }
        if (query.isBlank() && selectedGenre == null && recentSearches.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "search-recent-history") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Recent searches", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        JaSearchButton("Clear", false, onClearRecentSearches, compact = true)
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        recentSearches.take(8).forEachIndexed { index, entry ->
                            JaSearchButton("${entry.query} · ${entry.mode.label}", false,
                                onClick = { onRunRecentSearch(entry) }, compact = true,
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        if (loading || genreLoading) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "search-progress") {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = searchAmber)
            }
        }
        error?.let { message ->
            item(span = { GridItemSpan(maxLineSpan) }, key = "search-error") {
                Text(message, color = Color(0xFFFFB4AB))
            }
        }

        if (selectedGenre != null) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "selected-genre-heading") {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    JaSearchButton("← Back to search", false, onCloseGenre)
                    Text(selectedGenre.name,
                        color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (!genreLoading && genreTitles.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "genre-empty") {
                    Text("No titles found in this genre.", color = searchMuted)
                }
            }
            // Keep existing titles visible during additional-page requests.
            items(genreTitles, key = { "genre-title-${it.type}-${it.id}" }, contentType = { "poster" }) { title ->
                JaSearchTitleCard(title,
                    returnFocus = returnFocus, returnKey = "Search:Genre:${selectedGenre.type}:${selectedGenre.id}:${title.type}:${title.id}",
                    restoreFocus = genreFocusId == title.id,
                    onFocusRestored = { genreFocusId = null }
                ) { onOpenTitle(title) }
            }
            if (genrePageError != null) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "genre-page-error") {
                    Text(genrePageError, color = Color(0xFFFFB4AB))
                }
            }
            if (genreLoadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "genre-more-progress") {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = searchAmber)
                }
            }
            if (!genreLoading && genreHasMore) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "genre-load-more") {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        JaSearchButton(
                            if (genreLoadingMore) "Loading…" else "Load More",
                            highlighted = true,
                            onClick = {
                                if (!genreLoadingMore) {
                                    val trailing = 2 + (if (genrePageError != null) 1 else 0)
                                    val firstTitleIndex = gridState.layoutInfo.totalItemsCount - genreTitles.size - trailing
                                    val index = lastLoadedRowIndex(gridState, genreTitles.size, firstTitleIndex)
                                    genreFocusIndex = (firstTitleIndex + index).coerceAtLeast(0)
                                    genreFocusId = genreTitles.getOrNull(index)?.id
                                    onLoadMoreGenre()
                                }
                            }
                        )
                    }
                }
            }
        } else {
            val movieResults = results.titles.filter { it.type == "movie" }
            val tvResults = results.titles.filter { it.type == "tv" }
            if (movieResults.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "movie-section") {
                    JaSearchSection("Movies", movieResults.size)
                }
                items(movieResults, key = { "movie-${it.id}" }, contentType = { "poster" }) { title ->
                    JaSearchTitleCard(title, returnFocus = returnFocus, returnKey = "Search:Result:${title.type}:${title.id}") { onOpenTitle(title) }
                }
            }
            if (tvResults.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "tv-section") {
                    JaSearchSection("TV Shows", tvResults.size)
                }
                items(tvResults, key = { "tv-${it.id}" }, contentType = { "poster" }) { title ->
                    JaSearchTitleCard(title, returnFocus = returnFocus, returnKey = "Search:Result:${title.type}:${title.id}") { onOpenTitle(title) }
                }
            }
            if (results.people.isNotEmpty()) {
                listOf(
                    JaPersonCategory.CAST to "Cast",
                    JaPersonCategory.CREW to "Crew"
                ).forEach { (category, label) ->
                    val matches = results.people.filter {
                        category in it.categories || (category == JaPersonCategory.CREW && JaPersonCategory.DIRECTOR in it.categories)
                    }
                    if (matches.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "people-section-$label") {
                            JaSearchSection(label, matches.size)
                        }
                        items(matches, key = { "person-$label-${it.credit.id}" }, contentType = { "person" }) { person ->
                            JaSearchPersonCard(person, returnFocus, category) { onOpenPerson(person.credit) }
                        }
                    }
                }
                if (results.peoplePage > 0 && results.peoplePage < results.peopleTotalPages) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "people-more") {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                            peoplePageError?.let { Text(it, color = Color(0xFFFFB4AB)) }
                            JaSearchButton(if (peopleLoadingMore) "Loading…" else "Load more people", highlighted = true,
                                onClick = { if (!peopleLoadingMore) onLoadMorePeople() })
                        }
                    }
                }
            }
            if (results.genres.isNotEmpty()) {
                if (mode == JaSearchMode.GENRES) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "genres-two-columns") {
                        JaSearchGenreColumns(results.genres, onOpenGenre)
                    }
                } else {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "genres-section") {
                        JaSearchSection("Genres", results.genres.size)
                    }
                    items(results.genres, key = { "genre-${it.type}-${it.id}" }, contentType = { "genre" }) { genre ->
                        JaSearchButton(
                            genre.name, false,
                            onClick = { onOpenGenre(genre) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
            if (!loading && hasSearched && error == null &&
                results.titles.isEmpty() && results.people.isEmpty() && results.genres.isEmpty()
            ) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "search-no-results") {
                    Text("No results from TMDB. Try another name or search category.", color = searchMuted)
                }
            }
            if (!loading && !hasSearched) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "search-hint") {
                    Text(
                        if (mode == JaSearchMode.GENRES) "Choose Browse genres to see TMDB's movie and TV categories."
                        else "Enter a name and press Search. Select a person to see their biography and filmography.",
                        color = searchMuted, fontSize = 14.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun JaSearchSection(text: String, count: Int) {
    Text("$text ($count)", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun JaSearchButton(
    text: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    downFocusRequester: FocusRequester? = null
) {
    var focused by remember { mutableStateOf(false) }
    JaButton(
        onClick = onClick,
        colors = jaButtonColors(highlighted),
        border = jaButtonFocusBorder(focused),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
        .then(if (jaPhoneUi()) Modifier.heightIn(min = 48.dp) else if (compact) Modifier.heightIn(min = 32.dp) else Modifier)
            .onPreviewKeyEvent { event ->
                if (downFocusRequester != null && event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                    downFocusRequester.requestFocus()
                    true
                } else false
            }
            .onFocusChanged { focused = it.isFocused },
        contentPadding = if (compact) PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            else PaddingValues(horizontal = 16.dp, vertical = 11.dp)
    ) {
        Text(text, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
            fontSize = if (jaPhoneUi()) 15.sp else if (compact) 12.sp else 13.sp)
    }
}

@Composable
internal fun JaSearchTitleCard(
    title: TitleItem,
    badge: String? = null,
    modifier: Modifier = Modifier,
    returnFocus: JaTitleReturnFocus? = null,
    returnKey: String? = null,
    restoreFocus: Boolean = false,
    onFocusRestored: () -> Unit = {},
    compact: Boolean = false,
    onClick: () -> Unit
) {
    LaunchedEffect(title.id,title.type,badge) { if (badge != "Upcoming") JaVidSrcCatalog.observe(title) }
    val ownRequester = rememberTitleReturnRequester(returnFocus, returnKey)
    LaunchedEffect(restoreFocus) {
        if (restoreFocus) {
            withFrameNanos { }
            ownRequester.requestFocus()
            onFocusRestored()
        }
    }
    var focused by remember { mutableStateOf(false) }
    val posterHeight = LocalJaCataloguePosterHeight.current
    val readableLandscape = jaPhoneLandscapeCatalogue()
    // All title grids (Movies, TV, Search, Search Genres, Favorites) match the
    // existing horizontal genre row: 140dp card / 190dp tall poster.
    // Center the fixed-size card inside the responsive grid cell.
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = modifier.width(140.dp).focusRequester(ownRequester)
                .onFocusChanged { focused = it.isFocused; if (it.isFocused && returnKey != null) returnFocus?.restored(returnKey) }
                .then(if (focused) Modifier.border(3.dp, Color.White, RoundedCornerShape(9.dp)) else Modifier)
                .clickable { if (returnKey != null) returnFocus?.opened(returnKey); onClick() }
                .padding(3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (badge != null) Text(badge, color = searchAmber, fontSize = 12.sp,
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
            AsyncImage(
                model = title.posterUrl,
                contentDescription = title.title,
                modifier = Modifier.fillMaxWidth()
                    .height(if (compact) posterHeight else 190.dp)
                    .clip(jaArtworkShape).background(searchPanel, jaArtworkShape),
                contentScale = ContentScale.Crop
            )
            Text(
                (if (title.watched) "✓ " else "") + title.title, color = Color.White,
                fontSize = if (readableLandscape) 16.sp else 13.sp,
                minLines = if (compact) 1 else 2, maxLines = if (readableLandscape) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun JaSearchPersonCard(person: JaSearchPerson, returnFocus: JaTitleReturnFocus?, category: JaPersonCategory, onClick: () -> Unit) {
    val returnKey = "Search:Person:$category:${person.credit.id}"
    val requester = rememberTitleReturnRequester(returnFocus, returnKey)
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().focusRequester(requester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) returnFocus?.restored(returnKey) }
            .then(if (focused) Modifier.border(3.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier)
            .clickable { returnFocus?.opened(returnKey); onClick() }.padding(3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        AsyncImage(
            model = person.credit.profileUrl, contentDescription = "Profile of ${person.credit.name}",
            modifier = Modifier.size(112.dp).background(searchPanel, RoundedCornerShape(56.dp)),
            contentScale = ContentScale.Crop
        )
        Text(person.credit.name, color = Color.White, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        (if (category == JaPersonCategory.CREW && JaPersonCategory.DIRECTOR in person.categories) "Director"
            else person.department)?.let {
            Text(it, color = searchAmber, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
        person.knownFor?.let {
            Text(it, color = searchMuted, fontSize = 11.sp, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}


/** Alphabetical side-by-side genre directories: Movies left, TV right.
 *  They share the main vertical grid's scroll; there is no nested vertical scroll.
 */
@Composable
private fun JaSearchGenreColumns(genres: List<JaSearchGenre>, onOpenGenre: (JaSearchGenre) -> Unit) {
    val movies = genres.filter { it.type == "movie" }.sortedBy { it.name.lowercase() }
    val tv = genres.filter { it.type == "tv" }.sortedBy { it.name.lowercase() }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Movies", color = searchAmber, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            movies.forEach { genre ->
                JaSearchButton(genre.name, false, { onOpenGenre(genre) }, Modifier.fillMaxWidth())
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("TV", color = searchAmber, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            tv.forEach { genre ->
                JaSearchButton(genre.name, false, { onOpenGenre(genre) }, Modifier.fillMaxWidth())
            }
        }
    }
}
