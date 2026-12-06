package qa.film

import app.tono.camera.FilmBase
import app.tono.camera.FilmLook
import app.tono.camera.FilmRecipe
import app.tono.camera.FilmTexture
import app.tono.camera.RecipeLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.colour.ColourScience
import qa.colour.Lab
import qa.film.FilmBenchmark.lab
import qa.film.FilmBenchmark.lookFor
import kotlin.math.abs
import kotlin.math.sqrt

/** Each recipe setting moves the picture the way recipe guides describe, and recipes read in correctly. */
class FilmRecipeTest {

    private fun grey(look: (FloatArray) -> FloatArray, lStar: Double): Lab =
        ColourScience.srgbToLab(look(ColourScience.labToSrgb(Lab(lStar, 0.0, 0.0))))

    private val base = "everyday"

    @Test fun colourSettingChangesSaturationInOrder() {
        val red = intArrayOf(175, 54, 60)
        val c = (-4..4 step 2).map { v -> lab(lookFor(base) { it.copy(colour = v) }, red[0], red[1], red[2]).chroma }
        for ((a, b) in c.zipWithNext()) assertTrue("colour steps should raise saturation: $c", b > a)
        assertTrue("colour +4 vs -4 should be a big difference", c.last() / c.first() > 1.4)
    }

    @Test fun highlightSettingMovesOnlyHighlights() {
        val up = lookFor(base) { it.copy(highlight = 2.0) }; val down = lookFor(base) { it.copy(highlight = -2.0) }; val zero = lookFor(base)
        assertTrue("highlight +2 should brighten light greys", grey(up, 80.0).l > grey(zero, 80.0).l + 1.5)
        assertTrue("highlight -2 should hold light greys back", grey(down, 80.0).l < grey(zero, 80.0).l - 1.0)
        assertEquals("highlight should not move shadows", grey(zero, 25.0).l, grey(up, 25.0).l, 0.05)
    }

    @Test fun shadowSettingMovesOnlyShadows() {
        val up = lookFor(base) { it.copy(shadow = 2.0) }; val down = lookFor(base) { it.copy(shadow = -2.0) }; val zero = lookFor(base)
        assertTrue("shadow +2 should deepen shadows", grey(up, 30.0).l < grey(zero, 30.0).l - 1.5)
        assertTrue("shadow -2 should open shadows", grey(down, 30.0).l > grey(zero, 30.0).l + 1.5)
        assertEquals("shadow should not move highlights", grey(zero, 85.0).l, grey(up, 85.0).l, 0.05)
    }

    @Test fun dynamicRangeSoftensHighlights() {
        val l100 = grey(lookFor(base), 85.0).l
        val l200 = grey(lookFor(base) { it.copy(dynamicRange = FilmRecipe.DynamicRange.DR200) }, 85.0).l
        val l400 = grey(lookFor(base) { it.copy(dynamicRange = FilmRecipe.DynamicRange.DR400) }, 85.0).l
        assertTrue("DR400 < DR200 < DR100 in highlight brightness: $l400 $l200 $l100", l400 < l200 && l200 < l100)
    }

    @Test fun whiteBalanceShiftAndKelvinMoveTheRightWay() {
        val zero = grey(lookFor(base), 60.0)
        val red = grey(lookFor(base) { it.copy(wbRed = 4) }, 60.0)
        val lessBlue = grey(lookFor(base) { it.copy(wbBlue = -6) }, 60.0)
        assertTrue("+red shift should add red (a*)", red.a > zero.a + 1.5)
        assertTrue("-blue shift should warm (b* up)", lessBlue.b > zero.b + 3)
        val k3200 = grey(lookFor(base) { it.copy(whiteBalance = FilmRecipe.WhiteBalance.KELVIN, kelvin = 3200) }, 60.0)
        val k8000 = grey(lookFor(base) { it.copy(whiteBalance = FilmRecipe.WhiteBalance.KELVIN, kelvin = 8000) }, 60.0)
        assertTrue("3200K should render daylight blue", k3200.b < -8)
        assertTrue("8000K should render daylight warm", k8000.b > 4)
        val daylight = grey(lookFor(base) { it.copy(whiteBalance = FilmRecipe.WhiteBalance.DAYLIGHT) }, 60.0)
        assertTrue("daylight preset in daylight stays neutral", abs(daylight.b - zero.b) < 0.5)
        assertEquals("white balance keeps mid grey brightness", zero.l, red.l, 1.5)
    }

    @Test fun colourChromeDeepensStrongColoursNotGreys() {
        val strong = lookFor(base) { it.copy(colourChrome = FilmRecipe.Strength.STRONG) }; val off = lookFor(base)
        val red = intArrayOf(175, 54, 60)
        assertTrue("strong colour chrome should darken a saturated red", lab(strong, red[0], red[1], red[2]).l < lab(off, red[0], red[1], red[2]).l - 1.5)
        assertEquals("colour chrome leaves greys alone", grey(off, 50.0).l, grey(strong, 50.0).l, 0.05)
        val skin = intArrayOf(194, 150, 130)
        assertTrue("colour chrome barely touches pale skin", abs(lab(strong, skin[0], skin[1], skin[2]).l - lab(off, skin[0], skin[1], skin[2]).l) < 1.0)
    }

    @Test fun chromeBlueOnlyDeepensBlues() {
        val fx = lookFor(base) { it.copy(chromeBlue = FilmRecipe.Strength.STRONG) }; val off = lookFor(base)
        val blue = intArrayOf(56, 61, 150); val red = intArrayOf(175, 54, 60)
        assertTrue("blue should get deeper", lab(fx, blue[0], blue[1], blue[2]).l < lab(off, blue[0], blue[1], blue[2]).l - 1.5)
        assertEquals("red should not change", lab(off, red[0], red[1], red[2]).l, lab(fx, red[0], red[1], red[2]).l, 0.3)
    }

    @Test fun monoToningTintsTheRightWay() {
        val warm = grey(lookFor("fine_mono") { it.copy(monoWarm = 4) }, 50.0)
        val cool = grey(lookFor("fine_mono") { it.copy(monoWarm = -4) }, 50.0)
        val mg = grey(lookFor("fine_mono") { it.copy(monoMagenta = 4) }, 50.0)
        assertTrue(warm.b > 2 && cool.b < -2 && mg.a > 1)
    }

    @Test fun everyRecipeSettingKeepsToneSmooth() {
        val extremes = listOf<(FilmRecipe) -> FilmRecipe>(
            { it.copy(highlight = 4.0, shadow = 4.0, colour = 4) },
            { it.copy(highlight = -2.0, shadow = -2.0, colour = -4, dynamicRange = FilmRecipe.DynamicRange.DR400) },
            { it.copy(highlight = 4.0, shadow = -2.0, colourChrome = FilmRecipe.Strength.STRONG, chromeBlue = FilmRecipe.Strength.STRONG) },
        )
        for (b in FilmBase.ALL) for (t in extremes) {
            val look = lookFor(b.id, t)
            val ramp = qa.colour.ReferenceScenes.greyRamp().map { ColourScience.srgbToLab(look(it)).l }
            val rev = ramp.zipWithNext().count { (x, y) -> y < x - 0.05 }
            assertEquals("${b.id} tone reverses with extreme settings", 0, rev)
        }
    }

    @Test fun builtInRecipesAreValid() {
        val ids = RecipeLibrary.all.map { it.id }
        assertEquals("duplicate recipe ids", ids.size, ids.toSet().size)
        for (r in RecipeLibrary.all) {
            assertEquals("${r.name} is outside the allowed ranges", r.normalised(), r)
            assertTrue("${r.name} has an unknown base", FilmBase.ALL.any { it.id == r.baseId })
        }
        val ids2 = RecipeLibrary.popular.map { FilmLook(it).id }
        assertEquals("two popular recipes render identically", ids2.size, ids2.toSet().size)
    }

    @Test fun readsARecipeAsPublishedOnRecipeSites() {
        val text = """
            Film Simulation: Classic Chrome
            Dynamic Range: DR400
            Grain Effect: Weak, Small
            Color Chrome Effect: Strong
            Color Chrome FX Blue: Off
            White Balance: 5200K, +1 Red & -6 Blue
            Highlight: -1.5
            Shadow: -2 (Soft)
            Color: +2
            Sharpness: −2
            High ISO NR: -4
            Clarity: -3
            ISO: Auto, up to ISO 6400
            Exposure Compensation: +1/3 to +1 (typically)
        """.trimIndent()
        val p = FilmRecipe.parse(text, "x", "My recipe")
        val r = p.recipe
        assertTrue(p.foundBase)
        assertEquals(FilmBase.MUTED_CHROME.id, r.baseId)
        assertEquals(FilmRecipe.DynamicRange.DR400, r.dynamicRange)
        assertEquals(FilmRecipe.Grain.WEAK, r.grain); assertEquals(FilmRecipe.GrainSize.SMALL, r.grainSize)
        assertEquals(FilmRecipe.Strength.STRONG, r.colourChrome); assertEquals(FilmRecipe.Strength.OFF, r.chromeBlue)
        assertEquals(FilmRecipe.WhiteBalance.KELVIN, r.whiteBalance); assertEquals(5200, r.kelvin)
        assertEquals(1, r.wbRed); assertEquals(-6, r.wbBlue)
        assertEquals(-1.5, r.highlight, 0.0); assertEquals(-2.0, r.shadow, 0.0)
        assertEquals(2, r.colour); assertEquals(-2, r.sharpness); assertEquals(-3, r.clarity)
        assertTrue("ISO/NR/exposure lines are reported as skipped", p.skippedLines.size == 3)
    }

    @Test fun readsSimulationNamesAndAliases() {
        val cases = mapOf(
            "Classic Negative" to "street_neg", "Classic Neg." to "street_neg", "Nostalgic Neg." to "amber_print",
            "Eterna Bleach Bypass" to "silver_bleach", "Eterna" to "cinema", "Velvia/Vivid" to "bold",
            "Provia/Standard" to "everyday", "Astia/Soft" to "soft", "Pro Neg. Hi" to "portrait_hi",
            "Pro Neg. Std" to "portrait_soft", "Reala Ace" to "true_colour", "Acros+R" to "fine_mono_r",
            "Acros (or Acros+Y, Acros+R, Acros+G)" to "fine_mono", "Monochrome+Ye" to "plain_mono_ye",
            "Sepia" to "sepia", "Muted Chrome" to "muted_chrome", "Forte Chrome" to "rich_chrome",
        )
        for ((name, id) in cases) assertEquals(name, id, FilmBase.fromRecipeName(name)?.id)
    }

    @Test fun wbPresetsAndToningParse() {
        val r = FilmRecipe.parse("Film Simulation: Acros+G\nWhite Balance: Auto Ambience Priority, -2 Red & +2 Blue\nToning: WC +2 & MG -1", "x").recipe
        assertEquals("fine_mono_g", r.baseId)
        assertEquals(FilmRecipe.WhiteBalance.AUTO_AMBIENCE, r.whiteBalance)
        assertEquals(-2, r.wbRed); assertEquals(2, r.wbBlue)
        assertEquals(2, r.monoWarm); assertEquals(-1, r.monoMagenta)
        val f = FilmRecipe.parse("White Balance: Fluorescent 1, -6 Red, +2 Blue", "x").recipe
        assertEquals(FilmRecipe.WhiteBalance.FLUORESCENT_1, f.whiteBalance)
    }

    @Test fun textRoundTrips() {
        for (r in RecipeLibrary.all) {
            val back = FilmRecipe.parse(r.toText(), r.id).recipe.copy(builtIn = r.builtIn)
            // Mono recipes drop colour; colour recipes drop toning: compare what the text carries.
            val want = if (r.base.isMono) r.copy(colour = 0) else r.copy(monoWarm = 0, monoMagenta = 0)
            val wantG = if (want.grain == FilmRecipe.Grain.OFF) want.copy(grainSize = FilmRecipe.GrainSize.SMALL) else want
            assertEquals(r.name, wantG, back)
        }
    }

    @Test fun textureIsOffByDefaultAndGrainIsZeroMean() {
        assertFalse(FilmTexture(FilmRecipe("x", "x"), 4, 4).active)
        val w = 256; val h = 256
        val t = FilmTexture(FilmRecipe("x", "x", grain = FilmRecipe.Grain.STRONG), w, h)
        val row = IntArray(w) { 0xFF808080.toInt() }
        for (y in 0 until h) t.setLumaRow(y, row)
        t.prepare()
        var sum = 0.0; var sq = 0.0
        for (y in 0 until h) {
            val r = row.copyOf(); t.processRow(y, r)
            for (p in r) { val d = ((p shr 8) and 0xFF) - 128.0; sum += d; sq += d * d }
        }
        val n = w * h
        val mean = sum / n; val sd = sqrt(sq / n - mean * mean)
        assertTrue("grain shifts brightness: mean %.2f".format(mean), abs(mean) < 0.5)
        assertTrue("strong grain sd %.1f".format(sd), sd in 6.0..14.0)
    }

    @Test fun clarityAndSharpnessRaiseLocalContrast() {
        val w = 240; val h = 240
        // A soft vertical edge.
        fun edge(soft: Double) = Array(h) { IntArray(w) { x -> val v = (90 + 80.0 / (1 + kotlin.math.exp(-(x - 120) / soft))).toInt(); (0xFF shl 24) or (v shl 16) or (v shl 8) or v } }
        var src = edge(1.5)
        fun edgeSpan(r: FilmRecipe): Int {
            // (named for what clarity changes; sharpness shows up as a steeper step)
            val t = FilmTexture(r, w, h)
            for (y in 0 until h) t.setLumaRow(y, src[y])
            t.prepare()
            val row = src[120].copyOf(); t.processRow(120, row)
            // Steepest one-pixel step across the edge.
            return (100 until 140).maxOf { (row[it + 1] and 0xFF) - (row[it] and 0xFF) }
        }
        val plain = edgeSpan(FilmRecipe("x", "x"))
        assertTrue("sharpness +4 should steepen the edge", edgeSpan(FilmRecipe("x", "x", sharpness = 4)) > plain)
        fun span(r: FilmRecipe): Int {
            val t = FilmTexture(r, w, h)
            for (y in 0 until h) t.setLumaRow(y, src[y])
            t.prepare()
            val row = src[120].copyOf(); t.processRow(120, row)
            return (row[128] and 0xFF) - (row[112] and 0xFF)
        }
        src = edge(6.0)
        val plainSpan = span(FilmRecipe("x", "x"))
        assertTrue("clarity +5 should add local contrast", span(FilmRecipe("x", "x", clarity = 5)) > plainSpan + 2)
        assertTrue("clarity -5 should soften", span(FilmRecipe("x", "x", clarity = -5)) < plainSpan - 2)
    }
}
