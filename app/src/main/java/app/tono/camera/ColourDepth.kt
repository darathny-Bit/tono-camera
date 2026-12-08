package app.tono.camera

import android.graphics.Bitmap
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Two hue-selective touches on RAW photos, leaving every other colour as it is (Darath, 2026-12-08:
 * the hues are right and more real than the stock Pixel's "machine-like" vibrance, but reds lack
 * depth and skin looks pale):
 *
 *  - Reds get depth: a little darker and a little richer, the way a dense slide or a Leica red
 *    looks, instead of simply more saturated.
 *  - Skin tones (the orange band between red and yellow) get a little warmth and colour back.
 *
 * Works on Y and the plain colour differences Cb = B - Y, Cr = R - Y in 0..255 units (as
 * [NightMerge] keeps them). Near-grey pixels are left alone, so noise isn't coloured.
 */
object ColourDepth {
    // Hue = atan2(R - Y, B - Y) in degrees: deep red is about 113, light to dark skin 131..141,
    // orange 145, yellow 173, magenta-red 85.
    private const val RED_HUE = 110.0
    private const val RED_WIDTH = 13.0
    private const val SKIN_HUE = 136.0
    private const val SKIN_WIDTH = 9.0

    private fun bell(d: Double, width: Double): Double { val t = d / width; return exp(-0.5 * t * t) }

    private fun hueDistance(a: Double, b: Double): Double { var d = a - b; while (d > 180) d -= 360; while (d < -180) d += 360; return d }

    /** How much of the red and skin adjustment a colour gets (0..1 each). */
    fun weights(cb: Float, cr: Float): Pair<Double, Double> {
        val c = sqrt((cb * cb + cr * cr).toDouble())
        // Fade in over chroma 4..20 (0..255 units): greys and noise stay untouched.
        val g = ((c - 4.0) / 16.0).coerceIn(0.0, 1.0)
        if (g == 0.0) return 0.0 to 0.0
        val gate = g * g * (3 - 2 * g)
        val h = Math.toDegrees(atan2(cr.toDouble(), cb.toDouble()))
        var red = bell(hueDistance(h, RED_HUE), RED_WIDTH)
        val skin = bell(hueDistance(h, SKIN_HUE), SKIN_WIDTH)
        // Skin wins where the two meet, so faces aren't darkened.
        red *= (1 - skin)
        return red * gate to skin * gate
    }

    /**
     * Colour gain for a RAW develop: the full [boost] for real colours, less than 1 for
     * near-neutrals, so a slight white-balance cast on a wall or a grey is eased instead of
     * amplified. [y] and [chroma] (the length of Cb, Cr) in 0..255 units.
     */
    fun neutralAwareGain(y: Float, chroma: Float, boost: Float): Float {
        val tp = Tuning.night
        val rel = chroma / maxOf(y, 24f)
        val t = ((rel - tp.neutralLo) / (tp.neutralHi - tp.neutralLo)).coerceIn(0f, 1f)
        val s = t * t * (3 - 2 * t)
        return tp.neutralKeep + (boost - tp.neutralKeep) * s
    }

    fun applyYcc(y: FloatArray, cb: FloatArray, cr: FloatArray) {
        val tp = Tuning.night
        val dk = tp.redDepth; val rc = tp.redChroma; val sc = tp.skinChroma; val sw = tp.skinWarmth
        if (dk == 0f && rc == 0f && sc == 0f && sw == 0f) return
        for (i in y.indices) {
            val (wr, ws) = weights(cb[i], cr[i])
            if (wr == 0.0 && ws == 0.0) continue
            val k = (1 + rc * wr + sc * ws).toFloat()
            cb[i] *= k; cr[i] *= k
            // Warmth: skin moves a touch toward orange-red (less blue, more red difference).
            if (ws > 0) { cb[i] -= (sw * ws).toFloat(); cr[i] += (0.5 * sw * ws).toFloat() }
            y[i] *= (1 - dk * wr).toFloat()
        }
    }

    /** The same on an ARGB bitmap (25/50 MP), row by row. */
    fun applyBitmap(bmp: Bitmap) {
        val w = bmp.width; val row = IntArray(w)
        val yy = FloatArray(w); val cbb = FloatArray(w); val crr = FloatArray(w)
        for (r in 0 until bmp.height) {
            bmp.getPixels(row, 0, w, 0, r, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val R = ((c shr 16) and 255).toFloat(); val G = ((c shr 8) and 255).toFloat(); val B = (c and 255).toFloat()
                yy[x] = 0.299f * R + 0.587f * G + 0.114f * B
                cbb[x] = B - yy[x]
                crr[x] = R - yy[x]
            }
            applyYcc(yy, cbb, crr)
            for (x in 0 until w) {
                val Y = yy[x]; val rf = Y + crr[x]; val bf = Y + cbb[x]
                val gf = (Y - 0.299f * rf - 0.114f * bf) / 0.587f
                val R = (rf + 0.5f).toInt().coerceIn(0, 255)
                val G = (gf + 0.5f).toInt().coerceIn(0, 255)
                val B = (bf + 0.5f).toInt().coerceIn(0, 255)
                row[x] = (row[x] and (0xFF shl 24)) or (R shl 16) or (G shl 8) or B
            }
            bmp.setPixels(row, 0, w, 0, r, w, 1)
        }
    }
}
