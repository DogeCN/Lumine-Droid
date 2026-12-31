package com.moi.lumine.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max
import kotlin.math.min
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * Geometric drag-brush multi-selection: after a long-press, the
 * finger drags out a rectangle anchored at the press point, and
 * every item whose bounds intersect that rectangle is painted in
 * (anchor item unselected) or out (anchor item selected). The
 * selection is recomputed from the snapshot taken at drag start
 * on every move, so dragging back over items un-paints them.
 * Rectangles use the container's own layout coordinates, matching
 * LazyList/LazyGrid item offsets.
 */
internal class BrushController<T>(
    private val rects: () -> List<Pair<T, Rect>>,
    private val selected: () -> Set<T>?,
    private val onChange: (Set<T>?) -> Unit
) {
    private var anchored = false
    private var anchor = Offset.Zero
    private var base: Set<T> = emptySet()
    private var value = true
    private var anchorItem: T? = null

    /** True when [pos] lands inside any known item rectangle. */
    fun covers(pos: Offset): Boolean = rects().any { (_, r) ->
        pos.x >= r.left && pos.x < r.right && pos.y >= r.top && pos.y < r.bottom
    }

    fun selectedCount(): Int = selected()?.size ?: 0

    fun start(pos: Offset): Int {
        val list = rects()
        val hit = list.firstOrNull { (_, r) ->
            pos.x >= r.left && pos.x < r.right && pos.y >= r.top && pos.y < r.bottom
        } ?: return 0
        anchored = true
        anchorItem = hit.first
        anchor = pos
        base = selected() ?: emptySet()
        value = hit.first !in base
        return paint(pos)
    }

    fun dragTo(pos: Offset): Int {
        return if (anchored) paint(pos) else 0
    }

    fun end() {
        anchored = false
        anchorItem = null
    }

    private fun paint(pos: Offset): Int {
        // Inflate by a couple of px so the zero-area box at drag
        // start still covers the anchor item.
        val box = Rect(
            min(anchor.x, pos.x),
            min(anchor.y, pos.y),
            max(anchor.x, pos.x),
            max(anchor.y, pos.y)
        ).inflate(2f)
        // Always include the anchor item's current rect: layout
        // shifts mid-gesture must not drop the anchor out of the
        // painted set (observed: entry painted then immediately
        // unpainted itself after a shift above the grid).
        val anchorRect = anchorItem?.let { key ->
            rects().firstOrNull { it.first == key }?.second
        }
        val effBox = if (anchorRect != null) {
            Rect(
                min(box.left, anchorRect.left),
                min(box.top, anchorRect.top),
                max(box.right, anchorRect.right),
                max(box.bottom, anchorRect.bottom)
            )
        } else {
            box
        }
        val hit = rects()
            .filter { it.second.overlaps(effBox) }
            .map { it.first }
        val next = if (value) base + hit else base - hit.toSet()
        onChange(next.takeIf { it.isNotEmpty() })
        return hit.size
    }
}

/**
 * Long-press-then-drag geometric brush selection for lazy
 * lists/grids.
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
internal fun Modifier.selectionBrush(
    controller: BrushController<*>,
    onDebug: ((String) -> Unit)? = null
): Modifier {
    val currentController = rememberUpdatedState(controller)
    val haptic = LocalHapticFeedback.current
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                val down = downEvent.changes.firstOrNull() ?: continue
                if (!down.pressed) continue
                if (!currentController.value.covers(down.position)) {
                    onDebug?.invoke("按下未命中卡片区域")
                    continue
                }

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
                if (released) {
                    onDebug?.invoke("未达长按时长即松开")
                    continue
                }
                if (aborted) {
                    onDebug?.invoke("长按中滑动放弃（当作滚动）")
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
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                val hitCount = currentController.value.start(down.position)
                onDebug?.invoke("进入框选，命中 $hitCount 项")
                last.consume()
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val ch = ev.changes.firstOrNull() ?: break
                    ch.consume()
                    if (!ch.pressed) break
                    val n = currentController.value.dragTo(ch.position)
                    onDebug?.invoke("框选拖动中，命中 $n 项")
                }
                onDebug?.invoke("抬手结束，当前已选 ${currentController.value.selectedCount()} 项")
                currentController.value.end()
            }
        }
    }
}
