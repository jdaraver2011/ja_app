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
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.mipmap.ic_launcher_foreground), "JA logo", Modifier.size(52.dp), contentScale = ContentScale.Fit)
            Spacer(Modifier.weight(1f))
            JaMainTabButton("Weather", false, onClick = onWeather)
            Spacer(Modifier.width(8.dp))
            JaHeaderClock()
        }
        if (!showCategories) JaMainTabButton("‹ Main areas", false, onClick = onMain)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val categoryWidth = minOf(maxWidth * 0.42f, 250.dp)
            val sectionWidth = if (showCategories) minOf(maxWidth * 0.55f, 340.dp) else minOf(maxWidth, 420.dp)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (showCategories) Column(Modifier.width(categoryWidth).fillMaxHeight()
                    .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(category, color = JaDesignColors.mutedText)
                    sections.forEach { item ->
                        JaMainTabButton(item, !showCategories && item == selectedSection, Modifier.fillMaxWidth()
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
