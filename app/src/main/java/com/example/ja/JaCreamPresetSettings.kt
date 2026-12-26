package com.example.ja

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun JaCreamPresetSettings() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<JaCreamPresets.Catalog?>(null) }
    var enabled by remember { mutableStateOf<Map<String, JaCreamPresets.Entry>>(emptyMap()) }
    var folder by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var rotationSeconds by remember { mutableIntStateOf(JaCreamPresets.rotationSeconds(context)) }
    var showRotation by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        try {
            val loaded = withContext(Dispatchers.IO) { JaCreamPresets.catalog(context) to JaCreamPresets.enabled(context) }
            catalog = loaded.first
            enabled = loaded.second
        } catch (e: Exception) { message = e.message ?: "Could not load presets" }
    }
    fun parentFolder() {
        val current = folder.orEmpty()
        folder = if ('/' in current) current.substringBeforeLast('/') else null
        query = ""
        message = ""
    }
    BackHandler(enabled = folder != null) { parentFolder() }
    val current = catalog
    val folders = remember(current, folder) {
        val selected = folder
        current?.entries.orEmpty().mapNotNull { entry ->
            when {
                selected == null -> entry.folder.substringBefore('/')
                selected.isEmpty() || !entry.folder.startsWith("$selected/") -> null
                else -> "$selected/" + entry.folder.removePrefix("$selected/").substringBefore('/')
            }
        }.groupingBy { it }.eachCount().toSortedMap()
    }
    val entries = remember(current, folder, query) {
        current?.entries.orEmpty().asSequence().filter {
            it.folder == folder && it.name.contains(query, ignoreCase = true)
        }.sortedBy { it.name.lowercase() }.toList()
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (folder == null) "Visual Presets" else folder.orEmpty().ifEmpty { "General" },
            style = MaterialTheme.typography.headlineSmall, color = Color.White)
        Text("Cream of the Crop · ${enabled.size} enabled for offline playback", color = Color.LightGray)
        Text("Enabled presets join the MilkDrop rotation.", color = Color.LightGray)
        Text("The projectM collection notes that individual preset rights may vary. Some presets may require textures outside this pack.",
            color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
        if (message.isNotBlank()) Text(message, color = Color(0xFFFFC46B))
        if (folder == null) {
            TvFocusButton(onClick = { showRotation = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Preset rotation · ${JaCreamPresets.rotationLabel(rotationSeconds)}")
            }
            TvFocusButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/projectM-visualizer/presets-cream-of-the-crop"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { message = "No browser is available." }
            }) { Text("View source on GitHub") }
            TvFocusButton(onClick = {
                if (!busy) scope.launch {
                    busy = true
                    try {
                        catalog = withContext(Dispatchers.IO) { JaCreamPresets.refresh(context) }
                        message = "GitHub catalog refreshed."
                    } catch (e: Exception) { message = e.message ?: "Could not refresh GitHub catalog" }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Loading…" else "Refresh from GitHub") }
        } else {
            TvFocusButton(onClick = { parentFolder() }) { Text("‹ Back") }
            JaEntryField(value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("Search this folder") }, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Search))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (query.isEmpty()) items(folders.entries.toList(), key = { "folder:" + it.key }) { (name, count) ->
                TvFocusButton(onClick = { folder = name; query = ""; message = "" }, modifier = Modifier.fillMaxWidth()) {
                    Text("${name.substringAfterLast('/').ifEmpty { "General" }}  ·  $count presets")
                }
            }
            if (folder != null) {
                items(entries, key = { it.path }) { entry ->
                    val checked = enabled.containsKey(entry.path)
                    TvFocusButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                        if (!busy) scope.launch {
                            busy = true
                            try {
                                enabled = withContext(Dispatchers.IO) {
                                    if (checked) JaCreamPresets.disable(context, entry.path)
                                    else JaCreamPresets.enable(context, entry)
                                    JaCreamPresets.enabled(context)
                                }
                                message = if (checked) "Preset disabled." else "Preset downloaded and enabled."
                            } catch (e: Exception) { message = e.message ?: "Could not download preset" }
                            finally { busy = false }
                        }
                    }) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(entry.name, Modifier.weight(1f), maxLines = 3)
                            Switch(checked = checked, onCheckedChange = null, enabled = !busy)
                        }
                    }
                }
            }
        }
    }
    if (showRotation) {
        AlertDialog(onDismissRequest = { showRotation = false },
            title = { Text("Preset rotation") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    JaCreamPresets.rotationOptions.forEach { seconds ->
                        TvFocusButton(onClick = {
                            JaCreamPresets.setRotationSeconds(context, seconds)
                            rotationSeconds = seconds
                            showRotation = false
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text((if (rotationSeconds == seconds) "✓ " else "") + JaCreamPresets.rotationLabel(seconds))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showRotation = false }) { Text("Cancel") } })
    }
}
