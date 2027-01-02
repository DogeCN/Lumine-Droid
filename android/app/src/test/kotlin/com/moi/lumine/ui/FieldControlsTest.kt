package com.moi.lumine.ui

import com.moi.lumine.ui.screens.durationMillis
import com.moi.lumine.ui.screens.formatDurationMillis
import com.moi.lumine.ui.screens.goDurationNanos
import com.moi.lumine.ui.screens.steppedInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FieldControlsTest {
    @Test
    fun segmentStepperSkipsZeroAndKeepsNegativeOneSentinel() {
        assertEquals(-1, steppedInteger(1, -1, -1, Int.MAX_VALUE, skipZero = true))
        assertEquals(1, steppedInteger(-1, 1, -1, Int.MAX_VALUE, skipZero = true))
        assertEquals(-1, steppedInteger(-1, -1, -1, Int.MAX_VALUE, skipZero = true))
    }

    @Test
    fun numericStepperUsesEffectiveDefaultAndRespectsBounds() {
        assertEquals(444, steppedInteger(443, 1, 1, 65535))
        assertEquals(1, steppedInteger(1, -1, 1, 65535))
        assertEquals(255, steppedInteger(255, 1, 0, 255))
    }

    @Test
    fun durationParserAcceptsGoUnitsButRejectsDays() {
        assertEquals(90_000_000_000.0, goDurationNanos("1m30s")!!, 0.0)
        assertEquals(0.0, goDurationNanos("0")!!, 0.0)
        assertNull(goDurationNanos("1d"))
        assertEquals(1_500L, durationMillis("1.5s")!!)
        assertEquals("1m", formatDurationMillis(60_000L))
        assertEquals("1500ms", formatDurationMillis(1_500L))
    }
}
