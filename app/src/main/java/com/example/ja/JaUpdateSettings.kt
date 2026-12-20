package com.example.ja

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun JaUpdateSettings() {
    val context = LocalContext.current
    val updater = remember { JaAppUpdates(context.applicationContext) }
    val state by updater.state.collectAsState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    val updateFocus = remember { FocusRequester() }
    var startedHere by remember { mutableStateOf(false) }
    LaunchedEffect(state.ready) {
        if (startedHere && state.ready) {
            withFrameNanos { }
            runCatching { updateFocus.requestFocus() }
            startedHere = false
        }
    }
    JaSettingsText("App updates", style = MaterialTheme.typography.titleLarge, color = Color.White)
    JaSettingsText("Installed version: ${BuildConfig.VERSION_NAME}", color = Color.LightGray)
    JaButton(
        onClick = { if(state.ready) updater.install(context) else if (!state.busy) {
            startedHere = true
            scope.launch { updater.updateNow() }
        } },
        modifier = Modifier.focusRequester(updateFocus).onFocusChanged { focused = it.isFocused },
        border = jaButtonFocusBorder(focused)
    ) { JaSettingsText(if(state.ready) "Install Update" else if(state.busy) "Updating…" else "Update Now") }
    if(state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if(state.message.isNotBlank()) JaSettingsText(state.message, color = Color.LightGray)
    JaSettingsText("Checks published updates over the internet. Android will ask you to confirm installation.",
        color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(16.dp))
}
