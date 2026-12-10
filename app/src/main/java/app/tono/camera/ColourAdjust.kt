package app.tono.camera

import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Lightroom-style colour controls (Darath, 2026-12-10: "just a way to adjust colour and stuff"):
 * Warmth, Tint, Vibrance and Saturation, plus a colour mixer with Hue, Saturation and Luminance
 * for eight colours. They apply after the look, to every photo (and the viewfinder) until changed.
 *
 * Plain Kotlin, so it runs in the JVM tests. Everything happens on one colour at a time and is
 * baked into the same 3D cube as the look, so a photo costs nothing extra and is never quantised
 * twice:
 * - Warmth and Tint are white-balance gains in linear light, scaled so greys keep their brightness.
 * - Saturation, Vibrance and the mixer work in OKLab (perceptual), so a hue shift keeps brightness
 *   and a saturation change keeps hue. The mixer fades out on near-greys, so noise and white walls
 *   don't pick up colour.
 * - Colours pushed outside sRGB are brought back by lowering their chroma, not by clipping a
 *   channel (which would change the hue).
 */
object ColourAdjust {
    /** The mixer's colours, Lightroom's eight. */
    val BAND_NAMES = listOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta")

    /** Swatch colours for the mixer's buttons (ARGB). */
    val BAND_SWATCHES = intArrayOf(
        0xFFE0453A.toInt(), 0xFFEE8A2C.toInt(), 0xFFE8D03A.toInt(), 0xFF4CB050.toInt(),
        0xFF3FC4C8.toInt(), 0xFF3F6FE0.toInt(), 0xFF8E54D8.toInt(), 0xFFD84FB0.toInt(),
    )

    /** Each band's centre, as an OKLab hue in degrees (sRGB red is about 29, orange/skin 60, blue 264). */
    private val CENTRES = doubleArrayOf(25.0, 62.0, 105.0, 145.0, 195.0, 255.0, 295.0, 335.0)

    /** How far a slider at its end moves things. */
    const val WARMTH_STOPS = 0.50   // red up and blue down by this many stops at +100
    const val TINT_STOPS = 0.40     // green down (towards magenta) at +100, as Lightroom's Tint
    const val HUE_DEGREES = 30.0    // a mixer Hue slider at its end turns that colour this far
    const val LUM_RANGE = 0.30      // a mixer Luminance slider at its end: lightness x (1 +/- this)

    /** All values -1..1, 0 = no change. */
    data class Settings(
        val warmth: Float = 0f,
        val tint: Float = 0f,
        val vibrance: Float = 0f,
        val saturation: Float = 0f,
        val hue: FloatArray = FloatArray(8),
        val sat: FloatArray = FloatArray(8),
        val lum: FloatArray = FloatArray(8),
    ) {
        val isIdentity: Boolean
            get() = warmth == 0f && tint == 0f && vibrance == 0f && saturation == 0f &&
                hue.all { it == 0f } && sat.all { it == 0f } && lum.all { it == 0f }

        val mixerIsIdentity: Boolean get() = hue.all { it == 0f } && sat.all { it == 0f } && lum.all { it == 0f }

        /** "w,t,v,s;h0..h7;s0..s7;l0..l7", values as whole slider steps (-100..100). */
        fun encode(): String {
            fun f(v: Float) = Math.round(v * 100f).toString()
            return listOf(warmth, tint, vibrance, saturation).joinToString(",") { f(it) } + ";" +
                hue.joinToString(",") { f(it) } + ";" + sat.joinToString(",") { f(it) } + ";" + lum.joinToString(",") { f(it) }
        }

        override fun equals(other: Any?) = other is Settings && encode() == other.encode()
        override fun hashCode() = encode().hashCode()
        override fun toString() = "ColourAdjust(${encode()})"

        /** A short line for the info screen. */
        fun describe(): String {
            if (isIdentity) return "none"
            val parts = mutableListOf<String>()
            fun add(name: String, v: Float) { if (v != 0f) parts += "$name ${"%+d".format(Locale.US, Math.round(v * 100))}" }
            add("warmth", warmth); add("tint", tint); add("vibrance", vibrance); add("saturation", saturation)
            for (i in 0 until 8) {
                if (hue[i] != 0f || sat[i] != 0f || lum[i] != 0f) parts += BAND_NAMES[i].lowercase(Locale.US) + " mix"
            }
            return parts.joinToString(", ")
        }

        companion object {
            val NONE = Settings()

            fun decode(s: String?): Settings? = try {
                val parts = s!!.split(";")
                fun nums(p: String) = p.split(",").map { (it.trim().toInt().coerceIn(-100, 100)) / 100f }
                val g = nums(parts[0])
                val h = nums(parts[1]); val sa = nums(parts[2]); val l = nums(parts[3])
                require(g.size == 4 && h.size == 8 && sa.size == 8 && l.size == 8)
                Settings(g[0], g[1], g[2], g[3], h.toFloatArray(), sa.toFloatArray(), l.toFloatArray())
            } catch (_: Throwable) { null }
        }
    }

    /** The settings for the next photo; the camera screen keeps this in step with its saved choice. */
    @Volatile var current: Settings = Settings.NONE

    // ------------------------------------------------------------ the colour mapping

    /** How much of each band a hue (degrees) belongs to: smooth, and the eight always add up to 1. */
    fun bandWeights(hueDeg: Double, out: DoubleArray) {
        java.util.Arrays.fill(out, 0.0)
        val h = ((hueDeg % 360.0) + 360.0) % 360.0
        val n = CENTRES.size
        for (i in 0 until n) {
            val c0 = CENTRES[i]
            var c1 = CENTRES[(i + 1) % n]
            if (c1 <= c0) c1 += 360.0
            var hh = h
            if (hh < c0) hh += 360.0
            if (hh >= c0 && hh < c1) {
                val t = (hh - c0) / (c1 - c0)
                val w1 = (1.0 - cos(PI * t)) / 2.0
                out[i] = 1.0 - w1
                out[(i + 1) % n] = w1
                return
            }
        }
        out[0] = 1.0
    }

    private fun smoothstep(e0: Double, e1: Double, x: Double): Double {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    /**
     * One sRGB colour (0..1) through the adjustments into [out] (may be the same array as the
     * input's source). [scratch] avoids allocation when building cubes; pass null to allocate.
     */
    fun map(s: Settings, rIn: Double, gIn: Double, bIn: Double, out: DoubleArray, scratch: DoubleArray? = null) {
        if (s.isIdentity) { out[0] = rIn; out[1] = gIn; out[2] = bIn; return }
        var r = srgbToLinear(rIn); var g = srgbToLinear(gIn); var b = srgbToLinear(bIn)

        // White balance in linear light; a grey keeps its luminance.
        if (s.warmth != 0f || s.tint != 0f) {
            val gr = 2.0.pow(WARMTH_STOPS * s.warmth)
            val gb = 2.0.pow(-WARMTH_STOPS * s.warmth)
            val gg = 2.0.pow(-TINT_STOPS * s.tint)
            val norm = 0.2126 * gr + 0.7152 * gg + 0.0722 * gb
            r *= gr / norm; g *= gg / norm; b *= gb / norm
        }

        // To OKLab, then lightness L, chroma C and hue.
        val lab = scratch ?: DoubleArray(11)
        linearToOklab(r, g, b, lab)
        var l = lab[0]
        var c = hypot(lab[1], lab[2])
        var hue = Math.toDegrees(atan2(lab[2], lab[1]))

        if (!s.mixerIsIdentity && c > 1e-6) {
            val w = DoubleArray(8)
            bandWeights(hue, w)
            var dh = 0.0; var ds = 0.0; var dl = 0.0
            for (i in 0 until 8) { dh += w[i] * s.hue[i]; ds += w[i] * s.sat[i]; dl += w[i] * s.lum[i] }
            // Fade out on near-greys: they have no real hue, so noise must not get one.
            val coloured = smoothstep(0.004, 0.035, c)
            hue += dh * HUE_DEGREES * coloured
            c *= (1.0 + ds * coloured).coerceAtLeast(0.0)
            // Lightness moves only where there is clear colour (darker blue sky, lighter skin).
            l *= 1.0 + dl * LUM_RANGE * smoothstep(0.02, 0.09, c)
        }

        if (s.vibrance != 0f && c > 1e-6) {
            val v = s.vibrance.toDouble()
            // Vibrance: dull colours move most, strong ones least; skin (orange) is spared half of a boost.
            val dull = 1.0 - smoothstep(0.0, 0.22, c)
            val w = DoubleArray(8); bandWeights(hue, w)
            val skin = if (v > 0) 1.0 - 0.5 * w[1] * smoothstep(0.01, 0.04, c) else 1.0
            val amount = if (v > 0) v * dull * skin else v * (0.4 + 0.6 * (1.0 - dull))
            c *= (1.0 + amount).coerceAtLeast(0.0)
        }
        if (s.saturation != 0f) c *= (1.0 + s.saturation).coerceAtLeast(0.0)

        // Back to sRGB, lowering chroma (keeping lightness and hue) if the colour falls outside.
        l = l.coerceIn(0.0, 1.0)
        val hr = Math.toRadians(hue)
        val ca = cos(hr); val sb = sin(hr)
        oklabToLinear(l, c * ca, c * sb, lab, 3)
        if (!inGamut(lab, 3)) {
            var lo = 0.0; var hi = 1.0
            for (it in 0 until 12) {
                val k = (lo + hi) / 2
                oklabToLinear(l, c * k * ca, c * k * sb, lab, 3)
                if (inGamut(lab, 3)) lo = k else hi = k
            }
            oklabToLinear(l, c * lo * ca, c * lo * sb, lab, 3)
        }
        out[0] = linearToSrgb(lab[3].coerceIn(0.0, 1.0))
        out[1] = linearToSrgb(lab[4].coerceIn(0.0, 1.0))
        out[2] = linearToSrgb(lab[5].coerceIn(0.0, 1.0))
    }

    private fun inGamut(v: DoubleArray, o: Int): Boolean {
        val e = 1e-4
        return v[o] >= -e && v[o] <= 1 + e && v[o + 1] >= -e && v[o + 1] <= 1 + e && v[o + 2] >= -e && v[o + 2] <= 1 + e
    }

    /**
     * A look's packed float cube (as PhotoDeveloper uses: [r][g][b] x 3, size n) with the
     * adjustments applied after it. A null look cube means the look changes nothing.
     */
    fun composeFloatCube(lookCube: FloatArray?, n: Int, s: Settings): FloatArray {
        val data = FloatArray(n * n * n * 3)
        val io = DoubleArray(3); val scratch = DoubleArray(11)
        val step = 1.0 / (n - 1)
        var i = 0
        for (ri in 0 until n) for (gi in 0 until n) for (bi in 0 until n) {
            val r: Double; val g: Double; val b: Double
            if (lookCube != null) { r = lookCube[i].toDouble(); g = lookCube[i + 1].toDouble(); b = lookCube[i + 2].toDouble() }
            else { r = ri * step; g = gi * step; b = bi * step }
            map(s, r, g, b, io, scratch)
            data[i] = io[0].toFloat(); data[i + 1] = io[1].toFloat(); data[i + 2] = io[2].toFloat()
            i += 3
        }
        return data
    }

    // ------------------------------------------------------------ colour science

    fun srgbToLinear(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    fun linearToSrgb(v: Double): Double = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055

    /** Linear sRGB to OKLab (Björn Ottosson's published matrices) into out[0..2]. */
    fun linearToOklab(r: Double, g: Double, b: Double, out: DoubleArray) {
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        out[0] = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        out[1] = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        out[2] = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    }

    /** OKLab to linear sRGB into out[o..o+2]. */
    fun oklabToLinear(L: Double, a: Double, b: Double, out: DoubleArray, o: Int = 0) {
        val l1 = L + 0.3963377774 * a + 0.2158037573 * b
        val m1 = L - 0.1055613458 * a - 0.0638541728 * b
        val s1 = L - 0.0894841775 * a - 1.2914855480 * b
        val l = l1 * l1 * l1; val m = m1 * m1 * m1; val s = s1 * s1 * s1
        out[o] = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s
        out[o + 1] = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s
        out[o + 2] = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    }
}
