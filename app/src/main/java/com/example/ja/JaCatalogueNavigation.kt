package com.example.ja

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*

internal val LocalJaCatalogueNavigation = staticCompositionLocalOf<(() -> Unit)?> { null }

internal class JaCatalogueFocus {
    val firstTitle = FocusRequester()
    val rail = FocusRequester()
    var request by mutableIntStateOf(0)
}

internal val LocalJaCatalogueFocus = staticCompositionLocalOf<JaCatalogueFocus?> { null }

@Composable
internal fun JaFirstRowTitleFocus(list: LazyListState, hasRows: Boolean): JaCatalogueFocus? {
    val focus = LocalJaCatalogueFocus.current
    val request = focus?.request ?: 0
    LaunchedEffect(focus, request, hasRows) {
        if (focus != null && request > 0 && hasRows) list.scrollToItem(0)
    }
    return focus
}

@Composable
internal fun JaFirstRowPosterFocus(focus: JaCatalogueFocus?, row: LazyListState, ready: Boolean) {
    val request = focus?.request ?: 0
    LaunchedEffect(focus, request, ready) {
        if (focus != null && request > 0 && ready) {
            row.scrollToItem(0)
            withFrameNanos { }
            if (runCatching { focus.firstTitle.requestFocus(); true }.getOrDefault(false)) focus.request = 0
        }
    }
}

@Composable
internal fun JaFirstGridTitleFocus(state: LazyGridState, hasTitles: Boolean): JaCatalogueFocus? {
    val focus = LocalJaCatalogueFocus.current
    val request = focus?.request ?: 0
    LaunchedEffect(focus, request, hasTitles) {
        if (focus != null && request > 0 && hasTitles) {
            state.scrollToItem(0)
            withFrameNanos { }
            if (runCatching { focus.firstTitle.requestFocus(); true }.getOrDefault(false)) focus.request = 0
        }
    }
    return focus
}

internal fun Modifier.jaGridTitleNavigation(focus: JaCatalogueFocus?, state: LazyGridState,
    itemKey: String, first: Boolean): Modifier {
    if (focus == null) return this
    return then(if (first) Modifier.focusRequester(focus.firstTitle) else Modifier)
        .onPreviewKeyEvent { event ->
            if (event.key != Key.DirectionLeft) false
            else if (state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }?.column != 0) false
            else {
                if (event.type == KeyEventType.KeyDown) runCatching { focus.rail.requestFocus() }
                true
            }
        }
}
