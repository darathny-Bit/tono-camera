package qa.film

import app.tono.camera.FilmBase
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.colour.ColourScience
import qa.film.FilmBenchmark.contrast
import qa.film.FilmBenchmark.lab
import qa.film.FilmBenchmark.lookFor
import kotlin.math.abs

/**
 * Benchmarks every Tono film base against its researched target ([FilmSpec]), then checks the
 * relationships between bases that public comparisons agree on.
 */
class FilmBenchmarkTest {

    companion object {
        private val results = mutableMapOf<String, FilmBenchmark.Result>()
        private val notes = mutableListOf<String>()

        fun result(id: String) = results.getOrPut(id) { FilmBenchmark.evaluate(FilmSpec.ALL.getValue(id)) }

        @JvmStatic
        @AfterClass
        fun report() {
            FilmSpec.ALL.keys.forEach { result(it) }
            FilmBenchmark.writeReport(FilmSpec.ALL.keys.map { result(it) }, notes)
        }
    }

    private fun assertBase(id: String) {
        val r = result(id)
        assertTrue("$id: ${r.failures.joinToString("; ")}  metrics=${r.metrics.mapValues { "%.2f".format(it.value) }}", r.failures.isEmpty())
    }

    @Test fun everyRealBaseHasASpec() {
        val missing = FilmBase.COLOUR.map { it.id }.filter { it !in FilmSpec.ALL }
        assertTrue("no benchmark target for $missing", missing.isEmpty())
    }

    @Test fun everyday() = assertBase("everyday")
    @Test fun bold() = assertBase("bold")
    @Test fun soft() = assertBase("soft")
    @Test fun mutedChrome() = assertBase("muted_chrome")
    @Test fun trueColour() = assertBase("true_colour")
    @Test fun richChrome() = assertBase("rich_chrome")
    @Test fun portraitHi() = assertBase("portrait_hi")
    @Test fun portraitSoft() = assertBase("portrait_soft")
    @Test fun streetNeg() = assertBase("street_neg")
    @Test fun amberPrint() = assertBase("amber_print")
    @Test fun cinema() = assertBase("cinema")
    @Test fun silverBleach() = assertBase("silver_bleach")

    @Test fun saturationOrderMatchesComparisons() {
        // Least to most saturated, as comparison guides rank the styles.
        val order = listOf("silver_bleach", "cinema", "muted_chrome", "portrait_soft", "portrait_hi", "everyday", "rich_chrome", "bold")
        val sats = order.map { it to result(it).metrics.getValue("saturation") }
        notes += "Saturation order: " + sats.joinToString(" < ") { "%s x%.2f".format(it.first, it.second) }
        for ((a, b) in sats.zipWithNext()) assertTrue("${a.first} (x%.2f) should be less saturated than ${b.first} (x%.2f)".format(a.second, b.second), a.second < b.second)
    }

    @Test fun contrastOrderMatchesComparisons() {
        val c = FilmSpec.ALL.keys.associateWith { contrast(lookFor(it)) }
        notes += "Mid-tone contrast: " + c.entries.sortedBy { it.value }.joinToString(", ") { "%s %.2f".format(it.key, it.value) }
        // Flattest: the soft portrait negative and the cinema base.
        val flattest = c.entries.sortedBy { it.value }.take(2).map { it.key }.toSet()
        assertTrue("flattest should be portrait_soft and cinema, got $flattest", flattest == setOf("portrait_soft", "cinema"))
        // Hardest: bold slide, street negative and silver bleach all beat the neutral everyday base.
        for (id in listOf("bold", "street_neg", "silver_bleach")) assertTrue("$id should be harder than everyday", c.getValue(id) > c.getValue("everyday"))
        assertTrue("soft slide should be softer than everyday", c.getValue("soft") < c.getValue("everyday"))
        assertTrue("portrait_hi should be harder than portrait_soft", c.getValue("portrait_hi") > c.getValue("portrait_soft"))
    }

    @Test fun skiesTurnOppositeWaysInTheTwoClassicLooks() {
        // Side-by-side comparisons: muted chrome pushes blue sky toward cyan, street negative toward magenta.
        val sky = intArrayOf(98, 122, 157)
        val ref = ColourScience.srgbToLab(floatArrayOf(sky[0] / 255f, sky[1] / 255f, sky[2] / 255f)).hue
        val chrome = lab(lookFor("muted_chrome"), sky[0], sky[1], sky[2]).hue
        val neg = lab(lookFor("street_neg"), sky[0], sky[1], sky[2]).hue
        notes += "Sky hue: input %.0f°, muted chrome %.0f°, street negative %.0f°".format(ref, chrome, neg)
        assertTrue("muted chrome sky should turn toward cyan", ColourScience.hueDelta(ref, chrome) < -2)
        assertTrue("street negative sky should turn toward magenta", ColourScience.hueDelta(ref, neg) > 2)
    }

    @Test fun streetNegativeSplitsTealShadowsAndWarmHighlights() {
        val r = result("street_neg").metrics
        assertTrue("shadows should be teal (a* < 0)", r.getValue("shadowA") < -0.6)
        assertTrue("highlights should be warmer than shadows", r.getValue("highlightB") - r.getValue("shadowB") > 1.0)
    }

    @Test fun amberPrintHasAmberHighlights() {
        val amber = result("amber_print").metrics.getValue("highlightB")
        val everyday = result("everyday").metrics.getValue("highlightB")
        notes += "Highlight b*: amber print %+.1f vs everyday %+.1f".format(amber, everyday)
        assertTrue("amber print highlights should be clearly warmer", amber - everyday > 1.8)
    }

    @Test fun boldSlideHasDeeperGreensThanEveryday() {
        val g = intArrayOf(70, 148, 73)
        val bold = lab(lookFor("bold"), g[0], g[1], g[2]); val every = lab(lookFor("everyday"), g[0], g[1], g[2])
        assertTrue("bold greens should be more saturated", bold.chroma > every.chroma * 1.15)
    }

    @Test fun monoBasesHaveNoColourAndFiltersWork() {
        for (b in FilmBase.MONO.filter { it.id != "sepia" }) {
            val look = lookFor(b.id)
            val maxC = qa.colour.ReferenceScenes.all.maxOf { ColourScience.srgbToLab(look(it.rgb())).chroma }
            assertTrue("${b.id} has colour (C* %.1f)".format(maxC), maxC < 1.0)
        }
        val sky = intArrayOf(70, 120, 190)
        val plain = lab(lookFor("fine_mono"), sky[0], sky[1], sky[2]).l
        val red = lab(lookFor("fine_mono_r"), sky[0], sky[1], sky[2]).l
        val ye = lab(lookFor("fine_mono_ye"), sky[0], sky[1], sky[2]).l
        notes += "Mono sky L*: no filter %.1f, yellow %.1f, red %.1f".format(plain, ye, red)
        assertTrue("red filter should darken blue sky a lot", plain - red > 6)
        assertTrue("yellow filter should darken sky a little", plain - ye in 1.0..(plain - red))
        val skin = intArrayOf(194, 150, 130)
        assertTrue("green filter should darken skin", lab(lookFor("fine_mono_g"), skin[0], skin[1], skin[2]).l < lab(lookFor("fine_mono"), skin[0], skin[1], skin[2]).l)
        assertTrue("fine mono should be harder than plain mono", contrast(lookFor("fine_mono")) > contrast(lookFor("plain_mono")))
        val sepia = lab(lookFor("sepia"), 128, 128, 128)
        assertTrue("sepia should be brown", sepia.b > 5 && abs(sepia.a) < sepia.b)
    }

    @Test fun everyBaseVisiblyDiffersFromNatural() {
        // Near-neutral bases (everyday, soft, true colour, portrait) stay close to the phone's own
        // rendering on purpose, but none may be a no-op; the strong-character bases must be obvious.
        val strong = setOf("bold", "muted_chrome", "street_neg", "cinema", "silver_bleach", "rich_chrome")
        for (id in FilmSpec.ALL.keys) {
            val d = result(id).metrics.getValue("fromNatural")
            val min = if (id in strong) 3.0 else 0.9
            assertTrue("$id only %.2f ΔE from the unprocessed photo (needs %.1f)".format(d, min), d > min)
        }
    }
}
