package com.example.ja

import androidx.compose.foundation.background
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

/** Home feed uses JA's existing catalogue, history, and title-detail actions. */
@Composable
internal fun JaHomeScreen(
    repo: TmdbRepository,
    movies: List<TitleItem>,
    shows: List<TitleItem>,
    continueWatching: List<TitleItem>,
    loading: Boolean,
    returnFocus: JaTitleReturnFocus,
    firstFocusRequester: FocusRequester,
    onOpenTitle: (TitleItem) -> Unit,
    onBrowseMovies: () -> Unit,
    onBrowseTv: () -> Unit,
    onBrowseAnime: () -> Unit,
    onOpenMusic: (JaMusicCatalog.Card?) -> Unit,
    preview: Boolean = false,
    modifier: Modifier = Modifier
) {
    val featured = movies.firstOrNull() ?: shows.firstOrNull()
    var anime by remember(repo) { mutableStateOf(emptyList<TitleItem>()) }
    var music by remember { mutableStateOf(emptyMap<String, List<JaMusicCatalog.Card>>()) }
    LaunchedEffect(repo) {
        suspend fun <T> optional(block: suspend () -> T): T? = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        coroutineScope {
            for (type in listOf("movie", "tv")) launch {
                val found = optional { repo.anime(type, 1) }.orEmpty()
                anime = (anime + found).distinctBy { it.type to it.id }
            }
            for ((label, kind, path) in listOf(
                Triple("Popular Artists", "artist", "chart/0/artists?limit=20"),
                Triple("Popular Albums", "album", "chart/0/albums?limit=20"),
                Triple("Featured Playlists", "playlist", "chart/0/playlists?limit=20")
            )) launch {
                val found = optional { withContext(Dispatchers.IO) { JaMusicCatalog.page(path, kind).cards } }.orEmpty()
                music = music + (label to found)
            }
        }
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        if (featured != null) {
            item(key = "home-featured") {
                Box(
                    Modifier.fillMaxWidth().height(if (preview) 180.dp else 240.dp).clip(RoundedCornerShape(24.dp))
                        .background(JaDesignColors.elevatedSurface)
                ) {
                    featured.backdropUrl?.let { url ->
                        AsyncImage(
                            model = url,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    }
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.horizontalGradient(
                                0f to JaDesignColors.background.copy(alpha = 0.96f),
                                0.62f to JaDesignColors.background.copy(alpha = 0.48f),
                                1f to Color.Transparent
                            )
                        )
                    )
                    Column(
                        Modifier.align(Alignment.BottomStart).fillMaxWidth(0.84f).padding(if (preview) 12.dp else 20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "FEATURED",
                            color = JaDesignColors.secondary,
                            style = MaterialTheme.typography.labelMedium,
                            letterSpacing = 1.6.sp
                        )
                        Text(
                            featured.title,
                            color = Color.White,
                            style = MaterialTheme.typography.headlineSmall,
                            maxLines = if (preview) 1 else 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (featured.overview.isNotBlank()) {
                            Text(
                                featured.overview,
                                color = JaDesignColors.mutedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = if (preview) 1 else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TvFocusButton(
                            onClick = { onOpenTitle(featured) },
                            modifier = Modifier.focusRequester(firstFocusRequester)
                                .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier),
                        colors = jaButtonColors(true)
                        ) { Text("View details") }
                    }
                }
            }
        } else if (loading) {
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
        } else {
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
                HomeTitleRail("Continue watching", continueWatching, returnFocus, onOpenTitle, preview = preview)
            }
        }
        if (movies.isNotEmpty()) {
            item(key = "home-movies") {
                HomeTitleRail("Popular Movies", movies, returnFocus, onOpenTitle, onBrowseMovies, preview)
            }
        }
        if (shows.isNotEmpty()) {
            item(key = "home-tv") {
                HomeTitleRail("Popular TV Shows", shows, returnFocus, onOpenTitle, onBrowseTv, preview)
            }
        }
        if (anime.isNotEmpty()) item(key = "home-anime") {
            HomeTitleRail("Popular Anime", anime, returnFocus, onOpenTitle, onBrowseAnime, preview)
        }
        for (label in listOf("Popular Artists", "Popular Albums", "Featured Playlists")) {
            val cards = music[label].orEmpty()
            if (cards.isNotEmpty()) item(key = "home-$label") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleLarge)
                        TvFocusButton(onClick = { onOpenMusic(null) },
                            modifier = if (preview) Modifier.focusProperties { canFocus = false } else Modifier,
                            colors = jaButtonColors()) { Text("See all") }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(cards.take(12), key = { it.id }) { card ->
                            Column(Modifier.width(132.dp)
                                .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier)
                                .clickable { onOpenMusic(card) }, horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                AsyncImage(card.art, null, Modifier.size(110.dp).clip(
                                    if (card.kind == "artist") androidx.compose.foundation.shape.CircleShape else RoundedCornerShape(10.dp)
                                ), contentScale = ContentScale.Crop)
                                Text(card.title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (card.subtitle.isNotBlank()) Text(card.subtitle, color = JaDesignColors.mutedText,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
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
    onBrowse: (() -> Unit)? = null,
    preview: Boolean = false
) {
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
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(items.take(12), key = { "home-${title}-${it.type}-${it.id}" }) { item ->
                PosterTile(
                    item = item,
                    returnFocus = returnFocus,
                    returnKey = "Home:${title}:${item.type}:${item.id}",
                    preview = preview
                ) { onOpenTitle(item) }
            }
        }
    }
}
