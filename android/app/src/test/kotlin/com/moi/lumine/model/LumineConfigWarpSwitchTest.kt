package com.moi.lumine.model

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The global WARP switch: a missing key keeps WARP on, an explicit off survives a round trip. */
class LumineConfigWarpSwitchTest {
    private val adapter = Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(LumineConfig::class.java)

    @Test
    fun missingKeyKeepsWarpOn() {
        assertTrue(adapter.fromJson("{}")!!.warpEnabled)
    }

    @Test
    fun explicitOffRoundTrips() {
        val off = adapter.fromJson("""{"warp_enabled":false}""")!!
        assertFalse(off.warpEnabled)
        assertTrue(adapter.toJson(off).contains("\"warp_enabled\":false"))
    }
}
