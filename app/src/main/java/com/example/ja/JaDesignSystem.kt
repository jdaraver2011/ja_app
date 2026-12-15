package com.example.ja

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import android.content.Context
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared colors for the JA design. */
internal object JaDesignColors {
    val background = Color(0xFF09090B)
    val surface = Color(0xFF111115)
    val elevatedSurface = Color(0xFF1D1D23)
    val border = Color(0xFF2B2A32)
    val defaultGreen = Color(0xFF5BFA0E)
    var primary by mutableStateOf(defaultGreen)
        private set
    var button by mutableStateOf(defaultGreen)
        private set
    val onPrimary get() = readableOn(primary)
    val onButton get() = readableOn(button)
    val secondary = Color(0xFF25C5E8)
    val text = Color(0xFFFAFAFA)
    val mutedText = Color(0xFFA09EAA)

    private fun preferences(context: Context) = context.getSharedPreferences("ja_appearance", Context.MODE_PRIVATE)
    fun load(context: Context) {
        val prefs = preferences(context)
        primary = Color(prefs.getInt("selected", defaultGreen.toArgb()))
        button = Color(prefs.getInt("button", defaultGreen.toArgb()))
    }
    fun update(context: Context, selected: Color = primary, regular: Color = button) {
        primary = selected
        button = regular
        preferences(context).edit().putInt("selected", selected.toArgb()).putInt("button", regular.toArgb()).apply()
    }
    fun readableOn(color: Color): Color = if (color.luminance() > 0.179f) Color.Black else Color.White
}

/** Shared colors for regular and selected action buttons. */
@Composable
internal fun jaButtonColors(selected: Boolean = false) = ButtonDefaults.buttonColors(
    containerColor = if (selected) JaDesignColors.primary else JaDesignColors.button,
    contentColor = if (selected) JaDesignColors.onPrimary else JaDesignColors.onButton
)

/** Shared main-navigation control with a generous touch target and visible TV focus. */
@Composable
internal fun JaMainTabButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        modifier = modifier.widthIn(min = 76.dp).heightIn(min = 44.dp)
            .onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(14.dp),
        border = when {
            focused -> BorderStroke(2.dp, Color.White)
            selected -> BorderStroke(2.dp, JaDesignColors.readableOn(JaDesignColors.primary))
            else -> BorderStroke(1.dp, JaDesignColors.border)
        },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        colors = jaButtonColors(selected)
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, fontSize = 13.sp)
    }
}
