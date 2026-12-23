package com.example.ja

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

/** TV shows compact section icons beside the catalogue and expands navigation on demand. */
@Composable
internal fun JaTvCatalogueFrame(
    enabled: Boolean, categories: List<String>, category: String, sections: List<String>, selectedSection: String?,
    onMain: (String) -> Unit, onSection: (String) -> Unit,
    focusHomeTitles: Boolean = false, onHomeFocusHandled: () -> Unit = {},
    content: @Composable () -> Unit
) {
    val config = LocalConfiguration.current
    val tv = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    if (!enabled || !tv) {
        content()
        return
    }
    var railFocused by remember(category) { mutableStateOf(false) }
    var showSections by remember(category) { mutableStateOf(false) }
    var returnToContent by remember { mutableStateOf(false) }
    val catalogueFocus = remember(category) { JaCatalogueFocus().apply { if (category != "Home" || focusHomeTitles) request = 1 } }
    LaunchedEffect(category) { if (category == "Home" && focusHomeTitles) onHomeFocusHandled() }
    val sectionFocus = remember(category, sections) { sections.associateWith { FocusRequester() } }
    val focusManager = LocalFocusManager.current
    fun revealSections() {
        if (sections.isEmpty()) onMain(category) else showSections = true
    }
    fun enterContent(section: String) {
        onSection(section)
        returnToContent = true
        showSections = false
    }
    BackHandler {
        if (showSections) onMain(category) else revealSections()
    }
    LaunchedEffect(showSections, returnToContent) {
        if (showSections) {
            withFrameNanos { }
            val target = selectedSection?.let { sectionFocus[it] } ?: sections.firstOrNull()?.let { sectionFocus[it] }
            runCatching { target?.requestFocus() }
        } else if (returnToContent) {
            withFrameNanos { }
            catalogueFocus.request++
            returnToContent = false
        }
    }
    Row(Modifier.fillMaxSize().background(JaDesignColors.background)
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        // Reserve only the icon column. Labels extend over the catalogue while
        // navigating the rail, so the grid never reflows or moves its titles.
        Row(Modifier.width(48.dp).fillMaxHeight().zIndex(1f)
            .wrapContentWidth(Alignment.Start, unbounded = true)
            // Start below the shared header (16dp inset, 56dp logo, 2dp gap).
            .padding(top = if (sections.isEmpty()) 0.dp else 74.dp)
            .background(if (sections.isNotEmpty() && (railFocused || showSections))
                JaDesignColors.surface else JaDesignColors.background)
            .onFocusChanged { railFocused = it.hasFocus }.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val collapsed = !showSections && sections.isNotEmpty()
            Column(Modifier.width(if (collapsed && railFocused) 208.dp else 48.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (collapsed) {
                    sections.forEach { item ->
                        JaNavigationRow(item, item == selectedSection, Modifier.fillMaxWidth()
                            .then(if (item == selectedSection) Modifier.focusRequester(catalogueFocus.rail) else Modifier)
                            .onPreviewKeyEvent { event ->
                                when (event.key) {
                                    Key.DirectionLeft -> {
                                        if (event.type == KeyEventType.KeyDown) revealSections()
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        if (event.type == KeyEventType.KeyDown) enterContent(item)
                                        true
                                    }
                                    else -> false
                                }
                            }, iconOnly = !railFocused) { enterContent(item) }
                    }
                } else {
                    categories.forEach { item ->
                        JaNavigationRow(item, item == category, Modifier.fillMaxWidth()
                            .then(if (category == "Home" && item == category) Modifier.focusRequester(catalogueFocus.rail) else Modifier)
                            .focusProperties { canFocus = showSections || category == "Home" }
                            .onPreviewKeyEvent { event ->
                                if (category == "Home" && item == category && event.key == Key.DirectionRight) {
                                    if (event.type == KeyEventType.KeyDown) catalogueFocus.request++
                                    true
                                } else false
                            },
                            iconOnly = true) { onMain(item) }
                    }
                }
            }
            if (showSections) {
                Column(Modifier.width(152.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    sections.forEach { item ->
                        JaNavigationRow(item, item == selectedSection, Modifier.fillMaxWidth()
                            .focusRequester(sectionFocus.getValue(item))
                            .onPreviewKeyEvent { event ->
                                when (event.key) {
                                    Key.DirectionLeft -> {
                                        if (event.type == KeyEventType.KeyDown) onMain(category)
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        if (event.type == KeyEventType.KeyDown) enterContent(item)
                                        true
                                    }
                                    else -> false
                                }
                            }, onClick = { enterContent(item) })
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()
            .onFocusChanged { if (it.hasFocus && showSections) showSections = false }
            .focusGroup()
            .onKeyEvent { event ->
                if (event.key != Key.DirectionLeft || showSections) false
                else {
                    if (event.type == KeyEventType.KeyDown) {
                        val moved = focusManager.moveFocus(FocusDirection.Left)
                        if (!moved) revealSections()
                    }
                    true
                }
            }) {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalJaCatalogueNavigation provides { revealSections() },
                LocalJaCatalogueFocus provides catalogueFocus
            ) {
                content()
            }
        }
    }
}
