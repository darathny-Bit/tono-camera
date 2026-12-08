package qa.dark

import app.tono.camera.FilmRecipe
import app.tono.camera.RawDeveloper
import app.tono.camera.RawImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Darath 2026-12-08: a near-dark room came out as bright as daylight, pink, with coloured specks,
 * where the Pixel kept it dark. Dark scenes must stay dark, and hot pixels must not survive.
 */
class DarkSceneTest {
    private val n = 64

    /** A flat grey raw at [level] of white, shot at [t] s and ISO [iso], with one hot pixel. */
    private fun raw(level: Double, t: Double, iso: Double, hot: Boolean = true): RawImage {
        val data = ShortArray(n * n) { (64 + level * (1023 - 64)).toInt().toShort() }
        if (hot) data[30 * n + 30] = 1000
        return RawImage(
            width = n, height = n, cfa = intArrayOf(0, 1, 1, 2), data = data,
            black = FloatArray(4) { 64f }, white = 1023f,
            colorMatrix1 = null, colorMatrix2 = null, forwardMatrix1 = null, forwardMatrix2 = null,
            illuminant1 = 21, illuminant2 = 0, asShotNeutral = doubleArrayOf(1.0, 1.0, 1.0),
            baselineExposure = 0.0, orientation = 1, gainMaps = emptyList(), warp = null,
            exposureTime = t, iso = iso, fNumber = 1.68,
        )
    }

    private fun develop(r: RawImage): Pair<RawDeveloper, IntArray> {
        val d = RawDeveloper(r, FilmRecipe(id = "t", name = "t"), 1.0, null, false, directional = false, blackPoint = false)
        d.prepare()
        val row = IntArray(d.outWidth)
        d.renderRow(30, row)
        return d to row
    }

    private fun grey(c: Int) = (c shr 8) and 255

    @Test fun sceneEvIsSensible() {
        // Daylight: 1/1000 s at ISO 50, picture at mid level.
        assertEquals(12.5, raw(0.12, 0.001, 50.0).sceneEv(0.12)!!, 0.3)
        // Darath's room: 1/4 s at ISO 376, very underexposed.
        assertTrue(raw(0.02, 0.25, 376.0).sceneEv(0.02)!! < 1.0)
    }

    @Test fun darkRoomStaysDark() {
        val (_, bright) = develop(raw(0.12, 0.01, 100.0, hot = false))
        val (dd, dark) = develop(raw(0.02, 0.25, 376.0, hot = false))
        assertTrue("scene EV ${dd.sceneEv}", dd.sceneEv!! < 1.0)
        // Lit scene near mid-grey; the dark room clearly darker, about the Pixel's look.
        assertTrue(grey(bright[10]) in 95..135)
        assertTrue("dark room grey ${grey(dark[10])}", grey(dark[10]) in 15..45)
    }

    @Test fun hotPixelRemoved() {
        val (d, row) = develop(raw(0.12, 0.01, 100.0))
        assertTrue(d.hotPixels >= 1)
        assertTrue(kotlin.math.abs(grey(row[30]) - grey(row[10])) <= 3)
    }

    /** The brightness slider: +1 stop must make the RAW develop brighter, -1 darker (it was ignored). */
    @Test fun brightnessSliderMovesTheDevelop() {
        fun at(ev: Double): Int {
            val d = RawDeveloper(raw(0.12, 0.01, 100.0, hot = false), FilmRecipe(id = "t", name = "t"), 1.0, null, false,
                directional = false, blackPoint = false, evBias = ev)
            d.prepare()
            val row = IntArray(d.outWidth); d.renderRow(30, row)
            return grey(row[10])
        }
        val mid = at(0.0); val up = at(1.0); val down = at(-1.0)
        assertTrue("+1 EV $up vs $mid", up > mid + 20)
        assertTrue("-1 EV $down vs $mid", down < mid - 20)
    }
}
