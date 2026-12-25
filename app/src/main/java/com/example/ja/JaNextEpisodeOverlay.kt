package com.example.ja

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import java.time.LocalDate

internal suspend fun resolveNextEpisode(
    repo: TmdbRepository, request: PlaybackRequest, delayEpisodes: Boolean
): EpisodeItem? {
    if (request.media.type != "tv" || request.season <= 0 || request.episode <= 0) return null
    val current = repo.episodes(request.media.id, request.season).sortedBy { it.episode }
    if (current.none { it.episode == request.episode }) return null
    val next = current.firstOrNull { it.episode > request.episode } ?: run {
        val season = repo.seasons(request.media.id).filter { it > request.season }.minOrNull() ?: return null
        repo.episodes(request.media.id, season).minByOrNull { it.episode } ?: return null
    }
    return next.takeIf { JaEpisodeReleaseRules.visible(it.airDate, LocalDate.now(), delayEpisodes) }
}

@Composable
internal fun JaNextEpisodeOverlay(
    title: TitleItem, episode: EpisodeItem?, related: List<TitleItem>, autoplayDelay: JaEpisodeAutoplayDelay,
    onDismiss: () -> Unit, onPlay: () -> Unit, onShow: (TitleItem) -> Unit, allowContinue: Boolean = false
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            (view.parent as? DialogWindowProvider)?.window?.let {
                WindowCompat.getInsetsController(it, view).hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {}
        }
        val episodeFocus = remember { FocusRequester() }
        val firstShowFocus = remember { FocusRequester() }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val playNext by rememberUpdatedState(onPlay)
        var autoplayCancelled by remember(episode, autoplayDelay) { mutableStateOf(false) }
        var remainingSeconds by remember(episode, autoplayDelay) { mutableIntStateOf(autoplayDelay.seconds) }
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) autoplayCancelled = true
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(episode, autoplayDelay, autoplayCancelled) {
            if (episode == null || autoplayDelay.seconds == 0 || autoplayCancelled) return@LaunchedEffect
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                autoplayCancelled = true
                return@LaunchedEffect
            }
            val deadline = SystemClock.elapsedRealtime() + autoplayDelay.seconds * 1000L
            while (true) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0L) {
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) playNext()
                    break
                }
                remainingSeconds = ((left + 999L) / 1000L).toInt()
                delay((left % 1000L).takeIf { it > 0L } ?: 1000L)
            }
        }
        LaunchedEffect(episode != null, episode == null && related.isNotEmpty()) {
            withFrameNanos { }
            if (episode != null) episodeFocus.requestFocus()
            else if (related.isNotEmpty()) firstShowFocus.requestFocus()
        }
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)),
            contentAlignment = Alignment.Center
        ) {
            val episodeWidth = minOf(320.dp, maxWidth * 0.72f, maxHeight * 0.53f)
            val posterWidth = minOf(112.dp, maxHeight * 0.23f)
            Column(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (episode != null) {
                    var focused by remember { mutableStateOf(false) }
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier.width(episodeWidth)
                            .background(Color(0xFF172129), shape)
                            .border(if (focused) 3.dp else 1.dp, if (focused) Color.White else Color.Gray, shape)
                            .focusRequester(episodeFocus).onFocusChanged { focused = it.isFocused }
                            .clickable(role = Role.Button, onClick = onPlay).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("Next episode", color = Color.White, fontSize = 18.sp)
                        AsyncImage(
                            model = episode.stillUrl ?: title.backdropUrl ?: title.posterUrl,
                            contentDescription = null, contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(jaArtworkShape)
                        )
                        Text("S${episode.season} E${episode.episode} · ${episode.name.ifBlank { title.title }}",
                            color = Color.White, fontSize = 15.sp, maxLines = 2)
                        if (autoplayDelay.seconds > 0) {
                            Text(
                                if (autoplayCancelled) "Autoplay canceled" else "Playing in $remainingSeconds s",
                                color = Color.LightGray, fontSize = 14.sp
                            )
                        }
                    }
                    if (autoplayDelay.seconds > 0 && !autoplayCancelled) {
                        TvFocusButton(onClick = { autoplayCancelled = true }) { Text("Cancel autoplay") }
                    }
                }
                if (title.type == "movie" && related.isEmpty()) {
                    Text("No movie recommendations available yet.", color = Color.LightGray, fontSize = 16.sp)
                }
                if (related.isNotEmpty()) {
                    Text(if (title.type == "movie") "Movies like this" else "More like this", color = Color.White, fontSize = 18.sp)
                    LazyRow(
                        Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(related, key = { it.id }) { show ->
                            var focused by remember { mutableStateOf(false) }
                            val shape = RoundedCornerShape(10.dp)
                            val first = show.id == related.first().id
                            Column(
                                Modifier.width(posterWidth)
                                    .then(if (first) Modifier.focusRequester(firstShowFocus) else Modifier)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        if (it.isFocused && episode != null) autoplayCancelled = true
                                    }
                                    .focusProperties { if (episode != null) up = episodeFocus }
                                    .border(if (focused) 3.dp else 1.dp, if (focused) Color.White else Color.Transparent, shape)
                                    .background(Color(0xFF172129), shape)
                                    .clickable(role = Role.Button) { onShow(show) }.padding(5.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                AsyncImage(model = show.posterUrl, contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(jaArtworkShape))
                                Text(show.title, color = Color.White, fontSize = 13.sp, maxLines = 2)
                            }
                        }
                    }
                }
                if (allowContinue || title.type == "movie") {
                    TvFocusButton(onClick = onDismiss) { Text(if (allowContinue) "Continue watching" else "Close") }
                }
            }
        }
    }
}
