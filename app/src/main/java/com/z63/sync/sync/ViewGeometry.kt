package com.z63.sync.sync

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A rectangle in picture fractions (0..1). */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Turning the camera's picture clockwise for display, and mapping points between the two. */
object Turn {
    fun normalize(degrees: Int) = ((degrees % 360) + 360) % 360

    /** A point of the camera's picture → the same point on the turned picture. */
    fun toView(degrees: Int, x: Float, y: Float): Pair<Float, Float> = when (normalize(degrees)) {
        90 -> (1 - y) to x
        180 -> (1 - x) to (1 - y)
        270 -> y to (1 - x)
        else -> x to y
    }

    /** A point on the turned picture → the same point of the camera's picture. */
    fun toCamera(degrees: Int, x: Float, y: Float): Pair<Float, Float> = when (normalize(degrees)) {
        90 -> y to (1 - x)
        180 -> (1 - x) to (1 - y)
        270 -> (1 - y) to x
        else -> x to y
    }

    fun box(degrees: Int, b: Box): Box {
        val (x1, y1) = toView(degrees, b.left, b.top)
        val (x2, y2) = toView(degrees, b.right, b.bottom)
        return Box(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
    }

    /**
     * Nikon CameraOrientation (0xD10E) → clockwise turn for display. libgphoto2 names the values
     * 0 = 0°, 1 = 270°, 2 = 90°, 3 = 180°; the direction is not confirmed on a Z body, so the
     * remote tab also has a manual turn.
     */
    fun fromNikon(v: Int): Int = when (v) {
        1 -> 270
        2 -> 90
        3 -> 180
        else -> 0
    }
}

/** Fitting the picture into the room above the controls. */
object Fit {
    /**
     * How far to raise a picture of [aspect] (width / height), centred in a [boxW] × [boxH] box,
     * so a panel [panel] tall at the bottom of the box does not cover it. Never past the top.
     */
    fun lift(boxW: Float, boxH: Float, aspect: Float, panel: Float): Float {
        val below = (boxH - min(boxH, boxW / aspect)) / 2
        return (panel - below).coerceIn(0f, below)
    }
}

/** Composition guides drawn over live view, in picture fractions. */
object Guides {
    private const val PHI = 1.618034f

    /** The golden squares (left, top, right, bottom) and the spiral through them. */
    class Spiral(val squares: List<Box>, val path: List<Pair<Float, Float>>) {
        /** Where the spiral winds in. */
        val eye get() = path.last()
    }

    /** Corners the spiral can wind into, in the order the corner button cycles through them. */
    val CORNERS = listOf("右下", "左下", "左上", "右上")

    /**
     * A Fibonacci (golden) spiral stretched over the frame. [corner] indexes [CORNERS];
     * [portrait] lays it out for a frame taller than wide.
     */
    fun spiral(corner: Int, portrait: Boolean, depth: Int = 10, steps: Int = 14): Spiral {
        var x0 = 0f
        var y0 = 0f
        var x1 = PHI
        var y1 = 1f
        val squares = ArrayList<Box>()
        val path = ArrayList<Pair<Float, Float>>()
        for (i in 0 until depth) {
            val s = min(x1 - x0, y1 - y0)
            val cx: Float
            val cy: Float
            when (i % 4) {
                0 -> { squares += Box(x0, y0, x0 + s, y1); cx = x0 + s; cy = y1; x0 += s }
                1 -> { squares += Box(x0, y0, x1, y0 + s); cx = x0; cy = y0 + s; y0 += s }
                2 -> { squares += Box(x1 - s, y0, x1, y1); cx = x1 - s; cy = y0; x1 -= s }
                else -> { squares += Box(x0, y1 - s, x1, y1); cx = x1; cy = y1 - s; y1 -= s }
            }
            val start = Math.toRadians(180.0 + 90.0 * (i % 4))
            for (k in (if (i == 0) 0 else 1)..steps) {
                val a = start + Math.PI / 2 * k / steps
                path += (cx + s * cos(a).toFloat()) to (cy + s * sin(a).toFloat())
            }
        }
        // Base layout winds into the lower right; mirror for the other corners.
        val mx = corner % 4 == 1 || corner % 4 == 2
        val my = corner % 4 == 2 || corner % 4 == 3
        fun map(x: Float, y: Float): Pair<Float, Float> {
            var u = if (portrait) y else x / PHI
            var v = if (portrait) x / PHI else y
            if (mx) u = 1 - u
            if (my) v = 1 - v
            return u to v
        }
        return Spiral(
            squares.map { b ->
                val (ax, ay) = map(b.left, b.top)
                val (bx, by) = map(b.right, b.bottom)
                Box(min(ax, bx), min(ay, by), max(ax, bx), max(ay, by))
            },
            path.map { (x, y) -> map(x, y) },
        )
    }
}
