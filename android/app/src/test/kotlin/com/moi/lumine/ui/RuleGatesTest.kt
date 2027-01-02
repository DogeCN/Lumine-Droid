package com.moi.lumine.ui

import com.moi.lumine.model.Policy
import com.moi.lumine.ui.screens.ruleGates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which rule-editor fields stay live for a given exit and fragmentation mode. */
class RuleGatesTest {
    private fun gates(
        policy: Policy,
        defaultEgress: String = "",
        defaultDesync: String = "tls-rf"
    ) = ruleGates(policy, defaultEgress, defaultDesync)

    @Test
    fun blockGreysDnsTlsFragmentTimeoutRetryAndCacheFields() {
        val g = gates(Policy(mode = "block"))
        assertEquals("block", g.egress)
        assertFalse(g.dns)
        assertFalse(g.tls)
        assertFalse(g.network)
        assertFalse(g.fragmentMode)
        assertFalse(g.fragmentDetails)
        // No field that can affect a dialed connection remains live.
        assertFalse(g.mapping)
    }

    @Test
    fun warpIgnoresMappingAndHasNoClientHelloToFragment() {
        val g = gates(Policy(mode = "warp"))
        assertEquals("warp", g.egress)
        assertFalse(g.mapping)
        assertFalse(g.fragmentMode)
        assertFalse(g.fragmentDetails)
        assertTrue(g.dns)
        assertTrue(g.tls)
        assertTrue(g.network)
    }

    @Test
    fun rawAndTtlModesDoNotFragmentButStaySelectable() {
        // Direct without an interference strategy is the raw mode.
        assertFalse(gates(Policy(mode = "direct", nat64 = false)).fragmentDetails)
        assertFalse(gates(Policy(mode = "raw", nat64 = false)).fragmentDetails)
        assertFalse(gates(Policy(mode = "ttl-d", nat64 = false)).fragmentDetails)
        assertTrue(gates(Policy(mode = "tls-rf", nat64 = false)).fragmentDetails)
        assertTrue(gates(Policy(mode = "raw", nat64 = false)).fragmentMode)
    }

    @Test
    fun nat64LegsAreAlwaysFragmented() {
        assertTrue(gates(Policy(mode = "raw", nat64 = true)).fragmentDetails)
    }

    @Test
    fun followingTheDefaultInheritsItsExitAndMode() {
        assertTrue(gates(Policy()).fragmentDetails)
        assertFalse(gates(Policy(), defaultDesync = "raw").fragmentDetails)
        assertFalse(gates(Policy(), defaultEgress = "block").dns)
        assertFalse(gates(Policy(), defaultEgress = "warp").mapping)
        assertTrue(gates(Policy(), defaultEgress = "nat64", defaultDesync = "raw").fragmentDetails)
    }

    @Test
    fun aRulesOwnExitBeatsTheDefault() {
        assertTrue(gates(Policy(mode = "direct", nat64 = false), defaultEgress = "warp").mapping)
        assertTrue(gates(Policy(mode = "tls-rf", nat64 = false), defaultEgress = "block").dns)
    }
}
