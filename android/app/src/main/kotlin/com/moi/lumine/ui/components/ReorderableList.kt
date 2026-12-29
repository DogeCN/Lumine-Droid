package com.moi.lumine.ui.components

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

/**
 * LazyColumn with long-press drag-to-reorder on a per-item drag handle.
 *
 * The caller attaches the returned [dragHandleModifier] to a handle
 * element inside [itemContent]. While dragging, [onMove] is invoked
 * incrementally as the item crosses target slots (update the backing
 * list in memory only); [onDragEnd] fires once when the drag finishes
 * (persist there). Keys must be stable and unique per item.
 */
@Composable
fun <T> ReorderableLazyColumn(
    items: List<T>,
    key: (T) -> Any,
    onMove: (from: Int, to: Int) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(8.dp),
    itemContent: @Composable (item: T, index: Int, dragHandleModifier: Modifier) -> Unit
) {
    var draggingIndex by androidx.compose.runtime.remember { mutableStateOf<Int?>(null) }
    var draggingOffset by androidx.compose.runtime.remember { mutableFloatStateOf(0f) }
    var itemHeightPx by androidx.compose.runtime.remember { mutableFloatStateOf(1f) }

    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = verticalArrangement
    ) {
        itemsIndexed(items, key = { _, item -> key(item) }) { index, item ->
            val isDragging = draggingIndex == index
            val handleModifier = Modifier.pointerInput("drag_handle_" + key(item)) {
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        draggingIndex = index
                        draggingOffset = 0f
                    },
                    onDragEnd = {
                        draggingIndex = null
                        draggingOffset = 0f
                        onDragEnd()
                    },
                    onDragCancel = {
                        draggingIndex = null
                        draggingOffset = 0f
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val cur = draggingIndex ?: return@detectDragGesturesAfterLongPress
                        draggingOffset += dragAmount.y
                        val target = (cur + (draggingOffset / itemHeightPx).roundToInt())
                            .coerceIn(0, items.lastIndex)
                        if (target != cur) {
                            onMove(cur, target)
                            draggingOffset -= (target - cur) * itemHeightPx
                            draggingIndex = target
                        }
                    }
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { itemHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .then(
                        if (isDragging) {
                            Modifier.zIndex(1f).offset {
                                IntOffset(0, draggingOffset.roundToInt())
                            }
                        } else {
                            Modifier
                        }
                    )
            ) {
                itemContent(item, index, handleModifier)
            }
        }
    }
}
