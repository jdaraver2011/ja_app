package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/** Compact current conditions entry using the same observation and icon as the weather page. */
@Composable
internal fun JaNavigationWeather(state: JaWeatherState, focusRequester: FocusRequester? = null, onClick: () -> Unit) {
    val data = state.data?.takeIf { it.zip == state.zip }
    var focused by remember { mutableStateOf(false) }
    Row(Modifier.then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
        .onFocusChanged { focused = it.isFocused }
        .background(if (focused) JaDesignColors.primary.copy(alpha = 0.2f) else Color.Transparent, RoundedCornerShape(8.dp))
        .semantics { contentDescription = data?.let { "Weather, ${it.temperature}, ${it.conditions}" } ?: "Weather" }
        .clickable(role = Role.Button, onClick = onClick).height(38.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (data != null) {
            Text(data.temperature, color = JaDesignColors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            AsyncImage(model = JaWeatherIcons.asset(data.icon, data.conditions, null), contentDescription = null,
                modifier = Modifier.size(28.dp), placeholder = painterResource(R.drawable.ic_ja_nav_weather),
                error = painterResource(R.drawable.ic_ja_nav_weather))
        } else {
            Icon(painterResource(R.drawable.ic_ja_nav_weather), contentDescription = null,
                tint = JaDesignColors.text, modifier = Modifier.size(21.dp))
            Text("Weather", color = JaDesignColors.text, fontSize = 13.sp)
        }
    }
}
