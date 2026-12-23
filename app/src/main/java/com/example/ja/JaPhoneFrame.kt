package com.example.ja

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

@Composable
internal fun jaPhoneUi(): Boolean {
    val config = LocalConfiguration.current
    return (config.uiMode and Configuration.UI_MODE_TYPE_MASK) != Configuration.UI_MODE_TYPE_TELEVISION &&
        config.smallestScreenWidthDp < 600
}

@Composable
internal fun JaPhoneFrame(
    enabled: Boolean, tabs: List<String>, tab: String, sections: List<String>, current: String?,
    onSection: (String) -> Unit, onTab: (String) -> Unit, content: @Composable () -> Unit
) {
    if (!enabled) {
        content()
        return
    }
    var more by remember { mutableStateOf(false) }
    val primary = listOf("Home", "Movies", "TV", "Search")
    val accent = JaDesignColors.primary
    val panel = Color(0xFF171C22)
    Column(Modifier.fillMaxSize().background(panel).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        if (tab in listOf("Movies", "TV", "Anime")) {
            key(tab) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    sections.forEach { section ->
                        FilterChip(selected = current == section, onClick = { onSection(section) },
                            label = { Text(section, style = MaterialTheme.typography.labelMedium) }, colors = FilterChipDefaults.filterChipColors(
                                labelColor = Color.White, selectedLabelColor = accent,
                                selectedContainerColor = accent.copy(alpha = 0.14f)))
                    }
                }
            }
        }
        NavigationBar(containerColor = panel, windowInsets = WindowInsets(0, 0, 0, 0)) {
            (primary + "More").forEach { name ->
                NavigationBarItem(
                    selected = if (name == "More") tab !in primary else name == tab,
                    onClick = { if (name == "More") more = true else onTab(name) },
                    icon = { Icon(painterResource(jaNavigationIcon(if (name == "More") "Other" else name)), null,
                        Modifier.size(24.dp)) },
                    label = { Text(name, maxLines = 1) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = accent, selectedTextColor = accent,
                        indicatorColor = accent.copy(alpha = 0.14f),
                        unselectedIconColor = Color.LightGray, unselectedTextColor = Color.LightGray)
                )
            }
        }
    }
    if (more) AlertDialog(
        onDismissRequest = { more = false }, title = { Text("More") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                tabs.filterNot { it in primary }.forEach { name ->
                    TextButton(onClick = { more = false; onTab(name) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Icon(painterResource(jaNavigationIcon(name)), null, Modifier.size(24.dp))
                        Spacer(Modifier.width(16.dp))
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { more = false }) { Text("Close") } }
    )
}
