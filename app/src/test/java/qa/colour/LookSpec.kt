package qa.colour

/**
 * What each look is meant to do to colour (its target), and how far it may drift before a test fails.
 *
 * Target: reference Lab with chroma scaled by [chromaScale] and a small warm shift ([warmA], [warmB]).
 * "Delta E" in the tests is CIEDE2000 between the look's output and that target.
 * Rough scale: under 1 is invisible, 2 to 3 is noticeable side by side, over 6 is an obvious change.
 */
data class LookSpec(
    val name: String,
    val chromaScale: Double,
    val warmA: Double,
    val warmB: Double,
    val monochrome: Boolean = false,
    // Closeness to the target look
    val maxMeanDeltaE: Double,
    val maxPatchDeltaE: Double,
    // Saturation: average output chroma / input chroma over coloured patches
    val chromaGainRange: ClosedFloatingPointRange<Double>,
    // Skin: people notice skin first, so it gets its own limits
    val maxSkinChromaGain: Double,
    val maxSkinHueShift: Double,
    // Sky and foliage hue drift in degrees (stops cyan skies and neon grass)
    val maxSkyFoliageHueShift: Double,
    // Neutrals: greys stay grey, with an allowed warm tint in b*
    val maxNeutralA: Double,
    val neutralBShift: ClosedFloatingPointRange<Double>,
    // Tone: keep highlight and shadow detail (gentle contrast, film-like)
    val maxWhiteL: Double = 98.5,
    val maxShadowLoss: Double = 6.0,
    val maxContrastGain: Double = 1.15,
    // Mono only: largest colour (C*) allowed in any output, for a faint paper tone at most
    val maxMonoChroma: Double = 0.0,
) {
    fun target(ref: Lab): Lab =
        if (monochrome) Lab(ref.l, 0.0, warmB)
        else Lab(ref.l, ref.a * chromaScale + warmA, ref.b * chromaScale + warmB)

    companion object {
        /** Any look whose average saturation boost passes this reads as stock-phone "punchy" processing. */
        const val OVERSATURATION_GUARD = 1.25

        val NATURAL = LookSpec(
            name = "Natural", chromaScale = 1.0, warmA = 0.0, warmB = 0.0,
            maxMeanDeltaE = 1.5, maxPatchDeltaE = 3.5,
            chromaGainRange = 0.95..1.05, maxSkinChromaGain = 1.05, maxSkinHueShift = 2.0,
            maxSkyFoliageHueShift = 3.0, maxNeutralA = 1.0, neutralBShift = -1.0..1.0,
        )
        val CLASSIC = LookSpec(
            name = "Classic", chromaScale = 0.92, warmA = 0.5, warmB = 2.5,
            maxMeanDeltaE = 3.0, maxPatchDeltaE = 7.0,
            chromaGainRange = 0.82..1.05, maxSkinChromaGain = 1.08, maxSkinHueShift = 4.0,
            maxSkyFoliageHueShift = 6.0, maxNeutralA = 2.0, neutralBShift = 0.5..5.0,
        )
        val VIVID = LookSpec(
            name = "Vivid", chromaScale = 1.12, warmA = 0.5, warmB = 1.5,
            maxMeanDeltaE = 3.5, maxPatchDeltaE = 8.0,
            chromaGainRange = 1.02..1.20, maxSkinChromaGain = 1.12, maxSkinHueShift = 5.0,
            maxSkyFoliageHueShift = 8.0, maxNeutralA = 2.0, neutralBShift = 0.0..4.0,
            maxContrastGain = 1.25, maxShadowLoss = 8.0,
        )
        val MONO = LookSpec(
            name = "Mono", chromaScale = 0.0, warmA = 0.0, warmB = 1.0, monochrome = true,
            // Mono uses a red-filter response on purpose, so coloured patches change brightness: looser Delta E.
            maxMeanDeltaE = 7.0, maxPatchDeltaE = 14.0,
            chromaGainRange = 0.0..1.0, maxSkinChromaGain = 1.0, maxSkinHueShift = 360.0,
            maxSkyFoliageHueShift = 360.0, maxNeutralA = 1.0, neutralBShift = -1.0..3.0,
            maxContrastGain = 1.3, maxShadowLoss = 12.0, maxMonoChroma = 4.0,
        )

        val byName = listOf(NATURAL, CLASSIC, VIVID, MONO).associateBy { it.name }
    }
}
