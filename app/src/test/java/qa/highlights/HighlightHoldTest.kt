package qa.highlights

import app.tono.camera.FilmRecipe
import app.tono.camera.RawDeveloper
import app.tono.camera.RawImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Darath, 2026-12-12: the Pixel keeps a backlit window's view but looks flat; Tono kept the mood
 * but blew the window out. Wanted: in between. With highlight hold, a window that the RAW still
 * holds keeps its gradation, while the room's shadows and mid-tones stay where they were.
 */
class HighlightHoldTest {
    private val w = 128
    private val h = 64
    private val black = 64f

    /**
     * Frames shot 1.3 stops darker to hold the window. Left 3/4: a dim room (0.8% to 5% of white).
     * Right 1/4: the window, 10% to 100% of white, top to bottom.
     */
    private fun backlit(): RawImage {
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = if (x < w * 3 / 4) 0.008 + 0.042 * x / (w * 0.75) else 0.10 + 0.90 * y / (h - 1.0)
            (black + v * (1023 - black)).toInt().toShort()
        }
        return RawImage(
            width = w, height = h, cfa = intArrayOf(0, 1, 1, 2), data = data,
            black = FloatArray(4) { black }, white = 1023f,
            colorMatrix1 = null, colorMatrix2 = null, forwardMatrix1 = null, forwardMatrix2 = null,
            illuminant1 = 21, illuminant2 = 0, asShotNeutral = doubleArrayOf(1.0, 1.0, 1.0),
            baselineExposure = 0.0, orientation = 1, gainMaps = emptyList(), warp = null,
            exposureTime = 0.01, iso = 30.0, fNumber = 1.68,
        )
    }

    private fun develop(hold: Boolean): Pair<RawDeveloper, Array<IntArray>> {
        val d = RawDeveloper(backlit(), FilmRecipe(id = "t", name = "t"), 1.0, null, false, directional = false, holdHighlights = hold)
        d.prepare()
        val rows = Array(d.outHeight) { y -> IntArray(d.outWidth).also { d.renderRow(y, it) } }
        return d to rows
    }

    private fun g(c: Int) = (c shr 8) and 255

    @Test fun windowKeepsItsGradation() {
        val (dOff, off) = develop(false)
        val (dOn, on) = develop(true)
        val x = w - 12
        val colOff = IntArray(h) { g(off[it][x]) }
        val colOn = IntArray(h) { g(on[it][x]) }
        val clippedOff = colOff.count { it >= 254 }
        val clippedOn = colOn.count { it >= 254 }
        println("window column off=${colOff.toList()}\nwindow column on=${colOn.toList()} range=${dOn.highlightRange}")
        assertTrue("hold must find a range above white (${dOn.highlightRange})", dOn.highlightRange > 1.0)
        assertEquals("without hold nothing changes", 0.0, dOff.highlightRange, 0.0)
        assertTrue("the window should clip without hold ($clippedOff rows), or the test shows nothing", clippedOff >= h / 4)
        assertTrue("with hold the window may clip only at its very top ($clippedOn rows)", clippedOn <= h / 8)
        // Gradation: brightness keeps rising down the window.
        val distinct = colOn.toSet().size
        assertTrue("window needs at least 20 distinct levels with hold, has $distinct", distinct >= 20)
        for (y in 1 until h) assertTrue("window must not reverse at row $y", colOn[y] >= colOn[y - 1])
    }

    @Test fun roomShadowsAndMidsStay() {
        val (_, off) = develop(false)
        val (_, on) = develop(true)
        for (x in listOf(4, 30, 60, 90)) {
            val a = g(off[h / 2][x]); val b = g(on[h / 2][x])
            assertTrue("room at x=$x moved from $a to $b (shadows/mids must keep their mood)", kotlin.math.abs(a - b) <= 6)
        }
    }

    @Test fun shoulderIsSmoothAndMonotone() {
        val (d, _) = develop(true)
        var prev = -1.0
        var v = 0.0
        while (v < d.highlightRange + 0.5) {
            val s = d.shoulder(v)
            assertTrue("shoulder reversed at $v", s >= prev - 1e-12)
            assertTrue("shoulder above white at $v", s <= 1.0 + 1e-12)
            prev = s; v += 0.005
        }
        assertEquals("white at the range", 1.0, d.shoulder(d.highlightRange), 1e-9)
    }
}
