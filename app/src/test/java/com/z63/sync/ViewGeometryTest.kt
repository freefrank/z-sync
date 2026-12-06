package com.z63.sync

import com.z63.sync.sync.Box
import com.z63.sync.sync.Fit
import com.z63.sync.sync.Guides
import com.z63.sync.sync.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewGeometryTest {
    private fun near(a: Float, b: Float) = assertEquals(a, b, 1e-4f)

    @Test fun turnsRoundTrip() {
        for (d in listOf(0, 90, 180, 270, -90, 450)) {
            for ((x, y) in listOf(0.1f to 0.2f, 0.9f to 0.3f, 0.5f to 0.5f)) {
                val (vx, vy) = Turn.toView(d, x, y)
                val (cx, cy) = Turn.toCamera(d, vx, vy)
                near(x, cx); near(y, cy)
            }
        }
        // Turned clockwise: the camera's top-left lands top-right.
        assertEquals(1f to 0f, Turn.toView(90, 0f, 0f))
        assertEquals(0f to 1f, Turn.toView(270, 0f, 0f))
        assertEquals(Box(0.6f, 0.1f, 0.8f, 0.4f), Turn.box(90, Box(0.1f, 0.2f, 0.4f, 0.4f)))
        assertEquals(listOf(0, 270, 90, 180, 0), listOf(0, 1, 2, 3, 9).map(Turn::fromNikon))
    }

    @Test fun spiralWindsIntoTheChosenCorner() {
        val expect = listOf(true to true, false to true, false to false, true to false) // right?, bottom?
        for (portrait in listOf(false, true)) {
            Guides.CORNERS.indices.forEach { c ->
                val s = Guides.spiral(c, portrait)
                val (ex, ey) = s.eye
                assertEquals("corner $c portrait $portrait eye $ex,$ey", expect[c], (ex > 0.5f) to (ey > 0.5f))
                // Everything stays inside the frame and the first square spans a full side.
                (s.squares.flatMap { listOf(it.left to it.top, it.right to it.bottom) } + s.path).forEach { (x, y) ->
                    assertTrue(x in -1e-3f..1.001f && y in -1e-3f..1.001f)
                }
                val first = s.squares.first()
                if (portrait) near(1f, first.right - first.left) else near(1f, first.bottom - first.top)
            }
        }
    }

    @Test fun liftClearsTheOpenPanel() {
        // 360 × 468 dp box, 150 dp panel: a 3:2 picture is 240 tall with 114 below it.
        near(36f, Fit.lift(360f, 468f, 1.5f, 150f))
        near(0f, Fit.lift(360f, 468f, 2f / 3f, 150f))
        near(0f, Fit.lift(360f, 468f, 1.5f, 100f))
        // A panel taller than the room raises the picture only to the top.
        near(114f, Fit.lift(360f, 468f, 1.5f, 400f))
    }
}
