package com.moi.lumine.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridScope
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What every searchable list says when nothing matches. */
const val EMPTY_RESULT_TEXT = "未找到结果"

/** Opacity of the empty-state icon against its text colour. */
const val EMPTY_STATE_ICON_ALPHA = 0.6f

private const val EMPTY_STATE_KEY = "lumine.empty-state"

/**
 * The one empty state of every searchable list: a 48dp [SearchOff][Icons.Rounded.SearchOff]
 * icon, a 12dp gap and a 15sp Medium message, centred on both axes of the
 * space [modifier] gives it.
 *
 * Pass a size that fills the list's viewport ([Modifier.fillMaxSize], or one
 * of the `emptyStateItem` helpers inside a lazy list) so the centre is the
 * centre of the visible list area, not of the first row. [tint] defaults to
 * `onSurfaceVariant`; only a list drawn on its own fixed canvas overrides it.
 */
@Composable
fun EmptyState(
    modifier: Modifier = Modifier,
    message: String = EMPTY_RESULT_TEXT,
    tint: Color = Color.Unspecified
) {
    val content = if (tint == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else tint
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.SearchOff,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = content.copy(alpha = EMPTY_STATE_ICON_ALPHA)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = message,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = content
        )
    }
}

/** Empty state for a [LazyColumn][androidx.compose.foundation.lazy.LazyColumn]: one item as large as the list. */
fun LazyListScope.emptyStateItem(
    message: String = EMPTY_RESULT_TEXT,
    tint: Color = Color.Unspecified
) {
    item(key = EMPTY_STATE_KEY, contentType = EMPTY_STATE_KEY) {
        EmptyState(modifier = Modifier.fillParentMaxSize(), message = message, tint = tint)
    }
}

/**
 * Empty state for a two-column [LazyVerticalGrid][androidx.compose.foundation.lazy.grid.LazyVerticalGrid]:
 * one full-line item [viewportHeight] tall. A grid item cannot measure its
 * parent, so wrap the grid in a `BoxWithConstraints` and pass its `maxHeight`
 * minus the grid's vertical content padding.
 */
fun LazyGridScope.emptyStateItem(
    viewportHeight: Dp,
    message: String = EMPTY_RESULT_TEXT,
    tint: Color = Color.Unspecified
) {
    item(
        key = EMPTY_STATE_KEY,
        span = { GridItemSpan(maxLineSpan) },
        contentType = EMPTY_STATE_KEY
    ) {
        EmptyState(
            modifier = Modifier.fillMaxWidth().height(viewportHeight),
            message = message,
            tint = tint
        )
    }
}

/**
 * Empty state for a [LazyVerticalStaggeredGrid][androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid]:
 * one [StaggeredGridItemSpan.FullLine] item [viewportHeight] tall, so it is
 * centred across both columns instead of sitting in the left one.
 */
fun LazyStaggeredGridScope.emptyStateItem(
    viewportHeight: Dp,
    message: String = EMPTY_RESULT_TEXT,
    tint: Color = Color.Unspecified
) {
    item(
        key = EMPTY_STATE_KEY,
        contentType = EMPTY_STATE_KEY,
        span = StaggeredGridItemSpan.FullLine
    ) {
        EmptyState(
            modifier = Modifier.fillMaxWidth().height(viewportHeight),
            message = message,
            tint = tint
        )
    }
}

/** The height a grid's empty item can take: the viewport minus the grid's vertical content padding. */
fun Dp.emptyViewport(verticalPadding: Dp): Dp = (this - verticalPadding).coerceAtLeast(0.dp)
