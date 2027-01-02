package com.moi.lumine

import org.junit.Assert.assertEquals
import org.junit.Test

class LogHistoryTest {
    @Test
    fun mergeRemovesOnlyDiskTailLivePrefixOverlap() {
        val disk = listOf("old", "a", "b")
        assertEquals(
            listOf("old", "a", "b", "c"),
            mergeLogHistory(disk, listOf("a", "b", "c"))
        )
        assertEquals(
            listOf("old", "a", "b", "c"),
            mergeLogHistory(disk, listOf("a", "b"))
        )
    }

    @Test
    fun mergeDoesNotTreatMiddleMatchAsBoundaryOverlap() {
        val disk = listOf("old", "a", "b", "new-disk")
        val live = listOf("a", "b", "new-live")
        assertEquals(
            listOf("old", "a", "b", "new-disk", "a", "b", "new-live"),
            mergeLogHistory(disk, live)
        )
    }

    @Test
    fun chronologicalOrderKeepsStackWithItsRecord() {
        val lines = listOf(
            "2026-12-31 10:00:02.000 INFO  second",
            "2026-12-31 10:00:01.000 ERROR first",
            "    at example.Failure.call(Failure.kt:1)",
            "Caused by: java.io.IOException: boom"
        )
        assertEquals(
            listOf(
                "2026-12-31 10:00:01.000 ERROR first",
                "    at example.Failure.call(Failure.kt:1)",
                "Caused by: java.io.IOException: boom",
                "2026-12-31 10:00:02.000 INFO  second"
            ),
            chronologicalLogLines(lines)
        )
    }

    @Test
    fun chronologicalOrderPreservesUnknownTimestampSequence() {
        val lines = listOf("plain", "2026-12-31 10:00:01.000 INFO  later")
        assertEquals(lines, chronologicalLogLines(lines))
    }
}
