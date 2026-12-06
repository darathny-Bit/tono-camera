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
     * Edge 10-90% rise distance in pixels (of the measured image), averaged over rows across the
     * slanted edge. Lower is sharper.
     */
    fun edgeRise(bmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): Double {
        val (px, w, h) = pixels(bmp, bx, sx, sy, inset = 0.1)
        val rises = mutableListOf<Double>()
        for (y in 0 until h step 2) {
            val row = DoubleArray(w) { luma(px[y * w + it]) }
            val lo = row.minOrNull()!!; val hi = row.maxOrNull()!!
            if (hi - lo < 60) continue
            val t10 = lo + 0.1 * (hi - lo); val t90 = lo + 0.9 * (hi - lo)
            val i10 = row.indexOfFirst { it > t10 }; val i90 = row.indexOfFirst { it > t90 }
            if (i10 >= 0 && i90 > i10) rises += (i90 - i10).toDouble()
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

    /** Usable stops in the gradient: steps from the darkest to the brightest still-distinct level. */
    fun gradientStops(bmp: Bitmap, scene: TestScene, sx: Double, sy: Double): Double {
        val bx = scene.gradBox
        val y = (((bx.y0 + bx.y1) / 2) * sy).toInt()
        val x0 = (bx.x0 * sx).toInt(); val x1 = (bx.x1 * sx).toInt()
        val row = (x0 until x1).map { luma(bmp.getPixel(it, y)) }
        val smooth = row.windowed(9, 1) { it.average() }
        // Stops span about 9 across the box; count the part where the level is above the noise floor and below clip
        val floor = smooth.take(smooth.size / 20).average() + 3
        val first = smooth.indexOfFirst { it > floor }
        val last = smooth.indexOfLast { it < 250 }
        if (first < 0 || last <= first) return 0.0
        return 9.0 * (last - first) / smooth.size
    }

    /** Mean absolute luma difference (0..255) inside a box: used for ghosting. */
    fun meanDiff(a: Bitmap, bBmp: Bitmap, bx: TestScene.Box, sx: Double, sy: Double): Double {
        val (pa, _, _) = pixels(a, bx, sx, sy, 0.0); val (pb, _, _) = pixels(bBmp, bx, sx, sy, 0.0)
        return pa.indices.sumOf { abs(luma(pa[it]) - luma(pb[it])) } / pa.size
    }
}
