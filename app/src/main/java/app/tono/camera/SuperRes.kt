package app.tono.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Multi-frame high resolution, the idea behind Pixel's Super Res Zoom: your hand moves a little
 * between frames, so each frame samples the scene at slightly different sub-pixel positions.
 * We measure each frame's shift to a fraction of a pixel and drop its pixels onto a grid twice as
 * fine (four times the pixels), then sharpen lightly. Frames stay compressed and are decoded one
 * band at a time, so memory stays modest even at ~50 MP.
 */
object SuperRes {
    // Tuning lives in Tuning.superRes; these read the current values.
    val FRAMES get() = Tuning.superRes.frames
    val SCALE get() = Tuning.superRes.scale
    /** About 25 MP from 12.5 MP frames: half the pixels of the 2x grid. */
    val MID_SCALE get() = Tuning.superRes.midScale
    val MID_FRAMES get() = Tuning.superRes.midFrames
    private const val BAND = 256 // output rows per band

    /** Sub-pixel shift (dx, dy) of [frame] relative to [ref], in input pixels. */
    private fun measureShift(ref: IntArray, frame: IntArray, w: Int, h: Int): Pair<Float, Float> {
        // Coarse: whole-pixel search on 1/4 scale, then whole-pixel at full scale on a centre crop,
        // then a parabola through the neighbours for the fraction.
        val q = 4
        val rq = shrink(ref, w, h, q); val fq = shrink(frame, w, h, q)
        val (cx, cy) = search(rq, fq, w / q, h / q, 0, 0, 6, 1)
        val (ix, iy) = search(ref, frame, w, h, cx * q, cy * q, 3, 2)
        fun cost(dx: Int, dy: Int) = sad(ref, frame, w, h, dx, dy, 2).toDouble()
        val c0 = cost(ix, iy)
        val fx = parabola(cost(ix - 1, iy), c0, cost(ix + 1, iy))
        val fy = parabola(cost(ix, iy - 1), c0, cost(ix, iy + 1))
        return (ix + fx).toFloat() to (iy + fy).toFloat()
    }

    private fun parabola(a: Double, b: Double, c: Double): Double {
        val d = a - 2 * b + c
        return if (d <= 0) 0.0 else (0.5 * (a - c) / d).coerceIn(-0.5, 0.5)
    }

    private fun shrink(px: IntArray, w: Int, h: Int, f: Int): IntArray {
        val ow = w / f; val oh = h / f
        val out = IntArray(ow * oh)
        for (oy in 0 until oh) for (ox in 0 until ow) {
            var s = 0
            for (yy in 0 until f) { val r = (oy * f + yy) * w + ox * f; for (xx in 0 until f) s += px[r + xx] }
            out[oy * ow + ox] = s / (f * f)
        }
        return out
    }

    /** Mean absolute difference over the central region for shift (dx, dy). */
    private fun sad(ref: IntArray, img: IntArray, w: Int, h: Int, dx: Int, dy: Int, step: Int): Long {
        val x0 = w / 4; val x1 = w * 3 / 4; val y0 = h / 4; val y1 = h * 3 / 4
        var s = 0L
        var y = y0
        while (y < y1) {
            val sy = (y + dy).coerceIn(0, h - 1)
            var x = x0
            while (x < x1) {
                s += abs(ref[y * w + x] - img[sy * w + (x + dx).coerceIn(0, w - 1)])
                x += step
            }
            y += step
        }
        return s
    }

    private fun search(ref: IntArray, img: IntArray, w: Int, h: Int, gx: Int, gy: Int, r: Int, step: Int): Pair<Int, Int> {
        var best = Long.MAX_VALUE; var bx = gx; var by = gy
        for (dy in gy - r..gy + r) for (dx in gx - r..gx + r) {
            val s = sad(ref, img, w, h, dx, dy, step)
            if (s < best) { best = s; bx = dx; by = dy }
        }
        return bx to by
    }

    /** Green channel of a whole frame, for alignment. */
    private fun green(jpeg: ByteArray): Triple<IntArray, Int, Int> {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: error("Could not decode frame")
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        for (i in px.indices) px[i] = (px[i] shr 8) and 0xFF
        return Triple(px, w, h)
    }

    /** Merges [frames] (same-size JPEGs) into one picture [SCALE] times larger each way. */
    suspend fun merge(frames: List<ByteArray>, scale: Float = SCALE.toFloat(), onProgress: (Float) -> Unit = {}): Bitmap = withContext(Dispatchers.Default) {
        val tp = Tuning.superRes
        val SCALE = scale
        val (ref, w, h) = green(frames[0])
        val shifts = ArrayList<Pair<Float, Float>>()
        shifts.add(0f to 0f)
        for (i in 1 until frames.size) {
            val (g, fw, fh) = green(frames[i])
            shifts.add(if (fw == w && fh == h) measureShift(ref, g, w, h) else Float.NaN to Float.NaN)
            onProgress(0.4f * i / (frames.size - 1))
        }
        android.util.Log.i("TonoSuperRes", "shifts $shifts")
        // Frames whose shift couldn't be measured, or that moved too far, are left out.
        val usable = frames.indices.filter { i ->
            val (dx, dy) = shifts[i]
            !dx.isNaN() && abs(dx) < w * tp.maxShiftFraction && abs(dy) < h * tp.maxShiftFraction
        }

        val ow = (w * SCALE).roundToInt(); val oh = (h * SCALE).roundToInt()
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val decoders = usable.map { BitmapRegionDecoder.newInstance(frames[it], 0, frames[it].size) }
        try {
            val bands = (oh + BAND - 1) / BAND
            for (band in 0 until bands) {
                val oy0 = band * BAND
                val oy1 = minOf(oh, oy0 + BAND)
                val bh = oy1 - oy0
                val accR = FloatArray(ow * bh); val accG = FloatArray(ow * bh); val accB = FloatArray(ow * bh)
                val accW = FloatArray(ow * bh)
                for ((k, fi) in usable.withIndex()) {
                    val (dx, dy) = shifts[fi]
                    // Input rows that land in this band (scene y = input y - dy).
                    val iy0 = (floor(oy0.toFloat() / SCALE + dy).toInt() - 2).coerceIn(0, h - 1)
                    val iy1 = (floor(oy1.toFloat() / SCALE + dy).toInt() + 2).coerceIn(iy0 + 1, h)
                    val region = decoders[k].decodeRegion(Rect(0, iy0, w, iy1), null) ?: continue
                    val rh = region.height
                    val px = IntArray(w * rh)
                    region.getPixels(px, 0, w, 0, 0, w, rh)
                    region.recycle()
                    // Splat each input pixel bilinearly at its true scene position on the fine grid.
                    coroutineScope {
                        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
                        // Split by output columns so threads never write the same cell.
                        (0 until parts).map { p ->
                            async {
                                val ox0 = p * ow / parts
                                val ox1 = (p + 1) * ow / parts
                                for (ry in 0 until rh) {
                                    val fy = ((iy0 + ry - dy) * SCALE + (SCALE - 1) / 2f) - oy0
                                    val y0 = floor(fy).toInt()
                                    val ty = fy - y0
                                    if (y0 < -1 || y0 >= bh) continue
                                    for (x in 0 until w) {
                                        val fx = (x - dx) * SCALE + (SCALE - 1) / 2f
                                        val x0 = floor(fx).toInt()
                                        if (x0 + 1 < ox0 || x0 >= ox1) continue
                                        val tx = fx - x0
                                        val c = px[ry * w + x]
                                        val r = ((c shr 16) and 0xFF).toFloat()
                                        val g = ((c shr 8) and 0xFF).toFloat()
                                        val b = (c and 0xFF).toFloat()
                                        for (j in 0..1) {
                                            val yy = y0 + j
                                            if (yy < 0 || yy >= bh) continue
                                            val wy = if (j == 0) 1 - ty else ty
                                            for (i in 0..1) {
                                                val xx = x0 + i
                                                if (xx < ox0 || xx >= ox1 || xx >= ow) continue
                                                val wgt = wy * (if (i == 0) 1 - tx else tx)
                                                val o = yy * ow + xx
                                                accR[o] += r * wgt; accG[o] += g * wgt; accB[o] += b * wgt
                                                accW[o] += wgt
                                            }
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
                // Normalise, light unsharp mask on brightness, write the band.
                val row = IntArray(ow)
                for (y in 0 until bh) {
                    for (x in 0 until ow) {
                        val o = y * ow + x
                        val wt = accW[o]
                        row[x] = if (wt > 1e-4f) {
                            val r = (accR[o] / wt).roundToInt().coerceIn(0, 255)
                            val g = (accG[o] / wt).roundToInt().coerceIn(0, 255)
                            val b = (accB[o] / wt).roundToInt().coerceIn(0, 255)
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        } else 0xFF000000.toInt()
                    }
                    out.setPixels(row, 0, ow, 0, oy0 + y, ow, 1)
                }
                onProgress(0.4f + 0.6f * (band + 1) / bands)
            }
        } finally {
            decoders.forEach { it.recycle() }
        }
        sharpen(out, tp.sharpenAmount)
        out
    }

    /** Gentle unsharp mask (radius 1 at the fine scale) to bring out the recovered detail. */
    internal suspend fun sharpen(bmp: Bitmap, amount: Float) = coroutineScope {
        val w = bmp.width; val h = bmp.height
        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + parts - 1) / parts
        (0 until parts).map { p ->
            async(Dispatchers.Default) {
                val y0 = p * rowsPer; val y1 = minOf(h, y0 + rowsPer)
                if (y0 >= y1) return@async
                val up = IntArray(w); val mid = IntArray(w); val dn = IntArray(w); val out = IntArray(w)
                for (y in y0 until y1) {
                    bmp.getPixels(up, 0, w, 0, (y - 1).coerceAtLeast(0), w, 1)
                    bmp.getPixels(mid, 0, w, 0, y, w, 1)
                    bmp.getPixels(dn, 0, w, 0, (y + 1).coerceAtMost(h - 1), w, 1)
                    for (x in 0 until w) {
                        val l = mid[(x - 1).coerceAtLeast(0)]; val r = mid[(x + 1).coerceAtMost(w - 1)]
                        var res = 0xFF shl 24
                        for (sh in intArrayOf(16, 8, 0)) {
                            val c = (mid[x] shr sh) and 0xFF
                            val blur = (((up[x] shr sh) and 0xFF) + ((dn[x] shr sh) and 0xFF) +
                                ((l shr sh) and 0xFF) + ((r shr sh) and 0xFF)) / 4f
                            val v = (c + amount * (c - blur)).roundToInt().coerceIn(0, 255)
                            res = res or (v shl sh)
                        }
                        out[x] = res
                    }
                    // Rows are written after reading neighbours of the next row from the
                    // original; a one-row lag is acceptable for a mild sharpen.
                    bmp.setPixels(out, 0, w, 0, y, w, 1)
                }
            }
        }.awaitAll()
    }
}
