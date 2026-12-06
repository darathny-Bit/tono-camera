package qa.film

import app.tono.camera.DngReader
import app.tono.camera.FilmRecipe
import app.tono.camera.RawDeveloper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.colour.ColourScience
import qa.colour.Lab
import qa.colour.ReferenceScenes
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** Raw development: reading DNGs, real white balance, colour, lens shading, highlights and DR. */
class RawDevelopTest {

    private fun develop(
        dng: ByteArray, recipe: FilmRecipe = FilmRecipe("t", "t"), zoom: Double = 1.0,
        targetMeanLog: Double? = null, nr: Boolean = false,
    ): Triple<RawDeveloper, IntArray, Int> {
        val raw = DngReader.read(ByteBuffer.wrap(dng))
        val dev = RawDeveloper(raw, recipe, zoom, targetMeanLog, nr)
        dev.prepare()
        val out = IntArray(dev.outWidth * dev.outHeight)
        val row = IntArray(dev.outWidth)
        for (y in 0 until dev.outHeight) { dev.renderRow(y, row); row.copyInto(out, y * dev.outWidth) }
        return Triple(dev, out, dev.outWidth)
    }

    private fun lab(p: Int) = ColourScience.srgbToLab(floatArrayOf(((p shr 16) and 0xFF) / 255f, ((p shr 8) and 0xFF) / 255f, (p and 0xFF) / 255f))

    private fun mean(out: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Lab {
        var l = 0.0; var a = 0.0; var b = 0.0; var n = 0
        for (y in y0 until y1) for (x in x0 until x1) { val c = lab(out[y * w + x]); l += c.l; a += c.a; b += c.b; n++ }
        return Lab(l / n, a / n, b / n)
    }

    private fun linear(v: Double) = doubleArrayOf(v, v, v)

    @Test fun readsBothByteOrdersAndTheTagsDngCreatorWrites() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val t = TestDng(order = order, orientation = 6)
            val raw = DngReader.read(ByteBuffer.wrap(t.build { _, _ -> linear(0.2) }))
            assertEquals(64, raw.width); assertEquals(48, raw.height)
            assertEquals(listOf(0, 1, 1, 2), raw.cfa.toList())
            assertEquals(64f, raw.black[3], 0.01f); assertEquals(1023f, raw.white, 0.01f)
            assertEquals(6, raw.orientation)
            assertEquals(0.55, raw.asShotNeutral!![0], 0.01)
            assertTrue(raw.forwardMatrix1 != null && raw.colorMatrix1 != null)
        }
    }

    @Test fun autoWhiteBalanceNeutralisesTheLight() {
        for (k in listOf(2856.0, 4000.0, 6504.0, 9000.0)) {
            val (_, out, w) = develop(TestDng(sceneKelvin = k).build { _, _ -> linear(0.18) })
            val g = mean(out, w, 8, 8, 56, 40)
            assertTrue("grey under ${k}K came out tinted: $g", abs(g.a) < 1.0 && abs(g.b) < 1.5)
        }
    }

    @Test fun recipeWhiteBalanceUsesTheRealLight() {
        // Tungsten light with the camera set to Daylight: warm/orange, like on a film camera.
        val tungsten = TestDng(sceneKelvin = 3000.0).build { _, _ -> linear(0.18) }
        val day = mean(develop(tungsten, FilmRecipe("t", "t", whiteBalance = FilmRecipe.WhiteBalance.DAYLIGHT)).second, 64, 8, 8, 56, 40)
        assertTrue("daylight WB under tungsten should be warm: $day", day.b > 15)
        // Daylight scene, camera at 3200K: blue.
        val daylight = TestDng(sceneKelvin = 5500.0).build { _, _ -> linear(0.18) }
        val k3200 = mean(develop(daylight, FilmRecipe("t", "t", whiteBalance = FilmRecipe.WhiteBalance.KELVIN, kelvin = 3200)).second, 64, 8, 8, 56, 40)
        assertTrue("3200K in daylight should be blue: $k3200", k3200.b < -15)
        // Matching Kelvin to the light gives neutral.
        val match = mean(develop(daylight, FilmRecipe("t", "t", whiteBalance = FilmRecipe.WhiteBalance.KELVIN, kelvin = 5500)).second, 64, 8, 8, 56, 40)
        assertTrue("5500K in 5500K light should be neutral: $match", abs(match.a) < 1.5 && abs(match.b) < 2.0)
    }

    @Test fun coloursComeOutAccurately() {
        // The colour checker in daylight, one patch per 8x8 block, exposed so mid grey stays mid grey.
        val patches = ReferenceScenes.colourChecker.filter { !it.name.startsWith("white") }
        val dng = TestDng(width = 8 * 6, height = 8 * 4, sceneKelvin = 6504.0).build { x, y ->
            val p = patches[((y / 8) * 6 + x / 8).coerceAtMost(patches.size - 1)]
            doubleArrayOf(lin(p.r), lin(p.g), lin(p.b))
        }
        val raw = DngReader.read(ByteBuffer.wrap(dng))
        val dev = RawDeveloper(raw, FilmRecipe("t", "t"), chromaNoiseReduction = false)
        dev.prepare()
        // Compare at a fixed exposure of 1 so the test isolates colour, not auto exposure.
        val f = RawDeveloper::class.java.getDeclaredField("exposure"); f.isAccessible = true; f.setDouble(dev, 1.0)
        val row = IntArray(dev.outWidth)
        var worst = 0.0; var sum = 0.0; var n = 0
        for ((i, p) in patches.withIndex()) {
            val by = (i / 6) * 8 + 4; val bx = (i % 6) * 8 + 4
            dev.renderRow(by, row)
            val out = lab(row[bx])
            val ref = ColourScience.srgbToLab(p.rgb())
            if (ref.l > 85) continue // the highlight shoulder may soften near-white patches
            val de = ColourScience.deltaE2000(out, ref)
            worst = maxOf(worst, de); sum += de; n++
        }
        assertTrue("mean ΔE %.2f, worst %.2f".format(sum / n, worst), sum / n < 1.5 && worst < 4.0)
    }

    private fun lin(c: Int): Double { val v = c / 255.0; return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }

    @Test fun lensShadingGainMapIsApplied() {
        val t = TestDng(vignette = 0.6, withGainMap = true)
        val (_, out, w) = develop(t.build { _, _ -> linear(0.18) })
        val centre = mean(out, w, 28, 20, 36, 28).l
        val corner = mean(out, w, 2, 2, 8, 8).l
        assertTrue("corner %.1f vs centre %.1f: shading not corrected".format(corner, centre), abs(corner - centre) < 1.5)
        val (_, plain, _) = develop(TestDng(vignette = 0.6).build { _, _ -> linear(0.18) })
        assertTrue("without a gain map the corner stays dark", mean(plain, w, 2, 2, 8, 8).l < mean(plain, w, 28, 20, 36, 28).l - 3)
    }

    @Test fun clippedHighlightsStayNeutral() {
        // Sensor clipped in every channel (exposure 3x on a white card) under warm light.
        val raw = DngReader.read(ByteBuffer.wrap(TestDng(sceneKelvin = 3200.0).build(exposure = 3.0) { _, _ -> linear(0.9) }))
        val dev = RawDeveloper(raw, FilmRecipe("t", "t"), chromaNoiseReduction = false)
        dev.prepare()
        val f = RawDeveloper::class.java.getDeclaredField("exposure"); f.isAccessible = true; f.setDouble(dev, 1.0)
        val w = dev.outWidth; val out = IntArray(w * dev.outHeight); val row = IntArray(w)
        for (y in 0 until dev.outHeight) { dev.renderRow(y, row); row.copyInto(out, y * w) }
        val c = mean(out, w, 8, 8, 56, 40)
        assertTrue("clipped white should not turn pink or cyan: $c", abs(c.a) < 1.0 && abs(c.b) < 1.0 && c.l > 90)
    }

    @Test fun dynamicRangeKeepsHighlightDetail() {
        // Two highlights at 1x and 2x of display white (the phone's JPEG would clip both).
        fun separation(dr: FilmRecipe.DynamicRange): Double {
            val dng = TestDng().build(exposure = 0.25) { x, _ -> linear(if (x < 32) 1.0 else 2.0) }
            val raw = DngReader.read(ByteBuffer.wrap(dng))
            val dev = RawDeveloper(raw, FilmRecipe("t", "t", dynamicRange = dr), chromaNoiseReduction = false)
            dev.prepare()
            val f = RawDeveloper::class.java.getDeclaredField("exposure"); f.isAccessible = true; f.setDouble(dev, 4.0 * 1.0)
            val row = IntArray(dev.outWidth); dev.renderRow(24, row)
            return lab(row[50]).l - lab(row[10]).l
        }
        val d100 = separation(FilmRecipe.DynamicRange.DR100)
        val d400 = separation(FilmRecipe.DynamicRange.DR400)
        assertTrue("DR400 should keep two highlight levels apart (%.1f) better than DR100 (%.1f)".format(d400, d100), d400 > d100 + 3)
    }

    @Test fun exposureMatchesThePhonesJpeg() {
        val dng = TestDng().build(exposure = 0.3) { x, y -> linear(0.05 + 0.6 * ((x + y) % 16) / 16.0) }
        for (target in listOf(ln(0.08), ln(0.2))) {
            val (_, out, w) = develop(dng, targetMeanLog = target)
            val got = RawDeveloper.meanLogLuminance(out, w, 48)
            assertEquals("brightness should match the JPEG's", target, got, 0.08)
        }
    }

    @Test fun zoomCropsTheCentre() {
        val (dev, out, w) = develop(TestDng().build { x, _ -> linear(if (x in 24 until 40) 0.6 else 0.05) }, zoom = 2.0)
        assertEquals(32, dev.outWidth); assertEquals(24, dev.outHeight)
        assertTrue("centre of a 2x crop should be the bright band", lab(out[12 * w + 16]).l > lab(out[12 * w + 1]).l + 20)
    }

    @Test fun chromaNoiseReductionCalmsColourSpeckle() {
        val rnd = java.util.Random(3)
        val dng = TestDng().build { _, _ -> DoubleArray(3) { (0.18 * (1 + 0.5 * rnd.nextGaussian())).coerceAtLeast(0.0) } }
        fun spread(nr: Boolean): Double {
            val (_, out, w) = develop(dng, nr = nr)
            val c = (0 until out.size).map { lab(out[it]) }
            return c.map { kotlin.math.hypot(it.a, it.b) }.average()
        }
        val off = spread(false); val on = spread(true)
        assertTrue("colour noise %.1f with NR vs %.1f without".format(on, off), on < off * 0.6)
    }

    @Test fun lumaIsUnchangedByChromaNoiseReduction() {
        val dng = TestDng().build { x, _ -> doubleArrayOf(if (x < 32) 0.5 else 0.1, 0.2, if (x < 32) 0.05 else 0.4) }
        val (_, a, w) = develop(dng, nr = false); val (_, b, _) = develop(dng, nr = true)
        val la = mean(a, w, 4, 4, 28, 44).l; val lb = mean(b, w, 4, 4, 28, 44).l
        assertEquals(la, lb, 1.5)
    }
}
