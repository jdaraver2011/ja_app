package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import android.content.res.Configuration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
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
    label: String = "FEATURED",
    weatherFocus: FocusRequester? = null,
    returnFocus: JaTitleReturnFocus? = null
) {
    if (titles.isEmpty()) return
    val compact = jaLandscapeCatalogue()
    var focused by remember { mutableStateOf(false) }
    val initialPage = titles.indexOfFirst { returnFocus?.pending == "Home:Featured:${it.type}:${it.id}" }
        .coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initialPage, pageCount = { titles.size })
    val scope = rememberCoroutineScope()
    var manualNavigationRevision by remember(titles) { mutableIntStateOf(0) }
    val current = pager.currentPage.coerceIn(titles.indices)
    val returnKey = "Home:Featured:${titles[current].type}:${titles[current].id}"
    val returnRequester = rememberTitleReturnRequester(returnFocus, returnKey)
    fun openFeatured() {
        returnFocus?.opened(returnKey)
        onOpenTitle(titles[current])
    }
    LaunchedEffect(titles, preview, pager.settledPage, manualNavigationRevision) {
        if (!preview && titles.size > 1) {
            delay(10_000)
            if (!pager.isScrollInProgress) {
                pager.animateScrollToPage((pager.currentPage + 1) % titles.size)
            }
        }
    }
    val shape = jaArtworkShape
    Box(Modifier.fillMaxWidth().height(if (compact) jaSystemDp(180.dp) else if (preview) 180.dp else 260.dp)
        .clip(shape).background(JaDesignColors.elevatedSurface)
        .onPreviewKeyEvent { event ->
            if (preview || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> 0
            }
            val next = Math.floorMod(pager.targetPage + direction, titles.size)
            if (direction == 0 || titles.size < 2) false
            else {
                manualNavigationRevision++
                scope.launch { pager.animateScrollToPage(next) }
                true
            }
        }
        .then(if (compact || jaPhoneUi()) Modifier
            .focusRequester(firstFocusRequester)
            .focusRequester(returnRequester)
            .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier)
            .focusProperties { if (weatherFocus != null) up = weatherFocus }
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) returnFocus?.restored(returnKey) }
            .then(if (focused) Modifier.border(3.dp, Color.White, shape) else Modifier)
            .clickable(role = Role.Button) { openFeatured() }
        else Modifier)) {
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
                    0.62f to JaDesignColors.background.copy(alpha = if (jaPhoneUi()) 0.80f else 0.55f),
                    1f to JaDesignColors.background.copy(alpha = if (jaPhoneUi()) 0.35f else 0.08f)
                )))
                Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(0.84f)
                    .padding(start = if (preview || compact) 12.dp else 20.dp, end = 8.dp,
                        bottom = if (compact) 0.dp else if (jaPhoneUi()) 0.dp else if (preview) 28.dp else 52.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 5.dp)) {
                    Text(label, color = JaDesignColors.secondary, style = MaterialTheme.typography.labelMedium)
                    Text(title.title, color = Color.White, style = MaterialTheme.typography.headlineSmall,
                        maxLines = if (preview || compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                    if ((!preview || compact) && title.overview.isNotBlank()) {
                        Text(if (jaPhoneUi() && title.overview.length > 80) title.overview.take(80).substringBeforeLast(" ") + "…" else title.overview, color = Color(0xFFDBDEE5), style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (compact || jaPhoneUi()) Text("${current + 1} / ${titles.size}",
            Modifier.align(Alignment.BottomEnd).padding(8.dp), color = Color.White,
            style = MaterialTheme.typography.labelSmall)
        else Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvFocusButton(onClick = { openFeatured() },
                modifier = Modifier.focusRequester(firstFocusRequester)
                    .focusRequester(returnRequester)
                    .onFocusChanged { if (it.isFocused) returnFocus?.restored(returnKey) }
                    .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier),
                colors = jaButtonColors(true)) { Text("View details") }
            Text("${current + 1} / ${titles.size}", color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun jaLandscapeCatalogue(): Boolean {
    val config = LocalConfiguration.current
    return config.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
}

@Composable
internal fun jaPhoneLandscapeCatalogue(): Boolean {
    val config = LocalConfiguration.current
    return config.orientation == Configuration.ORIENTATION_LANDSCAPE &&
        (config.uiMode and Configuration.UI_MODE_TYPE_MASK) != Configuration.UI_MODE_TYPE_TELEVISION
}

internal val LocalJaCataloguePosterHeight = staticCompositionLocalOf<Dp> { 190.dp }
