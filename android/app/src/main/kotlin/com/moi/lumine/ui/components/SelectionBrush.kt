package com.moi.lumine.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.consume
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Drag-brush multi-selection: pressing and dragging after a
 * long-press paints items in or out. The value is decided by the
 * item where the drag starts (unselected -> paint in, selected ->
 * paint out); the selection is always recomputed from the snapshot
 * taken at drag start, so dragging back over items un-paints them.
 */
internal class BrushController<T>(
    private val ids: () -> List<T>,
    private val selected: () -> Set<T>?,
    private val onChange: (Set<T>?) -> Unit
) {
    private var anchor = -1
    private var base: Set<T> = emptySet()
    private var value = true

    fun start(index: Int) {
        val list = ids()
        val id = list.getOrNull(index) ?: return
        base = selected() ?: emptySet()
        value = id !in base
        anchor = index
        apply(index)
    }

    fun dragTo(index: Int) {
        if (anchor >= 0) apply(index)
    }

    private fun apply(current: Int) {
        val list = ids()
        val lo = minOf(anchor, current).coerceAtLeast(0)
        val hi = maxOf(anchor, current).coerceAtMost(list.lastIndex)
        if (hi < lo) return
        val range = list.subList(lo, hi + 1)
        val next = if (value) base + range else base - range.toSet()
        onChange(next.takeIf { it.isNotEmpty() })
    }
}

/**
 * Long-press-then-drag brush selection for lazy lists/grids.
 *
 * Detection runs in the Initial pointer pass, ahead of item clicks,
 * reorder handles, pager swipes and list scrolling, so none of
 * them can swallow the long-press (the failure mode of a plain
 * Main-pass detector stacked on clickable/reorderable items).
 * A quick tap or a scrolling drag is never consumed: clicks and
 * scrolls keep working exactly as before. Once the long-press
 * threshold is reached inside the touch slop, the gesture enters
 * brush mode and consumes the rest of the stroke.
 */
@Composable
fun Modifier.selectionBrush(
    controller: BrushController<*>,
    indexAt: (Float, Float) -> Int?
): Modifier {
    val currentIndexAt = rememberUpdatedState(indexAt)
    val currentController = rememberUpdatedState(controller)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                val down = downEvent.changes.firstOrNull() ?: continue
                if (!down.pressed) continue
                val startIndex =
                    currentIndexAt.value(down.position.x, down.position.y) ?: continue

                var last: PointerInputChange = down
                var released = false
                var aborted = false
                withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis.toLong()) {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = ev.changes.firstOrNull() ?: continue
                        last = ch
                        if (!ch.pressed) {
                            released = true
                            break
                        }
                        if ((ch.position - down.position).getDistance() >
                            viewConfiguration.touchSlop
                        ) {
                            aborted = true
                            break
                        }
                    }
                }
                if (released) continue
                if (aborted) {
                    // Drain until the pointer lifts so the aborted
                    // gesture (a scroll or a handle drag) cannot
                    // restart as a phantom fresh down.
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = ev.changes.firstOrNull() ?: break
                        if (!ch.pressed) break
                    }
                    continue
                }

                // Long-press reached: enter brush mode, claim the
                // rest of the stroke.
                currentController.value.start(startIndex)
                last.consume()
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val ch = ev.changes.firstOrNull() ?: break
                    ch.consume()
                    if (!ch.pressed) break
                    currentIndexAt.value(ch.position.x, ch.position.y)
                        ?.let { currentController.value.dragTo(it) }
                }
            }
        }
    }
}
