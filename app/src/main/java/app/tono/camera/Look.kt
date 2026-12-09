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
 * Tono's own colour looks. Each look is a pure function from display RGB (sRGB, 0..1) to
 * display RGB, baked into an N x N x N cube that both the live preview (GPU) and saved
 * photos (CPU) use, so what you see is what you get.
 */
data class HueBand(
    val centerDeg: Double,
    val widthDeg: Double,
    val sat: Double,
    val hueShiftDeg: Double,
    val light: Double,
)

data class Look(
    override val id: String,
    override val label: String,
    override val identity: Boolean = false,
    val warmth: Double = 0.0,
    val saturation: Double = 1.0,
    val chromaKnee: Double = 0.3,
    val bands: List<HueBand> = emptyList(),
    val contrast: Double = 5.0,
    val pivot: Double = 0.5,
    val black: Double = 0.0,
    val white: Double = 1.0,
    val shadowTint: Pair<Double, Double> = 0.0 to 0.0,
    val highlightTint: Pair<Double, Double> = 0.0 to 0.0,
    val mono: Boolean = false,
    /** Saved photos get [AdaptiveColour]'s per-scene blend of Classic variants. */
    val adaptive: Boolean = false,
    /** Extra hue turn for dark greens only (conifers, shade), toward olive. */
    val darkGreenShiftDeg: Double = 0.0,
) : ColourLook {
    companion object {
        val NATURAL = Look(id = "natural", label = "Natural", identity = true)

        /**
         * Classic: deep, dense shadows, soft warm highlight roll-off, quiet olive greens and
         * natural skin. A rangefinder-print feel.
         */
        val CLASSIC = Look(
            id = "classic", label = "Classic",
            warmth = 0.02, saturation = 0.95, chromaKnee = 0.30,
            bands = listOf(
                HueBand(29.0, 30.0, 1.08, 3.0, 1.0),     // reds stay rich
                HueBand(60.0, 25.0, 0.90, 0.0, 0.96),    // skin / orange
                HueBand(110.0, 30.0, 0.97, -4.0, 1.0),   // yellow
                HueBand(145.0, 35.0, 0.88, -6.0, 0.97),  // greens toward olive
                HueBand(195.0, 30.0, 0.88, 5.0, 1.0),    // cyan toward blue
                HueBand(262.0, 30.0, 0.97, -2.0, 0.95),  // deeper blues
                HueBand(330.0, 35.0, 0.92, 0.0, 1.0),    // magenta
            ),
            // Curve on OKLab lightness: true blacks, highlights rolled off below paper white.
            darkGreenShiftDeg = -12.0,
            contrast = 5.5, pivot = 0.51, black = 0.02, white = 0.93,
            // Shadows cool but not green, highlights only faintly warm (2026-12-08: walls looked yellow-green).
            shadowTint = 0.0 to -0.003, highlightTint = 0.003 to 0.011,
        )

        /** Vivid: richer colour and punch, deep shadows, warm but cleaner highlights. */
        val VIVID = Look(
            id = "vivid", label = "Vivid",
            warmth = 0.015, saturation = 1.15, chromaKnee = 0.32,
            bands = listOf(
                HueBand(29.0, 30.0, 1.05, 2.0, 1.0),
                HueBand(60.0, 25.0, 0.84, 0.0, 1.0),
                HueBand(110.0, 30.0, 1.0, -2.0, 1.0),
                HueBand(145.0, 35.0, 0.95, -6.0, 0.98),
                HueBand(195.0, 30.0, 1.0, 3.0, 1.0),
                HueBand(262.0, 30.0, 1.10, -2.0, 0.97),
                HueBand(300.0, 30.0, 1.08, 0.0, 1.0),
                HueBand(330.0, 35.0, 1.0, 0.0, 1.0),
            ),
            contrast = 5.0, pivot = 0.5649, black = 0.06, white = 0.97,
            shadowTint = 0.0 to -0.003, highlightTint = 0.002 to 0.007,
        )

        /** Black and white with a slight red-filter response and deep contrast. */
        val MONO = Look(
            id = "mono", label = "Mono", mono = true,
            contrast = 6.5, pivot = 0.5, black = 0.02, white = 0.985,
        )

        /** Auto: Classic in the viewfinder; the saved photo is tuned to the scene by our small colour model. */
        val AUTO = CLASSIC.copy(id = "auto", label = "Auto", adaptive = true)

        val ALL = listOf(NATURAL, CLASSIC, AUTO, VIVID, MONO)

        fun byId(id: String?): Look = ALL.firstOrNull { it.id == id } ?: CLASSIC
    }

    /** Maps one sRGB colour (0..1 each) through the look. */
    override fun map(rIn: Double, gIn: Double, bIn: Double, out: DoubleArray) {
        if (identity) {
            out[0] = rIn; out[1] = gIn; out[2] = bIn; return
        }
        var r = srgbToLinear(rIn)
        var g = srgbToLinear(gIn)
        var b = srgbToLinear(bIn)

        if (mono) {
            val y = 0.36 * r + 0.52 * g + 0.12 * b
            val v = curve(linearToSrgb(y).coerceIn(0.0, 1.0))
            // A barely-there warm paper tone.
            out[0] = (v * 1.008).coerceIn(0.0, 1.0)
            out[1] = v
            out[2] = (v * 0.985).coerceIn(0.0, 1.0)
            return
        }

        r *= 1 + warmth
        b *= 1 - warmth

        // To OKLab.
        val l0 = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m0 = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s0 = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val lum = 0.2104542553 * l0 + 0.7936177850 * m0 - 0.0040720468 * s0
        val la = 1.9779984951 * l0 - 2.4285922050 * m0 + 0.4505937099 * s0
        val lb = 0.0259040371 * l0 + 0.7827717662 * m0 - 0.8086757660 * s0
        val chroma = hypot(la, lb)
        val hue = ((Math.toDegrees(atan2(lb, la)) % 360.0) + 360.0) % 360.0

        var satMul = saturation
        var shift = 0.0
        var lightMul = 1.0
        var cw = (chroma / 0.08).coerceIn(0.0, 1.0)
        cw = cw * cw * (3 - 2 * cw)
        for (band in bands) {
            val d = ((hue - band.centerDeg + 540.0) % 360.0) - 180.0
            val w = exp(-0.5 * (d / band.widthDeg).pow(2))
            satMul *= 1 + w * (band.sat - 1)
            shift += w * band.hueShiftDeg
            lightMul *= 1 + w * cw * (band.light - 1)
        }
        if (darkGreenShiftDeg != 0.0) {
            val gd = ((hue - 145.0 + 540.0) % 360.0) - 180.0
            val dark = ((0.62 - lum) / 0.25).coerceIn(0.0, 1.0)
            shift += exp(-0.5 * (gd / 30.0).pow(2)) * dark * darkGreenShiftDeg
        }
        val c2 = chromaKnee * tanh(chroma * satMul / chromaKnee)
        val h2 = (hue + shift * cw) * PI / 180.0
        val l2 = lum * lightMul
        // Tints mostly colour the neutrals (greys, whites, blacks), not skin or foliage.
        val skinD = ((hue - 60.0 + 540.0) % 360.0) - 180.0
        val skinBump = exp(-0.5 * (skinD / 25.0).pow(2)) * (chroma / 0.02).coerceIn(0.0, 1.0)
        val tw = (1 - 0.8 * cw) * (1 - 0.85 * skinBump)
        val a2 = c2 * cos(h2) + tw * (shadowTint.first * (1 - l2) + highlightTint.first * l2)
        val b2 = c2 * sin(h2) + tw * (shadowTint.second * (1 - l2) + highlightTint.second * l2)

        // Contrast on lightness only, so the S-curve doesn't push saturation around.
        val lc = curve(l2.coerceIn(0.0, 1.0))
        val f = if (l2 > 1e-6) minOf(1.0, lc / l2) else 1.0
        val a3 = a2 * f
        val b3 = b2 * f

        // Back to linear sRGB.
        val l1 = (lc + 0.3963377774 * a3 + 0.2158037573 * b3).pow3()
        val m1 = (lc - 0.1055613458 * a3 - 0.0638541728 * b3).pow3()
        val s1 = (lc - 0.0894841775 * a3 - 1.2914855480 * b3).pow3()
        r = 4.0767416621 * l1 - 3.3077115913 * m1 + 0.2309699292 * s1
        g = -1.2684380046 * l1 + 2.6097574011 * m1 - 0.3413193965 * s1
        b = -0.0041960863 * l1 - 0.7034186147 * m1 + 1.7076147010 * s1

        out[0] = linearToSrgb(r).coerceIn(0.0, 1.0)
        out[1] = linearToSrgb(g).coerceIn(0.0, 1.0)
        out[2] = linearToSrgb(b).coerceIn(0.0, 1.0)
    }

    private fun curve(x: Double): Double {
        val lo = sigmoid(-contrast * pivot)
        val hi = sigmoid(contrast * (1 - pivot))
        val g = (sigmoid(contrast * (x - pivot)) - lo) / (hi - lo)
        return black + (white - black) * g
    }

    /** The look as a cube of ARGB ints, indexed [r][g][b], as Media3's SingleColorLut wants. */
    override fun cube(size: Int): Array<Array<IntArray>> {
        val out = DoubleArray(3)
        val n = (size - 1).toDouble()
        return Array(size) { ri ->
            Array(size) { gi ->
                IntArray(size) { bi ->
                    map(ri / n, gi / n, bi / n, out)
                    (0xFF shl 24) or (to8(out[0]) shl 16) or (to8(out[1]) shl 8) or to8(out[2])
                }
            }
        }
    }

    /** The same cube as packed floats for the CPU photo path: index ((r*N+g)*N+b)*3. */
    override fun floatCube(size: Int): FloatArray {
        val out = DoubleArray(3)
        val n = (size - 1).toDouble()
        val data = FloatArray(size * size * size * 3)
        var i = 0
        for (ri in 0 until size) for (gi in 0 until size) for (bi in 0 until size) {
            map(ri / n, gi / n, bi / n, out)
            data[i++] = out[0].toFloat(); data[i++] = out[1].toFloat(); data[i++] = out[2].toFloat()
        }
        return data
    }
}

private fun to8(v: Double) = (v * 255.0 + 0.5).toInt().coerceIn(0, 255)
private fun sigmoid(x: Double) = 1.0 / (1.0 + exp(-x))
private fun cbrt(x: Double) = Math.cbrt(x)
private fun Double.pow3() = this * this * this
private fun srgbToLinear(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
private fun linearToSrgb(c: Double): Double {
    val v = if (c < 0) 0.0 else c
    return if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055
}
