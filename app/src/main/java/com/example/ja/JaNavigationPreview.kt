package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal data class JaNavigationPreviewItem(val title: String, val subtitle: String = "", val image: String? = null)

/** A lightweight preview; opening it uses the same section navigation as the rail. */
@Composable
internal fun JaNavigationPreview(
    category: String, section: String?,
    load: suspend (String, String?) -> List<JaNavigationPreviewItem>, onOpen: () -> Unit
) {
    val cache = remember { mutableMapOf<Pair<String, String?>, List<JaNavigationPreviewItem>>() }
    var entries by remember(category, section) { mutableStateOf(cache[category to section].orEmpty()) }
    var loading by remember(category, section) { mutableStateOf(entries.isEmpty()) }
    var failed by remember(category, section) { mutableStateOf(false) }
    LaunchedEffect(category, section) {
        val key = category to section
        if (cache.containsKey(key)) return@LaunchedEffect
        delay(180)
        try {
            entries = load(category, section).take(20)
            if (entries.isNotEmpty()) {
                if (cache.size >= 24) cache.remove(cache.keys.first())
                cache[key] = entries
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    Column(Modifier.fillMaxSize().padding(end = 4.dp, top = 8.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(section ?: "Dashboard", Modifier.weight(1f), color = JaDesignColors.text,
                fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Open ›", color = JaDesignColors.primary, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
        when {
            loading -> Text("Loading…", Modifier.padding(8.dp), color = JaDesignColors.mutedText, fontSize = 13.sp)
            failed -> Text("Preview unavailable", Modifier.padding(8.dp), color = JaDesignColors.mutedText, fontSize = 13.sp)
            entries.isEmpty() -> Text("No items to preview", Modifier.padding(8.dp), color = JaDesignColors.mutedText, fontSize = 13.sp)
            else -> key(category, section) {
                LazyVerticalGrid(GridCells.Adaptive(100.dp), modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(start = 0.dp, top = 4.dp, end = 4.dp, bottom = 4.dp)) {
                    items(entries) { item ->
                        Column(Modifier.focusProperties { canFocus = false }.clickable(onClick = onOpen), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (item.image != null) {
                                AsyncImage(item.image, contentDescription = null, contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                                        .clip(jaArtworkShape).background(Color.DarkGray, jaArtworkShape))
                                Spacer(Modifier.height(4.dp))
                            }
                            Text(item.title, color = JaDesignColors.text, fontSize = 13.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                            if (item.subtitle.isNotBlank()) Text(item.subtitle, color = JaDesignColors.mutedText,
                                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}
