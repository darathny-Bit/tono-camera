package app.tono.camera

/**
 * Pure-Kotlin entry point to the colour maths (no Android imports), for JVM unit tests.
 * Input and output are sRGB-encoded values in 0..1. The live preview and saved photos use
 * a 33-point cube sampled from exactly this function ([Look.cube] / [Look.floatCube]).
 */
object Looks {
    fun apply(look: Look, rgb: FloatArray): FloatArray {
        val out = DoubleArray(3)
        look.map(rgb[0].toDouble(), rgb[1].toDouble(), rgb[2].toDouble(), out)
        return floatArrayOf(out[0].toFloat(), out[1].toFloat(), out[2].toFloat())
    }
}
