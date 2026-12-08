package qa.colourdepth

import app.tono.camera.ColourDepth
import app.tono.camera.RawDeveloper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Darath 2026-12-08: deeper reds and warmer skin only; every other colour, and greys, untouched. */
class ColourDepthTest {
    private fun ycc(r: Float, g: Float, b: Float): FloatArray {
        val y = 0.299f * r + 0.587f * g + 0.114f * b
        return floatArrayOf(y, b - y, r - y)
    }

    private fun run(r: Float, g: Float, b: Float): Pair<FloatArray, FloatArray> {
        val c = ycc(r, g, b)
        val y = floatArrayOf(c[0]); val cb = floatArrayOf(c[1]); val cr = floatArrayOf(c[2])
        ColourDepth.applyYcc(y, cb, cr)
        return c to floatArrayOf(y[0], cb[0], cr[0])
    }

    @Test fun redGetsDeeperAndRicher() {
        val (a, b) = run(180f, 30f, 30f)
        assertTrue("darker", b[0] < a[0] * 0.97f)
        assertTrue("richer", b[2] > a[2] * 1.04f)
    }

    @Test fun skinGetsColourNotDarkness() {
        for (s in listOf(floatArrayOf(224f, 172f, 140f), floatArrayOf(240f, 200f, 180f), floatArrayOf(141f, 85f, 36f))) {
            val (a, b) = run(s[0], s[1], s[2])
            assertTrue("skin keeps its brightness", b[0] >= a[0] * 0.99f)
            assertTrue("skin gets colour", b[2] > a[2])
        }
    }

    @Test fun othersUntouched() {
        for (s in listOf(floatArrayOf(40f, 90f, 200f), floatArrayOf(60f, 160f, 70f), floatArrayOf(128f, 128f, 128f), floatArrayOf(130f, 128f, 127f))) {
            val (a, b) = run(s[0], s[1], s[2])
            for (k in 0..2) assertEquals(a[k], b[k], 0.3f)
        }
    }

    @Test fun flareBlackIsCappedAndAdaptive() {
        // A clean scene: its darkest tones are near zero, so black barely moves.
        val clean = List(1000) { it / 1000.0 * 0.5 }
        assertTrue(RawDeveloper.flareBlack(clean) < 0.002)
        // Shooting toward the light: a veil lifts everything by 0.015.
        val hazy = clean.map { it + 0.015 }
        val b = RawDeveloper.flareBlack(hazy)
        assertTrue(b > 0.01 && b <= 0.02)
        // Heavy haze is only taken out up to the cap.
        assertEquals(0.02, RawDeveloper.flareBlack(clean.map { it + 0.1 }), 1e-9)
    }
}
