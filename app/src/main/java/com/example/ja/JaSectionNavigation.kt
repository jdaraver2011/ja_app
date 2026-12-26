package com.example.ja

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.ui.unit.dp

/** The section picker and catalogue are separate screens so neither rail covers titles. */
@Composable
internal fun JaSectionNavigation(
    categories: List<String>, category: String, sections: List<String>, showCategories: Boolean,
    selectedSection: String?, onCategory: (String) -> Unit, onCategoryClick: (String) -> Unit,
    onSection: (String) -> Unit, onMain: () -> Unit, onSubFocus: () -> Unit,
    weather: JaWeatherState, onWeather: () -> Unit,
    homeDashboard: @Composable () -> Unit,
    settingsContent: @Composable (String) -> Unit,
    catalogueContent: @Composable (String, String, () -> Unit) -> Unit,
    loadPreview: suspend (String, String?) -> List<JaNavigationPreviewItem>
) {
    val config = LocalConfiguration.current
    val tv = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val portrait = config.orientation == Configuration.ORIENTATION_PORTRAIT &&
        (config.uiMode and Configuration.UI_MODE_TYPE_MASK) != Configuration.UI_MODE_TYPE_TELEVISION
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var previewFocused by remember(category) { mutableStateOf(false) }
    var subFocused by remember(category) { mutableStateOf(false) }
    val iconsOnly = tv && previewFocused && sections.isNotEmpty()
    val categoryIconsOnly = tv && (subFocused || previewFocused)
    val categoryFocus = remember(categories) { categories.associateWith { FocusRequester() } }
    val sectionFocus = remember(category, sections) { sections.associateWith { FocusRequester() } }
    val sectionScroll = key(category) { rememberScrollState() }
    var focusedSection by remember(category, tv || showCategories) { mutableStateOf<String?>(null) }
    val previewSection = focusedSection ?: sections.firstOrNull { it == "Popular" }
        ?: selectedSection?.takeIf { it in sections } ?: sections.firstOrNull()
    if (tv) {
        androidx.activity.compose.BackHandler(enabled = !showCategories) {
            onMain()
            categoryFocus[category]?.requestFocus()
        }
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        if (showCategories) runCatching { categoryFocus[category]?.requestFocus() }
        else runCatching { (selectedSection?.let { sectionFocus[it] } ?: sections.firstOrNull()?.let { sectionFocus[it] })?.requestFocus() }
    }
    Column(Modifier.fillMaxSize().background(JaDesignColors.background)
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.mipmap.ic_launcher_foreground), "JA logo", Modifier.size(38.dp), contentScale = ContentScale.Fit)
            Spacer(Modifier.width(8.dp))
            JaNavigationWeather(weather, onClick = onWeather)
            Spacer(Modifier.weight(1f))
            JaHeaderClock()
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val categoryWidth = if (portrait || categoryIconsOnly) 52.dp else minOf(maxWidth * 0.28f, 140.dp)
            val sectionMaxWidth = minOf(maxWidth * 0.36f, if (showCategories) 216.dp else 240.dp)
            val settingsIconRail = !tv && category == "Settings"
            val sectionWidth = if (iconsOnly) Modifier.width(48.dp)
                else if (tv && category != "Settings") Modifier.width(132.dp)
                else if (portrait || settingsIconRail) Modifier.width(52.dp)
                else Modifier.widthIn(max = sectionMaxWidth).width(IntrinsicSize.Max)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (showCategories || tv) Column(Modifier.width(categoryWidth)
                    .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    categories.forEach { item ->
                        JaNavigationRow(item, item == category, Modifier.fillMaxWidth()
                            .focusRequester(categoryFocus.getValue(item)).onFocusChanged { if (it.isFocused) onCategory(item) }
                            .onPreviewKeyEvent { event ->
                                if ((event.key == Key.DirectionRight || item == "Home" && event.key == Key.DirectionLeft) && event.type == KeyEventType.KeyDown) {
                                    if (item == "Home" || sections.isEmpty()) onCategoryClick(item)
                                    else (if (tv) selectedSection?.takeIf { it in sections } ?: sections.firstOrNull() else sections.firstOrNull())?.let { runCatching { sectionFocus[it]?.requestFocus() } }
                                    true
                                } else false
                            }, iconOnly = portrait || categoryIconsOnly) {
                                if (tv && sections.isNotEmpty()) {
                                    val next = selectedSection?.takeIf { it in sections } ?: sections.first()
                                    sectionFocus.getValue(next).requestFocus()
                                } else onCategoryClick(item)
                            }
                    }
                }
                if (sections.isNotEmpty()) Column(sectionWidth.verticalScroll(sectionScroll)
                    .onFocusChanged { subFocused = it.hasFocus }.focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (!portrait && !settingsIconRail && !iconsOnly) Text(category, color = JaDesignColors.mutedText)
                    sections.forEach { item ->
                        JaNavigationRow(item, item == selectedSection, (if (iconsOnly) Modifier.width(48.dp) else Modifier.fillMaxWidth())
                            .focusRequester(sectionFocus.getValue(item)).onFocusChanged {
                                if (it.isFocused) {
                                    focusedSection = item
                                    if (tv && showCategories) onSubFocus()
                                }
                            }.onPreviewKeyEvent { event ->
                                if (event.key == Key.DirectionLeft && event.type == KeyEventType.KeyDown) {
                                    if (showCategories || tv) {
                                        runCatching { categoryFocus[category]?.requestFocus() }
                                        onMain()
                                    } else onMain()
                                    true
                                } else if (tv && category != "Settings" && event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown) {
                                    onSection(item)
                                    true
                                } else false
                            }, iconOnly = iconsOnly || portrait || settingsIconRail) {
                            focusedSection = item
                            onSection(item)
                            if (tv && category == "Settings") focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Right)
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight().then(if (tv && sections.isNotEmpty())
                    Modifier.onFocusChanged { previewFocused = it.hasFocus }.focusGroup() else Modifier)) {
                    if (category == "Home") {
                        homeDashboard()
                    } else if (category == "Settings") {
                        settingsContent(previewSection ?: selectedSection ?: "Account")
                    } else if ((category == "Movies" || category == "TV") &&
                        (previewSection == "Genres" || category == "TV" && previewSection == "Networks")) {
                        val section = previewSection!!
                        key(category, previewSection) {
                            catalogueContent(category, section) {
                                runCatching { sectionFocus[section]?.requestFocus() }
                            }
                        }
                    } else if (category !in setOf("Music", "IPTV", "Search")) {
                        JaNavigationPreview(category, previewSection, loadPreview) {
                            if (previewSection != null) onSection(previewSection) else onCategoryClick(category)
                        }
                    }
                }
            }
        }
    }
}
