package com.example.ja

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun jaIsPhone(): Boolean {
    val config = LocalConfiguration.current
    return (config.uiMode and Configuration.UI_MODE_TYPE_MASK) != Configuration.UI_MODE_TYPE_TELEVISION &&
        (config.smallestScreenWidthDp in 1..599 || config.screenWidthDp in 1..599)
}

@Stable
internal class JaPhoneNavigationState {
    var visible by mutableStateOf(false)
    var category by mutableStateOf("Home")
    var sections by mutableStateOf(emptyList<String>())
    var section by mutableStateOf<String?>(null)
    var available by mutableStateOf(listOf("Home", "Movies", "TV", "Anime", "IPTV", "Music", "Search", "Settings"))
    var onCategory: (String) -> Unit = {}
    var onSection: (String) -> Unit = {}
}

/** Keeps touch navigation outside individual catalogue and player screens. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JaPhoneNavigationHost(
    enabled: Boolean,
    state: JaPhoneNavigationState,
    content: @Composable () -> Unit
) {
    if (!enabled) {
        Column(Modifier.fillMaxSize().background(JaDesignColors.background)) {
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
            if (state.visible) JaMusicMiniPlayer(state)
        }
        return
    }
    var moreOpen by remember { mutableStateOf(false) }
    val primary = listOf("Home", "Movies", "TV")
    Column(Modifier.fillMaxSize().background(JaDesignColors.background)) {
        Column(Modifier.fillMaxWidth().weight(1f)) {
            if (state.visible && state.sections.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.sections.forEach { section ->
                        FilterChip(
                            selected = section == state.section,
                            onClick = { state.onSection(section) },
                            label = { Text(section, maxLines = 1) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = JaDesignColors.primary.copy(alpha = 0.18f),
                                selectedLabelColor = JaDesignColors.primary,
                                labelColor = JaDesignColors.text
                            )
                        )
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
        }
        if (state.visible) {
            JaMusicMiniPlayer(state)
            NavigationBar(containerColor = JaDesignColors.surface, tonalElevation = 0.dp) {
                primary.forEach { category ->
                    NavigationBarItem(
                        selected = state.category == category,
                        onClick = { state.onCategory(category) },
                        icon = { Icon(painterResource(jaNavigationIcon(category)), null) },
                        label = { Text(category) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = JaDesignColors.primary,
                            selectedTextColor = JaDesignColors.primary,
                            indicatorColor = JaDesignColors.primary.copy(alpha = 0.16f),
                            unselectedIconColor = JaDesignColors.mutedText,
                            unselectedTextColor = JaDesignColors.mutedText
                        )
                    )
                }
                NavigationBarItem(
                    selected = state.category !in primary,
                    onClick = { moreOpen = true },
                    icon = { Icon(painterResource(jaNavigationIcon("Other")), null) },
                    label = { Text("More") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = JaDesignColors.primary,
                        selectedTextColor = JaDesignColors.primary,
                        indicatorColor = JaDesignColors.primary.copy(alpha = 0.16f),
                        unselectedIconColor = JaDesignColors.mutedText,
                        unselectedTextColor = JaDesignColors.mutedText
                    )
                )
            }
        }
    }
    if (moreOpen && state.visible) {
        ModalBottomSheet(onDismissRequest = { moreOpen = false }, containerColor = JaDesignColors.surface) {
            Text("More", Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                color = JaDesignColors.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            listOf("Anime", "IPTV", "Music", "Search", "Settings").forEach { category ->
                if ((category != "Anime" || "Anime" in state.available) &&
                    (category != "IPTV" || "IPTV" in state.available) &&
                    (category != "Music" || "Music" in state.available)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .clickable { moreOpen = false; state.onCategory(category) }
                        .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(jaNavigationIcon(category)), null,
                            Modifier.size(24.dp), tint = JaDesignColors.primary)
                        Spacer(Modifier.width(16.dp))
                        Text(category, color = JaDesignColors.text, fontSize = 16.sp)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun JaMusicMiniPlayer(state: JaPhoneNavigationState) {
    val native by JaMusicLabService.state.collectAsState()
    val web by JaMusicService.state.collectAsState()
    val nativeAvailable = native.running && (native.title.isNotBlank() || native.busy)
    val webAvailable = web.running && (web.playing || web.loading)
    if (state.category != "Music" && (nativeAvailable || webAvailable)) {
        val title = if (nativeAvailable) native.title.ifBlank { "Loading music" } else web.title
        val subtitle = if (nativeAvailable) native.artist else "Deezer"
        val playing = if (nativeAvailable) native.playing else web.playing
        Row(
            Modifier.fillMaxWidth().background(JaDesignColors.elevatedSurface)
                .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painterResource(R.drawable.ic_ja_nav_music), null,
                Modifier.size(24.dp), tint = JaDesignColors.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).clickable(role = Role.Button) { state.onCategory("Music") }
                .heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                Text(title, color = JaDesignColors.text, fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) Text(subtitle, color = JaDesignColors.mutedText,
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = {
                if (nativeAvailable) JaMusicLabService.playPause() else JaMusicService.playPause()
            }, modifier = Modifier.size(48.dp)) {
                Text(if (playing) "Ⅱ" else "▶", color = JaDesignColors.primary, fontSize = 19.sp)
            }
        }
    }
}
