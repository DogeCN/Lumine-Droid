package com.moi.lumine.ui.theme

import androidx.compose.ui.graphics.Color

// Baseline (pre-Android-12) Material 3 color roles derived from a blue seed.
val BluePrimary = Color(0xFF005AC1)
val BlueSecondary = Color(0xFF535F70)
val BlueTertiary = Color(0xFF6B5778)

val LightBackground = Color(0xFFFEFBFF)
val LightSurface = Color(0xFFFEFBFF)
val LightOnSurface = Color(0xFF1B1B1F)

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
