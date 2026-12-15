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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared colors for the JA design. */
internal object JaDesignColors {
    val background = Color(0xFF09090B)
    val surface = Color(0xFF111115)
    val elevatedSurface = Color(0xFF1D1D23)
    val border = Color(0xFF2B2A32)
    val primary = Color(0xFF5BFA0E)
    val onPrimary = Color(0xFF0A1304)
    val secondary = Color(0xFF25C5E8)
    val text = Color(0xFFFAFAFA)
    val mutedText = Color(0xFFA09EAA)
}

/** Shared main-navigation control with a generous touch target and visible TV focus. */
@Composable
internal fun JaMainTabButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val container = when {
        selected -> JaDesignColors.primary
        focused -> JaDesignColors.elevatedSurface
        else -> JaDesignColors.surface
    }
    Button(
        onClick = onClick,
        modifier = modifier.widthIn(min = 76.dp).heightIn(min = 44.dp)
            .onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(14.dp),
        border = when {
            focused -> BorderStroke(2.dp, Color.White)
            selected -> BorderStroke(1.dp, JaDesignColors.primary)
            else -> BorderStroke(1.dp, JaDesignColors.border)
        },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = if (selected) JaDesignColors.onPrimary else JaDesignColors.mutedText
        )
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, fontSize = 13.sp)
    }
}
