package app.tono.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The tone curve every Photo shot gets (film recipes, Rich and flash have their own tone).
 * Darath edits it like Photoshop's Curves (2026-12-07): a diagonal line with points to drag, in
 * the quick settings, remembered until changed. It applies to brightness; colour follows a little,
 * so deep shadows stay rich rather than grey.
 *
 * The default is moody, not washed out (Darath found the first curve whitened the shadows): the
 * darkest 3% go black, a quarter-tone 0.25 drops to 0.17, mid-grey stays, 0.75 goes to 0.83.
 */
object ToneCurve {
    /** Control points, x and y on 0..1, sorted by x; the first and last are the end points. */
    data class Curve(val xs: FloatArray, val ys: FloatArray) {
        val size get() = xs.size

        /** 257 entries: brightness i/256 -> output, both 0..1. */
        fun lut(): FloatArray {
            val m = slopes()
            return FloatArray(257) { i -> eval(i / 256f, m) }
        }

        fun at(x: Float): Float = eval(x, slopes())

        /** How much this curve deepens the shadows, 0 (none or lifts) .. 1 (as deep as the default or more). */
        fun shadowDepth(): Float = ((0.25f - at(0.25f)) / 0.08f).coerceIn(0f, 1f)

        val isIdentity: Boolean get() = (0..16).all { abs(at(it / 16f) - it / 16f) < 0.004f }

        fun encode(): String = xs.indices.joinToString(";") { "%.4f,%.4f".format(java.util.Locale.US, xs[it], ys[it]) }

        /** Monotone cubic slopes (Fritsch-Carlson), so the curve never overshoots between points. */
        private fun slopes(): FloatArray {
            val n = xs.size
            val m = FloatArray(n)
            if (n < 2) return m
            val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]).coerceAtLeast(1e-4f) }
            m[0] = d[0]; m[n - 1] = d[n - 2]
            for (i in 1 until n - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
            for (i in 0 until n - 1) {
                if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
                val a = m[i] / d[i]; val b = m[i + 1] / d[i]
                val s = a * a + b * b
                if (s > 9f) { val t = 3f / sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
            }
            return m
        }

        private fun eval(x: Float, m: FloatArray): Float {
            val n = xs.size
            if (n == 0) return x
            if (x <= xs[0]) return ys[0]
            if (x >= xs[n - 1]) return ys[n - 1]
            var k = 0
            while (k < n - 2 && x > xs[k + 1]) k++
            val h = (xs[k + 1] - xs[k]).coerceAtLeast(1e-4f)
            val t = (x - xs[k]) / h
            val t2 = t * t; val t3 = t2 * t
            val v = (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * h * m[k] +
                (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * h * m[k + 1]
            return v.coerceIn(0f, 1f)
        }

        override fun equals(other: Any?) = other is Curve && xs.contentEquals(other.xs) && ys.contentEquals(other.ys)
        override fun hashCode() = 31 * xs.contentHashCode() + ys.contentHashCode()

        companion object {
            fun of(vararg p: Pair<Float, Float>): Curve {
                val s = p.sortedBy { it.first }
                return Curve(FloatArray(s.size) { s[it].first }, FloatArray(s.size) { s[it].second })
            }

            /** Moody default: black point at 3%, deeper quarter-tones, brighter three-quarter tones. */
            val DEFAULT = of(0.03f to 0f, 0.25f to 0.17f, 0.5f to 0.5f, 0.75f to 0.83f, 1f to 1f)
            val STRAIGHT = of(0f to 0f, 1f to 1f)

            fun decode(s: String?): Curve? = try {
                val pts = s!!.split(";").map { it.split(",").let { (a, b) -> a.toFloat().coerceIn(0f, 1f) to b.toFloat().coerceIn(0f, 1f) } }
                if (pts.size < 2) null else of(*pts.toTypedArray())
            } catch (_: Throwable) { null }
        }
    }

    private fun interp(lut: FloatArray, l: Float): Float {
        val p = l.coerceIn(0f, 1f) * 256f
        val j = p.toInt().coerceAtMost(255); val t = p - j
        return lut[j] + (lut[j + 1] - lut[j]) * t
    }

    /** Colour follows brightness to this power where the curve brightens. */
    private const val CHROMA = 0.5f

    /**
     * Where the curve darkens, the colour keeps its strength, so deep reds stay red instead of
     * going maroon-grey (Darath, 2026-12-08); where it brightens, colour follows a little.
     * Near black it fades so noise doesn't turn into coloured speckles.
     */
    fun chromaFactor(l: Float, l2: Float): Float {
        if (l2 >= l) return (l2 / l).pow(CHROMA).coerceAtMost(1.8f)
        val nearBlack = (l2 / 0.06f).coerceIn(0f, 1f)
        return nearBlack + (1f - nearBlack) * (l2 / l)
    }

    /** In place on Y (0..255) and the colour differences. */
    fun applyYcc(y: FloatArray, cb: FloatArray, cr: FloatArray, lut: FloatArray?) {
        if (lut == null) return
        for (k in y.indices) {
            val l = y[k] / 255f
            val l2 = interp(lut, l)
            y[k] = l2 * 255f
            if (l <= 0.002f) { if (l2 <= 0.002f) { cb[k] = 0f; cr[k] = 0f }; continue }
            val f = chromaFactor(l, l2)
            cb[k] *= f; cr[k] *= f
        }
    }

    /** One sRGB colour (0..1) through the curve, for the viewfinder's preview cube. */
    fun mapRgb(r: Double, g: Double, b: Double, lut: FloatArray?, out: DoubleArray, chroma: Float = 1f) {
        val l = 0.299 * r + 0.587 * g + 0.114 * b
        val l2 = if (lut == null) l else interp(lut, l.toFloat()).toDouble()
        if (l <= 0.002) { out[0] = l2; out[1] = l2; out[2] = l2; return }
        // RAW colour boost, eased to below 1 on near-neutrals (see ColourDepth.neutralAwareGain).
        val k = if (chroma == 1f) 1.0 else ColourDepth.neutralAwareGain(
            (l * 255).toFloat(), (255 * kotlin.math.hypot(b - l, r - l)).toFloat(), chroma,
        ).toDouble()
        val f = chromaFactor(l.toFloat(), l2.toFloat()).toDouble() * k
        out[0] = (l2 + (r - l) * f).coerceIn(0.0, 1.0)
        out[1] = (l2 + (g - l) * f).coerceIn(0.0, 1.0)
        out[2] = (l2 + (b - l) * f).coerceIn(0.0, 1.0)
    }

    /**
     * The same on an ARGB bitmap (25/50 MP, which skip the YCbCr finish), a row at a time.
     * [chroma] scales the colour too (RAW develops, see Tuning.night.rawChroma); with no curve
     * only that is applied.
     */
    fun applyBitmap(bmp: Bitmap, lut: FloatArray?, chroma: Float = 1f) {
        if (lut == null && chroma == 1f) return
        val w = bmp.width; val h = bmp.height; val row = IntArray(w)
        val out = DoubleArray(3)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                mapRgb(((c shr 16) and 255) / 255.0, ((c shr 8) and 255) / 255.0, (c and 255) / 255.0, lut, out, chroma)
                row[x] = (c and (0xFF shl 24)) or (to8(out[0]) shl 16) or (to8(out[1]) shl 8) or to8(out[2])
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun to8(v: Double) = (v * 255.0 + 0.5).toInt().coerceIn(0, 255)
}
