package com.moi.lumine.ui

import com.moi.lumine.ui.screens.DurationRule
import com.moi.lumine.ui.screens.TextEditRequest
import com.moi.lumine.ui.screens.goDurationNanos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The editor never lets through a value the engine would refuse to load. */
class TextEditRequestTest {
    private fun numeric(allowZero: Boolean = false, max: Int? = null) = TextEditRequest(
        title = "t",
        initial = "",
        hint = "h",
        numeric = true,
        allowZero = allowZero,
        max = max,
        onConfirm = {}
    )

    private fun duration(rule: DurationRule) = TextEditRequest(
        title = "t",
        initial = "",
        hint = "h",
        duration = rule,
        onConfirm = {}
    )

    @Test
    fun parsesWhatGoParses() {
        assertEquals(10e9, goDurationNanos("10s")!!, 0.0)
        assertEquals(500e6, goDurationNanos("500ms")!!, 0.0)
        assertEquals(90e9, goDurationNanos("1m30s")!!, 0.0)
        assertEquals(5.4e12, goDurationNanos("1.5h")!!, 1.0)
        assertEquals(0.5e9, goDurationNanos(".5s")!!, 0.0)
        assertEquals(0.0, goDurationNanos("0")!!, 0.0)
        assertEquals(1e3, goDurationNanos("1us")!!, 0.0)
        assertEquals(1e3, goDurationNanos("1\u00b5s")!!, 0.0)
    }

    @Test
    fun rejectsWhatGoRejects() {
        for (bad in listOf("10", "s", "-5s", "+5s", "1d", "10 s", "1s2", "abc", "1..5s", "", "99999999999h")) {
            assertNull(bad, goDurationNanos(bad))
        }
    }

    @Test
    fun timeoutsMustBePositiveAndIntervalsMayBeZero() {
        assertFalse(duration(DurationRule.Positive).accepts("0s"))
        assertFalse(duration(DurationRule.Positive).accepts("0"))
        assertTrue(duration(DurationRule.Positive).accepts(" 10s "))
        assertTrue(duration(DurationRule.NonNegative).accepts("0s"))
        assertFalse(duration(DurationRule.NonNegative).accepts("ten"))
    }

    @Test
    fun emptyAlwaysPassesBecauseItFollowsTheDefault() {
        assertTrue(duration(DurationRule.Positive).accepts(""))
        assertTrue(numeric(max = 255).accepts("  "))
    }

    @Test
    fun numbersFollowTheEngineRanges() {
        assertFalse(numeric().accepts("0"))
        assertTrue(numeric(allowZero = true).accepts("0"))
        assertTrue(numeric(max = 255).accepts("255"))
        assertFalse(numeric(max = 255).accepts("256"))
        assertFalse(numeric().accepts("99999999999"))
    }

    @Test
    fun plainTextAcceptsAnything() {
        val request = TextEditRequest(title = "t", initial = "", hint = "h", onConfirm = {})
        assertTrue(request.accepts("cdn.example.com"))
    }
}
