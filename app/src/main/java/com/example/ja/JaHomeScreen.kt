package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/** Home feed uses JA's existing catalogue, history, and title-detail actions. */
@Composable
internal fun JaHomeScreen(
    movies: List<TitleItem>,
    shows: List<TitleItem>,
    continueWatching: List<TitleItem>,
    loading: Boolean,
    returnFocus: JaTitleReturnFocus,
    firstFocusRequester: FocusRequester,
    onOpenTitle: (TitleItem) -> Unit,
    onBrowseMovies: () -> Unit,
    onBrowseTv: () -> Unit,
    modifier: Modifier = Modifier
) {
    val featured = movies.firstOrNull() ?: shows.firstOrNull()
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        if (featured != null) {
            item(key = "home-featured") {
                Box(
                    Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(24.dp))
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
                        Modifier.align(Alignment.BottomStart).fillMaxWidth(0.84f).padding(20.dp),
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
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (featured.overview.isNotBlank()) {
                            Text(
                                featured.overview,
                                color = JaDesignColors.mutedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TvFocusButton(
                            onClick = { onOpenTitle(featured) },
                            modifier = Modifier.focusRequester(firstFocusRequester),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                containerColor = JaDesignColors.primary,
                                contentColor = JaDesignColors.onPrimary
                            )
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
                        modifier = Modifier.padding(top = 14.dp).focusRequester(firstFocusRequester),
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = JaDesignColors.surface,
                            contentColor = Color.White
                        )
                    ) { Text("Browse movies") }
                }
            }
        } else {
            item(key = "home-empty") {
                TvFocusButton(
                    onClick = onBrowseMovies,
                    modifier = Modifier.focusRequester(firstFocusRequester),
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = JaDesignColors.surface,
                        contentColor = Color.White
                    )
                ) { Text("Browse movies and TV") }
            }
        }

        if (continueWatching.isNotEmpty()) {
            item(key = "home-continue") {
                HomeTitleRail("Continue watching", continueWatching, returnFocus, onOpenTitle)
            }
        }
        if (movies.isNotEmpty()) {
            item(key = "home-movies") {
                HomeTitleRail("Popular movies", movies, returnFocus, onOpenTitle, onBrowseMovies)
            }
        }
        if (shows.isNotEmpty()) {
            item(key = "home-tv") {
                HomeTitleRail("Popular TV", shows, returnFocus, onOpenTitle, onBrowseTv)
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
    onBrowse: (() -> Unit)? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleLarge)
            onBrowse?.let {
                TvFocusButton(
                    onClick = it,
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = JaDesignColors.surface,
                        contentColor = Color.White
                    )
                ) { Text("See all") }
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(items.take(12), key = { "home-${title}-${it.type}-${it.id}" }) { item ->
                PosterTile(
                    item = item,
                    returnFocus = returnFocus,
                    returnKey = "Home:${title}:${item.type}:${item.id}"
                ) { onOpenTitle(item) }
            }
        }
    }
}
