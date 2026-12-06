package qa.colour

/** A named colour used as test input, as 8-bit sRGB. */
data class Patch(val name: String, val group: Group, val r: Int, val g: Int, val b: Int) {
    enum class Group { SKIN, SKY, FOLIAGE, CHROMATIC, NEUTRAL }
    fun rgb() = floatArrayOf(r / 255f, g / 255f, b / 255f)
}

/**
 * Reference inputs. The 24-patch chart uses the commonly published sRGB values of the
 * standard colour checker chart; the skin, sky and foliage sets add the subjects people notice most.
 */
object ReferenceScenes {

    val colourChecker = listOf(
        Patch("dark skin", Patch.Group.SKIN, 115, 82, 68),
        Patch("light skin", Patch.Group.SKIN, 194, 150, 130),
        Patch("blue sky", Patch.Group.SKY, 98, 122, 157),
        Patch("foliage", Patch.Group.FOLIAGE, 87, 108, 67),
        Patch("blue flower", Patch.Group.CHROMATIC, 133, 128, 177),
        Patch("bluish green", Patch.Group.CHROMATIC, 103, 189, 170),
        Patch("orange", Patch.Group.CHROMATIC, 214, 126, 44),
        Patch("purplish blue", Patch.Group.CHROMATIC, 80, 91, 166),
        Patch("moderate red", Patch.Group.CHROMATIC, 193, 90, 99),
        Patch("purple", Patch.Group.CHROMATIC, 94, 60, 108),
        Patch("yellow green", Patch.Group.CHROMATIC, 157, 188, 64),
        Patch("orange yellow", Patch.Group.CHROMATIC, 224, 163, 46),
        Patch("blue", Patch.Group.CHROMATIC, 56, 61, 150),
        Patch("green", Patch.Group.CHROMATIC, 70, 148, 73),
        Patch("red", Patch.Group.CHROMATIC, 175, 54, 60),
        Patch("yellow", Patch.Group.CHROMATIC, 231, 199, 31),
        Patch("magenta", Patch.Group.CHROMATIC, 187, 86, 149),
        Patch("cyan", Patch.Group.CHROMATIC, 8, 133, 161),
        Patch("white 9.5", Patch.Group.NEUTRAL, 243, 243, 242),
        Patch("neutral 8", Patch.Group.NEUTRAL, 200, 200, 200),
        Patch("neutral 6.5", Patch.Group.NEUTRAL, 160, 160, 160),
        Patch("neutral 5", Patch.Group.NEUTRAL, 122, 122, 121),
        Patch("neutral 3.5", Patch.Group.NEUTRAL, 85, 85, 85),
        Patch("black 2", Patch.Group.NEUTRAL, 52, 52, 52),
    )

    /** A spread of skin tones from very light to very deep. */
    val skinTones = listOf(
        Patch("skin very light", Patch.Group.SKIN, 246, 222, 206),
        Patch("skin light", Patch.Group.SKIN, 232, 190, 165),
        Patch("skin light-medium", Patch.Group.SKIN, 214, 165, 132),
        Patch("skin medium", Patch.Group.SKIN, 190, 135, 100),
        Patch("skin tan", Patch.Group.SKIN, 160, 108, 75),
        Patch("skin brown", Patch.Group.SKIN, 125, 82, 58),
        Patch("skin deep", Patch.Group.SKIN, 92, 60, 44),
        Patch("skin very deep", Patch.Group.SKIN, 62, 42, 33),
    )

    val skyAndFoliage = listOf(
        Patch("sky zenith", Patch.Group.SKY, 70, 120, 190),
        Patch("sky midday", Patch.Group.SKY, 120, 165, 220),
        Patch("sky horizon haze", Patch.Group.SKY, 175, 200, 225),
        Patch("sky dusk", Patch.Group.SKY, 95, 110, 160),
        Patch("leaf sunlit", Patch.Group.FOLIAGE, 120, 150, 60),
        Patch("leaf shade", Patch.Group.FOLIAGE, 55, 80, 40),
        Patch("grass", Patch.Group.FOLIAGE, 95, 135, 55),
        Patch("conifer", Patch.Group.FOLIAGE, 45, 70, 50),
    )

    val all: List<Patch> get() = colourChecker + skinTones + skyAndFoliage

    /** Grey ramp from black to white, for tone curve checks. */
    fun greyRamp(steps: Int = 256) = (0 until steps).map { i -> val v = i / (steps - 1f); floatArrayOf(v, v, v) }

    /** A ring of hues at a fixed lightness and chroma, for hue-order checks. */
    fun hueRing(steps: Int = 72, l: Double = 60.0, c: Double = 30.0) = (0 until steps).map { i ->
        val h = Math.toRadians(i * 360.0 / steps)
        ColourScience.labToSrgb(Lab(l, c * kotlin.math.cos(h), c * kotlin.math.sin(h)))
    }
}
