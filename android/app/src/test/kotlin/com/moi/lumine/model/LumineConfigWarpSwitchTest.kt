package com.moi.lumine.model

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The global WARP switch: a missing key keeps WARP on and stays out of the file,
 * so configs written by this build still load in older ones until WARP is off.
 */
class LumineConfigWarpSwitchTest {
    private val adapter = Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(LumineConfig::class.java)

    @Test
    fun missingKeyKeepsWarpOn() {
        val config = adapter.fromJson("{}")!!
        assertTrue(config.warpOn)
        assertFalse(adapter.toJson(config).contains("warp_enabled"))
    }

    @Test
    fun explicitOnIsOn() {
        assertTrue(adapter.fromJson("""{"warp_enabled":true}""")!!.warpOn)
    }

    @Test
    fun explicitOffRoundTrips() {
        val off = adapter.fromJson("""{"warp_enabled":false}""")!!
        assertFalse(off.warpOn)
        assertTrue(adapter.toJson(off).contains("\"warp_enabled\":false"))
    }

    @Test
    fun switchingBackOnLeavesNoKeyBehind() {
        val off = adapter.fromJson("""{"warp_enabled":false}""")!!
        val on = off.copy(warpEnabled = null)
        assertTrue(on.warpOn)
        assertFalse(adapter.toJson(on).contains("warp_enabled"))
    }
}
