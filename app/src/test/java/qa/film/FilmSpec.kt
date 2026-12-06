package qa.film

import qa.colour.ColourScience
import qa.colour.Lab
import qa.colour.Patch
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * What each Tono film base should do to colour, written as CIELAB targets.
 *
 * The targets are our own estimates, drawn from public descriptions and comparisons of the
 * film-simulation styles recipes are built on (see docs/FILM_RECIPES.md for sources):
 * a ColorChecker ΔE2000 study at 5000K (photoratio, note.com), the camera maker's own
 * one-line descriptions, and comparison guides (fujixrecipe.com, x-alchemy.app).
 * Where sources only describe a direction ("muted", "teal shadows"), the size is our estimate,
 * so tolerances are wide enough for that but tight enough that the character must be there.
 *
 * Hue bands use CIELAB hue: red ~30°, yellow ~90°, green ~140°, cyan ~200°, blue/sky ~260°.
 * Hue shifts: + turns counter-clockwise (red toward yellow, green toward cyan, blue toward magenta).
 */
data class FilmSpec(
    val baseId: String,
    val why: String,
    /** (input L*, output L*) anchors for greys; straight lines between them. */
    val tone: List<Pair<Double, Double>>,
    val saturation: Double,
    val red: Double = 1.0,
    val yellow: Double = 1.0,
    val green: Double = 1.0,
    val blue: Double = 1.0,
    val redShift: Double = 0.0,
    val yellowShift: Double = 0.0,
    val greenShift: Double = 0.0,
    val blueShift: Double = 0.0,
    val skinChroma: Double = 1.0,
    /** a*, b* added to dark greys (shadow tint) and light greys (highlight tint). */
    val shadowTint: Pair<Double, Double> = 0.0 to 0.0,
    val highlightTint: Pair<Double, Double> = 0.0 to 0.0,
    // Tolerances
    val maxMeanDeltaE: Double = 3.0,
    val maxPatchDeltaE: Double = 8.0,
    val satTolerance: Double = 0.07,
    val tintTolerance: Double = 1.3,
    val maxSkinHueDrift: Double = 6.0,
) {
    fun toneAt(l: Double): Double {
        for (i in 0 until tone.size - 1) {
            val (x0, y0) = tone[i]; val (x1, y1) = tone[i + 1]
            if (l <= x1) return y0 + (y1 - y0) * ((l - x0) / (x1 - x0)).coerceIn(0.0, 1.0)
        }
        return tone.last().second
    }

    fun target(ref: Lab, group: Patch.Group): Lab {
        val l = toneAt(ref.l)
        val h = ref.hue
        fun band(center: Double, width: Double) = exp(-0.5 * (ColourScience.hueDelta(center, h) / width).pow(2))
        val wr = band(30.0, 22.0); val wy = band(90.0, 22.0); val wg = band(140.0, 28.0); val wb = band(262.0, 30.0)
        var scale = saturation * (1 + wr * (red - 1)) * (1 + wy * (yellow - 1)) * (1 + wg * (green - 1)) * (1 + wb * (blue - 1))
        var shift = wr * redShift + wy * yellowShift + wg * greenShift + wb * blueShift
        if (group == Patch.Group.SKIN) { scale = skinChroma; shift = 0.0 }
        // Hue is meaningless for greys: shift only coloured patches.
        val cw = (ref.chroma / 20.0).coerceIn(0.0, 1.0)
        val c = ref.chroma * scale
        val hr = Math.toRadians(h + shift * cw)
        val t = (l / 100.0).coerceIn(0.0, 1.0)
        val nw = 1 - 0.5 * cw
        val sw = (1 - t).pow(1.5) * nw; val hw = t.pow(1.5) * nw
        return Lab(
            l,
            c * cos(hr) + shadowTint.first * sw + highlightTint.first * hw,
            c * sin(hr) + shadowTint.second * sw + highlightTint.second * hw,
        )
    }

    companion object {
        private val L = listOf(0.0, 20.0, 35.0, 50.0, 65.0, 80.0, 95.0, 100.0)
        private fun curve(vararg out: Double) = L.zip(out.toList())

        val ALL = listOf(
            FilmSpec(
                "everyday", "Neutral all-rounder; ΔE study: reds and yellows pushed, greens and blues held back, blacks tightened.",
                curve(0.0, 17.0, 32.5, 49.0, 65.5, 81.0, 95.5, 99.5),
                saturation = 1.05, red = 1.05, yellow = 1.08, green = 0.93, blue = 0.97, skinChroma = 1.05,
            ),
            FilmSpec(
                "bold", "Highly vivid landscape film: much higher saturation, high contrast, deep greens, bluer sky.",
                curve(0.0, 14.5, 30.5, 48.0, 65.5, 82.0, 96.5, 100.0),
                saturation = 1.30, green = 1.06, blue = 1.04, red = 1.02, skinChroma = 1.15, satTolerance = 0.09,
                maxMeanDeltaE = 3.5,
            ),
            FilmSpec(
                "soft", "Gentler colour and contrast; flattering skin, slightly stronger blues and greens.",
                curve(0.0, 18.5, 33.5, 50.0, 65.5, 80.5, 95.0, 99.0),
                saturation = 1.04, green = 1.05, blue = 1.05, skinChroma = 0.98,
            ),
            FilmSpec(
                "muted_chrome", "Soft muted colour with deep shadow contrast; slightly darker; skies toward cyan; cool shadows.",
                curve(0.0, 15.5, 31.0, 47.5, 64.0, 79.0, 92.5, 97.0),
                saturation = 0.80, red = 0.94, green = 0.86, blue = 0.97, greenShift = -4.0, blueShift = -7.0,
                skinChroma = 0.90, shadowTint = -0.5 to -2.0, highlightTint = 0.3 to 1.0,
            ),
            FilmSpec(
                "true_colour", "Accurate colour with firm, hard tonality; greens calmed, yellows warm, blues emphasised.",
                curve(0.0, 16.0, 32.0, 49.5, 66.0, 81.5, 95.5, 99.5),
                saturation = 1.04, yellow = 1.04, green = 0.95, blue = 1.06, yellowShift = -2.0, skinChroma = 1.03,
            ),
            FilmSpec(
                "rich_chrome", "Rich colour for strong emotion (few public measurements: lower-confidence target).",
                curve(0.0, 15.0, 31.0, 48.0, 65.5, 81.5, 95.5, 99.5),
                saturation = 1.14, red = 1.06, blue = 1.06, green = 0.95, skinChroma = 1.06, satTolerance = 0.09,
            ),
            FilmSpec(
                "portrait_hi", "Portrait negative with more snap: restrained colour, warm skin, tighter blacks.",
                curve(0.0, 17.5, 33.0, 49.5, 65.5, 80.5, 95.0, 99.0),
                saturation = 0.92, green = 0.93, skinChroma = 0.97, highlightTint = 0.3 to 0.7,
            ),
            FilmSpec(
                "portrait_soft", "The flattest tone curve; soft gradation; natural skin; low saturation.",
                curve(0.0, 20.5, 35.0, 50.0, 64.5, 79.0, 93.5, 98.5),
                saturation = 0.88, green = 0.92, skinChroma = 0.93,
            ),
            FilmSpec(
                "street_neg", "Hard tonality, darker; teal/cyan-green shadows, warm-magenta highlights; olive greens; sky toward magenta; reds toward orange.",
                curve(0.0, 13.0, 28.5, 45.5, 62.5, 78.5, 92.5, 97.0),
                saturation = 0.90, green = 0.86, yellow = 1.05, redShift = 3.0, greenShift = -6.0, blueShift = 6.0,
                skinChroma = 0.97, shadowTint = -2.5 to -1.5, highlightTint = 1.5 to 1.5, maxMeanDeltaE = 3.5,
                maxPatchDeltaE = 9.0,
            ),
            FilmSpec(
                "amber_print", "Amber-tinted highlights and rich, opened-up shadows like a print; greens and sky quieter.",
                curve(0.0, 19.5, 34.5, 50.0, 65.0, 79.5, 93.5, 98.0),
                saturation = 0.98, red = 1.05, yellow = 1.05, green = 0.85, blue = 0.86, skinChroma = 1.04,
                highlightTint = 1.0 to 6.5, maxMeanDeltaE = 3.5,
            ),
            FilmSpec(
                "cinema", "Soft colour, low saturation, very low contrast for a graded, cinematic look.",
                curve(0.0, 21.0, 34.5, 49.0, 63.5, 78.0, 92.0, 96.5),
                saturation = 0.73, green = 0.95, skinChroma = 0.80, shadowTint = -0.3 to -0.5,
            ),
            FilmSpec(
                "silver_bleach", "Strongly reduced saturation, high contrast, colours pushed cool.",
                curve(0.0, 12.5, 28.5, 49.0, 67.0, 83.0, 96.0, 99.0),
                saturation = 0.47, red = 0.88, skinChroma = 0.42, shadowTint = -0.2 to -0.8, satTolerance = 0.08,
                maxSkinHueDrift = 12.0,
            ),
        ).associateBy { it.baseId }
    }
}
