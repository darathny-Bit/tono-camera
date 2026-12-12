package qa.brightness

import app.tono.camera.RawDeveloper
import app.tono.camera.RawImage
import app.tono.camera.RawStackDeveloper
import app.tono.camera.RawSuperRes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.pow

/**
 * Darath, 2026-12-12: metering (Spot, Centre-weighted, a tap, the AE/AF lock) must carry into the
 * photo. Before, the RAW develop chose its own brightness and only used the viewfinder as a
 * ceiling, so a tap on a shadow brightened the viewfinder but not the photo. Now a metered shot
 * matches the viewfinder on every RAW path (12 MP, Rich, 25/50 MP, lens crops), and Night sits
 * a set lift above it.
 */
class MeteredBrightnessTest {
    private val w = 256
    private val h = 192
    private val cfa = intArrayOf(0, 1, 1, 2)

    /** A dim room with a bright window on the left and a dark subject in the middle. */
    private fun scene(x: Int, y: Int): Double = when {
        x < 70 && y < 110 -> 0.7                       // window
        x in 108..148 && y in 70..130 -> 0.03          // dark subject (the spot)
        else -> 0.09
    }

    private fun raw(gain: Double, t: Double = 1 / 60.0, iso: Double = 100.0) = RawImage(
        w, h, cfa, ShortArray(w * h) { i -> (64 + (scene(i % w, i / w) * gain).coerceIn(0.0, 1.0) * 959).toInt().toShort() },
        FloatArray(4) { 64f }, 1023f, null, null, null, null, 21, 0, doubleArrayOf(1.0, 1.0, 1.0), 0.0, 1, emptyList(), null,
        t * gain, iso, 1.68,
    )

    /** The phone's JPEG at [gain], centre 1/[crop] of the frame (the zoomed viewfinder). */
    private fun phoneJpeg(gain: Double, crop: Double = 1.0): Triple<IntArray, Int, Int> {
        val cw = (w / crop).toInt(); val ch = (h / crop).toInt()
        val x0 = (w - cw) / 2; val y0 = (h - ch) / 2
        val px = IntArray(cw * ch) { i ->
            val v = (scene(x0 + i % cw, y0 + i / cw) * gain).coerceIn(0.0, 1.0)
            val c = ((if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055) * 255 + 0.5).toInt()
            (0xFF shl 24) or (c shl 16) or (c shl 8) or c
        }
        return Triple(px, cw, ch)
    }

    private fun vf(gain: Double, crop: Double = 1.0): Double {
        val (px, cw, ch) = phoneJpeg(gain, crop)
        return RawDeveloper.viewfinderMeanLog(px, cw, ch)!!
    }

    /** Mean log luminance of the developed picture's centre 1/[crop] (what a zoomed photo keeps). */
    private fun outMeanLog(d: RawDeveloper, crop: Double = 1.0): Double {
        d.prepare()
        val px = IntArray(d.outWidth * d.outHeight); val row = IntArray(d.outWidth)
        for (y in 0 until d.outHeight) { d.renderRow(y, row); System.arraycopy(row, 0, px, y * d.outWidth, d.outWidth) }
        if (crop <= 1.0) return RawDeveloper.meanLogLuminance(px, d.outWidth, d.outHeight)
        val cw = (d.outWidth / crop).toInt(); val ch = (d.outHeight / crop).toInt()
        val x0 = (d.outWidth - cw) / 2; val y0 = (d.outHeight - ch) / 2
        val cut = IntArray(cw * ch) { i -> px[(y0 + i / cw) * d.outWidth + x0 + i % cw] }
        return RawDeveloper.meanLogLuminance(cut, cw, ch)
    }

    private fun stops(a: Double, b: Double) = (a - b) / ln(2.0)
    private fun sr(gain: Double, s: Float) = runBlocking { RawSuperRes.mergeFrames(4, { raw(gain) }, s) }

    @Test fun spotOnAShadowBrightensThePhotoOnEveryPath() {
        // Spot on the dark subject: the camera exposes 2.5x brighter than its whole-frame metering.
        val g = 2.5
        val target = vf(g)
        val paths = linkedMapOf<String, () -> RawImage>(
            "12 MP Photo / lens styles / Rich" to { raw(g) },
            "25 MP" to { sr(g, 1.4142f) },
            "50 MP" to { sr(g, 2f) },
        )
        for ((name, make) in paths) {
            val old = outMeanLog(RawStackDeveloper.developer(make(), softHighlights = false, maxMeanLog = target))
            val now = outMeanLog(RawStackDeveloper.developer(make(), softHighlights = false, targetMeanLog = target))
            println("$name: viewfinder ${"%.2f".format(target)}; before ${"%+.2f".format(stops(old, target))} stops, now ${"%+.2f".format(stops(now, target))} stops")
            assertTrue("$name: the old develop ignored the brighter metering, or this test shows nothing", stops(old, target) < -0.5)
            assertEquals("$name: metered photo vs viewfinder (stops)", 0.0, stops(now, target), 0.3)
        }
    }

    @Test fun lockOnTheWindowKeepsThePhotoDark() {
        // AE/AF lock on the window, then reframed: the camera holds a dark exposure (0.35x).
        val g = 0.35
        val target = vf(g)
        val now = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = false, targetMeanLog = target))
        val own = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = false))
        println("window lock: photo ${"%+.2f".format(stops(now, target))} stops vs viewfinder; the developer alone ${"%+.2f".format(stops(own, target))}")
        assertTrue("the developer alone would lift it, or this test shows nothing", stops(own, target) > 0.5)
        assertEquals("locked photo vs viewfinder (stops)", 0.0, stops(now, target), 0.3)
    }

    @Test fun zoomedLensCropMeasuresWhatTheViewfinderShowed() {
        // 2x crop (50 mm lens style): the phone's JPEG shows the middle; the RAW covers the whole sensor.
        val g = 2.5
        val crop = 2.0
        val target = vf(g, crop)
        val d = RawStackDeveloper.developer(raw(g), softHighlights = false, targetMeanLog = target, sampleZoom = crop)
        val now = outMeanLog(d, crop)
        val whole = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = false, targetMeanLog = target), crop)
        println("2x crop: photo ${"%+.2f".format(stops(now, target))} stops; measured over the whole frame ${"%+.2f".format(stops(whole, target))}")
        assertEquals("zoomed metered photo vs viewfinder (stops)", 0.0, stops(now, target), 0.3)
        assertTrue("sampling the crop is closer than sampling the whole frame", kotlin.math.abs(stops(now, target)) <= kotlin.math.abs(stops(whole, target)) + 0.05)
    }

    @Test fun nightLockOnAWindowStaysDark() {
        // Night, locked on the window: at most the metered viewfinder plus the lift.
        val g = 0.35
        val lift = app.tono.camera.Tuning.nightMeteredLiftStops
        val cap = vf(g) + ln(2.0) * lift
        val own = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = true))
        val now = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = true, maxMeanLog = cap, exactCap = true))
        println("Night window lock: ${"%+.2f".format(stops(now, vf(g)))} stops vs viewfinder; the developer alone ${"%+.2f".format(stops(own, vf(g)))}")
        assertTrue("the developer alone would lift it past the cap, or this test shows nothing", stops(own, vf(g)) > lift + 0.5)
        assertEquals("Night metered vs viewfinder + lift (stops)", lift, stops(now, vf(g)), 0.3)
    }

    @Test fun nightMeteredNeverWashesOut() {
        // Night with a bright metered viewfinder (the viewfinder lifts a dark scene to mid-grey):
        // the developer's own darker night brightness stays.
        val dim = { raw(1.0, t = 0.25, iso = 400.0) }
        val own = outMeanLog(RawStackDeveloper.developer(dim(), softHighlights = true))
        val bright = vf(6.0) + ln(2.0) * app.tono.camera.Tuning.nightMeteredLiftStops
        val now = outMeanLog(RawStackDeveloper.developer(dim(), softHighlights = true, maxMeanLog = bright, exactCap = true))
        assertTrue("Night not lifted by metering (own ${"%.2f".format(own)}, now ${"%.2f".format(now)})", now <= own + 0.05)
    }

    @Test fun matrixIsUnchanged() {
        // Not metered: sampleZoom 1 and no target give exactly the old develop.
        val a = outMeanLog(RawStackDeveloper.developer(raw(1.0), softHighlights = false, maxMeanLog = vf(1.0)))
        val b = outMeanLog(RawStackDeveloper.developer(raw(1.0), softHighlights = false, maxMeanLog = vf(1.0), sampleZoom = 1.0))
        assertEquals(a, b, 1e-9)
    }
}
