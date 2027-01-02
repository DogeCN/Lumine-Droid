package com.moi.lumine.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

/**
 * True when [visible] is non-empty and every element of it is selected.
 * Selection that reaches beyond the visible list (another tab) does not matter.
 */
fun <T> isAllSelected(current: Set<T>?, visible: Collection<T>): Boolean =
    current != null && visible.isNotEmpty() && visible.all { it in current }

/**
 * The select-all toggle of every multi-select top bar.
 *
 * The first tap selects exactly the list the user is looking at ([visible]:
 * the active tab, the search-filtered result). Tapping again, once all of it
 * is selected, clears the selection, which leaves selection mode (null),
 * like deselecting the last item does. An empty list changes nothing.
 */
fun <T> toggleSelectAll(current: Set<T>?, visible: Collection<T>): Set<T>? = when {
    visible.isEmpty() -> current
    isAllSelected(current, visible) -> null
    else -> visible.toSet()
}

/** Top-bar action for [toggleSelectAll]; tinted once the whole list is selected. */
@Composable
fun SelectAllAction(allSelected: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = Icons.Rounded.SelectAll,
            contentDescription = if (allSelected) "取消全选" else "全选",
            tint = if (allSelected) MaterialTheme.colorScheme.primary else LocalContentColor.current
        )
    }
}
