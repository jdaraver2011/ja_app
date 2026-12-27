package com.example.ja

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign

/** Opt-in access to Firefox's debugger for the shared Gecko runtime. */
@Composable
internal fun JaGeckoDeveloperToolsSettings() {
    val context = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(JaGeckoRuntime.remoteDebuggingEnabled(context)) }
    var confirmEnable by remember { mutableStateOf(false) }

    JaSettingsText("Firefox Developer Tools", style = MaterialTheme.typography.titleLarge, color = Color.White)
    TvSettingsToggle("Allow Firefox remote debugging", enabled) { requested ->
        if (requested) {
            confirmEnable = true
        } else {
            JaGeckoRuntime.setRemoteDebuggingEnabled(context, false)
            enabled = false
        }
    }
    JaSettingsText("Off by default. When enabled, a trusted Firefox desktop debugger can inspect JA's Gecko pages and network activity. Turn it off when finished.",
        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    if (enabled) {
        JaSettingsText("Connect the device with ADB, then open about:debugging in desktop Firefox and select the device to inspect a JA page. Debugging may expose private session data.",
            color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
    if (confirmEnable) {
        AlertDialog(
            onDismissRequest = { confirmEnable = false },
            title = { Text("Enable remote debugging?") },
            text = { Text("A connected debugger may inspect page content, requests and session data. Enable only on a trusted device and turn it off when finished.") },
            confirmButton = {
                TextButton(onClick = {
                    JaGeckoRuntime.setRemoteDebuggingEnabled(context, true)
                    enabled = true
                    confirmEnable = false
                }) { Text("Enable") }
            },
            dismissButton = { TextButton(onClick = { confirmEnable = false }) { Text("Cancel") } }
        )
    }
}
