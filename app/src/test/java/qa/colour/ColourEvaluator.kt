package qa.colour

import kotlin.math.abs

typealias LookFn = (FloatArray) -> FloatArray

data class PatchResult(val patch: Patch, val ref: Lab, val target: Lab, val out: Lab, val deltaE: Double) {
    val chromaGain get() = if (ref.chroma < 1e-6) 1.0 else out.chroma / ref.chroma
    val hueShift get() = ColourScience.hueDelta(ref.hue, out.hue)
}

data class LookResult(
    val spec: LookSpec,
    val patches: List<PatchResult>,
    val metrics: Map<String, Double>,
    val failures: List<String>,
) {
    val passed get() = failures.isEmpty()
}

/** Runs a look over the reference scenes and checks it against its [LookSpec]. */
object ColourEvaluator {

    fun evaluate(spec: LookSpec, look: LookFn): LookResult {
        val results = ReferenceScenes.all.map { p ->
            val ref = ColourScience.srgbToLab(p.rgb())
            val out = ColourScience.srgbToLab(look(p.rgb()))
            val target = spec.target(ref)
            PatchResult(p, ref, target, out, ColourScience.deltaE2000(out, target))
        }
        val fails = mutableListOf<String>()
        fun check(ok: Boolean, msg: () -> String) { if (!ok) fails += msg() }

        val meanDe = results.map { it.deltaE }.average()
        val worst = results.maxBy { it.deltaE }
        check(meanDe <= spec.maxMeanDeltaE) { "mean Delta E %.2f > %.2f: look has drifted from its target".format(meanDe, spec.maxMeanDeltaE) }
        check(worst.deltaE <= spec.maxPatchDeltaE) { "'${worst.patch.name}' Delta E %.2f > %.2f".format(worst.deltaE, spec.maxPatchDeltaE) }

        val coloured = results.filter { it.patch.group != Patch.Group.NEUTRAL && it.ref.chroma > 12 }
        val chromaGain = coloured.map { it.chromaGain }.average()
        check(chromaGain in spec.chromaGainRange) {
            "average saturation x%.2f outside %.2f..%.2f".format(chromaGain, spec.chromaGainRange.start, spec.chromaGainRange.endInclusive)
        }
        check(spec.monochrome || chromaGain <= LookSpec.OVERSATURATION_GUARD) {
            "average saturation x%.2f is oversaturated like stock phone processing (limit x%.2f)".format(chromaGain, LookSpec.OVERSATURATION_GUARD)
        }

        if (spec.monochrome) {
            val maxC = results.maxOf { it.out.chroma }
            check(maxC <= spec.maxMonoChroma) { "mono output has colour: C* %.1f > %.1f".format(maxC, spec.maxMonoChroma) }
        }

        // Hue is unstable for near-grey colours, so hue checks use only patches with real colour.
        val skin = results.filter { it.patch.group == Patch.Group.SKIN }
        // A ratio is unstable on pale, low-colour skin (C* under 15), so there the limit is on the
        // absolute chroma change instead: the same ratio applied to a C* of 15.
        val skinGain = skin.maxOf { if (it.ref.chroma >= 15) it.chromaGain else 1 + (it.out.chroma - it.ref.chroma) / 15.0 }
        val skinHue = skin.filter { it.ref.chroma >= 10 }.maxOf { abs(it.hueShift) }
        check(skinGain <= spec.maxSkinChromaGain) { "skin saturation x%.2f > x%.2f (skin looks orange/red)".format(skinGain, spec.maxSkinChromaGain) }
        check(skinHue <= spec.maxSkinHueShift) { "skin hue shifted %.1f° > %.1f°".format(skinHue, spec.maxSkinHueShift) }

        val skyFol = results.filter { it.patch.group == Patch.Group.SKY || it.patch.group == Patch.Group.FOLIAGE }
        val sfHue = skyFol.filter { it.ref.chroma >= 10 }.maxOf { abs(it.hueShift) }
        check(sfHue <= spec.maxSkyFoliageHueShift) { "sky/foliage hue shifted %.1f° > %.1f°".format(sfHue, spec.maxSkyFoliageHueShift) }

        val neutrals = results.filter { it.patch.group == Patch.Group.NEUTRAL }
        val neutralA = neutrals.maxOf { abs(it.out.a) }
        val neutralB = neutrals.map { it.out.b - it.ref.b }.average()
        check(neutralA <= spec.maxNeutralA) { "greys tinted green/magenta: |a*| %.2f > %.2f".format(neutralA, spec.maxNeutralA) }
        check(neutralB in spec.neutralBShift) {
            "grey warmth b* shift %.2f outside %.1f..%.1f".format(neutralB, spec.neutralBShift.start, spec.neutralBShift.endInclusive)
        }

        val white = neutrals.first { it.patch.name.startsWith("white") }
        val black = neutrals.first { it.patch.name.startsWith("black") }
        check(white.out.l <= spec.maxWhiteL) { "white patch L* %.1f > %.1f: highlights clipped".format(white.out.l, spec.maxWhiteL) }
        check(black.ref.l - black.out.l <= spec.maxShadowLoss) { "shadows crushed: black L* fell %.1f".format(black.ref.l - black.out.l) }
        val contrast = (white.out.l - black.out.l) / (white.ref.l - black.ref.l)
        check(contrast <= spec.maxContrastGain) { "contrast x%.2f > x%.2f (harsh, not film-like)".format(contrast, spec.maxContrastGain) }

        // Tone curve must never reverse (banding/solarising)
        val ramp = ReferenceScenes.greyRamp().map { ColourScience.srgbToLab(look(it)).l }
        val reversals = ramp.zipWithNext().count { (a, b) -> b < a - 0.05 }
        check(reversals == 0) { "grey ramp gets darker in $reversals places: tone curve not smooth" }

        // Hue order around the wheel must be kept (no colours swapping places)
        var hueFlips = 0
        if (!spec.monochrome) {
            val hues = ReferenceScenes.hueRing().map { ColourScience.srgbToLab(look(it)).hue }
            hueFlips = hues.indices.count { i -> ColourScience.hueDelta(hues[i], hues[(i + 1) % hues.size]) <= 0.0 }
            check(hueFlips == 0) { "hue order breaks in $hueFlips places: colours swap or posterise" }
        }

        val metrics = linkedMapOf(
            "meanDeltaE" to meanDe, "maxDeltaE" to worst.deltaE, "saturationGain" to chromaGain,
            "skinSaturationGainMax" to skinGain, "skinHueShiftMax" to skinHue, "skyFoliageHueShiftMax" to sfHue,
            "neutralTintA" to neutralA, "neutralWarmthB" to neutralB, "whiteL" to white.out.l,
            "contrastGain" to contrast, "toneReversals" to reversals.toDouble(), "hueFlips" to hueFlips.toDouble(),
        )
        return LookResult(spec, results, metrics, fails)
    }
}
