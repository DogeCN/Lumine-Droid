package com.moi.lumine.ui

import com.moi.lumine.ui.components.isAllSelected
import com.moi.lumine.ui.components.toggleSelectAll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The top-bar select-all toggle: first tap selects the list on screen, the next clears. */
class SelectAllTest {
    private val list = listOf("a", "b", "c")

    @Test
    fun firstTapSelectsTheWholeList() {
        assertEquals(setOf("a", "b", "c"), toggleSelectAll(setOf("a"), list))
    }

    @Test
    fun aSecondTapClearsAndLeavesSelectionMode() {
        val all = toggleSelectAll(setOf("a"), list)
        assertNull(toggleSelectAll(all, list))
    }

    @Test
    fun aPartialSelectionIsCompletedNotCleared() {
        assertFalse(isAllSelected(setOf("a", "b"), list))
        assertEquals(setOf("a", "b", "c"), toggleSelectAll(setOf("a", "b"), list))
    }

    @Test
    fun anEmptyListChangesNothing() {
        assertEquals(setOf("a"), toggleSelectAll(setOf("a"), emptyList()))
        assertNull(toggleSelectAll<String>(null, emptyList()))
        assertFalse(isAllSelected(setOf("a"), emptyList()))
    }

    @Test
    fun selectionOutsideTheVisibleListDoesNotCount() {
        // The other tab's rule stays selected, but "all" is about what is on screen.
        assertTrue(isAllSelected(setOf("a", "b", "c", "other"), list))
        // Tapping select-all replaces the selection with exactly the visible list.
        assertEquals(setOf("a", "b", "c"), toggleSelectAll(setOf("other"), list))
    }

    @Test
    fun noSelectionIsNeverAllSelected() {
        assertFalse(isAllSelected(null, list))
    }

    @Test
    fun aSearchFilteredListSelectsOnlyTheHits() {
        val visible = list.filter { it != "b" }
        assertEquals(setOf("a", "c"), toggleSelectAll(setOf("b"), visible))
    }
}
