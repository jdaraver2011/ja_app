package com.example.ja


import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonElevation
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import android.content.Context
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared radius for posters, featured banners and album artwork. */
internal val jaArtworkShape = RoundedCornerShape(8.dp)

/** Shared colors for the JA design. */
internal object JaDesignColors {
    val background = Color(0xFF101216)
    val surface = Color(0xFF191C22)
    val elevatedSurface = Color(0xFF252932)
    val border = Color(0xFF353A44)
    val defaultGreen = Color(0xFF78E653)
    var primary by mutableStateOf(defaultGreen)
        private set
    var button by mutableStateOf(defaultGreen)
        private set
    fun actionSurface(selected: Boolean, color: Color = if (selected) primary else button): Color =
        if (!selected && color == defaultGreen) surface
        else color.copy(alpha = color.alpha * if (selected) 0.16f else 0.20f).compositeOver(surface)

    fun actionText(selected: Boolean, color: Color = primary): Color {
        if (!selected) return text
        val background = actionSurface(true, color)
        val ink = color.compositeOver(background)
        val lighter = maxOf(ink.luminance(), background.luminance())
        val darker = minOf(ink.luminance(), background.luminance())
        return if ((lighter + 0.05f) / (darker + 0.05f) >= 4.5f) ink else text
    }

    val onPrimary get() = readableOn(primary)
    val onButton get() = readableOn(button)
    val secondary = Color(0xFF25C5E8)
    val text = Color(0xFFFAFAFA)
    val mutedText = Color(0xFFB1B5C0)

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
    containerColor = JaDesignColors.actionSurface(selected),
    contentColor = JaDesignColors.actionText(selected),
    disabledContainerColor = JaDesignColors.surface,
    disabledContentColor = JaDesignColors.mutedText.copy(alpha = 0.55f)
)

/** Shared compact navigation control. */
@Composable
internal fun JaMainTabButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    JaNavigationRow(label, selected, modifier, onClick = onClick)
}

/** Default action styling shared by screens. Explicit colors remain available for special controls. */
@Composable
internal fun JaButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(10.dp),
    border: BorderStroke? = BorderStroke(1.dp, JaDesignColors.border),
    colors: ButtonColors = jaButtonColors(),
    elevation: ButtonElevation? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick, enabled = enabled,
        modifier = modifier.then(if (jaPhoneUi()) Modifier.heightIn(min = 48.dp) else Modifier).onFocusChanged { focused = it.isFocused },
        shape = shape,
        border = if (focused) BorderStroke(2.dp, JaDesignColors.primary) else border,
        colors = colors, elevation = elevation, contentPadding = contentPadding, content = content
    )
}

@Composable
internal fun JaTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(10.dp),
    border: BorderStroke? = BorderStroke(1.dp, JaDesignColors.border),
    content: @Composable RowScope.() -> Unit
) {
    JaButton(onClick = onClick, modifier = modifier, enabled = enabled, shape = shape, border = border,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp), content = content)
}

@Composable
internal fun JaIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    androidx.compose.material3.FilledIconButton(
        onClick = onClick, enabled = enabled,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (focused) JaDesignColors.primary.copy(alpha = 0.18f).compositeOver(JaDesignColors.background) else JaDesignColors.surface,
            contentColor = if (focused) JaDesignColors.primary else JaDesignColors.text
        ), content = content
    )
}
