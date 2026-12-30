package com.moi.lumine.ui.theme

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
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
// accepts CornerBasedShape instances for its slots.
class ContinuousRoundedCornerShape(
    private val cornerSize: CornerSize
) : CornerBasedShape(cornerSize, cornerSize, cornerSize, cornerSize) {
    constructor(radius: androidx.compose.ui.unit.Dp) : this(CornerSize(radius))

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        val r = cornerSize.toPx(size, density)
        return Outline.Generic(continuousRoundedRectPath(size, r))
    }

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize
    ): Shape = ContinuousRoundedCornerShape(topStart)
}

private fun continuousRoundedRectPath(size: Size, cornerRadius: Float): Path {
    val w = size.width
    val h = size.height
    val r = cornerRadius.coerceIn(0f, minOf(w, h) / 2f)
    val path = Path()
    if (r <= 0f || w <= 0f || h <= 0f) {
        path.addRect(Rect(0f, 0f, w, h))
        return path
    }
    // Superellipse exponent 4 (squircle): |x|^4 + |y|^4 = r^4,
    // parametrized by angle with the 2/n = 0.5 power map.
    val power = 0.5
    val segments = 12
    fun arcPoint(cx: Float, cy: Float, theta: Double): Pair<Float, Float> {
        val c = cos(theta)
        val sn = sin(theta)
        val dx = r * sign(c) * abs(c).pow(power)
        val dy = r * sign(sn) * abs(sn).pow(power)
        return Pair(cx + dx.toFloat(), cy + dy.toFloat())
    }
    // Corners clockwise from top-right; each arc sweeps 90 degrees.
    val corners = listOf(
        Triple(w - r, r, -PI / 2),     // top-right: top edge -> right edge
        Triple(w - r, h - r, 0.0),     // bottom-right: right edge -> bottom edge
        Triple(r, h - r, PI / 2),      // bottom-left: bottom edge -> left edge
        Triple(r, r, PI)               // top-left: left edge -> top edge
    )
    var first = true
    for ((cx, cy, start) in corners) {
        for (i in 0..segments) {
            val theta = start + (PI / 2) * (i.toDouble() / segments)
            val (x, y) = arcPoint(cx, cy, theta)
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
    medium = RoundedCornerShape(12.dp),
    large = ContinuousRoundedCornerShape(16.dp),
    extraLarge = ContinuousRoundedCornerShape(28.dp)
)
