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
 * Darath, 2026-12-12 (12 MP, Rich, a moody room at EV 6.3): the saved photo came out about a stop
 * lighter than the viewfinder, with lifted shadows. The RAW develop aimed every lit room at
 * mid-grey. Now every RAW Photo path (12 MP stack, Rich, 25/50 MP, lens styles, highlight hold) is
 * never lighter than the phone's own frame, which is what the viewfinder shows; dark scenes stay
 * as dark as the developer's own rule makes them.
 */
class ViewfinderMatchTest {
    private val w = 256
    private val h = 192
    private val cfa = intArrayOf(0, 1, 1, 2)

    /** A moody room: dark carpet and walls, one lit white door. Linear reflectance x light. */
    private fun scene(x: Int, y: Int): Double = when {
        x in 100..150 && y in 30..160 -> 0.55          // lit door
        y > 140 -> 0.025                               // carpet
        else -> 0.06                                   // wall
    }

    /** Sensor frame at [gain] (1 = AE exposure), exposure time and ISO as the phone reported them. */
    private fun raw(gain: Double, t: Double = 1 / 30.0, iso: Double = 106.0) = RawImage(
        w, h, cfa, ShortArray(w * h) { i -> (64 + (scene(i % w, i / w) * gain).coerceIn(0.0, 1.0) * 959).toInt().toShort() },
        FloatArray(4) { 64f }, 1023f, null, null, null, null, 21, 0, doubleArrayOf(1.0, 1.0, 1.0), 0.0, 1, emptyList(), null,
        t * gain, iso, 1.68,
    )

    /** The phone's JPEG of the same frame: the scene at [gain], sRGB-encoded (what the viewfinder shows). */
    private fun phoneJpeg(gain: Double): IntArray = IntArray(w * h) { i ->
        val v = (scene(i % w, i / w) * gain).coerceIn(0.0, 1.0)
        val c = ((if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055) * 255 + 0.5).toInt()
        (0xFF shl 24) or (c shl 16) or (c shl 8) or c
    }

    private fun outMeanLog(d: RawDeveloper): Double {
        d.prepare()
        val px = IntArray(d.outWidth * d.outHeight); val row = IntArray(d.outWidth)
        for (y in 0 until d.outHeight) { d.renderRow(y, row); System.arraycopy(row, 0, px, y * d.outWidth, d.outWidth) }
        return RawDeveloper.meanLogLuminance(px, d.outWidth, d.outHeight)
    }

    private fun stops(a: Double, b: Double) = (a - b) / ln(2.0)

    @Test fun moodyRoomMatchesTheViewfinderOnEveryPath() {
        val ae = 1.0
        val vf = RawDeveloper.viewfinderMeanLog(phoneJpeg(ae), w, h)!!
        fun sr(s: Float) = runBlocking { RawSuperRes.mergeFrames(4, { raw(ae) }, s) }
        val paths = linkedMapOf<String, () -> RawDeveloper>(
            "12 MP Photo / lens styles" to { RawStackDeveloper.developer(raw(ae), softHighlights = false, maxMeanLog = vf) },
            "Rich" to { RawStackDeveloper.developer(raw(ae), softHighlights = false, maxMeanLog = vf) },
            "25 MP" to { RawStackDeveloper.developer(sr(1.4142f), softHighlights = false, maxMeanLog = vf) },
            "50 MP / lens crop" to { RawStackDeveloper.developer(sr(2f), softHighlights = false, chromaRadius = 4, maxMeanLog = vf) },
        )
        for ((name, make) in paths) {
            val uncapped = outMeanLog(RawStackDeveloper.developer(raw(ae), softHighlights = false))
            val d = make()
            val out = outMeanLog(d)
            println("$name: viewfinder ${"%.2f".format(vf)}, photo ${"%.2f".format(out)} (${"%+.2f".format(stops(out, vf))} stops); without the cap ${"%+.2f".format(stops(uncapped, vf))} stops")
            assertTrue("$name: the old develop should be lighter than the viewfinder here, or this test shows nothing", stops(uncapped, vf) > 0.5)
            assertTrue("$name: the cap should apply", d.viewfinderCapped)
            assertEquals("$name: photo vs viewfinder (stops)", 0.0, stops(out, vf), 0.3)
        }
    }

    @Test fun highlightHoldStillMatches() {
        // Frames 1.3 stops darker to keep the door; their JPEG is darker too, and the cap adds that back.
        val held = 1.3
        val g = 2.0.pow(-held)
        val vfHeld = RawDeveloper.viewfinderMeanLog(phoneJpeg(g), w, h, heldStops = held)!!
        val vf = RawDeveloper.viewfinderMeanLog(phoneJpeg(1.0), w, h)!!
        val out = outMeanLog(RawStackDeveloper.developer(raw(g), softHighlights = false, holdHighlights = true, maxMeanLog = vfHeld))
        println("held: photo ${"%+.2f".format(stops(out, vf))} stops vs the unheld viewfinder")
        assertEquals("held shot vs viewfinder (stops)", 0.0, stops(out, vf), 0.3)
    }

    @Test fun darkScenesAreNotBrightenedByTheCap() {
        // A near-dark room (1/4 s, ISO 400): the developer keeps it darker than mid-grey on its own;
        // a brighter phone JPEG must not lift it.
        val dim = raw(1.0, t = 0.25, iso = 400.0)
        val own = outMeanLog(RawStackDeveloper.developer(dim, softHighlights = false))
        val bright = RawDeveloper.viewfinderMeanLog(phoneJpeg(6.0), w, h)!!
        val d = RawStackDeveloper.developer(raw(1.0, t = 0.25, iso = 400.0), softHighlights = false, maxMeanLog = bright)
        val capped = outMeanLog(d)
        assertTrue("cap must not apply when the photo is already darker", !d.viewfinderCapped)
        assertEquals("unchanged", own, capped, 1e-6)
    }
}
