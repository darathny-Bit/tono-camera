package qa.adjust

import app.tono.camera.ColourAdjust
import app.tono.camera.ColourAdjust.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Darath's colour controls (2026-12-10). They must change only what each slider names, never
 * tint greys they shouldn't, never push colours out of range, and survive being saved.
 */
class ColourAdjustTest {
    private val out = DoubleArray(3)

    private fun map(s: Settings, r: Double, g: Double, b: Double): DoubleArray {
        ColourAdjust.map(s, r, g, b, out); return out.copyOf()
    }

    /** OKLab lightness, chroma, hue (degrees) of an sRGB colour. */
    private fun lch(c: DoubleArray): DoubleArray {
        val lab = DoubleArray(3)
        ColourAdjust.linearToOklab(ColourAdjust.srgbToLinear(c[0]), ColourAdjust.srgbToLinear(c[1]), ColourAdjust.srgbToLinear(c[2]), lab)
        return doubleArrayOf(lab[0], hypot(lab[1], lab[2]), Math.toDegrees(atan2(lab[2], lab[1])).let { if (it < 0) it + 360 else it })
    }

    private fun grid(step: Int = 6): List<DoubleArray> {
        val l = mutableListOf<DoubleArray>()
        for (r in 0..step) for (g in 0..step) for (b in 0..step) l += doubleArrayOf(r / step.toDouble(), g / step.toDouble(), b / step.toDouble())
        return l
    }

    private val red = doubleArrayOf(0.75, 0.18, 0.15)
    private val blue = doubleArrayOf(0.20, 0.35, 0.75)
    private val green = doubleArrayOf(0.25, 0.55, 0.22)
    private val skin = doubleArrayOf(0.85, 0.62, 0.50)
    private val dullBlue = doubleArrayOf(0.45, 0.50, 0.58)

    @Test fun noneChangesNothing() {
        for (c in grid()) {
            val o = map(Settings.NONE, c[0], c[1], c[2])
            for (i in 0..2) assertEquals(c[i], o[i], 1e-12)
        }
    }

    @Test fun roundTripThroughOklabIsExact() {
        // A setting that touches nothing on these colours still goes through the full conversion.
        val s = Settings(hue = FloatArray(8).also { it[3] = 1e-6f })
        for (c in grid()) {
            val o = map(s, c[0], c[1], c[2])
            for (i in 0..2) assertEquals("$i of ${c.toList()}", c[i], o[i], 2e-4)
        }
    }

    @Test fun greysStayGreyUnderSaturationVibranceAndMix() {
        val s = Settings(vibrance = 1f, saturation = 1f, hue = FloatArray(8) { 1f }, sat = FloatArray(8) { 1f }, lum = FloatArray(8) { 1f })
        for (v in listOf(0.02, 0.1, 0.3, 0.5, 0.8, 1.0)) {
            val o = map(s, v, v, v)
            for (i in 0..2) assertEquals("grey $v channel $i", v, o[i], 2e-3)
        }
    }

    @Test fun warmthWarmsAndKeepsGreyBrightness() {
        val g = 0.5
        val warm = map(Settings(warmth = 1f), g, g, g)
        val cool = map(Settings(warmth = -1f), g, g, g)
        println("warm ${warm.toList()} cool ${cool.toList()}")
        assertTrue(warm[0] > warm[2] + 0.1)
        assertTrue(cool[2] > cool[0] + 0.1)
        assertEquals(lch(doubleArrayOf(g, g, g))[0], lch(warm)[0], 0.02)
        assertEquals(lch(doubleArrayOf(g, g, g))[0], lch(cool)[0], 0.02)
        val magenta = map(Settings(tint = 1f), g, g, g)
        println("magenta ${magenta.toList()}")
        assertTrue("tint + is magenta", magenta[1] < magenta[0] - 0.05 && magenta[1] < magenta[2] - 0.05)
    }

    @Test fun saturationMinusOneIsMono() {
        val s = Settings(saturation = -1f)
        for (c in listOf(red, blue, green, skin)) {
            val o = map(s, c[0], c[1], c[2])
            assertTrue("${o.toList()}", abs(o[0] - o[1]) < 2e-3 && abs(o[1] - o[2]) < 2e-3)
            assertEquals("lightness kept", lch(c)[0], lch(o)[0], 2e-3)
        }
    }

    @Test fun saturationKeepsHue() {
        for (c in listOf(red, blue, green, skin)) {
            val o = map(Settings(saturation = 0.5f), c[0], c[1], c[2])
            assertTrue(lch(o)[1] > lch(c)[1])
            val dh = abs(lch(o)[2] - lch(c)[2]).let { minOf(it, 360 - it) }
            assertTrue("hue moved $dh for ${c.toList()}", dh < 3.0)
        }
    }

    @Test fun vibranceFavoursDullColoursAndSparesSkin() {
        val s = Settings(vibrance = 1f)
        fun gain(c: DoubleArray) = lch(map(s, c[0], c[1], c[2]))[1] / lch(c)[1]
        println("vibrance gain dull ${gain(dullBlue)} red ${gain(red)} skin ${gain(skin)}")
        assertTrue(gain(dullBlue) > gain(red))
        assertTrue(gain(dullBlue) > 1.3)
        assertTrue("skin spared", gain(skin) < gain(dullBlue))
        val sat = Settings(saturation = 1f)
        val skinSat = lch(map(sat, skin[0], skin[1], skin[2]))[1] / lch(skin)[1]
        assertTrue("vibrance gentler on skin than saturation", gain(skin) < skinSat)
    }

    @Test fun mixerChangesOnlyItsColour() {
        val bluePlus = Settings(sat = FloatArray(8).also { it[5] = 1f }, lum = FloatArray(8).also { it[5] = -1f })
        val b2 = map(bluePlus, blue[0], blue[1], blue[2])
        assertTrue("blue more saturated", lch(b2)[1] > lch(blue)[1] * 1.2)
        assertTrue("blue darker", lch(b2)[0] < lch(blue)[0] - 0.05)
        for (c in listOf(red, skin)) {
            val o = map(bluePlus, c[0], c[1], c[2])
            for (i in 0..2) assertEquals("${c.toList()} untouched", c[i], o[i], 2e-3)
        }
    }

    @Test fun mixerHueTurnsTheColour() {
        val s = Settings(hue = FloatArray(8).also { it[3] = 1f })
        val o = map(s, green[0], green[1], green[2])
        val dh = lch(o)[2] - lch(green)[2]
        println("green hue moved $dh")
        assertTrue(dh > 15 && dh < 35)
    }

    @Test fun bandWeightsAreSmoothAndSumToOne() {
        val w = DoubleArray(8); val prev = DoubleArray(8)
        ColourAdjust.bandWeights(0.0, prev)
        var h = 0.0
        while (h < 360.0) {
            ColourAdjust.bandWeights(h, w)
            assertEquals(1.0, w.sum(), 1e-9)
            for (i in 0 until 8) assertTrue("jump at $h", abs(w[i] - prev[i]) < 0.05)
            w.copyInto(prev)
            h += 0.5
        }
    }

    @Test fun everythingStaysInRangeAtTheExtremes() {
        val wild = Settings(1f, -1f, 1f, 1f, FloatArray(8) { if (it % 2 == 0) 1f else -1f }, FloatArray(8) { 1f }, FloatArray(8) { if (it % 2 == 0) 1f else -1f })
        for (c in grid(8)) {
            val o = map(wild, c[0], c[1], c[2])
            for (v in o) assertTrue("${c.toList()} -> ${o.toList()}", v in 0.0..1.0 && !v.isNaN())
        }
    }

    @Test fun outOfGamutKeepsHue() {
        // Saturated red pushed further: chroma is pulled back rather than a channel clipped.
        val o = map(Settings(saturation = 1f), red[0], red[1], red[2])
        val dh = abs(lch(o)[2] - lch(red)[2]).let { minOf(it, 360 - it) }
        assertTrue("hue moved $dh", dh < 4.0)
    }

    @Test fun savesAndLoads() {
        val s = Settings(0.25f, -0.4f, 0.1f, -1f, FloatArray(8) { it / 10f }, FloatArray(8) { -it / 10f }, FloatArray(8).also { it[7] = 1f })
        val d = Settings.decode(s.encode())
        assertEquals(s, d)
        assertEquals(null, Settings.decode("junk"))
        assertEquals(null, Settings.decode(null))
        assertTrue(Settings.decode(Settings.NONE.encode())!!.isIdentity)
    }

    @Test fun composedCubeMatchesDirectMapping() {
        val n = 17
        val s = Settings(warmth = 0.3f, vibrance = 0.4f)
        val cube = ColourAdjust.composeFloatCube(null, n, s)
        val i = ((5 * n + 9) * n + 12) * 3
        val o = map(s, 5 / 16.0, 9 / 16.0, 12 / 16.0)
        for (k in 0..2) assertEquals(o[k], cube[i + k].toDouble(), 1e-6)
    }
}
