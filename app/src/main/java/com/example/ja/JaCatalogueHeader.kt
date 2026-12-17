package com.example.ja

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalJaCatalogueHeader = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
internal val LocalJaCatalogueNavigation = staticCompositionLocalOf<(() -> Unit)?> { null }

internal fun LazyListScope.addCatalogueHeader(header: (@Composable () -> Unit)?) {
    if (header != null) item(key = "catalogue-header", contentType = "header") { header() }
}

internal fun LazyGridScope.addCatalogueHeader(header: (@Composable () -> Unit)?) {
    if (header != null) item(span = { GridItemSpan(maxLineSpan) }, key = "catalogue-header",
        contentType = "header") { header() }
}
