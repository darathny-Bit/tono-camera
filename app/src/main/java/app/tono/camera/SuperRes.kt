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

    /** Gradient energy of the centre of a frame, from a half-size decode: handshake blur lowers it. */
    private fun sharpnessOf(jpeg: ByteArray): Double {
        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return 0.0
        val w = bmp.width; val h = bmp.height
        val x0 = w / 4; val y0 = h / 4; val cw = w / 2; val ch = h / 2
        val px = IntArray(cw * ch)
        bmp.getPixels(px, 0, cw, x0, y0, cw, ch)
        bmp.recycle()
        var s = 0.0
        for (y in 1 until ch) for (x in 1 until cw) {
            val c = (px[y * cw + x] shr 8) and 0xFF
            val dx = c - ((px[y * cw + x - 1] shr 8) and 0xFF); val dy = c - ((px[(y - 1) * cw + x] shr 8) and 0xFF)
            s += (dx * dx + dy * dy).toDouble()
        }
        return s
    }

    /** Local shifts on a grid of tiles (handheld frames also turn a little), refined around the global shift. */
    private class ShiftField(val gx: Int, val gy: Int, val dx: FloatArray, val dy: FloatArray, val w: Int, val h: Int) {
        val minDy = dy.minOrNull() ?: 0f
        val maxDy = dy.maxOrNull() ?: 0f
        val minDx = dx.minOrNull() ?: 0f
        val maxDx = dx.maxOrNull() ?: 0f
        /** Bilinear between tile centres. */
        fun at(x: Int, y: Int, out: FloatArray) {
            val fx = (x.toFloat() / w * gx - 0.5f).coerceIn(0f, gx - 1f)
            val fy = (y.toFloat() / h * gy - 0.5f).coerceIn(0f, gy - 1f)
            val x0 = fx.toInt().coerceAtMost(gx - 1); val y0 = fy.toInt().coerceAtMost(gy - 1)
            val x1 = minOf(x0 + 1, gx - 1); val y1 = minOf(y0 + 1, gy - 1)
            val tx = fx - x0; val ty = fy - y0
            val i00 = y0 * gx + x0; val i01 = y0 * gx + x1; val i10 = y1 * gx + x0; val i11 = y1 * gx + x1
            out[0] = (dx[i00] * (1 - tx) + dx[i01] * tx) * (1 - ty) + (dx[i10] * (1 - tx) + dx[i11] * tx) * ty
            out[1] = (dy[i00] * (1 - tx) + dy[i01] * tx) * (1 - ty) + (dy[i10] * (1 - tx) + dy[i11] * tx) * ty
        }
    }

    private fun tileSad(ref: IntArray, img: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int): Long {
        var s = 0L
        var y = y0
        while (y < y1) {
            val sy = (y + dy).coerceIn(0, h - 1)
            var x = x0
            while (x < x1) { s += abs(ref[y * w + x] - img[sy * w + (x + dx).coerceIn(0, w - 1)]); x += 2 }
            y += 2
        }
        return s
    }

    private fun shiftField(ref: IntArray, img: IntArray, w: Int, h: Int, gdx: Float, gdy: Float): ShiftField {
        val gx = Tuning.superRes.tilesX; val gy = Tuning.superRes.tilesY
        val dx = FloatArray(gx * gy); val dy = FloatArray(gx * gy)
        val ix = gdx.roundToInt(); val iy = gdy.roundToInt()
        for (ty in 0 until gy) for (tx in 0 until gx) {
            val tw = w / gx; val th = h / gy
            val x0 = tx * tw + tw / 5; val x1 = (tx + 1) * tw - tw / 5
            val y0 = ty * th + th / 5; val y1 = (ty + 1) * th - th / 5
            var best = Long.MAX_VALUE; var bx = ix; var by = iy
            for (sy in iy - 3..iy + 3) for (sx in ix - 3..ix + 3) {
                val c = tileSad(ref, img, w, h, x0, y0, x1, y1, sx, sy)
                if (c < best) { best = c; bx = sx; by = sy }
            }
            fun c(a: Int, b: Int) = tileSad(ref, img, w, h, x0, y0, x1, y1, a, b).toDouble()
            val c0 = best.toDouble()
            val fx = bx + parabola(c(bx - 1, by), c0, c(bx + 1, by))
            val fy = by + parabola(c(bx, by - 1), c0, c(bx, by + 1))
            // Flat tiles (sky, walls) can't be measured: keep the global shift there.
            val flat = c(bx + 2, by) - c0 < c0 * 0.02 && c(bx, by + 2) - c0 < c0 * 0.02
            val t = ty * gx + tx
            if (flat || abs(fx - gdx) > 2.5 || abs(fy - gdy) > 2.5) { dx[t] = gdx; dy[t] = gdy } else { dx[t] = fx.toFloat(); dy[t] = fy.toFloat() }
        }
        return ShiftField(gx, gy, dx, dy, w, h)
    }

    /** What the last merge did, for the settings screen. */
    @Volatile var lastReport = "not used yet"

    /** Merges [frames] (same-size JPEGs) into one picture [SCALE] times larger each way. */
    suspend fun merge(frames: List<ByteArray>, scale: Float = SCALE.toFloat(), onProgress: (Float) -> Unit = {}): Bitmap = withContext(Dispatchers.Default) {
        val tp = Tuning.superRes
        val SCALE = scale
        // Reference: the sharpest frame (the first is often shaken by the shutter press); badly
        // shaken frames are left out, since every blurred frame softens the merged picture.
        val sharp = frames.map { sharpnessOf(it) }
        val best = sharp.maxOrNull() ?: 0.0
        val refIdx = sharp.indexOf(best).coerceAtLeast(0)
        val (ref, w, h) = green(frames[refIdx])
        val fields = arrayOfNulls<ShiftField>(frames.size)
        val usable = ArrayList<Int>()
        usable.add(refIdx)
        fields[refIdx] = ShiftField(1, 1, floatArrayOf(0f), floatArrayOf(0f), w, h)
        val others = frames.indices.filter { it != refIdx }
        for ((k, i) in others.withIndex()) {
            if (sharp[i] < best * tp.minSharpness) continue
            val (g, fw, fh) = green(frames[i])
            if (fw != w || fh != h) continue
            val (dx, dy) = measureShift(ref, g, w, h)
            if (dx.isNaN() || abs(dx) >= w * tp.maxShiftFraction || abs(dy) >= h * tp.maxShiftFraction) continue
            fields[i] = shiftField(ref, g, w, h, dx, dy)
            usable.add(i)
            onProgress(0.4f * (k + 1) / others.size.coerceAtLeast(1))
        }
        val sharpTxt = sharp.joinToString(",") { "%.2f".format(it / best.coerceAtLeast(1e-9)) }
        lastReport = "${usable.size} of ${frames.size} frames used (ref ${refIdx + 1}; sharpness $sharpTxt)"
        android.util.Log.i("TonoSuperRes", lastReport)
        // Reference green, compact, for the per-pixel motion check.
        val refG = ByteArray(w * h) { ref[it].toByte() }

        val ow = (w * SCALE).roundToInt(); val oh = (h * SCALE).roundToInt()
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val decoders = usable.map { BitmapRegionDecoder.newInstance(frames[it], 0, frames[it].size) }
        val robust = tp.robustness
        try {
            val bands = (oh + BAND - 1) / BAND
            for (band in 0 until bands) {
                val oy0 = band * BAND
                val oy1 = minOf(oh, oy0 + BAND)
                val bh = oy1 - oy0
                val accR = FloatArray(ow * bh); val accG = FloatArray(ow * bh); val accB = FloatArray(ow * bh)
                val accW = FloatArray(ow * bh)
                for ((k, fi) in usable.withIndex()) {
                    val field = fields[fi]!!
                    val isRef = fi == refIdx
                    // Input rows that land in this band (scene y = input y - dy).
                    val iy0 = (floor(oy0.toFloat() / SCALE + field.minDy).toInt() - 3).coerceIn(0, h - 1)
                    val iy1 = (floor(oy1.toFloat() / SCALE + field.maxDy).toInt() + 3).coerceIn(iy0 + 1, h)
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
                                val sh = FloatArray(2)
                                // Input columns that can land in this part's output columns.
                                val xs = (floor(ox0 / SCALE + field.minDx).toInt() - 3).coerceIn(0, w)
                                val xe = (floor(ox1 / SCALE + field.maxDx).toInt() + 3).coerceIn(xs, w)
                                for (ry in 0 until rh) {
                                    val iy = iy0 + ry
                                    for (x in xs until xe) {
                                        field.at(x, iy, sh)
                                        val dx = sh[0]; val dy = sh[1]
                                        val fx = (x - dx) * SCALE + (SCALE - 1) / 2f
                                        val x0 = floor(fx).toInt()
                                        if (x0 + 1 < ox0 || x0 >= ox1) continue
                                        val fy = ((iy - dy) * SCALE + (SCALE - 1) / 2f) - oy0
                                        val y0 = floor(fy).toInt()
                                        if (y0 < -1 || y0 >= bh) continue
                                        val tx = fx - x0
                                        val ty = fy - y0
                                        val c = px[ry * w + x]
                                        val r = ((c shr 16) and 0xFF).toFloat()
                                        val g = ((c shr 8) and 0xFF).toFloat()
                                        val b = (c and 0xFF).toFloat()
                                        // Motion check against the reference at the same scene point:
                                        // moving leaves, people and parallax come from the reference only.
                                        var rw = 1f
                                        if (robust && !isRef) {
                                            val sx = (x - dx).roundToInt().coerceIn(1, w - 2)
                                            val sy = (iy - dy).roundToInt().coerceIn(1, h - 2)
                                            val o = sy * w + sx
                                            val rc = refG[o].toInt() and 0xFF
                                            val grad = abs((refG[o + 1].toInt() and 0xFF) - (refG[o - 1].toInt() and 0xFF)) +
                                                abs((refG[o + w].toInt() and 0xFF) - (refG[o - w].toInt() and 0xFF))
                                            val t1 = tp.robustBase + tp.robustGrad * grad
                                            val d = abs(g - rc)
                                            rw = ((2.5f * t1 - d) / (1.5f * t1)).coerceIn(0f, 1f)
                                            if (rw == 0f) continue
                                        }
                                        for (j in 0..1) {
                                            val yy = y0 + j
                                            if (yy < 0 || yy >= bh) continue
                                            val wy = if (j == 0) 1 - ty else ty
                                            for (i in 0..1) {
                                                val xx = x0 + i
                                                if (xx < ox0 || xx >= ox1 || xx >= ow) continue
                                                val wgt = wy * (if (i == 0) 1 - tx else tx) * rw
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
