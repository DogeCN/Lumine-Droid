package com.moi.lumine.ui

import com.moi.lumine.ui.theme.ThemeMode
import com.moi.lumine.ui.theme.ThemeSettings
import com.moi.lumine.ui.theme.isDark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeSettingsTest {
    @Test
    fun systemModeFollowsTheSystem() {
        assertTrue(ThemeSettings().isDark(systemDark = true))
        assertFalse(ThemeSettings().isDark(systemDark = false))
    }

    @Test
    fun explicitModesIgnoreTheSystem() {
        val light = ThemeSettings(mode = ThemeMode.Light)
        val dark = ThemeSettings(mode = ThemeMode.Dark)
        assertFalse(light.isDark(systemDark = true))
        assertTrue(dark.isDark(systemDark = false))
    }

    @Test
    fun unknownStoredModeFallsBackToTheSystem() {
        assertEquals(ThemeMode.System, ThemeMode.of("sepia"))
        assertEquals(ThemeMode.System, ThemeMode.of(null))
        assertEquals(ThemeMode.Dark, ThemeMode.of("dark"))
        assertEquals(ThemeMode.Light, ThemeMode.of("light"))
    }

    @Test
    fun defaultsKeepMaterialYouOnAndAmoledOff() {
        val defaults = ThemeSettings()
        assertTrue(defaults.dynamicColor)
        assertFalse(defaults.amoled)
    }
}
