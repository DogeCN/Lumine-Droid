package com.moi.lumine.ui.components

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
