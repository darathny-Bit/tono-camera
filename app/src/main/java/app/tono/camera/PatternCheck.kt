package app.tono.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Finds a fixed pixel pattern (a grid) in a finished photo: the kind that came from the 2x
 * super-res weights (a 4-pixel grid), the Gr/Gb green mismatch (2 pixels) and JPEG blocks (8).
 * Pure Kotlin, so the JVM tests and the end-to-end tests on the emulator measure every feature's
 * output the same way.
 *
 * Per colour channel, the picture's fine detail (picture minus a 9x9 mean) is averaged over each
 * of the p x p phases (x mod p, y mod p), on smooth areas only. Real detail averages out over the
 * phases; a grid does not. The result is the largest phase-to-phase difference, in 8-bit levels.
 */
object PatternCheck {
    class Result(val p2: Double, val p4: Double, val p8: Double, val smoothShare: Double) {
        val worst: Double get() = max(p2, max(p4, p8))
        /** Within the limits for every period. */
        val clean: Boolean get() = p2 <= LIMIT_2 && p4 <= LIMIT_4 && p8 <= LIMIT_8
        override fun toString() = "grid 2px %.2f, 4px %.2f, 8px %.2f levels (smooth %.0f%%)".format(p2, p4, p8, smoothShare * 100)
    }

    /**
     * Limits in 8-bit levels (median over smooth 128-px tiles). Calibrated on Darath's photos of
     * 2026-12-12: the gridded 25 MP Lumen 28 shots measure 1.7 to 3.0 at 4 px, the clean plain
     * 25 MP shot 0.32 (4 px) and 0.80 (8 px, which has 64 phases, so a higher noise floor).
     */
    const val LIMIT_2 = 0.8
    const val LIMIT_4 = 1.0
    const val LIMIT_8 = 1.6

    private const val R = 4
    private const val SMOOTH_SD = 4.0
    private const val TILE = 128

    fun measure(argb: IntArray, w: Int, h: Int): Result {
        val periods = intArrayOf(2, 4, 8)
        val worst = DoubleArray(3)
        var smoothShare = 0.0
        val v = FloatArray(w * h)
        for (ch in 0..2) {
            val shift = 16 - 8 * ch
            for (i in v.indices) v[i] = ((argb[i] shr shift) and 0xFF).toFloat()
            val mean = boxMean(v, w, h, R)
            val hp = FloatArray(w * h) { v[it] - mean[it] }
            val sq = FloatArray(w * h) { hp[it] * hp[it] }
            val local = boxMean(sq, w, h, R)
            val smooth = BooleanArray(w * h)
            var ns = 0
            for (y in R until h - R) for (x in R until w - R) {
                val i = y * w + x
                if (sqrt(local[i].toDouble()) < SMOOTH_SD) { smooth[i] = true; ns++ }
            }
            smoothShare = max(smoothShare, ns.toDouble() / (w * h))
            // Per tile, so a grid whose phase drifts across the frame still counts; the median
            // over smooth tiles ignores the odd textured tile.
            for ((k, p) in periods.withIndex()) {
                val amps = ArrayList<Double>()
                var ty = 0
                while (ty + TILE <= h) {
                    var tx = 0
                    while (tx + TILE <= w) {
                        val sum = DoubleArray(p * p); val n = IntArray(p * p); var cnt = 0
                        for (y in ty until ty + TILE) for (x in tx until tx + TILE) {
                            val i = y * w + x
                            if (!smooth[i]) continue
                            val ph = (y % p) * p + (x % p)
                            sum[ph] += hp[i]; n[ph]++; cnt++
                        }
                        if (cnt >= TILE * TILE / 2) {
                            var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
                            for (ph in 0 until p * p) if (n[ph] > 0) { val m = sum[ph] / n[ph]; lo = min(lo, m); hi = max(hi, m) }
                            amps += hi - lo
                        }
                        tx += TILE
                    }
                    ty += TILE
                }
                if (amps.isNotEmpty()) { amps.sort(); worst[k] = max(worst[k], amps[amps.size / 2]) }
            }
        }
        return Result(worst[0], worst[1], worst[2], smoothShare)
    }

    /** Mean over a (2r+1)^2 box, edges clamped, from an integral image. */
    private fun boxMean(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val ii = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += a[y * w + x]
                ii[(y + 1) * (w + 1) + x + 1] = ii[y * (w + 1) + x + 1] + row
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - r); val y1 = min(h, y + r + 1)
            for (x in 0 until w) {
                val x0 = max(0, x - r); val x1 = min(w, x + r + 1)
                val s = ii[y1 * (w + 1) + x1] - ii[y0 * (w + 1) + x1] - ii[y1 * (w + 1) + x0] + ii[y0 * (w + 1) + x0]
                out[y * w + x] = (s / ((y1 - y0) * (x1 - x0))).toFloat()
            }
        }
        return out
    }
}
