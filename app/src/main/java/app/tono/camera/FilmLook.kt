package app.tono.camera

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * A film recipe turned into a colour mapping. Everything that is a per-colour change (base,
 * white balance and shift, colour, highlight, shadow, dynamic range, colour chrome) is here and
 * is baked into the preview/photo cube. Grain, sharpness and clarity depend on neighbouring
 * pixels, so they are applied to saved photos by [FilmTexture].
 */
class FilmLook(
    val recipe: FilmRecipe,
    private val base: FilmBase = recipe.base,
    /**
     * True when the photo was developed from raw by [RawDeveloper], which already applied the
     * white balance preset/Kelvin and the dynamic range: only the white balance shift remains here.
     */
    val fromRaw: Boolean = false,
) : ColourLook {
    override val id: String = "film:" + (if (fromRaw) "raw:" else "") +
        recipe.normalised().copy(id = "", name = "", credit = "", builtIn = false).hashCode()
    override val label: String get() = recipe.name
    override val identity = false

    // White balance as linear-RGB gains, normalised so mid grey keeps its brightness.
    private val wbGain: DoubleArray = whiteBalanceGains(
        if (fromRaw) recipe.copy(whiteBalance = FilmRecipe.WhiteBalance.AUTO) else recipe
    )

    // Tone: base curve on OKLab lightness, then highlight / shadow / dynamic range shaping.
    private val midL = 0.569 // OKLab L of sRGB 119 grey (~18% reflectance)
    private val pivot = (midL + base.midShift).coerceIn(0.3, 0.8)
    private val hlSteps = recipe.highlight + if (fromRaw) 0.0 else when (recipe.dynamicRange) {
        FilmRecipe.DynamicRange.DR100 -> 0.0
        FilmRecipe.DynamicRange.DR200 -> -0.75
        FilmRecipe.DynamicRange.DR400 -> -1.5
    }
    private val shSteps = recipe.shadow

    private val colourMul = 1.0 + 0.075 * recipe.colour
    private val chromeAmt = when (recipe.colourChrome) {
        FilmRecipe.Strength.OFF -> 0.0; FilmRecipe.Strength.WEAK -> 0.06; FilmRecipe.Strength.STRONG -> 0.12
    }
    private val blueAmt = when (recipe.chromeBlue) {
        FilmRecipe.Strength.OFF -> 0.0; FilmRecipe.Strength.WEAK -> 0.07; FilmRecipe.Strength.STRONG -> 0.14
    }

    /**
     * Base curve: a power toe below mid grey ([FilmBase.shadowContrast] > 1 = deeper shadows) and a
     * power shoulder above it ([FilmBase.highlightContrast] > 1 = brighter, harder highlights),
     * then the base's black and white points. Mid grey maps to midL + midShift.
     */
    private fun baseCurve(x: Double): Double {
        val p = pivot
        val y = if (x <= midL) p * (x / midL).pow(base.shadowContrast)
        else 1 - (1 - p) * ((1 - x) / (1 - midL)).coerceAtLeast(0.0).pow(base.highlightContrast)
        return base.black + (base.white - base.black) * y
    }

    /** Full tone curve on OKLab lightness, monotonic for every allowed recipe value. */
    fun tone(x: Double): Double {
        var l = baseCurve(x.coerceIn(0.0, 1.0))
        val p = pivot
        // Shadow: + deepens (darkens below mid grey), - opens up. Bump is zero at black and mid grey.
        if (l < p && shSteps != 0.0) {
            val t = l / p
            l -= shSteps * 0.085 * p * t * (1 - t) * (1 - 0.35 * t)
        }
        // Highlight: + brighter, harder highlights; - softer, held-back highlights.
        if (l > p && hlSteps != 0.0) {
            val top = base.white
            val t = ((l - p) / (top - p)).coerceIn(0.0, 1.0)
            l += hlSteps * 0.075 * (top - p) * t * (1 - t) * (0.6 + 0.4 * t)
        }
        return l.coerceIn(0.0, 1.0)
    }

    override fun map(rIn: Double, gIn: Double, bIn: Double, out: DoubleArray) {
        var r = srgbToLin(rIn) * wbGain[0]
        var g = srgbToLin(gIn) * wbGain[1]
        var b = srgbToLin(bIn) * wbGain[2]

        val mono = base.mono
        if (mono != null) {
            val y = (mono.r * r + mono.g * g + mono.b * b).coerceAtLeast(0.0)
            val l0 = Math.cbrt(y) // OKLab L of a grey with luminance y
            val l = tone(l0)
            val ta = base.monoTint.first + recipe.monoMagenta * 0.0028
            val tb = base.monoTint.second + recipe.monoWarm * 0.0040
            // Toning is strongest in the mid-tones, as with a print toner.
            val w = 4 * l * (1 - l)
            oklabToSrgb(l, ta * w, tb * w, out)
            return
        }

        // To OKLab.
        val l0 = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m0 = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s0 = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val lum = 0.2104542553 * l0 + 0.7936177850 * m0 - 0.0040720468 * s0
        val la = 1.9779984951 * l0 - 2.4285922050 * m0 + 0.4505937099 * s0
        val lb = 0.0259040371 * l0 + 0.7827717662 * m0 - 0.8086757660 * s0
        val chroma = hypot(la, lb)
        val hue = ((Math.toDegrees(atan2(lb, la)) % 360.0) + 360.0) % 360.0

        var satMul = base.saturation * colourMul
        var shift = 0.0
        var lightMul = 1.0
        var cw = (chroma / 0.08).coerceIn(0.0, 1.0)
        cw = cw * cw * (3 - 2 * cw)
        for (band in base.bands) {
            val d = ((hue - band.centerDeg + 540.0) % 360.0) - 180.0
            val w = exp(-0.5 * (d / band.widthDeg).pow(2))
            satMul *= 1 + w * (band.sat - 1)
            shift += w * band.hueShiftDeg
            lightMul *= 1 + w * cw * (band.light - 1)
        }
        // Richer (or thinner) colour in the shadows than the highlights.
        if (base.shadowSat != 0.0) satMul *= 1 + base.shadowSat * (1 - 2 * lum.coerceIn(0.0, 1.0))

        // Colour chrome: deepens strongly coloured areas so they keep gradation instead of glowing.
        if (chromeAmt > 0 || blueAmt > 0) {
            var sw = ((chroma - 0.06) / 0.12).coerceIn(0.0, 1.0)
            sw = sw * sw * (3 - 2 * sw)
            val dBlue = ((hue - 262.0 + 540.0) % 360.0) - 180.0
            val blueW = exp(-0.5 * (dBlue / 28.0).pow(2))
            lightMul *= 1 - sw * (chromeAmt + blueAmt * blueW)
            satMul *= 1 + 0.25 * sw * (chromeAmt + blueAmt * blueW)
        }

        val knee = base.chromaKnee
        val c2 = knee * tanh(chroma * satMul / knee)
        val h2 = (hue + shift * cw) * PI / 180.0
        val l2 = lum * lightMul
        // Split toning, weighted so it shows most in near-neutral areas.
        val neutralW = 1 - 0.5 * cw
        val sw = ((0.75 - l2) / 0.75).coerceIn(0.0, 1.0).pow(1.5)
        val hw = ((l2 - 0.35) / 0.65).coerceIn(0.0, 1.0).pow(1.5)
        val a2 = c2 * cos(h2) + neutralW * (base.shadowTint.first * sw + base.highlightTint.first * hw)
        val b2 = c2 * sin(h2) + neutralW * (base.shadowTint.second * sw + base.highlightTint.second * hw)

        // Tone on lightness only, so the curve doesn't push saturation around.
        val lc = tone(l2.coerceIn(0.0, 1.0))
        // Darker tones carry a little less chroma, as on film, but much less than proportionally.
        val f = if (l2 > 1e-6) minOf(1.0, lc / l2).pow(0.3) else 1.0
        oklabToSrgb(lc, a2 * f, b2 * f, out)
    }

    companion object {
        /**
         * White balance relative to the phone's own auto white balance, which already made the
         * scene neutral. A preset or Kelvin value re-renders that neutral as if the camera had
         * been set to it in 5500K light (lower Kelvin = cooler picture); the shift then adds
         * red/blue on top (~2% per step).
         */
        fun whiteBalanceGains(recipe: FilmRecipe): DoubleArray {
            var gr = 1.0; var gg = 1.0; var gb = 1.0
            val k: Int? = when (recipe.whiteBalance) {
                FilmRecipe.WhiteBalance.KELVIN -> recipe.kelvin
                FilmRecipe.WhiteBalance.AUTO_AMBIENCE -> 6000 // keeps some of the light's warmth
                FilmRecipe.WhiteBalance.AUTO_WHITE -> 5300
                else -> recipe.whiteBalance.kelvin
            }
            if (k != null) {
                val ref = kelvinToLinearRgb(5500.0)
                val set = kelvinToLinearRgb(k.toDouble())
                gr = ref[0] / set[0]; gg = ref[1] / set[1]; gb = ref[2] / set[2]
                if (recipe.whiteBalance == FilmRecipe.WhiteBalance.UNDERWATER) gr *= 1.10
                if (recipe.whiteBalance == FilmRecipe.WhiteBalance.FLUORESCENT_1 ||
                    recipe.whiteBalance == FilmRecipe.WhiteBalance.FLUORESCENT_2 ||
                    recipe.whiteBalance == FilmRecipe.WhiteBalance.FLUORESCENT_3) gg *= 0.97 // magenta compensation
            }
            gr *= exp(0.02 * recipe.wbRed)
            gb *= exp(0.02 * recipe.wbBlue)
            val y = 0.2126 * gr + 0.7152 * gg + 0.0722 * gb
            return doubleArrayOf(gr / y, gg / y, gb / y)
        }

        /** Linear sRGB of a light source's white at this colour temperature (Y = 1). */
        fun kelvinToLinearRgb(kelvin: Double): DoubleArray {
            val t = kelvin.coerceIn(2000.0, 12000.0)
            // CIE daylight locus above 4000K, Planckian (Kim et al. cubic spline) below.
            val x: Double
            val y: Double
            if (t >= 4000) {
                x = if (t <= 7000) -4.6070e9 / t.pow(3) + 2.9678e6 / t.pow(2) + 0.09911e3 / t + 0.244063
                else -2.0064e9 / t.pow(3) + 1.9018e6 / t.pow(2) + 0.24748e3 / t + 0.237040
                y = -3.0 * x * x + 2.87 * x - 0.275
            } else {
                x = -0.2661239e9 / t.pow(3) - 0.2343589e6 / t.pow(2) + 0.8776956e3 / t + 0.179910
                y = if (t <= 2222) -1.1063814 * x.pow(3) - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
                else -0.9549476 * x.pow(3) - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            }
            val bigX = x / y; val bigZ = (1 - x - y) / y
            val r = 3.2404542 * bigX - 1.5371385 - 0.4985314 * bigZ
            val g = -0.9692660 * bigX + 1.8760108 + 0.0415560 * bigZ
            val b = 0.0556434 * bigX - 0.2040259 + 1.0572252 * bigZ
            return doubleArrayOf(r, g, b)
        }
    }
}

private fun srgbToLin(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
private fun linToSrgb(c: Double): Double {
    val v = if (c < 0) 0.0 else c
    return if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055
}

private fun oklabToSrgb(l: Double, a: Double, b: Double, out: DoubleArray) {
    val l1 = (l + 0.3963377774 * a + 0.2158037573 * b).let { it * it * it }
    val m1 = (l - 0.1055613458 * a - 0.0638541728 * b).let { it * it * it }
    val s1 = (l - 0.0894841775 * a - 1.2914855480 * b).let { it * it * it }
    val r = 4.0767416621 * l1 - 3.3077115913 * m1 + 0.2309699292 * s1
    val g = -1.2684380046 * l1 + 2.6097574011 * m1 - 0.3413193965 * s1
    val bb = -0.0041960863 * l1 - 0.7034186147 * m1 + 1.7076147010 * s1
    out[0] = linToSrgb(r).coerceIn(0.0, 1.0)
    out[1] = linToSrgb(g).coerceIn(0.0, 1.0)
    out[2] = linToSrgb(bb).coerceIn(0.0, 1.0)
}
