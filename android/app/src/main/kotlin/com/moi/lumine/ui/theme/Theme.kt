package com.moi.lumine.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Static fallback used when Material You is off (or unavailable, before
// Android 12). Deliberately high contrast: every text role clears 7:1 on
// the card tone and the selected-border role clears 4.5:1 (checked by
// ScreenshotCaptureTest.colorSchemesMeetContrast).
private val LightColorScheme = lightColorScheme(
    primary = BluePrimary,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD2E0FF),
    onPrimaryContainer = Color(0xFF001433),
    secondary = BlueSecondary,
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD2DEF2),
    onSecondaryContainer = Color(0xFF0B1523),
    tertiary = BlueTertiary,
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEDD5FB),
    onTertiaryContainer = Color(0xFF1C0D27),
    error = Color(0xFF8C0009),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFD2CC),
    onErrorContainer = Color(0xFF330001),
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = Color(0xFFDDE0EA),
    onSurfaceVariant = Color(0xFF2A2D34),
    outline = Color(0xFF4B4E56),
    outlineVariant = Color(0xFF767982),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FF),
    surfaceContainer = Color(0xFFF2F3FA),
    surfaceContainerHigh = Color(0xFFECEEF4),
    surfaceContainerHighest = Color(0xFFE7E8EF),
    surfaceDim = LightSurfaceDim,
    surfaceBright = LightSurfaceBright,
    inverseSurface = Color(0xFF1F1F24),
    inverseOnSurface = Color(0xFFFFFFFF),
    inversePrimary = Color(0xFFD9E4FF),
    scrim = Color(0xFF000000)
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFD9E4FF),
    onPrimary = Color(0xFF00224F),
    primaryContainer = Color(0xFF2B5BB0),
    onPrimaryContainer = Color(0xFFFFFFFF),
    secondary = Color(0xFFDCE6F8),
    onSecondary = Color(0xFF1A2533),
    secondaryContainer = Color(0xFF4A5667),
    onSecondaryContainer = Color(0xFFFFFFFF),
    tertiary = Color(0xFFF0D8FF),
    onTertiary = Color(0xFF2F1B3C),
    tertiaryContainer = Color(0xFF65506F),
    onTertiaryContainer = Color(0xFFFFFFFF),
    error = Color(0xFFFFD2CC),
    onError = Color(0xFF4A0004),
    errorContainer = Color(0xFFB3131B),
    onErrorContainer = Color(0xFFFFFFFF),
    background = Color(0xFF131318),
    onBackground = Color(0xFFF9F9FD),
    surface = Color(0xFF131318),
    onSurface = Color(0xFFF9F9FD),
    surfaceVariant = Color(0xFF44474E),
    onSurfaceVariant = Color(0xFFE6E8F2),
    outline = Color(0xFFBDBFC9),
    outlineVariant = Color(0xFF8A8D97),
    surfaceContainerLowest = Color(0xFF0E0E13),
    surfaceContainerLow = Color(0xFF1B1B20),
    surfaceContainer = Color(0xFF1F1F24),
    surfaceContainerHigh = Color(0xFF292A2F),
    surfaceContainerHighest = Color(0xFF34343A),
    surfaceDim = DarkSurfaceDim,
    surfaceBright = DarkSurfaceBright,
    inverseSurface = Color(0xFFF9F9FD),
    inverseOnSurface = Color(0xFF1F1F24),
    inversePrimary = Color(0xFF00367E),
    scrim = Color(0xFF000000)
)

/**
 * Pure-black variant of a dark scheme: the page and the lowest ladder rung
 * are true black (AMOLED pixels off) and the rest of the surface ladder is
 * compressed towards it, so cards stay readable as slightly lifted tones.
 * Text, accent and outline roles keep the base scheme's values (dynamic or
 * static), which already contrast with near-black.
 */
private fun ColorScheme.toAmoled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0B0B0D),
    surfaceContainer = Color(0xFF141417),
    surfaceContainerHigh = Color(0xFF1C1C20),
    surfaceContainerHighest = Color(0xFF26262A)
)

@Composable
fun LumineTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    amoled: Boolean = false,
    content: @Composable () -> Unit
) {
    val base = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    // Pure black only exists in dark mode.
    val colorScheme = if (darkTheme && amoled) base.toAmoled() else base
    MaterialTheme(
        colorScheme = colorScheme,
        typography = LumineTypography,
        shapes = LumineShapes,
        content = content
    )
}
