package app.tono.camera

/**
 * Anything that maps one display colour to another: Tono's own [Look]s and film recipes
 * ([FilmLook]). The live preview and saved photos both use a cube sampled from [map].
 */
interface ColourLook {
    /** Stable id; changes whenever the colour mapping changes, so cached cubes stay correct. */
    val id: String
    val label: String
    val identity: Boolean

    /** Maps one sRGB colour (0..1 each) through the look into [out]. */
    fun map(rIn: Double, gIn: Double, bIn: Double, out: DoubleArray)

    /** The look as a cube of ARGB ints, indexed [r][g][b], as Media3's SingleColorLut wants. */
    fun cube(size: Int = 33): Array<Array<IntArray>> {
        val out = DoubleArray(3)
        val n = (size - 1).toDouble()
        return Array(size) { ri ->
            Array(size) { gi ->
                IntArray(size) { bi ->
                    map(ri / n, gi / n, bi / n, out)
                    (0xFF shl 24) or (to8bit(out[0]) shl 16) or (to8bit(out[1]) shl 8) or to8bit(out[2])
                }
            }
        }
    }

    /** The same cube as packed floats for the CPU photo path: index ((r*N+g)*N+b)*3. */
    fun floatCube(size: Int = 33): FloatArray {
        val out = DoubleArray(3)
        val n = (size - 1).toDouble()
        val data = FloatArray(size * size * size * 3)
        var i = 0
        for (ri in 0 until size) for (gi in 0 until size) for (bi in 0 until size) {
            map(ri / n, gi / n, bi / n, out)
            data[i++] = out[0].toFloat(); data[i++] = out[1].toFloat(); data[i++] = out[2].toFloat()
        }
        return data
    }
}

internal fun to8bit(v: Double) = (v * 255.0 + 0.5).toInt().coerceIn(0, 255)
