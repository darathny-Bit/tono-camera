package qa.colour

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * What each look is meant to do to colour (its target), and how far it may drift before a test fails.
 *
 * Classic and Vivid aim at a Leica-style rendering, as described in public reviews of the Leica LUX
 * app and Leica's own look descriptions (our own measured numbers, no Leica LUTs or assets):
 * deeper shadows and real light-and-shadow contrast instead of flat HDR, soft highlight roll-off,
 * restrained saturation with rich reds, calmer olive-leaning greens, deeper skies, natural skin,
 * and a warm, film-like white balance. Natural stays true to the input.
 *
 * "Delta E" is CIEDE2000 between the look's output and its target: under 1 is invisible,
 * 2 to 3 is noticeable side by side, over 6 is an obvious change.
 */
data class LookSpec(
    val name: String,
    /** Target lightness curve as (input L*, output L*) anchors; straight lines between them. */
    val toneAnchors: List<Pair<Double, Double>> = listOf(0.0 to 0.0, 100.0 to 100.0),
    val chromaScale: Double = 1.0,
    val redChroma: Double = 1.0,
    val greenChroma: Double = 1.0,
    val greenHueShift: Double = 0.0,
    val blueChroma: Double = 1.0,
    val skyDarken: Double = 0.0,
    val warmA: Double = 0.0,
    val warmB: Double = 0.0,
    val monochrome: Boolean = false,
    // Closeness to the target look
    val maxMeanDeltaE: Double,
    val maxPatchDeltaE: Double,
    /** The look must be visibly different from Natural (mean ΔE), so it never "does nothing". */
    val minDifferenceFromNatural: Double = 0.0,
    // Saturation: average output chroma / input chroma over coloured patches
    val chromaGainRange: ClosedFloatingPointRange<Double>,
    val maxSkinChromaGain: Double,
    val maxSkinHueShift: Double,
    val maxSkyFoliageHueShift: Double,
    // Neutrals: greys stay grey, with an allowed warm tint in b*
    val maxNeutralA: Double,
    val neutralBShift: ClosedFloatingPointRange<Double>,
    // Tone
    val blackDrop: ClosedFloatingPointRange<Double> = -2.0..6.0,
    val whiteL: ClosedFloatingPointRange<Double> = 80.0..98.5,
    val maxMidGreyShift: Double = 3.0,
    val maxMonoChroma: Double = 0.0,
) {
    fun tone(l: Double): Double {
        val a = toneAnchors
        for (i in 0 until a.size - 1) {
            val (x0, y0) = a[i]; val (x1, y1) = a[i + 1]
            if (l <= x1) return y0 + (y1 - y0) * ((l - x0) / (x1 - x0)).coerceIn(0.0, 1.0)
        }
        return a.last().second
    }

    fun target(ref: Lab, group: Patch.Group): Lab {
        val l = tone(ref.l)
        if (monochrome) return Lab(l, 0.0, warmB)
        val h = ref.hue
        // Smooth hue bands, so the target never has a seam that swaps neighbouring colours.
        fun band(center: Double, width: Double): Double {
            val d = ColourScience.hueDelta(center, h)
            return exp(-0.5 * (d / width).pow(2))
        }
        val wRed = band(20.0, 25.0); val wGreen = band(138.0, 28.0); val wBlue = band(255.0, 30.0)
        var scale = chromaScale * (1 + wRed * (redChroma - 1)) * (1 + wGreen * (greenChroma - 1)) * (1 + wBlue * (blueChroma - 1))
        val shift = wGreen * greenHueShift
        val dl = if (group == Patch.Group.SKY) -skyDarken * wBlue else 0.0
        if (group == Patch.Group.SKIN) scale = 1.0
        val c = ref.chroma * scale
        val hr = Math.toRadians(h + shift)
        // Skin keeps its own colour: the warm shift is for the scene, not for faces.
        val wa = if (group == Patch.Group.SKIN) 0.0 else warmA
        val wb = if (group == Patch.Group.SKIN) 0.0 else warmB
        return Lab(l + dl, c * cos(hr) + wa, c * sin(hr) + wb)
    }

    companion object {
        /** Any look whose average saturation boost passes this reads as stock-phone "punchy" processing. */
        const val OVERSATURATION_GUARD = 1.25
        const val MIN_DIFF_CLASSIC = 3.8
        const val MIN_DIFF_VIVID = 3.0

        val NATURAL = LookSpec(
            name = "Natural",
            maxMeanDeltaE = 1.5, maxPatchDeltaE = 3.5,
            chromaGainRange = 0.95..1.05, maxSkinChromaGain = 1.05, maxSkinHueShift = 2.0,
            maxSkyFoliageHueShift = 3.0, maxNeutralA = 1.0, neutralBShift = -1.0..1.0,
            blackDrop = -1.0..1.0, maxMidGreyShift = 1.0,
        )

        /** Leica-style classic: deep shadows, soft highlights, restrained warm colour. */
        val CLASSIC = LookSpec(
            name = "Classic",
            toneAnchors = listOf(0.0 to 0.0, 21.0 to 13.0, 36.0 to 29.5, 51.0 to 48.5, 66.0 to 65.0, 81.0 to 79.0, 96.5 to 92.5, 100.0 to 95.0),
            chromaScale = 0.86, redChroma = 1.08, greenChroma = 0.86, greenHueShift = -5.0, blueChroma = 1.0, skyDarken = 4.0,
            warmA = 0.8, warmB = 4.0,
            maxMeanDeltaE = 3.0, maxPatchDeltaE = 7.0, minDifferenceFromNatural = MIN_DIFF_CLASSIC,
            chromaGainRange = 0.78..0.94, maxSkinChromaGain = 1.08, maxSkinHueShift = 4.0,
            maxSkyFoliageHueShift = 8.0, maxNeutralA = 2.0, neutralBShift = 2.5..6.0,
            blackDrop = 5.0..11.0, whiteL = 89.0..95.0, maxMidGreyShift = 3.0,
        )

        /** Leica-style contemporary: more light-and-shadow contrast and richer colour, still natural skin. */
        val VIVID = LookSpec(
            name = "Vivid",
            toneAnchors = listOf(0.0 to 0.0, 21.0 to 12.0, 36.0 to 29.0, 51.0 to 49.5, 66.0 to 67.5, 81.0 to 82.5, 96.5 to 95.0, 100.0 to 97.5),
            chromaScale = 1.08, redChroma = 1.08, greenChroma = 0.92, greenHueShift = -4.0, blueChroma = 1.08, skyDarken = 5.0,
            warmA = 0.5, warmB = 2.5,
            maxMeanDeltaE = 3.5, maxPatchDeltaE = 8.0, minDifferenceFromNatural = MIN_DIFF_VIVID,
            chromaGainRange = 1.0..1.15, maxSkinChromaGain = 1.10, maxSkinHueShift = 5.0,
            maxSkyFoliageHueShift = 8.0, maxNeutralA = 2.0, neutralBShift = 1.0..5.0,
            blackDrop = 6.0..12.0, whiteL = 92.0..97.0, maxMidGreyShift = 3.0,
        )

        val MONO = LookSpec(
            name = "Mono", warmB = 1.0, monochrome = true,
            toneAnchors = listOf(0.0 to 0.0, 21.0 to 14.0, 51.0 to 50.0, 96.5 to 95.0, 100.0 to 97.0),
            // Mono uses a red-filter response on purpose, so coloured patches change brightness: looser Delta E.
            maxMeanDeltaE = 7.0, maxPatchDeltaE = 14.0, minDifferenceFromNatural = 4.0,
            chromaGainRange = 0.0..1.0, maxSkinChromaGain = 1.0, maxSkinHueShift = 360.0,
            maxSkyFoliageHueShift = 360.0, maxNeutralA = 1.0, neutralBShift = -1.0..3.0,
            blackDrop = 2.0..12.0, whiteL = 88.0..98.5, maxMidGreyShift = 4.0, maxMonoChroma = 4.0,
        )

        /** Auto starts from Classic (the viewfinder shows Classic); the per-scene blends are checked in AdaptiveColourTest. */
        val AUTO = CLASSIC.copy(name = "Auto")

        val byName = listOf(NATURAL, CLASSIC, AUTO, VIVID, MONO).associateBy { it.name }
    }
}
