package com.example.ja

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private data class JaColorChoice(val name: String, val color: Color)
private val colorChoices = listOf(
    JaColorChoice("JA Green", Color(0xFF5BFA0E)), JaColorChoice("Emerald", Color(0xFF00C878)),
    JaColorChoice("Teal", Color(0xFF00A99A)), JaColorChoice("Cyan", Color(0xFF25C5E8)),
    JaColorChoice("Blue", Color(0xFF448AFF)), JaColorChoice("Purple", Color(0xFFAB75F5)),
    JaColorChoice("Pink", Color(0xFFFF70AF)), JaColorChoice("Red", Color(0xFFFF5252)),
    JaColorChoice("Orange", Color(0xFFFF9433)), JaColorChoice("Gold", Color(0xFFE5A43B)),
    JaColorChoice("White", Color.White), JaColorChoice("Charcoal", Color(0xFF30343B))
)

private fun colorHex(color: Color) = "%06X".format(color.toArgb() and 0xFFFFFF)

@Composable
internal fun JaColorSettings() {
    val context = LocalContext.current
    var selectedHex by remember(JaDesignColors.primary) { mutableStateOf(colorHex(JaDesignColors.primary)) }
    var buttonHex by remember(JaDesignColors.button) { mutableStateOf(colorHex(JaDesignColors.button)) }
    var message by remember { mutableStateOf("") }
    fun applyHex(value: String, selected: Boolean) {
        val hex = value.trim().removePrefix("#")
        val rgb = hex.takeIf { it.length == 6 }?.toLongOrNull(16)
        if (rgb == null) { message = "Enter a six-digit hex color."; return }
        val color = Color(0xFF000000L or rgb)
        if (selected) JaDesignColors.update(context, selected = color)
        else JaDesignColors.update(context, regular = color)
        message = "Color saved."
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Button colors", color = JaDesignColors.text)
        Text("Choose a color for regular and selected buttons. Changes apply immediately.", color = JaDesignColors.mutedText)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Color", Modifier.weight(1f), color = JaDesignColors.mutedText)
            Text("Regular", Modifier.weight(1f), color = JaDesignColors.mutedText)
            Text("Selected", Modifier.weight(1f), color = JaDesignColors.mutedText)
        }
        colorChoices.forEach { choice ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(choice.name, Modifier.weight(1f), color = JaDesignColors.text)
                listOf(false, true).forEach { selected ->
                    val current = if (selected) JaDesignColors.primary else JaDesignColors.button
                    TvFocusButton(onClick = {
                        if (selected) JaDesignColors.update(context, selected = choice.color)
                        else JaDesignColors.update(context, regular = choice.color)
                        message = "Color saved."
                    }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(
                        containerColor = choice.color, contentColor = JaDesignColors.readableOn(choice.color))) {
                        Text(if (current == choice.color) "✓" else "Use", maxLines = 1)
                    }
                }
            }
        }
        Text("Custom colors", color = JaDesignColors.text)
        JaEntryField(buttonHex, { buttonHex = it.take(7) }, Modifier.fillMaxWidth(), label = { Text("Regular button hex") })
        TvFocusButton(onClick = { applyHex(buttonHex, false) }, colors = jaButtonColors()) { Text("Apply regular") }
        JaEntryField(selectedHex, { selectedHex = it.take(7) }, Modifier.fillMaxWidth(), label = { Text("Selected button hex") })
        TvFocusButton(onClick = { applyHex(selectedHex, true) }, colors = jaButtonColors()) { Text("Apply selected") }
        TvFocusButton(onClick = {
            val old = JaDesignColors.primary
            JaDesignColors.update(context, selected = JaDesignColors.button, regular = old)
            message = "Button colors swapped."
        }, colors = jaButtonColors(true)) { Text("Swap button colors") }
        TvFocusButton(onClick = {
            JaDesignColors.update(context, JaDesignColors.defaultGreen, JaDesignColors.defaultGreen)
            message = "JA Green restored."
        }, colors = jaButtonColors()) { Text("Reset to JA Green") }
        if (message.isNotBlank()) Text(message, color = JaDesignColors.mutedText)
    }
}
