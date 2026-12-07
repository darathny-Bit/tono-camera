package app.tono.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tone for flash photos: one properly metered flash frame comes out of the neutral sRGB curve
 * flat and hazy (lifted blacks, grey carpet). This sets a true black point, then puts a gentle
 * S-curve through the picture's luminance so shadows go deep and the flash-lit foreground gets a
 * soft shoulder instead of a hard clip. Colour is scaled with the luminance (hue is kept) and
 * given a small saturation lift, because flat flash frames also look pale.
 *
 * Pure Kotlin on ARGB pixels so the JVM tests (qa.flash) can check it without a phone.
 */
object FlashTone {
    data class Params(
        /** 0 = off, 1 = full. */
        val strength: Float = 1f,
        /** Luminance percentile taken as black (the haze floor). */
        val blackPercentile: Float = 0.005f,
        /**
         * Never move black by more than this many levels. A flash frame's darkest pixels (the room
         * the flash can't reach) should be near black; the washed-out shots sat at about 53.
         */
        val maxBlackLift: Int = 64,
        /** Luminance percentile taken as white. */
        val whitePercentile: Float = 0.998f,
        /** Never brighten by more than this (a dim picture stays dim). */
        val maxWhiteGain: Float = 1.12f,
        /** S-curve amount: 0 = straight, 1 = full smoothstep. */
        val contrast: Float = 0.40f,
        /** Mid-tone gamma above 1 sinks the mid-tones, below 1 opens them back up after the black point is pulled down (1 = none). */
        val midGamma: Float = 0.94f,
        /** Extra colour, 1.0 = none. */
        val saturation: Float = 1.15f,
    )

    @Volatile var params = Params()

    private fun luma(c: Int): Int {
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        return (r * 54 + g * 183 + b * 19) shr 8   // Rec.709 weights
    }

    /** The 256-entry luminance curve for [pixels]. */
    fun curveFor(pixels: IntArray, p: Params = params): FloatArray {
        val hist = IntArray(256)
        // A sparse sample is enough for percentiles and keeps 50 MP frames fast.
        val step = max(1, pixels.size / 2_000_000)
        var n = 0
        var i = 0
        while (i < pixels.size) { hist[luma(pixels[i])]++; n++; i += step }
        fun pct(q: Float): Int {
            val target = (q * n).toLong()
            var acc = 0L
            for (v in 0..255) { acc += hist[v]; if (acc > target) return v }
            return 255
        }
        val black = min(pct(p.blackPercentile), p.maxBlackLift).toFloat()
        val rawWhite = pct(p.whitePercentile).toFloat()
        val white = max(rawWhite, black + 1f + (255f - black) / p.maxWhiteGain).coerceAtMost(255f)
        val s = p.strength.coerceIn(0f, 1f)
        return FloatArray(256) { v ->
            val x = ((v - black) / (white - black)).coerceIn(0f, 1f)
            val smooth = x * x * (3f - 2f * x)
            val y = Math.pow((x + p.contrast * (smooth - x)).toDouble(), p.midGamma.toDouble()).toFloat()
            v + s * (y * 255f - v)
        }
    }

    /** Applies the flash tone to [pixels] (ARGB) in place. */
    fun apply(pixels: IntArray, p: Params = params) {
        if (p.strength <= 0f) return
        applyCurve(pixels, curveFor(pixels, p), p)
    }

    /** Applies a curve from [curveFor] (worked out on a small copy) to a strip of a large picture. */
    fun applyCurve(pixels: IntArray, curve: FloatArray, p: Params = params, count: Int = pixels.size) {
        if (p.strength <= 0f) return
        val sat = 1f + (p.saturation - 1f) * p.strength.coerceIn(0f, 1f)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF).toFloat()
            val g = ((c shr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val y = (r * 54 + g * 183 + b * 19) / 256f
            val ny = curve[y.roundToInt().coerceIn(0, 255)]
            // Scale the colour with the luminance (keeps hue), then a little extra saturation.
            val k = if (y > 0.5f) ny / y else 1f
            var nr = ny + (r * k - ny) * sat
            var ng = ny + (g * k - ny) * sat
            var nb = ny + (b * k - ny) * sat
            // Out of range: pull towards grey (same luminance) rather than clip one channel and shift hue.
            val hi = max(nr, max(ng, nb))
            if (hi > 255f && hi - ny > 1e-3f) {
                val t = (255f - ny) / (hi - ny)
                nr = ny + (nr - ny) * t; ng = ny + (ng - ny) * t; nb = ny + (nb - ny) * t
            }
            val lo = min(nr, min(ng, nb))
            if (lo < 0f && ny - lo > 1e-3f) {
                val t = ny / (ny - lo)
                nr = ny + (nr - ny) * t; ng = ny + (ng - ny) * t; nb = ny + (nb - ny) * t
            }
            pixels[i] = (c and 0xFF000000.toInt()) or
                (nr.roundToInt().coerceIn(0, 255) shl 16) or
                (ng.roundToInt().coerceIn(0, 255) shl 8) or
                nb.roundToInt().coerceIn(0, 255)
        }
    }
}
