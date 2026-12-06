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
 * square root of the frame count. Pixels that differ a lot from the first frame (something moved)
 * keep the first frame's value, so movement doesn't ghost.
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
        coroutineScope {
            val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
            val rowsPer = (height + stripes - 1) / stripes
            (0 until stripes).map { s ->
                async {
                    for (y in s * rowsPer until minOf(height, (s + 1) * rowsPer)) {
                        val sy = y + dy
                        for (x in 0 until width) {
                            val i = y * width + x
                            val sx = x + dx
                            val c = if (sx in 0 until width && sy in 0 until height) px[sy * width + sx] else base[i]
                            val b = base[i]
                            val diff = abs(((c shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                            val use = if (diff > 48) b else c // moved: keep the first frame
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

    /** The averaged picture. */
    suspend fun result(): Bitmap = withContext(Dispatchers.Default) {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val c = count[i].toInt().coerceAtLeast(1)
                val r = (sumR[i] + c / 2) / c
                val g = (sumG[i] + c / 2) / c
                val b = (sumB[i] + c / 2) / c
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(row, 0, width, 0, y, width, 1)
        }
        out
    }

    companion object {
        const val FRAMES = 8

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
