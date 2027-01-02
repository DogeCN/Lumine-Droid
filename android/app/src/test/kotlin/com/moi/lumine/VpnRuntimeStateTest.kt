package com.moi.lumine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class VpnRuntimeStateTest {
    @Before
    fun setUp() {
        VpnRuntimeState.setLogCaptureEnabled(true)
        VpnRuntimeState.clearLogs()
    }

    @After
    fun tearDown() {
        VpnRuntimeState.clearLogs()
    }

    @Test
    fun parsesGoTimestampLevelAndSessionTag() {
        VpnRuntimeState.appendLogs(
            listOf(
                "[Lumine] 2026-12-31 10:00:00.123 INFO  started",
                "[dial] 2026/12/31 10:00:01 WARNING  timed out",
                "[dial] 2026-12-31 10:00:02.000 ERROR  refused",
                "T1a2b 2026-12-31 10:00:03.000 INFO  connected",
                "2026-12-31 10:00:04.000 DEBUG [dial] retrying"
            )
        )

        val entries = VpnRuntimeState.logSnapshot.value.entries
        assertEquals(RuntimeLogLevel.Info, entries[0].level)
        assertEquals("[Lumine]", entries[0].tag)
        assertEquals("started", entries[0].message)
        assertEquals(RuntimeLogLevel.Warn, entries[1].level)
        assertEquals("[dial]", entries[1].tag)
        assertEquals(RuntimeLogLevel.Error, entries[2].level)
        assertEquals("T1a2b", entries[3].tag)
        assertEquals(RuntimeLogLevel.Debug, entries[4].level)
        assertEquals("[dial]", entries[4].tag)
        assertEquals("retrying", entries[4].message)
        assertEquals(1, VpnRuntimeState.logSnapshot.value.warnCount)
    }

    @Test
    fun restoreMergesDiskHistoryAndLiveSuffixWithoutDuplicates() {
        VpnRuntimeState.appendLogs(listOf("live-b", "live-c"))
        VpnRuntimeState.restoreLogs(listOf("old-a", "live-b", "live-c"))
        assertEquals(
            listOf("old-a", "live-b", "live-c"),
            VpnRuntimeState.logSnapshot.value.entries.map { it.raw }
        )

        VpnRuntimeState.restoreLogs(listOf("old-a", "live-b", "live-c", "live-d"))
        assertEquals(
            listOf("old-a", "live-b", "live-c", "live-d"),
            VpnRuntimeState.logSnapshot.value.entries.map { it.raw }
        )
    }

    @Test
    fun restoreKeepsNewLiveLinesWhenDiskHasNoOverlap() {
        VpnRuntimeState.appendLogs(listOf("new-live"))
        VpnRuntimeState.restoreLogs(listOf("old-a", "old-b"))
        assertEquals(
            listOf("old-a", "old-b", "new-live"),
            VpnRuntimeState.logSnapshot.value.entries.map { it.raw }
        )
    }
}
