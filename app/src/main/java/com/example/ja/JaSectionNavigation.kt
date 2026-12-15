package com.example.ja

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.ui.unit.dp

/** The section picker and catalogue are separate screens so neither rail covers titles. */
@Composable
internal fun JaSectionNavigation(
    categories: List<String>, category: String, sections: List<String>, showCategories: Boolean,
    selectedSection: String?, onCategory: (String) -> Unit, onSection: (String) -> Unit,
    onMain: () -> Unit, onWeather: () -> Unit
) {
    val categoryFocus = remember(categories) { categories.associateWith { FocusRequester() } }
    val sectionFocus = remember(category, sections) { sections.associateWith { FocusRequester() } }
    val sectionScroll = key(category) { rememberScrollState() }
    LaunchedEffect(showCategories) {
        withFrameNanos { }
        if (showCategories) runCatching { categoryFocus[category]?.requestFocus() }
        else runCatching { (selectedSection?.let { sectionFocus[it] } ?: sections.firstOrNull()?.let { sectionFocus[it] })?.requestFocus() }
    }
    Column(Modifier.fillMaxSize().background(JaDesignColors.background)
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.mipmap.ic_launcher_foreground), "JA logo", Modifier.size(38.dp), contentScale = ContentScale.Fit)
            Spacer(Modifier.weight(1f))
            JaMainTabButton("Weather", false, onClick = onWeather)
            Spacer(Modifier.width(8.dp))
            JaHeaderClock()
        }
        if (!showCategories) JaMainTabButton("‹ Main areas", false, onClick = onMain)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val categoryWidth = minOf(maxWidth * 0.36f, 140.dp)
            val sectionWidth = if (showCategories) minOf((maxWidth - categoryWidth - 8.dp).coerceAtLeast(1.dp), 216.dp) else minOf(maxWidth, 240.dp)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showCategories) Column(Modifier.width(categoryWidth).fillMaxHeight()
                    .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Main areas", color = JaDesignColors.mutedText)
                    categories.forEach { item ->
                        JaMainTabButton(item, item == category, Modifier.fillMaxWidth()
                            .focusRequester(categoryFocus.getValue(item)).onFocusChanged { if (it.isFocused) onCategory(item) }
                            .onPreviewKeyEvent { event ->
                                if (event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown) {
                                    sections.firstOrNull()?.let { runCatching { sectionFocus[it]?.requestFocus() } }; true
                                } else false
                            }) { onCategory(item) }
                    }
                }
                Column(Modifier.width(sectionWidth).fillMaxHeight().verticalScroll(sectionScroll),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(category, color = JaDesignColors.mutedText)
                    sections.forEach { item ->
                        JaMainTabButton(item, item == selectedSection, Modifier.fillMaxWidth()
                            .focusRequester(sectionFocus.getValue(item)).onPreviewKeyEvent { event ->
                                if (event.key == Key.DirectionLeft && event.type == KeyEventType.KeyDown) {
                                    if (showCategories) runCatching { categoryFocus[category]?.requestFocus() } else onMain()
                                    true
                                } else false
                            }) { onSection(item) }
                    }
                }
            }
        }
    }
}
