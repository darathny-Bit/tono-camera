package qa.iq

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A synthetic test scene and handheld-style bursts of it, so the merge code can be scored
 * against a known clean answer. Values are linear-ish 0..1 floats per channel.
 *
 * Layout (fractions of width/height):
 *  - left third: flat grey patches (noise), 6 colour patches (colour accuracy)
 *  - middle: Siemens star (resolution, aliasing)
 *  - right: a slanted black/white edge (sharpness) and a dark-to-light gradient (dynamic range)
 */
class TestScene(val w: Int, val h: Int) {
    val r = FloatArray(w * h); val g = FloatArray(w * h); val b = FloatArray(w * h)

    data class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    val greys = listOf(0.08f, 0.18f, 0.40f, 0.75f)
    val greyBoxes = greys.indices.map { i -> Box((0.04 * w).toInt(), ((0.06 + i * 0.11) * h).toInt(), (0.14 * w).toInt(), ((0.14 + i * 0.11) * h).toInt()) }
    val colours = listOf(
        floatArrayOf(0.45f, 0.30f, 0.24f), floatArrayOf(0.70f, 0.15f, 0.15f), floatArrayOf(0.20f, 0.45f, 0.20f),
        floatArrayOf(0.20f, 0.28f, 0.55f), floatArrayOf(0.80f, 0.65f, 0.15f), floatArrayOf(0.12f, 0.45f, 0.50f),
    )
    val colourBoxes = colours.indices.map { i -> Box((0.18 * w).toInt(), ((0.06 + i * 0.075) * h).toInt(), (0.28 * w).toInt(), ((0.115 + i * 0.075) * h).toInt()) }
    val starCx = (0.52 * w).toInt(); val starCy = (0.45 * h).toInt(); val starR = (0.2 * minOf(w, h)).toInt()
    val edgeBox = Box((0.74 * w).toInt(), (0.08 * h).toInt(), (0.94 * w).toInt(), (0.42 * h).toInt())
    val gradBox = Box((0.72 * w).toInt(), (0.55 * h).toInt(), (0.96 * w).toInt(), (0.70 * h).toInt())

    init {
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var c = floatArrayOf(0.30f, 0.30f, 0.30f)
            greyBoxes.forEachIndexed { k, bx -> if (inBox(x, y, bx)) c = floatArrayOf(greys[k], greys[k], greys[k]) }
            colourBoxes.forEachIndexed { k, bx -> if (inBox(x, y, bx)) c = colours[k] }
            val dx = x - starCx; val dy = y - starCy
            if (hypot(dx.toDouble(), dy.toDouble()) < starR) {
                val v = if (sin(36 * atan2(dy.toDouble(), dx.toDouble())) > 0) 0.85f else 0.05f
                c = floatArrayOf(v, v, v)
            }
            if (inBox(x, y, edgeBox)) {
                // Edge tilted about 5 degrees, the usual slanted-edge setup
                val side = (x - (edgeBox.x0 + edgeBox.x1) / 2) - (y - edgeBox.y0) * 0.087
                val v = if (side > 0) 0.85f else 0.05f
                c = floatArrayOf(v, v, v)
            }
            if (inBox(x, y, gradBox)) {
                val t = (x - gradBox.x0).toFloat() / (gradBox.x1 - gradBox.x0)
                val v = (0.002 * Math.pow(500.0, t.toDouble())).toFloat().coerceAtMost(1f) // about 9 stops
                c = floatArrayOf(v, v, v)
            }
            r[i] = c[0]; g[i] = c[1]; b[i] = c[2]
        }
    }

    fun inBox(x: Int, y: Int, bx: Box) = x in bx.x0 until bx.x1 && y in bx.y0 until bx.y1

    /**
     * One handheld frame: shifted by (sx, sy) pixels (sub-pixel, bilinear), scaled by [exposure],
     * with shot + read noise, gamma-encoded and JPEG-compressed like the phone's output.
     * [moving] paints a bright square that moves between frames, to check ghosting.
     */
    fun frame(sx: Float, sy: Float, exposure: Float, shotNoise: Float, readNoise: Float, rnd: Random, moving: Box? = null,
              rotDeg: Float = 0f, blurPx: Float = 0f): ByteArray {
        val ca = kotlin.math.cos(Math.toRadians(rotDeg.toDouble())).toFloat(); val sa = kotlin.math.sin(Math.toRadians(rotDeg.toDouble())).toFloat()
        val cx = w / 2f; val cy = h / 2f
        // Motion blur: average samples along a horizontal streak of blurPx pixels.
        val taps = if (blurPx > 0f) maxOf(2, kotlin.math.ceil(blurPx * 2).toInt()) else 1
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var cr = 0f; var cg = 0f; var cb = 0f
            for (k in 0 until taps) {
                val bx = if (taps == 1) 0f else blurPx * (k / (taps - 1f) - 0.5f)
                val fx = cx + (x - cx) * ca - (y - cy) * sa + sx + bx; val fy = cy + (x - cx) * sa + (y - cy) * ca + sy
                val x0 = floor(fx).toInt().coerceIn(0, w - 2); val y0 = floor(fy).toInt().coerceIn(0, h - 2)
                val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
                fun s(a: FloatArray): Float {
                    val i = y0 * w + x0
                    return (a[i] * (1 - ax) + a[i + 1] * ax) * (1 - ay) + (a[i + w] * (1 - ax) + a[i + w + 1] * ax) * ay
                }
                cr += s(r); cg += s(g); cb += s(b)
            }
            cr /= taps; cg /= taps; cb /= taps
            if (moving != null && inBox(x, y, moving)) { cr = 0.95f; cg = 0.9f; cb = 0.2f }
            fun noisy(v: Float): Int {
                val e = v * exposure
                val sigma = sqrt(shotNoise * shotNoise * e + readNoise * readNoise)
                val n = (e + sigma * gauss(rnd)).coerceIn(0f, 1f)
                return (encode(n) * 255f + 0.5f).toInt().coerceIn(0, 255)
            }
            px[y * w + x] = (0xFF shl 24) or (noisy(cr) shl 16) or (noisy(cg) shl 8) or noisy(cb)
        }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it); bmp.recycle() }.toByteArray()
    }

    /** The clean scene at a given exposure, gamma-encoded, for reference. */
    fun clean(exposure: Float, scale: Int = 1): Bitmap {
        val ow = w * scale; val oh = h * scale
        val px = IntArray(ow * oh)
        for (y in 0 until oh) for (x in 0 until ow) {
            val i = (y / scale) * w + (x / scale)
            fun e(v: Float) = (encode((v * exposure).coerceIn(0f, 1f)) * 255f + 0.5f).toInt()
            px[y * ow + x] = (0xFF shl 24) or (e(r[i]) shl 16) or (e(g[i]) shl 8) or e(b[i])
        }
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    companion object {
        fun encode(v: Float): Float = if (v <= 0.0031308f) 12.92f * v else (1.055 * Math.pow(v.toDouble(), 1 / 2.4) - 0.055).toFloat()
        fun gauss(rnd: Random): Float {
            val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble()
            return (sqrt(-2 * kotlin.math.ln(u1)) * cos(2 * PI * u2)).toFloat()
        }
        /** Handheld-like jitter: a slow drift plus small tremor, in pixels. */
        fun handShake(n: Int, rnd: Random, amp: Float = 3f): List<Pair<Float, Float>> =
            (0 until n).map { i -> Pair(amp * sin(i * 0.7f) + rnd.nextFloat() - 0.5f, amp * 0.6f * cos(i * 0.5f) + rnd.nextFloat() - 0.5f) }
    }
}
