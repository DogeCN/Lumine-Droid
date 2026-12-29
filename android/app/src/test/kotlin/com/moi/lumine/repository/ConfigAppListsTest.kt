package com.moi.lumine.repository

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigAppListsTest {
    @Test
    fun mergeAndExtractRoundTrip() {
        val base = """{"block_udp_443":true,"nat64_nodes":[{"name":"level66","prefix":"2001:67c:2960:6464::"}]}"""
        val merged = mergeAppListsIntoConfigJson(
            base,
            listOf("com.example.a", "com.example.b"),
            listOf("org.mozilla.firefox")
        )
        val (cleaned, direct, warp) = extractAppListsFromConfigJson(merged)
        assertEquals(setOf("com.example.a", "com.example.b"), direct)
        assertEquals(setOf("org.mozilla.firefox"), warp)
        val root = JSONObject(cleaned)
        assertTrue(root.getBoolean("block_udp_443"))
        assertFalse(root.has("app_routing_packages"))
        assertFalse(root.has("warp_routing_packages"))
        assertEquals(
            "2001:67c:2960:6464::",
            root.getJSONArray("nat64_nodes").getJSONObject(0).getString("prefix")
        )
    }

    @Test
    fun emptyListsAreOmitted() {
        val merged = mergeAppListsIntoConfigJson("""{"block_udp_443":false}""", emptyList(), emptyList())
        val root = JSONObject(merged)
        assertFalse(root.has("app_routing_packages"))
        assertFalse(root.has("warp_routing_packages"))
    }

    @Test
    fun legacyExportWithoutKeysYieldsNullLists() {
        val (cleaned, direct, warp) = extractAppListsFromConfigJson("""{"block_udp_443":true}""")
        assertNull(direct)
        assertNull(warp)
        assertTrue(JSONObject(cleaned).getBoolean("block_udp_443"))
    }
}
