package qa.superres

import app.tono.camera.RawImage
import app.tono.camera.RawSuperRes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Darath, 2026-12-12: a backlit room at 25 MP with the Lumen 28 lens style (a 1.15x crop, so the
 * super-res built its 2x grid) showed "every pixel": a 4-pixel grid over the whole frame, a magenta
 * cast and lifted blacks. The 2x Bayer splat normalised each site by a truncated copy of its weight,
 * so the sparse red and blue sites (the same ones every 4 pixels) came out too bright. A flat scene
 * must come out flat at every site, in every colour, at 2x and at 1.41x, however the hand moved.
 */
class SuperResGridTest {
    private val w = 96
    private val h = 72
    private val cfa = intArrayOf(0, 1, 1, 2) // RGGB
    private val black = 64f
    /** Signal above black per colour: a dim, slightly blue room wall. */
    private val level = floatArrayOf(90f, 120f, 110f)

    private fun frame(noise: Float = 0f, seed: Int = 0): RawImage {
        val rnd = Random(seed)
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            val c = cfa[((y and 1) shl 1) or (x and 1)]
            val n = if (noise > 0f) (rnd.nextFloat() - 0.5f) * 2f * noise else 0f
            (black + level[c] + n).toInt().toShort()
        }
        return RawImage(
            width = w, height = h, cfa = cfa, data = data,
            black = FloatArray(4) { black }, white = 1023f,
            colorMatrix1 = null, colorMatrix2 = null, forwardMatrix1 = null, forwardMatrix2 = null,
            illuminant1 = 21, illuminant2 = 0, asShotNeutral = doubleArrayOf(1.0, 1.0, 1.0),
            baselineExposure = 0.0, orientation = 1, gainMaps = emptyList(), warp = null,
            exposureTime = 0.02, iso = 30.0, fNumber = 1.68,
        )
    }

    /** Per colour: mean of each of the 16 phases (x mod 4, y mod 4) inside a margin. */
    private fun phaseMeans(m: RawImage): Array<DoubleArray> {
        val s = Array(3) { DoubleArray(16) }; val n = Array(3) { IntArray(16) }
        val mg = 12
        for (y in mg until m.height - mg) for (x in mg until m.width - mg) {
            val c = m.cfa[((y and 1) shl 1) or (x and 1)]
            val p = (y and 3) * 4 + (x and 3)
            s[c][p] += (m.data[y * m.width + x].toInt() and 0xFFFF).toDouble(); n[c][p]++
        }
        return Array(3) { c -> DoubleArray(16) { p -> if (n[c][p] > 0) s[c][p] / n[c][p] else Double.NaN } }
    }

    private fun check(scale: Float, frames: List<RawImage>, tol: Double, what: String) {
        val out = runBlocking { RawSuperRes.mergeFrames(frames.size, { frames[it] }, scale) }
        val k = out.white / (1023f - black) // the merge's own scale
        val pm = phaseMeans(out)
        for (c in 0..2) {
            val want = level[c] * k
            for (v in pm[c]) {
                if (v.isNaN()) continue
                val err = abs(v / want - 1)
                assertTrue("$what scale $scale colour $c: a phase mean is off by ${"%.1f".format(err * 100)}% (grid / cast)", err <= tol)
            }
        }
    }

    @Test fun steadyHandsAt2xGiveNoGrid() {
        // Phone braced: every frame lands on the same sub-pixel spot, the worst case for coverage.
        check(2f, List(8) { frame() }, 0.005, "identical frames")
    }

    @Test fun steadyHandsAtMidScaleGiveNoGrid() {
        check(1.4142f, List(6) { frame() }, 0.005, "identical frames")
    }

    @Test fun noisyFramesStayUnbiased() {
        // Shadow noise must average out, not lift one colour (magenta) or one phase (grid).
        check(2f, List(8) { frame(noise = 12f, seed = it) }, 0.02, "noisy frames")
    }
}
