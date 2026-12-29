package com.moi.lumine.ui.components

import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

// Hold time that arms a handle drag. The stock long-press timeout
// (~400ms+) feels sluggish on a dedicated drag handle; 200ms still
// separates a hold from a tap, and any movement past touch slop
// before the hold elapses is left to list scrolling.
private const val REORDER_HOLD_MS = 200L

/**
 * LazyColumn with hold-to-drag-to-reorder on a per-item drag handle.
 *
 * The caller attaches the returned [dragHandleModifier] to a handle
 * element inside [itemContent]. A short still hold on the handle
 * arms the drag (with a haptic tick); while dragging, [onMove] is
 * invoked incrementally as the item crosses target slots (update the
 * backing list in memory only); [onDragEnd] fires once when the drag
 * finishes (persist there). Keys must be stable and unique per item.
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
    val haptics = LocalHapticFeedback.current

    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = verticalArrangement
    ) {
        itemsIndexed(items, key = { _, item -> key(item) }) { index, item ->
            val isDragging = draggingIndex == index
            val handleModifier = Modifier.pointerInput("drag_handle_" + key(item)) {
                awaitPointerEventScope {
                    while (true) {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var lastPos = down.position
                        // Hold phase: pointer still down inside touch
                        // slop for REORDER_HOLD_MS arms the drag.
                        // Lifting or sliding out first aborts back to
                        // tap/scroll handling by the list.
                        val armed = withTimeoutOrNull(REORDER_HOLD_MS) {
                            while (true) {
                                val e = awaitPointerEvent(PointerEventPass.Main)
                                val ch = e.changes.firstOrNull()
                                    ?: return@withTimeoutOrNull false
                                if (!ch.pressed) return@withTimeoutOrNull false
                                if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                    return@withTimeoutOrNull false
                                }
                                lastPos = ch.position
                            }
                        }
                        if (armed != null) continue
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        draggingIndex = index
                        draggingOffset = 0f
                        while (true) {
                            val e = awaitPointerEvent(PointerEventPass.Main)
                            val ch = e.changes.firstOrNull() ?: break
                            if (!ch.pressed) break
                            ch.consume()
                            val deltaY = ch.position.y - lastPos.y
                            lastPos = ch.position
                            val cur = draggingIndex ?: break
                            draggingOffset += deltaY
                            val target = (cur + (draggingOffset / itemHeightPx).roundToInt())
                                .coerceIn(0, items.lastIndex)
                            if (target != cur) {
                                onMove(cur, target)
                                draggingOffset -= (target - cur) * itemHeightPx
                                draggingIndex = target
                            }
                        }
                        draggingIndex = null
                        draggingOffset = 0f
                        onDragEnd()
                    }
                }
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
