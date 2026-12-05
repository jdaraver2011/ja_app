package com.example.ja

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.Player
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import java.util.Locale

/** Full-frame title art shown only until ExoPlayer renders its first frame. */
@Composable
internal fun JaExoLoadingScreen(
    media: TitleItem?,
    details: TmdbTitleDetails?,
    player: Player?,
    status: String = "Finding the smoothest stream…",
    modifier: Modifier = Modifier
) {
    var bufferedFraction by remember(player) { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        if (player == null) {
            bufferedFraction = null
            return@LaunchedEffect
        }
        while (true) {
            val duration = player.duration
            val buffered = player.bufferedPosition
            bufferedFraction = if (duration != C.TIME_UNSET && duration > 0L && buffered > 0L) {
                (buffered.toFloat() / duration.toFloat()).coerceIn(0.02f, 1f)
            } else null
            delay(250L)
        }
    }

    val title = details?.title?.takeIf { it.isNotBlank() } ?: media?.title.orEmpty()
    val backdrop = details?.backdropUrl ?: media?.backdropUrl ?: media?.posterUrl
    val meta = buildList {
        details?.releaseYear?.let(::add)
        details?.runtimeMinutes?.takeIf { it > 0 }?.let { minutes ->
            add(if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes}m")
        }
        details?.genres.orEmpty().take(2).takeIf { it.isNotEmpty() }?.joinToString(", ")?.let(::add)
        (details?.rating ?: media?.rating?.takeIf { it > 0.0 })?.let {
            add("★ ${String.format(Locale.US, "%.1f", it)}")
        }
    }.joinToString("  ·  ")

    Box(modifier.fillMaxSize().background(Color.Black).padding(10.dp)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(Color(0xFF101820))) {
            AsyncImage(
                model = backdrop,
                contentDescription = if (title.isBlank()) "Title artwork" else "$title backdrop",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Black.copy(alpha = 0.08f),
                            0.38f to Color.Transparent,
                            0.68f to Color.Black.copy(alpha = 0.54f),
                            1.0f to Color.Black.copy(alpha = 0.94f)
                        )
                    )
                )
            )
            Column(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .padding(start = 22.dp, end = 22.dp, top = 20.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (title.isNotBlank()) {
                    Text(title, color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (meta.isNotBlank()) {
                    Text(meta, color = Color.White.copy(alpha = 0.94f), fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(status, color = Color.White, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(1.dp))
                JaExoLoadingBar(bufferedFraction, Modifier.fillMaxWidth().height(4.dp))
            }
        }
    }
}

@Composable
private fun JaExoLoadingBar(progress: Float?, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.clip(CircleShape).background(Color.White.copy(alpha = 0.34f))) {
        if (progress != null) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Color.White))
        } else {
            val transition = rememberInfiniteTransition(label = "exo-loading-bar")
            val travel by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(1_300, easing = LinearEasing), RepeatMode.Restart),
                label = "exo-loading-travel"
            )
            val segmentWidth = maxWidth * 0.24f
            Box(
                Modifier.fillMaxHeight().width(segmentWidth)
                    .offset(x = (maxWidth - segmentWidth) * travel)
                    .background(Color.White)
            )
        }
    }
}
