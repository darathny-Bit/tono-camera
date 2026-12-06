package qa.film

import app.tono.camera.FilmLook
import app.tono.camera.FilmRecipe
import qa.colour.ColourScience
import qa.colour.Lab
import qa.colour.Patch
import qa.colour.ReferenceScenes
import java.io.File
import kotlin.math.abs

/** Measures one film base (with default recipe settings) against its [FilmSpec]. */
object FilmBenchmark {

    data class Row(val patch: Patch, val ref: Lab, val target: Lab, val out: Lab, val deltaE: Double)

    data class Result(val spec: FilmSpec, val rows: List<Row>, val metrics: Map<String, Double>, val failures: List<String>)

    fun lookFor(baseId: String, tweak: (FilmRecipe) -> FilmRecipe = { it }): (FloatArray) -> FloatArray {
        val look = FilmLook(tweak(FilmRecipe(id = "t", name = "t", baseId = baseId)))
        val out = DoubleArray(3)
        return { rgb ->
            look.map(rgb[0].toDouble(), rgb[1].toDouble(), rgb[2].toDouble(), out)
            floatArrayOf(out[0].toFloat(), out[1].toFloat(), out[2].toFloat())
        }
    }

    fun lab(look: (FloatArray) -> FloatArray, r: Int, g: Int, b: Int) =
        ColourScience.srgbToLab(look(floatArrayOf(r / 255f, g / 255f, b / 255f)))

    /** Average saturation change over clearly coloured, non-skin patches. */
    fun saturationGain(rows: List<Row>) = rows
        .filter { it.patch.group != Patch.Group.NEUTRAL && it.patch.group != Patch.Group.SKIN && it.ref.chroma > 12 }
        .map { it.out.chroma / it.ref.chroma }.average()

    fun evaluate(spec: FilmSpec): Result {
        val look = lookFor(spec.baseId)
        val rows = ReferenceScenes.all.map { p ->
            val ref = ColourScience.srgbToLab(p.rgb())
            val out = ColourScience.srgbToLab(look(p.rgb()))
            val target = spec.target(ref, p.group)
            Row(p, ref, target, out, ColourScience.deltaE2000(out, target))
        }
        val fails = mutableListOf<String>()
        fun check(ok: Boolean, msg: () -> String) { if (!ok) fails += msg() }

        val mean = rows.map { it.deltaE }.average()
        val worst = rows.maxBy { it.deltaE }
        check(mean <= spec.maxMeanDeltaE) { "mean ΔE %.2f > %.2f".format(mean, spec.maxMeanDeltaE) }
        check(worst.deltaE <= spec.maxPatchDeltaE) { "'${worst.patch.name}' ΔE %.2f > %.2f".format(worst.deltaE, spec.maxPatchDeltaE) }

        val sat = saturationGain(rows)
        check(abs(sat - spec.saturation) <= spec.satTolerance) {
            "saturation x%.2f, target x%.2f ± %.2f".format(sat, spec.saturation, spec.satTolerance)
        }

        val greys = ReferenceScenes.greyRamp(64).map { ColourScience.srgbToLab(look(it)) to ColourScience.srgbToLab(it) }
        val darks = greys.filter { it.second.l in 15.0..40.0 }.map { it.first }
        val lights = greys.filter { it.second.l in 70.0..92.0 }.map { it.first }
        val shA = darks.map { it.a }.average(); val shB = darks.map { it.b }.average()
        val hiA = lights.map { it.a }.average(); val hiB = lights.map { it.b }.average()
        fun expectTint(name: String, got: Double, want: Double) =
            check(abs(got - want) <= spec.tintTolerance) { "$name %.2f, target %.2f ± %.1f".format(got, want, spec.tintTolerance) }
        // Targets are the full tint at the ends; mid-range greys carry about 60% of it.
        expectTint("shadow a*", shA, spec.shadowTint.first * 0.6)
        expectTint("shadow b*", shB, spec.shadowTint.second * 0.6)
        expectTint("highlight a*", hiA, spec.highlightTint.first * 0.6)
        expectTint("highlight b*", hiB, spec.highlightTint.second * 0.6)

        val skin = rows.filter { it.patch.group == Patch.Group.SKIN && it.ref.chroma >= 10 }
        val skinDrift = skin.maxOf { abs(ColourScience.hueDelta(it.ref.hue, it.out.hue)) }
        check(skinDrift <= spec.maxSkinHueDrift) { "skin hue moved %.1f° > %.1f°".format(skinDrift, spec.maxSkinHueDrift) }

        val ramp = ReferenceScenes.greyRamp().map { ColourScience.srgbToLab(look(it)).l }
        val reversals = ramp.zipWithNext().count { (a, b) -> b < a - 0.05 }
        check(reversals == 0) { "grey ramp reverses in $reversals places" }
        val hues = ReferenceScenes.hueRing().map { ColourScience.srgbToLab(look(it)).hue }
        val flips = hues.indices.count { i -> ColourScience.hueDelta(hues[i], hues[(i + 1) % hues.size]) <= 0.0 }
        check(flips == 0) { "hue order breaks in $flips places" }

        val metrics = linkedMapOf(
            "meanDeltaE" to mean, "maxDeltaE" to worst.deltaE, "saturation" to sat,
            "contrast" to contrast(look), "shadowA" to shA, "shadowB" to shB, "highlightA" to hiA, "highlightB" to hiB,
            "skinHueDrift" to skinDrift, "fromNatural" to rows.map { ColourScience.deltaE2000(it.out, it.ref) }.average(),
        )
        return Result(spec, rows, metrics, fails)
    }

    /** Mid-tone contrast: output L* span of input greys L* 30..80, relative to the input span. */
    fun contrast(look: (FloatArray) -> FloatArray): Double {
        fun greyOut(lStar: Double): Double {
            val rgb = ColourScience.labToSrgb(Lab(lStar, 0.0, 0.0))
            return ColourScience.srgbToLab(look(rgb)).l
        }
        return (greyOut(80.0) - greyOut(30.0)) / 50.0
    }

    fun writeReport(results: List<Result>, extra: List<String>) {
        val dir = File("build/reports/film").apply { mkdirs() }
        val sb = StringBuilder()
        sb.appendLine("# Film base benchmark\n")
        sb.appendLine("Each Tono film base with default recipe settings, measured on the 24-patch chart plus skin, sky and foliage, against targets drawn from public descriptions of each film-simulation style. ΔE is CIEDE2000 to the target.\n")
        sb.appendLine("| Base | Pass | Mean ΔE | Max ΔE | Saturation (target) | Contrast | Shadow a/b | Highlight a/b | ΔE from Natural |")
        sb.appendLine("|---|---|---|---|---|---|---|---|---|")
        for (r in results) {
            val m = r.metrics
            sb.appendLine(
                "| %s | %s | %.2f | %.2f | x%.2f (x%.2f) | %.2f | %+.1f / %+.1f | %+.1f / %+.1f | %.1f |".format(
                    r.spec.baseId, if (r.failures.isEmpty()) "yes" else "NO", m["meanDeltaE"], m["maxDeltaE"], m["saturation"],
                    r.spec.saturation, m["contrast"], m["shadowA"], m["shadowB"], m["highlightA"], m["highlightB"], m["fromNatural"],
                )
            )
        }
        for (r in results.filter { it.failures.isNotEmpty() }) {
            sb.appendLine("\n**${r.spec.baseId}** failed:")
            r.failures.forEach { sb.appendLine("- $it") }
        }
        if (extra.isNotEmpty()) {
            sb.appendLine("\n## Character checks\n")
            extra.forEach { sb.appendLine("- $it") }
        }
        File(dir, "film-report.md").writeText(sb.toString())
    }
}
