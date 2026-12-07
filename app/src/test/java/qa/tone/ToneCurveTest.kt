package qa.tone

import app.tono.camera.ToneCurve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Darath wants the curve moody, never washed out: shadows go down, milky blacks go away. */
class ToneCurveTest {
    private val d = ToneCurve.DEFAULT_PERCENT / 100f

    @Test fun shadowsSinkNeverLift() {
        for (x in listOf(0.05f, 0.1f, 0.2f, 0.3f, 0.4f)) {
            val y = ToneCurve.s(x, d)
            println("shadow ${"%.2f".format(x)} -> ${"%.3f".format(y)}")
            assertTrue("shadow $x lifted to $y", y < x)
        }
        assertTrue("0.2 should be clearly deeper", ToneCurve.s(0.2f, d) < 0.15f)
    }

    @Test fun highlightsBrightenMidGreyStays() {
        assertTrue(ToneCurve.s(0.8f, d) > 0.8f)
        assertEquals(0.5f, ToneCurve.s(0.5f, d), 0.005f)
        assertEquals(0f, ToneCurve.s(0f, d), 1e-6f)
        assertEquals(1f, ToneCurve.s(1f, d), 1e-6f)
    }

    @Test fun monotonicAtEveryStrength() {
        for (k in listOf(0f, 0.3f, 0.6f, 1f)) {
            var prev = -1f
            for (i in 0..1000) { val y = ToneCurve.map(i / 1000f, k, 0.04f); assertTrue(y >= prev); prev = y }
        }
    }

    @Test fun milkyBlacksBecomeBlack() {
        // A flat develop whose darkest pixels sit at 12/255.
        val hist = IntArray(256); hist[12] = 50; hist[40] = 10_000; hist[200] = 10_000
        val black = ToneCurve.blackPoint(hist, 20_050, 1f)
        assertTrue("black point $black", black in 0.04f..0.07f)
        assertEquals(0f, ToneCurve.map(12 / 255f, 1f, black), 0.01f)
        assertEquals("off means off", 0f, ToneCurve.blackPoint(hist, 20_050, 0f), 0f)
    }

    @Test fun strengthZeroIsIdentity() {
        for (i in 0..10) assertEquals(i / 10f, ToneCurve.map(i / 10f, 0f, 0f), 1e-6f)
    }
}
