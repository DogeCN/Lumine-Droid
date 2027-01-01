package com.moi.lumine.ui.theme

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Which light/dark variant the app shows. */
enum class ThemeMode(val id: String) {
    System("system"),
    Light("light"),
    Dark("dark");

    companion object {
        fun of(id: String?): ThemeMode = entries.firstOrNull { it.id == id } ?: System
    }
}

/**
 * Appearance choices. They are app-level (not part of an exportable engine
 * config), so they live in their own preferences file and apply instantly:
 * every change publishes a new value on [ThemePrefs.settings] and the whole
 * tree recomposes.
 */
data class ThemeSettings(
    val mode: ThemeMode = ThemeMode.System,
    /** Material You wallpaper colors. Off selects the high-contrast baseline palette. */
    val dynamicColor: Boolean = true,
    /** Pure-black surfaces; only takes effect while the dark theme is showing. */
    val amoled: Boolean = false
)

/** Whether [ThemeSettings.mode] resolves to the dark theme, given the system's current state. */
fun ThemeSettings.isDark(systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.System -> systemDark
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

object ThemePrefs {
    private const val FILE = "lumine_theme"
    private const val KEY_MODE = "mode"
    private const val KEY_DYNAMIC = "dynamic_color"
    private const val KEY_AMOLED = "amoled"

    private val state = MutableStateFlow(ThemeSettings())
    private var prefs: SharedPreferences? = null

    val settings: StateFlow<ThemeSettings> = state

    /** Loads the stored choices; call before the first frame so the theme never flashes. */
    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        state.value = ThemeSettings(
            mode = ThemeMode.of(p.getString(KEY_MODE, null)),
            dynamicColor = p.getBoolean(KEY_DYNAMIC, true),
            amoled = p.getBoolean(KEY_AMOLED, false)
        )
    }

    @Synchronized
    fun update(transform: (ThemeSettings) -> ThemeSettings) {
        val next = transform(state.value)
        state.value = next
        prefs?.edit()
            ?.putString(KEY_MODE, next.mode.id)
            ?.putBoolean(KEY_DYNAMIC, next.dynamicColor)
            ?.putBoolean(KEY_AMOLED, next.amoled)
            ?.apply()
    }
}
