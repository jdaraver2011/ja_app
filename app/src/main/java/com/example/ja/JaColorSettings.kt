package com.example.ja

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

private fun themeHex(color: Color) = "#%08X".format(Locale.US, color.toArgb())
private fun themeHsv(color: Color) = FloatArray(3).also { android.graphics.Color.colorToHSV(color.toArgb(), it) }
private fun themeColor(h: Float, s: Float, v: Float, alpha: Float) =
    Color(android.graphics.Color.HSVToColor((alpha.coerceIn(0f, 1f) * 255).roundToInt(),
        floatArrayOf(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f))))

@Composable
internal fun JaColorSettings() {
    val context = LocalContext.current
    var selectedColor by remember { mutableStateOf(false) }
    var resetEditor by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        JaSettingsText("Action colors", color = JaDesignColors.text)
        JaSettingsText("Choose an accent for selected actions and a tint for regular buttons.", color = JaDesignColors.mutedText)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            listOf(false, true).forEach { selected ->
                TvFocusButton(onClick = { selectedColor = selected; message = "" },
                    colors = jaButtonColors(selectedColor == selected)) {
                    JaSettingsText(if (selected) "Selected accent" else "Regular tint")
                }
            }
        }
        key(selectedColor, resetEditor) {
            ThemeColorEditor(
                selected = selectedColor,
                initial = if (selectedColor) JaDesignColors.primary else JaDesignColors.button,
                onApply = { color ->
                    if (selectedColor) JaDesignColors.update(context, selected = color)
                    else JaDesignColors.update(context, regular = color)
                    val prefs = context.getSharedPreferences("ja_color_swatches", Context.MODE_PRIVATE)
                    val hex = themeHex(color)
                    val recent = (listOf(hex) + prefs.getString("recent", "").orEmpty().split(","))
                        .filter { it.isNotBlank() }.distinct().take(8)
                    prefs.edit().putString("recent", recent.joinToString(",")).apply()
                    message = "Color saved."
                },
                onCancel = { resetEditor++; message = "Unapplied color changes discarded." }
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvFocusButton(onClick = {
                val old = JaDesignColors.primary
                JaDesignColors.update(context, selected = JaDesignColors.button, regular = old)
                message = "Button colors swapped."
                resetEditor++
            }, colors = jaButtonColors()) { JaSettingsText("Swap") }
            TvFocusButton(onClick = {
                JaDesignColors.update(context, JaDesignColors.defaultGreen, JaDesignColors.defaultGreen)
                message = "JA Green restored."
                resetEditor++
            }, colors = jaButtonColors()) { JaSettingsText("Reset") }
        }
        if (message.isNotBlank()) JaSettingsText(message, color = JaDesignColors.mutedText)
    }
}

@Composable
private fun ThemeColorEditor(selected: Boolean, initial: Color, onApply: (Color) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var color by remember { mutableStateOf(initial) }
    var hsv by remember { mutableStateOf(themeHsv(initial)) }
    var mode by remember { mutableIntStateOf(0) }
    var hex by remember { mutableStateOf(themeHex(initial)) }
    var invalid by remember { mutableStateOf(false) }
    fun setColor(value: Color) {
        color = value
        val next = themeHsv(value)
        if (next[1] == 0f) next[0] = hsv[0]
        hsv = next
        hex = themeHex(value)
        invalid = false
    }
    fun setHsv(h: Float, s: Float, v: Float, alpha: Float = color.alpha) {
        hsv = floatArrayOf(h, s, v)
        color = themeColor(h, s, v, alpha)
        hex = themeHex(color)
        invalid = false
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .background(JaDesignColors.surface).border(1.dp, JaDesignColors.border, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(color).border(1.dp, JaDesignColors.mutedText, CircleShape))
            Box(Modifier.clip(RoundedCornerShape(10.dp))
                .background(JaDesignColors.actionSurface(selected, color))
                .border(1.dp, if (selected) color else JaDesignColors.border, RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp)) {
                JaSettingsText("Preview", color = JaDesignColors.actionText(selected, color))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Grid", "Spectrum", "Sliders").forEachIndexed { index, label ->
                TvFocusButton(onClick = { mode = index }, modifier = Modifier.weight(1f),
                    colors = jaButtonColors(mode == index)) { JaSettingsText(label, maxLines = 1) }
            }
        }
        when (mode) {
            0 -> {
                val palette = remember {
                    (0..5).map { row ->
                        (0..11).map { col -> themeColor(col * 30f, if (row == 0) 0f else 0.85f,
                            if (row == 0) col / 11f else (0.35f + row * 0.13f).coerceAtMost(1f), 1f) }
                    }
                }
                palette.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        row.forEach { swatch ->
                            ThemeSwatch(swatch, Modifier.weight(1f).height(32.dp)) {
                                setColor(swatch.copy(alpha = color.alpha))
                            }
                        }
                    }
                }
            }
            1 -> {
                val hues = remember { (0..6).map { themeColor(it * 60f, 1f, 1f, 1f) } }
                Canvas(Modifier.fillMaxWidth().height(170.dp).clip(RoundedCornerShape(12.dp))
                    .pointerInput(color.alpha, hsv[2]) {
                        fun select(p: Offset) {
                            setHsv((p.x / size.width).coerceIn(0f, 1f) * 360f,
                                (p.y / size.height).coerceIn(0f, 1f), hsv[2])
                        }
                        detectTapGestures { select(it) }
                    }.pointerInput(color.alpha, hsv[2]) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            setHsv((change.position.x / size.width).coerceIn(0f, 1f) * 360f,
                                (change.position.y / size.height).coerceIn(0f, 1f), hsv[2])
                        }
                    }) {
                    drawRect(Brush.horizontalGradient(hues))
                    drawRect(Brush.verticalGradient(listOf(Color.White, Color.Transparent)))
                    drawRect(Color.Black.copy(alpha = 1f - hsv[2]))
                    val p = Offset(size.width * hsv[0] / 360f, size.height * hsv[1])
                    drawCircle(Color.Black, 10.dp.toPx(), p)
                    drawCircle(Color.White, 8.dp.toPx(), p)
                    drawCircle(color.copy(alpha = 1f), 6.dp.toPx(), p)
                }
                ThemeSlider("Brightness", hsv[2], 0f..1f) { setHsv(hsv[0], hsv[1], it) }
            }
            2 -> {
                ThemeSlider("Red", color.red, 0f..1f) { setColor(color.copy(red = it)) }
                ThemeSlider("Green", color.green, 0f..1f) { setColor(color.copy(green = it)) }
                ThemeSlider("Blue", color.blue, 0f..1f) { setColor(color.copy(blue = it)) }
            }
        }
        if (mode != 2) {
            ThemeSlider("Hue", hsv[0], 0f..360f) { setHsv(it, hsv[1], hsv[2]) }
            ThemeSlider("Saturation", hsv[1], 0f..1f) { setHsv(hsv[0], it, hsv[2]) }
        }
        ThemeSlider("Opacity", color.alpha, 0f..1f) { setHsv(hsv[0], hsv[1], hsv[2], it) }
        JaEntryField(hex, { hex = it.take(9); invalid = false }, Modifier.fillMaxWidth(),
            label = { JaSettingsText("Hex · #AARRGGBB or #RRGGBB") })
        if (invalid) JaSettingsText("Enter a valid 6- or 8-digit hex color.", color = JaDesignColors.mutedText)
        val recent = remember {
            context.getSharedPreferences("ja_color_swatches", Context.MODE_PRIVATE)
                .getString("recent", "").orEmpty().split(",").mapNotNull { parseThemeHex(it) }
        }
        if (recent.isNotEmpty()) {
            JaSettingsText("Recent colors", color = JaDesignColors.text)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                recent.forEach { swatch ->
                    ThemeSwatch(swatch, Modifier.size(32.dp)) { setColor(swatch) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            TvFocusButton(onClick = {
                val parsed = parseThemeHex(hex)
                if (parsed == null) invalid = true else onApply(parsed)
            }, colors = jaButtonColors(true)) { JaSettingsText("Apply") }
            TvFocusButton(onClick = onCancel, colors = jaButtonColors()) { JaSettingsText("Cancel") }
        }
    }
}

@Composable
private fun ThemeSwatch(color: Color, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(modifier.clip(RoundedCornerShape(4.dp)).background(color)
        .onFocusChanged { focused = it.isFocused }
        .border(if (focused) 3.dp else 1.dp, if (focused) Color.White else JaDesignColors.mutedText, RoundedCornerShape(4.dp))
        .semantics { contentDescription = themeHex(color) }.clickable(onClick = onClick))
}

private fun parseThemeHex(input: String): Color? {
    val hex = input.trim().removePrefix("#")
    if (hex.length != 6 && hex.length != 8) return null
    val value = hex.toLongOrNull(16) ?: return null
    return Color(if (hex.length == 6) 0xFF000000L or value else value)
}

@Composable
private fun ThemeSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, change: (Float) -> Unit) {
    Column {
        val displayed = if (range.endInclusive > 1f) value.roundToInt().toString() else "${(value * 100).roundToInt()}%"
        JaSettingsText("$label · $displayed", color = JaDesignColors.text)
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = change, valueRange = range,
            colors = SliderDefaults.colors(thumbColor = JaDesignColors.primary,
                activeTrackColor = JaDesignColors.primary, inactiveTrackColor = JaDesignColors.border))
    }
}
