package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.random.Random

internal fun featuredWeek(date: LocalDate): Long = Math.floorDiv(date.toEpochDay() + 3, 7)

internal fun weeklyFeatured(movies: List<TitleItem>, shows: List<TitleItem>, week: Long): List<TitleItem> {
    val pool = (movies.take(40) + shows.take(40)).distinctBy { it.type to it.id }
        .sortedWith(compareBy<TitleItem> { it.type }.thenBy { it.id })
    return pool.shuffled(Random(week)).take(12)
}

@Composable
internal fun rememberWeeklyFeatured(movies: List<TitleItem>, shows: List<TitleItem>): List<TitleItem> {
    var week by remember { mutableLongStateOf(featuredWeek(LocalDate.now())) }
    LaunchedEffect(Unit) {
        while (true) {
            week = featuredWeek(LocalDate.now())
            delay(60_000)
        }
    }
    return remember(movies, shows, week) { weeklyFeatured(movies, shows, week) }
}

@Composable
internal fun JaFeaturedCarousel(
    titles: List<TitleItem>,
    preview: Boolean,
    firstFocusRequester: FocusRequester,
    onOpenTitle: (TitleItem) -> Unit,
    label: String = "FEATURED"
) {
    if (titles.isEmpty()) return
    val pager = rememberPagerState(pageCount = { titles.size })
    val scope = rememberCoroutineScope()
    var manualNavigationRevision by remember(titles) { mutableIntStateOf(0) }
    val current = pager.currentPage.coerceIn(titles.indices)
    LaunchedEffect(titles, preview, pager.settledPage, manualNavigationRevision) {
        if (!preview && titles.size > 1) {
            delay(5_000)
            if (!pager.isScrollInProgress) {
                pager.animateScrollToPage((pager.currentPage + 1) % titles.size)
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(if (preview) 180.dp else 260.dp)
        .clip(RoundedCornerShape(24.dp)).background(JaDesignColors.elevatedSurface)
        .onPreviewKeyEvent { event ->
            if (preview || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> 0
            }
            val next = pager.targetPage + direction
            if (direction == 0 || next !in titles.indices) false
            else {
                manualNavigationRevision++
                scope.launch { pager.animateScrollToPage(next) }
                true
            }
        }) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(), userScrollEnabled = !preview) { page ->
            val title = titles[page]
            Box(Modifier.fillMaxSize()) {
                (title.backdropUrl ?: title.posterUrl)?.let { url ->
                    AsyncImage(url, null, Modifier.fillMaxSize(),
                        alignment = if (title.backdropUrl != null) Alignment.TopEnd else Alignment.CenterEnd,
                        contentScale = if (title.backdropUrl != null) ContentScale.Crop else ContentScale.Fit)
                }
                Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                    0f to JaDesignColors.background.copy(alpha = 0.96f),
                    0.62f to JaDesignColors.background.copy(alpha = 0.55f),
                    1f to JaDesignColors.background.copy(alpha = 0.08f)
                )))
                Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(0.84f)
                    .padding(start = if (preview) 12.dp else 20.dp, end = 8.dp, bottom = if (preview) 28.dp else 52.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(label, color = JaDesignColors.secondary, style = MaterialTheme.typography.labelMedium)
                    Text(title.title, color = Color.White, style = MaterialTheme.typography.headlineSmall,
                        maxLines = if (preview) 1 else 2, overflow = TextOverflow.Ellipsis)
                    if (!preview && title.overview.isNotBlank()) {
                        Text(title.overview, color = JaDesignColors.mutedText, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvFocusButton(onClick = { onOpenTitle(titles[current]) },
                modifier = Modifier.focusRequester(firstFocusRequester)
                    .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier),
                colors = jaButtonColors(true)) { Text("View details") }
            Text("${current + 1} / ${titles.size}", color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
    }
}
