package com.moi.lumine.ui.theme

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/**
 * Continuous-corner ("squircle") rounded rectangle, approximating
 * the iOS-style continuous curvature used by Easy Notes'
 * shapeManager: corner arcs follow a superellipse (exponent 4)
 * instead of a circular arc, so large-radius cards keep even
 * visual thickness near the corners. Falls back to a plain rect
 * at zero radius and clamps to half the smaller dimension.
 */
// Extends CornerBasedShape because Material3's Shapes() only
// accepts CornerBasedShape instances for its slots. The base
// class resolves the four CornerSize values to px and calls the
// six-argument createOutline; copy() must return CornerBasedShape.
class ContinuousRoundedCornerShape(
    private val cornerSize: CornerSize
) : CornerBasedShape(cornerSize, cornerSize, cornerSize, cornerSize) {
    constructor(radius: Dp) : this(CornerSize(radius))

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection
    ): Outline {
        // Mirror start/end for RTL, like RoundedCornerShape does.
        val rtl = layoutDirection == LayoutDirection.Rtl
        return Outline.Generic(
            continuousRoundedRectPath(
                size = size,
                topStart = if (rtl) topEnd else topStart,
                topEnd = if (rtl) topStart else topEnd,
                bottomEnd = if (rtl) bottomStart else bottomEnd,
                bottomStart = if (rtl) bottomEnd else bottomStart
            )
        )
    }

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize
    ): CornerBasedShape =
        if (topStart == topEnd && topEnd == bottomEnd && bottomEnd == bottomStart) {
            ContinuousRoundedCornerShape(topStart)
        } else {
            RoundedCornerShape(topStart, topEnd, bottomEnd, bottomStart)
        }
}

private fun continuousRoundedRectPath(
    size: Size,
    topStart: Float,
    topEnd: Float,
    bottomEnd: Float,
    bottomStart: Float
): Path {
    val w = size.width
    val h = size.height
    val path = Path()
    if (w <= 0f || h <= 0f) {
        return path
    }
    val maxR = minOf(w, h) / 2f
    val rTopStart = topStart.coerceIn(0f, maxR)
    val rTopEnd = topEnd.coerceIn(0f, maxR)
    val rBottomEnd = bottomEnd.coerceIn(0f, maxR)
    val rBottomStart = bottomStart.coerceIn(0f, maxR)
    if (rTopStart <= 0f && rTopEnd <= 0f && rBottomEnd <= 0f && rBottomStart <= 0f) {
        path.addRect(Rect(0f, 0f, w, h))
        return path
    }
    // Superellipse exponent 4 (squircle): |x|^4 + |y|^4 = r^4,
    // parametrized by angle with the 2/n = 0.5 power map.
    val power = 0.5
    val segments = 12
    fun arcPoint(cx: Float, cy: Float, r: Float, theta: Double): Pair<Float, Float> {
        val c = cos(theta)
        val sn = sin(theta)
        val dx = r * sign(c) * abs(c).pow(power)
        val dy = r * sign(sn) * abs(sn).pow(power)
        return Pair(cx + dx.toFloat(), cy + dy.toFloat())
    }
    // Corners clockwise from top-right; each arc sweeps 90 degrees.
    // A zero radius degenerates to the corner point itself.
    val corners = listOf(
        Triple(w - rTopEnd, rTopEnd, -PI / 2),      // top-right
        Triple(w - rBottomEnd, h - rBottomEnd, 0.0), // bottom-right
        Triple(rBottomStart, h - rBottomStart, PI / 2), // bottom-left
        Triple(rTopStart, rTopStart, PI)             // top-left
    )
    val radii = listOf(rTopEnd, rBottomEnd, rBottomStart, rTopStart)
    var first = true
    for ((index, corner) in corners.withIndex()) {
        val (cx, cy, start) = corner
        val r = radii[index]
        for (i in 0..segments) {
            val theta = start + (PI / 2) * (i.toDouble() / segments)
            val (x, y) = arcPoint(cx, cy, r, theta)
            if (first) {
                path.moveTo(x, y)
                first = false
            } else {
                path.lineTo(x, y)
            }
        }
    }
    path.close()
    return path
}

// Material Design 3 shape scale (corner radii per role). Large
// radii use continuous corners; small radii stay circular.
val LumineShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = ContinuousRoundedCornerShape(16.dp),
    // Cards, search fields, dialogs and their inputs share one large
    // continuous corner so nested surfaces do not develop hard seams.
    large = ContinuousRoundedCornerShape(24.dp),
    extraLarge = ContinuousRoundedCornerShape(24.dp)
)
