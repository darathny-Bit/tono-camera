package app.tono.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Our own night mode for phones that don't offer one to other apps: several handheld frames are
 * aligned (whole-frame shift, coarse to fine) and averaged, which cuts noise roughly by the
 * square root of the frame count. Motion is judged on 8x8 blocks of the smoothed picture (not
 * single noisy pixels), so noise is averaged away while a block where something really moved
 * keeps the first frame. A final edge-aware pass cleans up colour speckle and leftover grain.
 */
class NightStacker(private val width: Int, private val height: Int) {
    private val n = width * height
    private val sumR = ShortArray(n)
    private val sumG = ShortArray(n)
    private val sumB = ShortArray(n)
    private val count = ByteArray(n)
    private var ref: IntArray? = null
    private var refSmall: IntArray? = null
    private var refMid: IntArray? = null
    var frames = 0
        private set

    /** Adds one decoded frame (same size as the first). */
    suspend fun add(frame: Bitmap) = withContext(Dispatchers.Default) {
        require(frame.width == width && frame.height == height) { "Frame size changed" }
        val px = IntArray(n)
        frame.getPixels(px, 0, width, 0, 0, width, height)
        val small = luma(px, width, height, 8)
        val mid = luma(px, width, height, 2)
        var dx = 0
        var dy = 0
        val r = ref
        if (r == null) {
            ref = px; refSmall = small; refMid = mid
        } else {
            // Coarse search at 1/8 scale, then refine at 1/2 scale.
            val (cx, cy) = bestShift(refSmall!!, small, width / 8, height / 8, 0, 0, 5)
            val (fx, fy) = bestShift(refMid!!, mid, width / 2, height / 2, cx * 4, cy * 4, 3)
            dx = fx * 2; dy = fy * 2
        }
        val base = ref!!
        // Per 8x8 block: did the (aligned) picture change more than noise would explain?
        val sw = width / 8
        val sh = height / 8
        val rs = refSmall!!
        val movedTile = BooleanArray(sw * sh)
        if (r != null) {
            val bx = dx / 8
            val by = dy / 8
            for (ty in 0 until sh) for (tx in 0 until sw) {
                val sx = (tx + bx).coerceIn(0, sw - 1)
                val sy = (ty + by).coerceIn(0, sh - 1)
                val a = rs[ty * sw + tx]
                val d = abs(small[sy * sw + sx] - a)
                movedTile[ty * sw + tx] = d > 10 + a / 6
            }
        }
        coroutineScope {
            val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
            val rowsPer = (height + stripes - 1) / stripes
            (0 until stripes).map { s ->
                async {
                    for (y in s * rowsPer until minOf(height, (s + 1) * rowsPer)) {
                        val sy = y + dy
                        val ty = (y / 8).coerceAtMost(sh - 1)
                        for (x in 0 until width) {
                            val i = y * width + x
                            val sx = x + dx
                            val c = if (sx in 0 until width && sy in 0 until height) px[sy * width + sx] else base[i]
                            val b = base[i]
                            val moved = r != null && movedTile[ty * sw + (x / 8).coerceAtMost(sw - 1)]
                            val use = if (moved) b else c // moved: keep the first frame
                            sumR[i] = (sumR[i] + ((use shr 16) and 0xFF)).toShort()
                            sumG[i] = (sumG[i] + ((use shr 8) and 0xFF)).toShort()
                            sumB[i] = (sumB[i] + (use and 0xFF)).toShort()
                            count[i] = (count[i] + 1).toByte()
                        }
                    }
                }
            }.awaitAll()
        }
        frames++
    }

    /** The averaged picture, with a final clean-up of colour speckle and grain. */
    suspend fun result(): Bitmap = withContext(Dispatchers.Default) {
        ref = null; refSmall = null; refMid = null // free memory before the big buffers
        // Average into Y / Cb / Cr planes.
        val yP = FloatArray(n); val cb = FloatArray(n); val cr = FloatArray(n)
        for (i in 0 until n) {
            val c = count[i].toInt().coerceAtLeast(1).toFloat()
            val r = sumR[i] / c; val g = sumG[i] / c; val b = sumB[i] / c
            yP[i] = 0.299f * r + 0.587f * g + 0.114f * b
            cb[i] = b - yP[i]
            cr[i] = r - yP[i]
        }
        // Colour noise is the ugly part at night: smooth chroma strongly (it carries little detail).
        boxBlur(cb, width, height, 4)
        boxBlur(cr, width, height, 4)
        // Brightness: blend toward a light blur only where it's flat, so edges stay sharp.
        val ySoft = yP.copyOf()
        boxBlur(ySoft, width, height, 1)
        val strength = (1.0f / kotlin.math.sqrt(frames.toFloat())).coerceIn(0.25f, 1f)
        for (i in 0 until n) {
            val d = abs(yP[i] - ySoft[i])
            val dark = 1f - (ySoft[i] / 255f).coerceIn(0f, 1f)
            val w = strength * dark * (1f - (d / 12f).coerceIn(0f, 1f))
            yP[i] += (ySoft[i] - yP[i]) * w
        }
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val yy = yP[i]
                val r = (yy + cr[i]).toInt().coerceIn(0, 255)
                val b = (yy + cb[i]).toInt().coerceIn(0, 255)
                val g = ((yy - 0.299f * r - 0.114f * b) / 0.587f).toInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(row, 0, width, 0, y, width, 1)
        }
        out
    }

    companion object {
        const val FRAMES = 12

        /** Separable box blur of radius [r], in place (two passes approximate a gentle Gaussian). */
        private fun boxBlur(p: FloatArray, w: Int, h: Int, r: Int) {
            if (r <= 0) return
            val tmp = FloatArray(maxOf(w, h))
            repeat(2) {
                for (y in 0 until h) {
                    val o = y * w
                    var s = 0f
                    for (x in -r..r) s += p[o + x.coerceIn(0, w - 1)]
                    for (x in 0 until w) {
                        tmp[x] = s / (2 * r + 1)
                        s += p[o + (x + r + 1).coerceAtMost(w - 1)] - p[o + (x - r).coerceAtLeast(0)]
                    }
                    System.arraycopy(tmp, 0, p, o, w)
                }
                for (x in 0 until w) {
                    var s = 0f
                    for (y in -r..r) s += p[y.coerceIn(0, h - 1) * w + x]
                    for (y in 0 until h) {
                        tmp[y] = s / (2 * r + 1)
                        s += p[(y + r + 1).coerceAtMost(h - 1) * w + x] - p[(y - r).coerceAtLeast(0) * w + x]
                    }
                    for (y in 0 until h) p[y * w + x] = tmp[y]
                }
            }
        }

        fun decode(jpeg: ByteArray): Bitmap =
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: error("Could not decode frame")

        /** Box-downscaled green channel, a good stand-in for brightness. */
        private fun luma(px: IntArray, w: Int, h: Int, f: Int): IntArray {
            val ow = w / f
            val oh = h / f
            val out = IntArray(ow * oh)
            for (oy in 0 until oh) for (ox in 0 until ow) {
                var s = 0
                for (yy in 0 until f) {
                    val row = (oy * f + yy) * w + ox * f
                    for (xx in 0 until f) s += (px[row + xx] shr 8) and 0xFF
                }
                out[oy * ow + ox] = s / (f * f)
            }
            return out
        }

        /** Integer shift (around a guess) that best lines [img] up with [ref], by mean abs difference. */
        private fun bestShift(ref: IntArray, img: IntArray, w: Int, h: Int, gx: Int, gy: Int, radius: Int): Pair<Int, Int> {
            var best = Long.MAX_VALUE
            var bx = gx
            var by = gy
            val margin = radius + maxOf(abs(gx), abs(gy)) + 1
            val step = if (w * h > 200_000) 2 else 1
            for (dy in gy - radius..gy + radius) for (dx in gx - radius..gx + radius) {
                var s = 0L
                var y = margin
                while (y < h - margin) {
                    var x = margin
                    val sy = y + dy
                    while (x < w - margin) {
                        s += abs(ref[y * w + x] - img[sy * w + x + dx])
                        x += step
                    }
                    y += step
                }
                if (s < best) { best = s; bx = dx; by = dy }
            }
            return bx to by
        }
    }
}
