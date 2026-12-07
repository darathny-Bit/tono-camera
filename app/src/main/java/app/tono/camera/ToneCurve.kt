package app.tono.camera

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.pow

/**
 * The tone curve every Photo shot gets (film recipes and flash have their own), with its
 * strength on a slider in the quick settings ("Curve", Darath 2026-12-07).
 *
 * Darath found the first version washed out ("the shadows are whitened... make it moody"). RAW
 * develops flat and the merge's exposure fusion lifts shadows, and a gentle S round 0.45 with black
 * pinned at zero couldn't undo that. So now:
 *
 * - a black point: the darkest 0.3% of the picture is set to black (at most 7% of the range), so
 *   lifted, milky blacks go;
 * - a steeper S round 0.5: shadows sink (0.2 -> about 0.13 at the default), highlights brighten a
 *   little, mid-grey barely moves;
 * - colour follows the brightness a little, so deep shadows stay rich, not grey.
 *
 * Pure maths except [applyBitmap]; strength 0 = off, 1 = strongest.
 */
object ToneCurve {
    /** Default slider position (0..100). */
    const val DEFAULT_PERCENT = 60

    /** Darkest share of pixels that becomes black. */
    private const val BLACK_SHARE = 0.003f
    /** The black point never takes more than this of the range (0..1). */
    private const val MAX_BLACK = 0.07f

    /** S-curve on 0..1 brightness: a blend of the input with a normalised sigmoid round [pivot]. */
    fun s(x: Float, strength: Float, steep: Float = 7f, pivot: Float = 0.5f): Float {
        if (strength <= 0f) return x
        val v = x.coerceIn(0f, 1f)
        fun sig(t: Float) = 1f / (1f + exp(-steep * (t - pivot)))
        val lo = sig(0f); val hi = sig(1f)
        val c = (sig(v) - lo) / (hi - lo)
        return v + strength.coerceAtMost(1f) * (c - v)
    }

    /** Black point (0..1) from a 256-bin brightness histogram, scaled by [strength]. */
    fun blackPoint(hist: IntArray, total: Long, strength: Float): Float {
        if (strength <= 0f || total <= 0) return 0f
        val want = (total * BLACK_SHARE).toLong()
        var acc = 0L; var bin = 0
        while (bin < 255 && acc + hist[bin] <= want) { acc += hist[bin]; bin++ }
        return (bin / 255f).coerceAtMost(MAX_BLACK) * strength.coerceAtMost(1f)
    }

    /** The whole mapping: black point, then the S. */
    fun map(x: Float, strength: Float, black: Float): Float {
        val v = if (black > 0f) ((x - black) / (1f - black)).coerceIn(0f, 1f) else x
        return s(v, strength)
    }

    /** In place on Y (0..255) and the colour differences. */
    fun applyYcc(y: FloatArray, cb: FloatArray, cr: FloatArray, strength: Float) {
        if (strength <= 0f) return
        val hist = IntArray(256)
        var i = 0
        while (i < y.size) { hist[y[i].toInt().coerceIn(0, 255)]++; i += 3 }
        val black = blackPoint(hist, ((y.size + 2) / 3).toLong(), strength)
        val lut = FloatArray(257) { map(it / 256f, strength, black) }
        for (k in y.indices) {
            val l = y[k] / 255f
            if (l <= 0.001f) { y[k] = 0f; cb[k] = 0f; cr[k] = 0f; continue }
            val p = l.coerceIn(0f, 1f) * 256f
            val j = p.toInt().coerceAtMost(255); val t = p - j
            val l2 = lut[j] + (lut[j + 1] - lut[j]) * t
            y[k] = l2 * 255f
            val f = (l2 / l).pow(0.5f).coerceIn(0.5f, 1.6f)
            cb[k] *= f; cr[k] *= f
        }
    }

    /** The same on an ARGB bitmap (25/50 MP, which skip the YCbCr finish), a row at a time. */
    fun applyBitmap(bmp: Bitmap, strength: Float) {
        if (strength <= 0f) return
        val w = bmp.width; val h = bmp.height; val row = IntArray(w)
        val hist = IntArray(256); var total = 0L
        var yy = 0
        while (yy < h) {
            bmp.getPixels(row, 0, w, 0, yy, w, 1)
            var x = 0
            while (x < w) { hist[luma(row[x]).toInt().coerceIn(0, 255)]++; total++; x += 4 }
            yy += 4
        }
        val black = blackPoint(hist, total, strength)
        val lut = FloatArray(256) { map(it / 255f, strength, black) * 255f }
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val r = ((c shr 16) and 255).toFloat(); val g = ((c shr 8) and 255).toFloat(); val b = (c and 255).toFloat()
                val l = luma(c)
                if (l < 0.5f) { row[x] = c and (0xFF shl 24); continue }
                val j = l.toInt().coerceIn(0, 254)
                val l2 = lut[j] + (lut[j + 1] - lut[j]) * (l - j)
                val f = (l2 / l).pow(0.5f).coerceIn(0.5f, 1.6f)
                fun ch(v: Float) = (l2 + (v - l) * f).coerceIn(0f, 255f).toInt()
                row[x] = (c and (0xFF shl 24)) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun luma(c: Int) = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
}
