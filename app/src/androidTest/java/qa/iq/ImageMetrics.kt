package qa.iq

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Simple, explainable image-quality measures on Bitmaps. */
object ImageMetrics {
    fun luma(c: Int) = 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)

    private fun pixels(bmp: Bitmap, bx: TestScene.Box, scaleX: Double, scaleY: Double, inset: Double = 0.2): Triple<IntArray, Int, Int> {
        val ix = ((bx.x1 - bx.x0) * inset).toInt(); val iy = ((bx.y1 - bx.y0) * inset).toInt()
        val x0 = ((bx.x0 + ix) * scaleX).toInt(); val x1 = ((bx.x1 - ix) * scaleX).toInt()
        val y0 = ((bx.y0 + iy) * scaleY).toInt(); val y1 = ((bx.y1 - iy) * scaleY).toInt()
        val w = max(1, x1 - x0); val h = max(1, y1 - y0)
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, x0, y0, w, h)
        return Triple(px, w, h)
    }

    /** Noise as the standard deviation of luma (0..255) inside a flat patch, after removing a plane fit. */
    fun noise(bmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): Double {
        val (px, w, h) = pixels(bmp, bx, sx, sy)
        val l = px.map { luma(it) }
        val mean = l.average()
        // Remove a linear tilt (vignetting or a lift would otherwise count as noise)
        var gx = 0.0; var gy = 0.0
        for (y in 0 until h) for (x in 0 until w) { gx += (x - w / 2.0) * (l[y * w + x] - mean); gy += (y - h / 2.0) * (l[y * w + x] - mean) }
        gx /= w * h * (w * w / 12.0); gy /= w * h * (h * h / 12.0)
        var s = 0.0
        for (y in 0 until h) for (x in 0 until w) { val d = l[y * w + x] - mean - gx * (x - w / 2.0) - gy * (y - h / 2.0); s += d * d }
        return sqrt(s / (w * h))
    }

    fun meanRgb(bmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): DoubleArray {
        val (px, _, _) = pixels(bmp, bx, sx, sy)
        return doubleArrayOf(px.map { (it shr 16) and 0xFF }.average(), px.map { (it shr 8) and 0xFF }.average(), px.map { it and 0xFF }.average())
    }

    /**
     * Edge 10-90% rise distance in pixels (of the measured image), median over rows across the
     * slanted edge. Each row is lightly smoothed and its dark/light levels taken from the row ends,
     * so noise spikes don't count as the edge. Lower is sharper.
     */
    fun edgeRise(bmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): Double {
        val (px, w, h) = pixels(bmp, bx, sx, sy, inset = 0.1)
        val rises = mutableListOf<Double>()
        val k = 2
        for (y in k until h - k step 2) {
            // Average 5 rows (the edge moves well under a pixel across them) and 3 columns
            val raw = DoubleArray(w) { x -> (-k..k).sumOf { dy -> luma(px[(y + dy) * w + x]) } / (2 * k + 1) }
            val row = DoubleArray(w) { x -> (maxOf(0, x - 1)..minOf(w - 1, x + 1)).sumOf { raw[it] } / (minOf(w - 1, x + 1) - maxOf(0, x - 1) + 1) }
            val lo = row.take(w / 6).average(); val hi = row.takeLast(w / 6).average()
            if (hi - lo < 40) continue
            val t10 = lo + 0.1 * (hi - lo); val t90 = lo + 0.9 * (hi - lo)
            // Edge position: where the row crosses the midpoint; measure outwards from there
            val mid = lo + 0.5 * (hi - lo)
            val c = (1 until w).firstOrNull { row[it - 1] < mid && row[it] >= mid } ?: continue
            var i10 = c; while (i10 > 0 && row[i10] > t10) i10--
            var i90 = c; while (i90 < w - 1 && row[i90] < t90) i90++
            rises += (i90 - i10).toDouble()
        }
        return if (rises.isEmpty()) Double.NaN else rises.sorted()[rises.size / 2]
    }

    /**
     * Fine-detail contrast near the middle of the Siemens star (where spokes are dense):
     * the luma standard deviation in a ring at [frac] of the radius. Higher = more resolved detail.
     */
    fun starDetail(bmp: Bitmap, scene: TestScene, frac: Double, sx: Double, sy: Double): Double {
        val cx = scene.starCx * sx; val cy = scene.starCy * sy; val rr = scene.starR * frac * sx
        val vals = mutableListOf<Double>()
        val n = 720
        for (k in 0 until n) {
            val a = 2 * Math.PI * k / n
            val x = (cx + rr * Math.cos(a)).toInt(); val y = (cy + rr * Math.sin(a)).toInt()
            if (x in 0 until bmp.width && y in 0 until bmp.height) vals += luma(bmp.getPixel(x, y))
        }
        val m = vals.average()
        return sqrt(vals.sumOf { (it - m) * (it - m) } / vals.size)
    }

    /**
     * Usable stops in the 9-stop gradient: split it into 36 steps (a quarter stop each) and count
     * the steps that are below clipping and stand out from black by more than 3 noise sigmas.
     */
    fun gradientStops(bmp: Bitmap, scene: TestScene, sx: Double, sy: Double): Double {
        val bx = scene.gradBox
        val x0 = (bx.x0 * sx).toInt(); val x1 = (bx.x1 * sx).toInt()
        val y0 = ((bx.y0 + (bx.y1 - bx.y0) * 0.2) * sy).toInt(); val y1 = ((bx.y1 - (bx.y1 - bx.y0) * 0.2) * sy).toInt()
        val bins = 36
        val stats = (0 until bins).map { b ->
            val xa = x0 + (x1 - x0) * b / bins; val xb = x0 + (x1 - x0) * (b + 1) / bins
            val v = mutableListOf<Double>()
            for (y in y0 until y1) for (x in xa until xb) v += luma(bmp.getPixel(x, y))
            val m = v.average(); m to sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
        }
        val (black, blackSigma) = stats.first()
        val usable = stats.count { (m, sd) -> m < 250 && m - black > 3 * maxOf(blackSigma, sd, 0.5) }
        return 9.0 * usable / bins
    }

    /** Mean absolute luma difference (0..255) inside a box: used for ghosting. */
    fun meanDiff(a: Bitmap, bBmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): Double {
        val (pa, _, _) = pixels(a, bx, sx, sy, 0.0); val (pb, _, _) = pixels(bBmp, bx, sx, sy, 0.0)
        return pa.indices.sumOf { abs(luma(pa[it]) - luma(pb[it])) } / pa.size
    }
}
