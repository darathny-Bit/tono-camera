package qa.tone

import app.tono.camera.ToneCurve
import app.tono.camera.ToneCurve.Curve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Darath edits the tone curve like Photoshop's Curves. The default must be moody, never washed
 * out; any curve must pass through its points without overshooting, and survive being saved.
 */
class ToneCurveTest {
    private val d = Curve.DEFAULT

    @Test fun defaultSinksShadowsNeverLifts() {
        for (x in listOf(0.05f, 0.1f, 0.2f, 0.3f, 0.4f)) {
            val y = d.at(x)
            println("shadow ${"%.2f".format(x)} -> ${"%.3f".format(y)}")
            assertTrue("shadow $x lifted to $y", y < x)
        }
        assertEquals("darkest 3% are black", 0f, d.at(0.02f), 1e-6f)
        assertEquals(0.5f, d.at(0.5f), 0.002f)
        assertTrue(d.at(0.8f) > 0.8f)
        assertEquals(1f, d.shadowDepth(), 1e-6f)
    }

    @Test fun passesThroughEveryPoint() {
        val c = Curve.of(0f to 0.05f, 0.3f to 0.1f, 0.6f to 0.7f, 1f to 0.95f)
        for (i in 0 until c.size) assertEquals(c.ys[i], c.at(c.xs[i]), 1e-4f)
    }

    @Test fun noOvershootAndMonotonicForRisingPoints() {
        val c = Curve.of(0f to 0f, 0.1f to 0.02f, 0.15f to 0.4f, 0.9f to 0.45f, 1f to 1f)
        val lut = c.lut()
        for (i in 1 until lut.size) assertTrue("dips at $i", lut[i] >= lut[i - 1] - 1e-5f)
        for (v in lut) assertTrue(v in 0f..1f)
    }

    @Test fun straightLineIsIdentity() {
        assertTrue(Curve.STRAIGHT.isIdentity)
        assertFalse(d.isIdentity)
        for (i in 0..10) assertEquals(i / 10f, Curve.STRAIGHT.at(i / 10f), 1e-4f)
        assertEquals(0f, Curve.STRAIGHT.shadowDepth(), 0f)
    }

    @Test fun savesAndLoads() {
        val back = Curve.decode(d.encode())!!
        for (i in 0..20) assertEquals(d.at(i / 20f), back.at(i / 20f), 1e-3f)
        assertEquals(null, Curve.decode("rubbish"))
    }

    @Test fun colourFollowsGently() {
        val out = DoubleArray(3)
        // A dark red gets darker but stays red (no grey shadows).
        ToneCurve.mapRgb(0.3, 0.1, 0.1, d.lut(), out)
        assertTrue(out[0] > out[1] * 1.8)
        assertTrue(out[0] < 0.3)
    }

    @Test fun darkenedRedKeepsItsStrength() {
        // Darath 2026-12-08: reds looked maroon. Where the curve darkens, the colour difference
        // must not shrink, so a red shadow stays as far from grey as before.
        val out = DoubleArray(3)
        ToneCurve.mapRgb(0.35, 0.12, 0.10, d.lut(), out)
        assertTrue(out[0] - out[1] >= (0.35 - 0.12) * 0.95)
        // RAW chroma boost: the same red, more colourful.
        val boosted = DoubleArray(3)
        ToneCurve.mapRgb(0.35, 0.12, 0.10, d.lut(), boosted, 1.22f)
        assertTrue(boosted[0] - boosted[1] > out[0] - out[1])
        // No curve: only the boost, and grey stays grey.
        ToneCurve.mapRgb(0.5, 0.5, 0.5, null, boosted, 1.22f)
        assertEquals(0.5, boosted[0], 1e-6); assertEquals(0.5, boosted[2], 1e-6)
    }
}
