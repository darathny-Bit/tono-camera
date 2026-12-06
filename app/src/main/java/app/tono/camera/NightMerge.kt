package app.tono.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Night merge, in the spirit of burst photography pipelines:
 *  1. Pick the sharpest frame of the burst as the reference ("lucky" frame).
 *  2. Align every other frame to it tile by tile (32 px tiles, sub-pixel), so hand rotation and
 *     small subject motion line up locally, not just one shift for the whole picture.
 *  3. Merge with a per-tile robust weight: tiles that match the reference well count fully,
 *     tiles that changed (something moved) fade out, so there's no ghosting.
 *  4. Finish: strong chroma denoise, edge-aware luminance smoothing in flat dark areas, then a
 *     thresholded sharpen so edges come back crisp without lifting grain.
 */
object NightMerge {
    const val HOLD_MS = 3000L
    const val MIN_FRAMES = 6
    const val MAX_FRAMES = 15
    private const val TILE = 32 // full-res tile size
    private const val TAG = "TonoNight"

    private fun decode(jpeg: ByteArray, sample: Int = 1): Bitmap =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("Could not decode frame")

    /** Half-resolution brightness (green), as floats. */
    private fun halfLuma(bmp: Bitmap): Triple<FloatArray, Int, Int> {
        val w = bmp.width / 2; val h = bmp.height / 2
        val px = IntArray(bmp.width * 2)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            bmp.getPixels(px, 0, bmp.width, 0, y * 2, bmp.width, 2)
            for (x in 0 until w) {
                val a = px[2 * x]; val b = px[2 * x + 1]; val c = px[bmp.width + 2 * x]; val d = px[bmp.width + 2 * x + 1]
                out[y * w + x] = (((a shr 8) and 0xFF) + ((b shr 8) and 0xFF) + ((c shr 8) and 0xFF) + ((d shr 8) and 0xFF)) / 4f
            }
        }
        return Triple(out, w, h)
    }

    /** Gradient energy of a quarter-size decode: higher = sharper (less shake). */
    private fun sharpness(jpeg: ByteArray): Double {
        val b = decode(jpeg, 4)
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        b.recycle()
        var s = 0.0
        for (y in 1 until h) for (x in 1 until w) {
            val g = (px[y * w + x] shr 8) and 0xFF
            val dx = g - ((px[y * w + x - 1] shr 8) and 0xFF)
            val dy = g - ((px[(y - 1) * w + x] shr 8) and 0xFF)
            s += (dx * dx + dy * dy).toDouble()
        }
        return s / (w * h)
    }

    private fun tileCost(ref: FloatArray, img: FloatArray, w: Int, h: Int, x0: Int, y0: Int, size: Int, dx: Int, dy: Int): Float {
        var s = 0f
        var y = y0
        while (y < y0 + size) {
            val sy = (y + dy).coerceIn(0, h - 1)
            var x = x0
            while (x < x0 + size) {
                s += abs(ref[y * w + x] - img[sy * w + (x + dx).coerceIn(0, w - 1)])
                x += 2
            }
            y += 2
        }
        return s
    }

    private fun parabola(a: Float, b: Float, c: Float): Float {
        val d = a - 2 * b + c
        return if (d <= 0f) 0f else (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f)
    }

    /** Whole-frame shift at half resolution, coarse to fine. */
    private fun globalShift(ref: FloatArray, img: FloatArray, w: Int, h: Int): Pair<Int, Int> {
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        val cx = w / 4; val cy = h / 4; val size = minOf(w, h) / 2
        for (dy in -12..12 step 2) for (dx in -12..12 step 2) {
            val c = tileCost(ref, img, w, h, cx, cy, size, dx, dy)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        val gx = bx; val gy = by
        for (dy in gy - 1..gy + 1) for (dx in gx - 1..gx + 1) {
            val c = tileCost(ref, img, w, h, cx, cy, size, dx, dy)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        return bx to by
    }

    /**
     * Merges a burst. [onProgress] gets 0..1. Returns the finished, not-yet-turned picture.
     */
    suspend fun merge(frames: List<ByteArray>, onProgress: (Float) -> Unit = {}): Bitmap = withContext(Dispatchers.Default) {
        // 1. Lucky reference.
        val scores = frames.map { sharpness(it) }
        val refIndex = scores.indices.maxByOrNull { scores[it] } ?: 0
        Log.i(TAG, "frames=${frames.size} ref=$refIndex sharpness=$scores")
        onProgress(0.1f)

        val refBmp = decode(frames[refIndex])
        val w = refBmp.width; val h = refBmp.height
        val (refHalf, hw, hh) = halfLuma(refBmp)
        val n = w * h
        val sumR = FloatArray(n); val sumG = FloatArray(n); val sumB = FloatArray(n)
        val tw = (w + TILE - 1) / TILE; val th = (h + TILE - 1) / TILE
        val tileWeight = FloatArray(tw * th)

        // The reference counts once, fully.
        run {
            val row = IntArray(w)
            for (y in 0 until h) {
                refBmp.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val c = row[x]; val i = y * w + x
                    sumR[i] = ((c shr 16) and 0xFF).toFloat(); sumG[i] = ((c shr 8) and 0xFF).toFloat(); sumB[i] = (c and 0xFF).toFloat()
                }
            }
            for (i in tileWeight.indices) tileWeight[i] = 1f
        }
        refBmp.recycle()

        val others = frames.indices.filter { it != refIndex }
        val px = IntArray(n)
        val shiftX = FloatArray(tw * th); val shiftY = FloatArray(tw * th); val wgt = FloatArray(tw * th)
        for ((k, fi) in others.withIndex()) {
            val bmp = decode(frames[fi])
            if (bmp.width != w || bmp.height != h) { bmp.recycle(); continue }
            val (half, _, _) = halfLuma(bmp)
            // Whole frame as one array: per-tile shifts jump between rows, so row caching thrashes.
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            val (gx, gy) = globalShift(refHalf, half, hw, hh)
            // 2. Per-tile search (half-res tiles of TILE/2) around the global shift, sub-pixel.
            val ht = TILE / 2
            val costs = FloatArray(tw * th)
            coroutineScope {
                (0 until th).map { ty ->
                    async {
                        for (tx in 0 until tw) {
                            val x0 = (tx * ht).coerceAtMost(hw - ht); val y0 = (ty * ht).coerceAtMost(hh - ht)
                            var best = Float.MAX_VALUE; var bx = gx; var by = gy
                            for (dy in gy - 2..gy + 2) for (dx in gx - 2..gx + 2) {
                                val c = tileCost(refHalf, half, hw, hh, x0, y0, ht, dx, dy)
                                if (c < best) { best = c; bx = dx; by = dy }
                            }
                            val fx = parabola(
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx - 1, by), best,
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx + 1, by),
                            )
                            val fy = parabola(
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx, by - 1), best,
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx, by + 1),
                            )
                            val t = ty * tw + tx
                            shiftX[t] = (bx + fx) * 2f; shiftY[t] = (by + fy) * 2f
                            costs[t] = best
                        }
                    }
                }.awaitAll()
            }
            // 3. Robust weights: a tile whose best match is much worse than typical has moved.
            val sorted = costs.copyOf().also { it.sort() }
            val typical = sorted[sorted.size / 2].coerceAtLeast(1f)
            for (t in wgt.indices) {
                val r = costs[t] / (1.6f * typical)
                wgt[t] = if (r <= 1f) 1f else (1f / (r * r)).let { if (it < 0.05f) 0f else it }
                tileWeight[t] += wgt[t]
            }
            // Accumulate with bilinear sampling at each tile's sub-pixel shift.
            coroutineScope {
                val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
                val rowsPer = (h + parts - 1) / parts
                (0 until parts).map { p ->
                    async {
                        for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                            val ty = y / TILE
                            for (x in 0 until w) {
                                val t = ty * tw + x / TILE
                                val wt = wgt[t]
                                if (wt == 0f) continue
                                val sx = x + shiftX[t]; val sy = y + shiftY[t]
                                val ix = floor(sx).toInt().coerceIn(0, w - 2); val iy = floor(sy).toInt().coerceIn(0, h - 2)
                                val fx = (sx - ix).coerceIn(0f, 1f); val fy = (sy - iy).coerceIn(0f, 1f)
                                val o = iy * w + ix
                                val a = px[o]; val b = px[o + 1]; val c = px[o + w]; val d = px[o + w + 1]
                                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                                val i = y * w + x
                                sumR[i] += wt * (w00 * ((a shr 16) and 0xFF) + w10 * ((b shr 16) and 0xFF) + w01 * ((c shr 16) and 0xFF) + w11 * ((d shr 16) and 0xFF))
                                sumG[i] += wt * (w00 * ((a shr 8) and 0xFF) + w10 * ((b shr 8) and 0xFF) + w01 * ((c shr 8) and 0xFF) + w11 * ((d shr 8) and 0xFF))
                                sumB[i] += wt * (w00 * (a and 0xFF) + w10 * (b and 0xFF) + w01 * (c and 0xFF) + w11 * (d and 0xFF))
                            }
                        }
                    }
                }.awaitAll()
            }
            onProgress(0.1f + 0.7f * (k + 1) / others.size.coerceAtLeast(1))
        }

        // 4. Normalise into Y / Cb / Cr (reusing the sum buffers), clean up, sharpen.
        val yP = sumG; val cb = sumB; val cr = sumR
        for (i in 0 until n) {
            val t = (i / w / TILE) * tw + (i % w) / TILE
            val k = 1f / tileWeight[t]
            val r = sumR[i] * k; val g = sumG[i] * k; val b = sumB[i] * k
            val yy = 0.299f * r + 0.587f * g + 0.114f * b
            yP[i] = yy; cb[i] = b - yy; cr[i] = r - yy
        }
        val framesUsed = tileWeight.average().toFloat()
        Log.i(TAG, "effective frames ${"%.1f".format(framesUsed)}")
        boxBlur(cb, w, h, 4)
        boxBlur(cr, w, h, 4)
        onProgress(0.88f)

        // Edge-aware smoothing of brightness where it's dark and flat; then a thresholded sharpen.
        val soft = yP.copyOf()
        boxBlur(soft, w, h, 1)
        val residual = (1f / sqrt(framesUsed.coerceAtLeast(1f))).coerceIn(0.2f, 1f)
        for (i in 0 until n) {
            val d = abs(yP[i] - soft[i])
            val dark = 1f - (soft[i] / 255f).coerceIn(0f, 1f)
            val k = residual * (0.4f + 0.6f * dark) * (1f - (d / 10f).coerceIn(0f, 1f))
            yP[i] += (soft[i] - yP[i]) * k
        }
        // Sharpen: unsharp mask radius 2, only on real detail (above a small threshold).
        System.arraycopy(yP, 0, soft, 0, n)
        boxBlur(soft, w, h, 2)
        for (i in 0 until n) {
            val detail = yP[i] - soft[i]
            val a = abs(detail)
            if (a > 1.5f) yP[i] += 0.7f * (if (detail > 0) a - 1.5f else -(a - 1.5f))
        }
        onProgress(0.95f)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val yy = yP[i]
                val r = (yy + cr[i]).roundToInt().coerceIn(0, 255)
                val b = (yy + cb[i]).roundToInt().coerceIn(0, 255)
                val g = ((yy - 0.299f * r - 0.114f * b) / 0.587f).roundToInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        onProgress(1f)
        out
    }

    /** Separable box blur of radius [r], two passes, in place. */
    private suspend fun boxBlur(p: FloatArray, w: Int, h: Int, r: Int) = coroutineScope {
        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        repeat(2) {
            (0 until parts).map { part ->
                async(Dispatchers.Default) {
                    val tmp = FloatArray(w)
                    for (y in part * h / parts until (part + 1) * h / parts) {
                        val o = y * w
                        var s = 0f
                        for (x in -r..r) s += p[o + x.coerceIn(0, w - 1)]
                        for (x in 0 until w) {
                            tmp[x] = s / (2 * r + 1)
                            s += p[o + (x + r + 1).coerceAtMost(w - 1)] - p[o + (x - r).coerceAtLeast(0)]
                        }
                        System.arraycopy(tmp, 0, p, o, w)
                    }
                }
            }.awaitAll()
            (0 until parts).map { part ->
                async(Dispatchers.Default) {
                    val tmp = FloatArray(h)
                    // Columns in blocks of 8 would be faster; plain columns keep it simple.
                    for (x in part * w / parts until (part + 1) * w / parts) {
                        var s = 0f
                        for (y in -r..r) s += p[y.coerceIn(0, h - 1) * w + x]
                        for (y in 0 until h) {
                            tmp[y] = s / (2 * r + 1)
                            s += p[(y + r + 1).coerceAtMost(h - 1) * w + x] - p[(y - r).coerceAtLeast(0) * w + x]
                        }
                        for (y in 0 until h) p[y * w + x] = tmp[y]
                    }
                }
            }.awaitAll()
        }
    }
}
