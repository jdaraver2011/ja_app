package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class JaHomeBrowseState {
    val list = LazyListState()
    val rails = mutableMapOf<String, LazyListState>()
    var featuredMovies by mutableStateOf(emptyList<TitleItem>())
    var featuredShows by mutableStateOf(emptyList<TitleItem>())
    var anime by mutableStateOf(emptyList<TitleItem>())
    var music by mutableStateOf(emptyMap<String, List<JaMusicCatalog.Card>>())
    var feedLoaded by mutableStateOf(false)
}

/** Home feed uses JA's existing catalogue, history, and title-detail actions. */
@Composable
internal fun JaHomeScreen(
    repo: TmdbRepository,
    movies: List<TitleItem>,
    shows: List<TitleItem>,
    continueWatching: List<TitleItem>,
    filterFeaturedMovies: (List<TitleItem>) -> List<TitleItem>,
    loading: Boolean,
    returnFocus: JaTitleReturnFocus,
    firstFocusRequester: FocusRequester,
    onOpenTitle: (TitleItem) -> Unit,
    onBrowseMovies: () -> Unit,
    onBrowseTv: () -> Unit,
    onBrowseAnime: () -> Unit,
    onOpenMusic: (JaMusicCatalog.Card?) -> Unit,
    onBrowseSavedArtists: () -> Unit = {},
    preview: Boolean = false,
    weatherFocus: FocusRequester? = null,
    browseState: JaHomeBrowseState? = null,
    modifier: Modifier = Modifier
) {
    val localState = remember { JaHomeBrowseState() }
    val state = browseState ?: localState
    val featured = rememberWeeklyFeatured(
        filterFeaturedMovies(state.featuredMovies.ifEmpty { movies }), state.featuredShows.ifEmpty { shows }
    )
    val context = LocalContext.current
    val library = remember(context) { JaMusicLibrary(context) }
    val libraryRevision by library.changes.collectAsState()
    val savedArtists = remember(library, libraryRevision) { library.saved().filter { it.kind == "artist" } }
    LaunchedEffect(repo) {
        coroutineScope {
            for (type in listOf("movie", "tv")) launch {
                if ((if (type == "movie") state.featuredMovies else state.featuredShows).isNotEmpty()) return@launch
                for (retryDelay in listOf(0L, 2_000L, 8_000L, 30_000L)) {
                    kotlinx.coroutines.delay(retryDelay)
                    val titles = try { repo.featuredUsEnglish(type) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { emptyList<TitleItem>() }
                    if (titles.isEmpty()) continue
                    if (type == "movie") state.featuredMovies = titles else state.featuredShows = titles
                    break
                }
            }
        }
    }
    val anime = state.anime
    val music = state.music
    val firstRail = when {
        continueWatching.isNotEmpty() -> "Continue watching"
        movies.isNotEmpty() -> "Popular Movies"
        shows.isNotEmpty() -> "Popular TV Shows"
        anime.isNotEmpty() -> "Popular Anime"
        else -> null
    }
    val listState = state.list
    val pending = returnFocus.pending
    val homeRowKeys = buildList {
        if (featured.isNotEmpty()) add("Home:Featured")
        if (featured.isEmpty()) add("Home:Loading")
        if (continueWatching.isNotEmpty()) add("Home:Continue watching")
        if (movies.isNotEmpty()) add("Home:Popular Movies")
        if (shows.isNotEmpty()) add("Home:Popular TV Shows")
        if (anime.isNotEmpty()) add("Home:Popular Anime")
    }
    val restoreRow = homeRowKeys.indexOfFirst { key -> pending?.startsWith("$key:") == true }
    LaunchedEffect(pending, restoreRow) {
        if (!preview && restoreRow >= 0) listState.scrollToItem(restoreRow)
    }
    val catalogueFocus = if (preview) null else LocalJaCatalogueFocus.current
    val focusRequest = catalogueFocus?.request ?: 0
    LaunchedEffect(catalogueFocus, focusRequest, firstRail, continueWatching.isNotEmpty(), movies.isNotEmpty(), shows.isNotEmpty()) {
        if (focusRequest > 0 && firstRail != null) listState.scrollToItem(1)
    }
    LaunchedEffect(repo) {
        if (state.feedLoaded) return@LaunchedEffect
        suspend fun <T> optional(block: suspend () -> T): T? = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        coroutineScope {
            for (type in listOf("movie", "tv")) launch {
                val found = optional { repo.anime(type, 1) }.orEmpty()
                state.anime = (state.anime + found).distinctBy { it.type to it.id }
            }
            for ((label, kind, path) in listOf(
                Triple("Popular Artists", "artist", "chart/0/artists?limit=20"),
                Triple("Popular Albums", "album", "chart/0/albums?limit=20"),
                Triple("Featured Playlists", "playlist", "chart/0/playlists?limit=20")
            )) launch {
                val found = optional { withContext(Dispatchers.IO) { JaMusicCatalog.page(path, kind).cards } }.orEmpty()
                state.music = state.music + (label to found)
            }
        }
        state.feedLoaded = true
    }
    Column(modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
        if (featured.isNotEmpty()) item(key = "home-featured") {
            JaFeaturedCarousel(featured, preview, firstFocusRequester, onOpenTitle, weatherFocus = weatherFocus,
                returnFocus = returnFocus)
        }
        if (featured.isEmpty() && loading) {
            item(key = "home-loading") {
                Column(
                    Modifier.fillMaxWidth().height(200.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = JaDesignColors.primary)
                    TvFocusButton(
                        onClick = onBrowseMovies,
                        modifier = Modifier.padding(top = 14.dp).focusRequester(firstFocusRequester)
                            .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier),
                        colors = jaButtonColors()
                    ) { Text("Browse movies") }
                }
            }
        } else if (featured.isEmpty()) {
            item(key = "home-empty") {
                TvFocusButton(
                    onClick = onBrowseMovies,
                    modifier = Modifier.focusRequester(firstFocusRequester)
                        .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier),
                    colors = jaButtonColors()
                ) { Text("Browse movies and TV") }
            }
        }

        if (continueWatching.isNotEmpty()) {
            item(key = "home-continue") {
                HomeTitleRail("Continue watching", continueWatching, returnFocus, onOpenTitle, state.rails, preview = preview,
                    focus = catalogueFocus.takeIf { firstRail == "Continue watching" })
            }
        }
        if (movies.isNotEmpty()) {
            item(key = "home-movies") {
                HomeTitleRail("Popular Movies", movies, returnFocus, onOpenTitle, state.rails, onBrowseMovies, preview,
                    catalogueFocus.takeIf { firstRail == "Popular Movies" })
            }
        }
        if (shows.isNotEmpty()) {
            item(key = "home-tv") {
                HomeTitleRail("Popular TV Shows", shows, returnFocus, onOpenTitle, state.rails, onBrowseTv, preview,
                    catalogueFocus.takeIf { firstRail == "Popular TV Shows" })
            }
        }
        if (anime.isNotEmpty()) item(key = "home-anime") {
            HomeTitleRail("Popular Anime", anime, returnFocus, onOpenTitle, state.rails, onBrowseAnime, preview,
                catalogueFocus.takeIf { firstRail == "Popular Anime" })
        }
        for (label in listOf("Saved Artists", "Popular Artists", "Popular Albums", "Featured Playlists")) {
            val cards = if (label == "Saved Artists") savedArtists else music[label].orEmpty()
            if (label == "Saved Artists" && cards.isEmpty()) item(key = "home-saved-artists-empty") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(label, color = Color.White, style = MaterialTheme.typography.titleLarge)
                    Text("No saved artists yet", color = JaDesignColors.mutedText, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (cards.isNotEmpty()) item(key = "home-$label") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleLarge)
                        TvFocusButton(onClick = { if (label == "Saved Artists") onBrowseSavedArtists() else onOpenMusic(null) },
                            modifier = if (preview) Modifier.focusProperties { canFocus = false } else Modifier,
                            colors = jaButtonColors()) { Text("See all") }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(cards.take(12), key = { it.id }) { card ->
                            var focused by remember(card.id) { mutableStateOf(false) }
                            val shape = RoundedCornerShape(10.dp)
                            Column(Modifier.width(148.dp)
                                .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier)
                                .clip(shape).onFocusChanged { focused = it.isFocused }
                                .then(if (focused) Modifier.border(3.dp, Color.White, shape) else Modifier)
                                .clickable { onOpenMusic(card) }.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                AsyncImage(card.art, null, Modifier.size(110.dp).clip(
                                    if (card.kind == "artist") androidx.compose.foundation.shape.CircleShape else jaArtworkShape
                                ), contentScale = ContentScale.Crop)
                                Text(card.title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                if (card.subtitle.isNotBlank()) Text(card.subtitle, color = JaDesignColors.mutedText,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun HomeTitleRail(
    title: String,
    items: List<TitleItem>,
    returnFocus: JaTitleReturnFocus,
    onOpenTitle: (TitleItem) -> Unit,
    railStates: MutableMap<String, LazyListState>,
    onBrowse: (() -> Unit)? = null,
    preview: Boolean = false,
    focus: JaCatalogueFocus? = null
) {
    val rowState = railStates.getOrPut(title) { LazyListState() }
    val restoreIndex = items.take(12).indexOfFirst {
        returnFocus.pending == "Home:$title:${it.type}:${it.id}"
    }
    LaunchedEffect(restoreIndex) {
        if (restoreIndex >= 0) rowState.scrollToItem(restoreIndex)
    }
    val catalogueFocus = LocalJaCatalogueFocus.current
    JaFirstRowPosterFocus(focus, rowState, items.isNotEmpty())
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleLarge)
            onBrowse?.let {
                TvFocusButton(
                    onClick = it,
                    modifier = if (preview) Modifier.focusProperties { canFocus = false } else Modifier,
                    colors = jaButtonColors()
                ) { Text("See all") }
            }
        }
        val fitThree = jaPhoneUi() && !jaLandscapeCatalogue()
        LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(if (fitThree) 0.dp else 14.dp)) {
            items(items.take(12), key = { "home-${title}-${it.type}-${it.id}" }) { item ->
                PosterTile(
                    item = item,
                    returnFocus = returnFocus,
                    returnKey = "Home:${title}:${item.type}:${item.id}",
                    preview = preview,
                    compact = !preview && jaLandscapeCatalogue(),
                    modifier = (if (fitThree) Modifier.fillParentMaxWidth(1f / 3f).padding(horizontal = 4.dp) else Modifier)
                        .then(if (item == items.firstOrNull() && focus != null) Modifier.focusRequester(focus.firstTitle) else Modifier)
                        .then(if (item == items.firstOrNull() && catalogueFocus != null && !preview)
                            Modifier.onPreviewKeyEvent { event ->
                                if (event.key == Key.DirectionLeft) {
                                    if (event.type == KeyEventType.KeyDown) runCatching { catalogueFocus.rail.requestFocus() }
                                    true
                                } else false
                            } else Modifier)
                ) { onOpenTitle(item) }
            }
        }
    }
}
