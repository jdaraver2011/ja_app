package com.example.ja

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun jaNavigationIcon(label: String): Int = when (label) {
    "Home", "Dashboard" -> R.drawable.ic_ja_nav_home
    "Movies" -> R.drawable.ic_ja_nav_movies
    "TV" -> R.drawable.ic_ja_nav_tv
    "Anime" -> R.drawable.ic_ja_nav_anime
    "IPTV" -> R.drawable.ic_ja_nav_iptv_main
    "Networks", "Sources" -> R.drawable.ic_ja_nav_iptv
    "Music" -> R.drawable.ic_ja_nav_music
    "Search", "All", "Titles" -> R.drawable.ic_ja_nav_search
    "Settings", "Tabs" -> R.drawable.ic_ja_nav_settings
    "Weather" -> R.drawable.ic_ja_nav_weather
    "‹ Sections", "‹ Main areas" -> R.drawable.ic_ja_nav_back
    "Popular" -> R.drawable.ic_ja_nav_star
    "Favorites" -> R.drawable.ic_ja_nav_heart
    "Continue" -> R.drawable.ic_ja_nav_clock
    "Genres" -> R.drawable.ic_ja_nav_grid
    "New Series" -> R.drawable.ic_ja_nav_calendar
    "People", "Actors", "Directors", "Account" -> R.drawable.ic_ja_nav_person
    "Internet Radio" -> R.drawable.ic_ja_nav_radio
    "Explore" -> R.drawable.ic_ja_nav_compass
    "Library" -> R.drawable.ic_ja_nav_book
    "Colors" -> R.drawable.ic_ja_nav_palette
    "Ad Blocking" -> R.drawable.ic_ja_nav_shield
    "Player", "Now Playing" -> R.drawable.ic_ja_nav_play
    "Other" -> R.drawable.ic_ja_nav_more
    else -> R.drawable.ic_ja_nav_list
}

/** Compact navigation row with a visible D-pad focus state and an accessible text label. */
@Composable
internal fun JaNavigationRow(label: String, isSelected: Boolean, modifier: Modifier = Modifier, iconOnly: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val config = LocalConfiguration.current
    val tv = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val highlight = JaDesignColors.primary
    val shape = RoundedCornerShape(6.dp)
    val ink = if (focused || isSelected) highlight else JaDesignColors.text
    Row(
        modifier.height(if (tv) 40.dp else 48.dp)
            .onFocusChanged { focused = it.isFocused }
            .background(if (focused) highlight.copy(alpha = 0.23f) else if (isSelected) highlight.copy(alpha = 0.14f) else Color.Transparent, shape)
            .border(if (focused) 2.dp else 0.dp, if (focused) Color.White else Color.Transparent, shape)
            .semantics { selected = isSelected }
            .then(if (iconOnly) Modifier.semantics { contentDescription = label } else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = if (iconOnly) 0.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(8.dp)
    ) {
        Icon(painterResource(jaNavigationIcon(label)), contentDescription = null, tint = ink, modifier = Modifier.size(19.dp))
        if (!iconOnly) Text(label, color = ink, fontSize = 14.sp, fontWeight = if (isSelected || focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
