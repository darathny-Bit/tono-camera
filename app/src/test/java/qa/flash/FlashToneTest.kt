package qa.flash

import app.tono.camera.FlashTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Flash photos must come out with deep blacks and contrast (no haze), mid-grey and hue kept,
 * colour a little richer, highlights not clipped harder, and nothing at strength 0.
 */
class FlashToneTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF
    private fun luma(c: Int) = (r(c) * 54 + g(c) * 183 + b(c) * 19) / 256.0

    /** A hazy flash frame: everything squeezed into 55..215, like the washed-out Tono shot. */
    private fun hazy(n: Int = 200_000): IntArray {
        val rnd = Random(7)
        return IntArray(n) {
            val v = 55 + rnd.nextInt(161)
            rgb(v, (v * 0.97).toInt(), (v * 0.93).toInt())
        }
    }

    private fun std(a: IntArray): Double {
        val m = a.map { luma(it) }.average()
        return sqrt(a.sumOf { (luma(it) - m) * (luma(it) - m) } / a.size)
    }

    private fun pct(a: IntArray, q: Double) = a.map { luma(it) }.sorted()[(q * (a.size - 1)).toInt()]

    @Test fun hazeIsRemovedAndBlacksGoDeep() {
        val img = hazy()
        val before = pct(img, 0.01)
        FlashTone.apply(img)
        val after = pct(img, 0.01)
        assertTrue("black floor $before -> $after should be near black", after < 12.0)
    }

    @Test fun contrastGoesUp() {
        val img = hazy()
        val before = std(img)
        FlashTone.apply(img)
        val after = std(img)
        assertTrue("contrast $before -> $after should rise by 30%+", after > before * 1.3)
    }

    /** Mid-grey stays about where it was (midGamma only nudges it). */
    @Test fun midGreyStaysAboutPut() {
        // A full-range picture (black to white) with a mid-grey patch.
        val img = IntArray(100_000) { i -> val v = i * 256 / 100_000; rgb(v, v, v) }
        val grey = intArrayOf(rgb(128, 128, 128))
        val curve = FlashTone.curveFor(img)
        FlashTone.applyCurve(grey, curve)
        assertEquals(132.0, luma(grey[0]), 8.0)
    }

    @Test fun shadowsGoDeeperNotLifted() {
        val img = IntArray(100_000) { i -> val v = i * 256 / 100_000; rgb(v, v, v) }
        val px = intArrayOf(rgb(50, 50, 50))
        FlashTone.applyCurve(px, FlashTone.curveFor(img))
        assertTrue("shadow 50 -> ${luma(px[0])} should sink", luma(px[0]) < 46.0)
    }

    @Test fun hueKeptAndColourRicher() {
        val img = hazy()
        // A red curtain in the middle of the hazy frame.
        val curtain = rgb(170, 90, 80)
        img[0] = curtain
        FlashTone.apply(img)
        val out = img[0]
        fun hue(c: Int) = Math.toDegrees(atan2(sqrt(3.0) * (g(c) - b(c)), 2.0 * r(c) - g(c) - b(c)))
        // Saturation (chroma over brightness): the curtain may get darker, but not paler.
        fun chroma(c: Int) = (maxOf(r(c), g(c), b(c)) - minOf(r(c), g(c), b(c))).toDouble() / maxOf(r(c), g(c), b(c))
        assertTrue("hue ${hue(curtain)} -> ${hue(out)}", abs(hue(curtain) - hue(out)) < 4.0)
        assertTrue("chroma ${chroma(curtain)} -> ${chroma(out)}", chroma(out) >= chroma(curtain))
    }

    @Test fun highlightsNotClippedHarder() {
        val img = IntArray(100_000) { i -> val v = i * 256 / 100_000; rgb(v, v, v) }
        val clippedBefore = img.count { luma(it) >= 254.5 }
        FlashTone.apply(img)
        val clippedAfter = img.count { luma(it) >= 254.5 }
        assertTrue("clipped $clippedBefore -> $clippedAfter", clippedAfter <= clippedBefore * 1.5 + 50)
    }

    @Test fun darkSubjectIsNotCrushedAsHaze() {
        // A genuinely dim picture (nothing below 100): black can't jump past maxBlackLift.
        val img = IntArray(50_000) { i -> val v = 100 + i * 100 / 50_000; rgb(v, v, v) }
        val curve = FlashTone.curveFor(img)
        assertTrue(curve[60] <= 1f)
        assertTrue("100 must stay visible: ${curve[100]}", curve[100] > 20f)
    }

    @Test fun strengthZeroIsIdentity() {
        val img = hazy(10_000)
        val copy = img.copyOf()
        FlashTone.apply(img, FlashTone.Params(strength = 0f))
        assertTrue(img.contentEquals(copy))
    }
}
