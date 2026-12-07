package qa.iq

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.NightMerge
import app.tono.camera.ToneFusion
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin

/**
 * Local tone mapping (exposure fusion) on a synthetic back-lit scene: a dark wall next to a bright
 * window, with fine texture in the shadows and in the highlights. Compares finishBitmap with the
 * Photo fusion strength against the same call with fusion off.
 *  - shadow texture should open up, highlight texture should be kept (not flattened or clipped)
 *  - no halo (glow or dark rim) beside the wall/window edge
 *  - the window still reads much brighter than the wall (global contrast not flattened)
 */
@RunWith(AndroidJUnit4::class)
class ToneFusionQualityTest {

    companion object {
        /** Linear reflectance of the test scene at (x, y), for a w x h frame. */
        fun backlit(x: Int, y: Int, w: Int, h: Int): Float {
            val top = y < h / 2
            return if (top) {
                if (x < w / 2) 0.03f else 0.85f                                     // wall | window, flat near the edge
            } else when {
                x < w * 0.4 -> 0.03f * (1f + 0.4f * sin(x * 0.8f) * sin(y * 0.8f))   // shadow texture
                x > w * 0.6 -> 0.78f * (1f + 0.08f * sin(x * 0.8f) * sin(y * 0.8f))  // highlight texture
                else -> 0.18f                                                        // mid grey
            }
        }

        fun sceneBitmap(w: Int, h: Int): Bitmap {
            val px = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val v = (ToneFusion.enc(backlit(x, y, w, h).coerceIn(0f, 1f)) * 255f + 0.5f).toInt()
                px[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }

        fun linLuma(c: Int) = ToneFusion.dec(ImageMetrics.luma(c).toFloat() / 255f).toDouble()
        fun boxMean(b: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Double {
            var s = 0.0; var n = 0
            for (y in y0 until y1) for (x in x0 until x1) { s += linLuma(b.getPixel(x, y)); n++ }
            return s / n
        }

        /** Texture strength: std of linear luma over its mean (scene-relative contrast of the pattern). */
        fun texture(b: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Double {
            val v = ArrayList<Double>()
            for (y in y0 until y1) for (x in x0 until x1) v += linLuma(b.getPixel(x, y))
            val m = v.average()
            return kotlin.math.sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
        }


        data class Metrics(val shadowLift: Double, val shadowDetail: Double, val highDetail: Double, val highLevel: Double,
                           val halo: Double, val contrast: Double, val stopsOn: Double, val stopsOff: Double, val ms: Double)

        /** Back-lit scene through finishBitmap with fusion at [strength] vs off. Uses the current Tuning. */
        suspend fun measure(w: Int, h: Int, strength: Float): Metrics {
            val off = NightMerge.finishBitmap(sceneBitmap(w, h), 8f, false, false, 0f, 0f)
            val t0 = System.nanoTime()
            val on = NightMerge.finishBitmap(sceneBitmap(w, h), 8f, false, false, 0f, strength)
            val ms = (System.nanoTime() - t0) / 1e6
            val sh = intArrayOf((w * 0.05).toInt(), (h * 0.6).toInt(), (w * 0.35).toInt(), (h * 0.9).toInt())
            val hi = intArrayOf((w * 0.65).toInt(), (h * 0.6).toInt(), (w * 0.95).toInt(), (h * 0.9).toInt())
            val shadowLift = boxMean(on, sh[0], sh[1], sh[2], sh[3]) / boxMean(off, sh[0], sh[1], sh[2], sh[3])
            val shadowDetail = texture(on, sh[0], sh[1], sh[2], sh[3]) / texture(off, sh[0], sh[1], sh[2], sh[3])
            val highDetail = texture(on, hi[0], hi[1], hi[2], hi[3]) / texture(off, hi[0], hi[1], hi[2], hi[3])
            val highLevel = boxMean(on, hi[0], hi[1], hi[2], hi[3]) / boxMean(off, hi[0], hi[1], hi[2], hi[3])
            val ey0 = (h * 0.1).toInt(); val ey1 = (h * 0.4).toInt(); val ex = w / 2
            val near = (w * 0.075).toInt(); val far0 = (w * 0.094).toInt(); val far1 = (w * 0.125).toInt()
            fun col(b: Bitmap, x: Int) = boxMean(b, x, ey0, x + 1, ey1)
            fun halo(b: Bitmap): Double {
                val darkFar = (far0..far1).map { col(b, ex - it) }.average()
                val brightFar = (far0..far1).map { col(b, ex + it) }.average()
                val darkNear = (4..near).maxOf { abs(col(b, ex - it) - darkFar) } / darkFar
                val brightNear = (4..near).maxOf { abs(col(b, ex + it) - brightFar) } / brightFar
                return maxOf(darkNear, brightNear)
            }
            fun stops(b: Bitmap) = ln((far0..far1).map { col(b, ex + it) }.average() / (far0..far1).map { col(b, ex - it) }.average()) / ln(2.0)
            val m = Metrics(shadowLift, shadowDetail, highDetail, highLevel, halo(on) - halo(off), stops(on) / stops(off), stops(on), stops(off), ms)
            on.recycle(); off.recycle()
            return m
        }
    }

    @Test fun fusionLiftsShadowsWithoutHalosOrFlattening() = runBlocking<Unit> {
        val r = QaReport("tone-fusion")
        val w = 1600; val h = 1200
        val strength = Tuning.night.fusionPhoto
        val m = measure(w, h, strength)
        r.info("fusion strength $strength, finishBitmap with fusion %.0f ms at %dx%d".format(m.ms, w, h))
        r.info("window vs wall: %.2f stops with fusion, %.2f without".format(m.stopsOn, m.stopsOff))
        r.info("highlight level %.2fx".format(m.highLevel))
        var ok = r.metric("Shadow brightness vs fusion off", m.shadowLift, "x", 1.10, higherIsBetter = true)
        ok = r.metric("Shadow texture vs fusion off", m.shadowDetail, "x", 1.10, higherIsBetter = true) && ok
        ok = r.metric("Highlight texture vs fusion off", m.highDetail, "x", 0.95, higherIsBetter = true) && ok
        ok = r.metric("Halo beside a high-contrast edge (extra over fusion off)", m.halo, "", 0.05) && ok
        ok = r.metric("Global contrast kept (window/wall stops vs fusion off)", m.contrast, "x", 0.70, higherIsBetter = true) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }
}
