package com.moi.lumine.ui.theme

import androidx.compose.ui.graphics.Color

// High-contrast baseline Material 3 color roles derived from a blue seed
// (the palette used when Material You is off or unavailable).
val BluePrimary = Color(0xFF00367E)
val BlueSecondary = Color(0xFF2F3B4C)
val BlueTertiary = Color(0xFF482F56)

val LightBackground = Color(0xFFFEFBFF)
val LightSurface = Color(0xFFFEFBFF)
val LightOnSurface = Color(0xFF0B0B0E)

// Light scheme surface container tones
val LightSurfaceDim = Color(0xFFDFE2EA)
val LightSurfaceBright = Color(0xFFFEFBFF)

// Dark scheme surface container tones
val DarkSurfaceDim = Color(0xFF131318)
val DarkSurfaceBright = Color(0xFF383940)

// Semantic status pairs (traffic-light hues). Deliberately NOT derived
// from the dynamic color scheme: WARP/IPv6 readiness must read
// identically on any wallpaper. Fill is the badge background; Content
// is the icon/text color on it. Components must reference these tokens
// instead of hardcoding hex values (ehmo android guidelines R1.2).
val StatusOkFill = Color(0xFF14532D)
val StatusOkContent = Color(0xFF86EFAC)
val StatusWarnFill = Color(0xFF7C4A03)
val StatusWarnContent = Color(0xFFFFC266)
val StatusBadFill = Color(0xFF7F1D1D)
val StatusBadContent = Color(0xFFFCA5A5)
