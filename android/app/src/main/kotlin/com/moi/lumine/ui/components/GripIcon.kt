package com.moi.lumine.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * Vertical drag grip: two columns by three rows of dots.
 * Replaces the horizontal-lines DragHandle, which reads as a
 * sideways hamburger inside tall list cards.
 */
internal val VerticalGripIcon: ImageVector by lazy {
    val r = 1.7f
    val pathData = buildString {
        for (cx in listOf(8f, 16f)) {
            for (cy in listOf(6f, 12f, 18f)) {
                append("M ${cx - r} $cy a $r $r 0 1 0 ${2 * r} 0 a $r $r 0 1 0 ${-2 * r} 0 ")
            }
        }
    }
    ImageVector.Builder("VerticalGrip", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = PathParser().parsePathString(pathData).toNodes(),
            fill = SolidColor(Color.Black)
        )
    }.build()
}
