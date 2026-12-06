package qa.iq

import android.graphics.Bitmap

/**
 * Ghosting of a moving yellow square along its path. The real subject is the strongest
 * square-sized window of "yellowness"; anything yellow elsewhere on the path is ghost trail.
 * Brightness-independent, so Night's brightening doesn't affect it.
 */
object GhostMeasure {
    data class Result(val subjectStrength: Double, val ratio: Double)

    fun measure(bmp: Bitmap, trail: TestScene.Box, size: Int, sx: Double, sy: Double): Result {
        val x0 = (trail.x0 * sx).toInt(); val x1 = minOf(bmp.width, (trail.x1 * sx).toInt())
        val y0 = (trail.y0 * sy).toInt(); val y1 = minOf(bmp.height, (trail.y1 * sy).toInt())
        val colYel = DoubleArray(x1 - x0)
        // Background yellowness from just above the path, to subtract
        val bgY = maxOf(0, y0 - (y1 - y0))
        var bg = 0.0; var bgN = 0
        for (y in bgY until y0) for (x in x0 until x1) { bg += yel(bmp.getPixel(x, y)); bgN++ }
        bg /= maxOf(1, bgN)
        for (x in x0 until x1) { var s = 0.0; for (y in y0 until y1) s += maxOf(0.0, yel(bmp.getPixel(x, y)) - bg); colYel[x - x0] = s }
        val win = (size * sx).toInt().coerceAtLeast(1)
        var best = 0.0; var bestAt = 0
        for (i in 0..colYel.size - win) { val s = (i until i + win).sumOf { colYel[it] }; if (s > best) { best = s; bestAt = i } }
        val total = colYel.sum()
        val rows = (y1 - y0).coerceAtLeast(1)
        return Result(best / (win * rows), if (best > 0) (total - best) / best else 0.0)
    }

    private fun yel(c: Int): Double = (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF)) / 2.0 - (c and 0xFF)
}
