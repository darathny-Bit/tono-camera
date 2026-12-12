package qa.meter

import app.tono.camera.ExposureLock
import app.tono.camera.Metering
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

/** The AE/AF lock's held exposure and the brightness dial on top of it (Darath, 2026-12-12). */
class ExposureLockTest {
    private fun lock(t: Long = 10_000_000L, iso: Int = 200) = ExposureLock(
        exposureNs = t, iso = iso, focusDioptres = 1.25f, manualExposure = true, manualFocus = true,
        isoMin = 50, isoMax = 6400, timeMinNs = 10_000L, timeMaxNs = 1_000_000_000L,
        flashRequired = false, u = 0.5f, v = 0.5f,
    )

    private fun ev(a: Pair<Long, Int>, b: Pair<Long, Int>) =
        ln((a.first.toDouble() * a.second) / (b.first.toDouble() * b.second)) / ln(2.0)

    @Test fun zeroIsTheLockedExposure() {
        assertEquals(10_000_000L to 200, lock().at(0.0))
    }

    @Test fun dialMovesIsoFirstAndKeepsTheShutter() {
        val l = lock()
        for (stops in listOf(-2.0, -1.0, -1 / 3.0, 1 / 3.0, 1.0, 2.0, 3.0)) {
            val r = l.at(stops)
            assertEquals("shutter kept at $stops", 10_000_000L, r.first)
            assertEquals("brightness at $stops", stops, ev(r, l.at(0.0)), 0.02)
        }
    }

    @Test fun shutterTakesOverWhenIsoRunsOut() {
        // ISO 50 already: darker needs a shorter shutter.
        val low = lock(iso = 50)
        val d = low.at(-2.0)
        assertEquals(50, d.second)
        assertEquals(2_500_000L, d.first)
        // ISO 3200: +2 stops needs more than ISO 6400, so the shutter gets longer, up to 1/15 s.
        val high = lock(t = 20_000_000L, iso = 3200)
        val b = high.at(2.0)
        assertEquals(6400, b.second)
        assertEquals(40_000_000L, b.first)
        assertEquals(2.0, ev(b, high.at(0.0)), 0.02)
        val capped = high.at(3.0)
        assertTrue("viewfinder stays fluid: at most 1/15 s", capped.first <= ExposureLock.MAX_PREVIEW_TIME_NS)
    }

    @Test fun frameDurationKeepsThirtyFramesASecond() {
        val l = lock()
        assertEquals(ExposureLock.FRAME_30FPS_NS, l.frameDurationFor(10_000_000L))
        assertEquals(50_000_000L, l.frameDurationFor(50_000_000L))
    }

    @Test fun describesForTheInfoScreen() {
        val s = lock().describe(0.0)
        assertTrue(s, s.startsWith("1/100 s ISO 200, focus 0.80 m"))
    }

    @Test fun meteringCyclesAndReadsBack() {
        assertEquals(Metering.CENTRE, Metering.MATRIX.next())
        assertEquals(Metering.SPOT, Metering.CENTRE.next())
        assertEquals(Metering.MATRIX, Metering.SPOT.next())
        for (m in Metering.entries) assertEquals(m, Metering.of(m.id))
        assertEquals(Metering.MATRIX, Metering.of(null))
        assertEquals(Metering.MATRIX, Metering.of("nonsense"))
        assertTrue("spot is small", Metering.SPOT_SIZE < Metering.TAP_SIZE)
        assertTrue("centre-weighted is large", Metering.CENTRE_SIZE > 0.4f)
    }
}
