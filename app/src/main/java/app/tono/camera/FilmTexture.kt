package app.tono.camera

/**
 * The parts of a film recipe that depend on neighbouring pixels: sharpness, clarity (local
 * mid-tone contrast) and grain. Applied to saved photos after the colour cube; the live
 * preview shows colour and tone only.
 *
 * Use: [setLumaRow] for every row (any order, any thread), then [prepare] once, then
 * [processRow] for every row (any order, any thread). Pure Kotlin, so it runs in JVM tests.
 */
class FilmTexture(
    recipe: FilmRecipe, val width: Int, val height: Int, private val seed: Int = 1,
    /** Extra sharpening on top of the recipe's, e.g. for raw photos that the phone has not sharpened. */
    baseSharpen: Double = 0.0,
) {
    private val sharpAmt = recipe.sharpness * (if (recipe.sharpness > 0) 0.35 else 0.2) + baseSharpen
    private val clarityAmt = recipe.clarity * 0.09
    private val grainSigma = when (recipe.grain) {
        FilmRecipe.Grain.OFF -> 0.0
        FilmRecipe.Grain.WEAK -> 5.5
        FilmRecipe.Grain.STRONG -> 10.0
    } * (if (recipe.grainSize == FilmRecipe.GrainSize.LARGE) 1.25 else 1.0)
    private val grainCell = if (recipe.grainSize == FilmRecipe.GrainSize.LARGE) 2 else 1

    val active: Boolean = sharpAmt != 0.0 || clarityAmt != 0.0 || grainSigma > 0.0

    private val luma = ByteArray(width * height)

    // Clarity works on a heavily downsampled, blurred copy of the brightness.
    private val step = maxOf(1, minOf(width, height) / 60)
    private val sw = (width + step - 1) / step
    private val sh = (height + step - 1) / step
    private val small = FloatArray(sw * sh)

    fun setLumaRow(y: Int, row: IntArray) {
        val o = y * width
        for (x in 0 until width) luma[o + x] = lumaOf(row[x]).toByte()
    }

    fun prepare() {
        if (clarityAmt == 0.0) return
        val sum = FloatArray(sw * sh); val cnt = IntArray(sw * sh)
        for (y in 0 until height) {
            val sy = (y / step) * sw
            val o = y * width
            for (x in 0 until width) {
                val i = sy + x / step
                sum[i] += (luma[o + x].toInt() and 0xFF).toFloat(); cnt[i]++
            }
        }
        for (i in sum.indices) small[i] = if (cnt[i] > 0) sum[i] / cnt[i] else 0f
        // Three box blur passes ~ a Gaussian about 3 cells wide.
        val tmp = FloatArray(small.size)
        repeat(3) {
            for (y in 0 until sh) for (x in 0 until sw) {
                var s = 0f; var n = 0
                for (dx in -1..1) { val xx = x + dx; if (xx in 0 until sw) { s += small[y * sw + xx]; n++ } }
                tmp[y * sw + x] = s / n
            }
            for (y in 0 until sh) for (x in 0 until sw) {
                var s = 0f; var n = 0
                for (dy in -1..1) { val yy = y + dy; if (yy in 0 until sh) { s += tmp[yy * sw + x]; n++ } }
                small[y * sw + x] = s / n
            }
        }
    }

    private fun lumaAt(x: Int, y: Int): Int {
        val xx = x.coerceIn(0, width - 1); val yy = y.coerceIn(0, height - 1)
        return luma[yy * width + xx].toInt() and 0xFF
    }

    private fun blurredAt(x: Int, y: Int): Float {
        val fx = ((x + 0.5f) / step - 0.5f).coerceIn(0f, (sw - 1).toFloat())
        val fy = ((y + 0.5f) / step - 0.5f).coerceIn(0f, (sh - 1).toFloat())
        val x0 = minOf(fx.toInt(), maxOf(0, sw - 2)); val y0 = minOf(fy.toInt(), maxOf(0, sh - 2))
        val x1 = minOf(x0 + 1, sw - 1); val y1 = minOf(y0 + 1, sh - 1)
        val dx = fx - x0; val dy = fy - y0
        val a = small[y0 * sw + x0] * (1 - dx) + small[y0 * sw + x1] * dx
        val b = small[y1 * sw + x0] * (1 - dx) + small[y1 * sw + x1] * dx
        return a * (1 - dy) + b * dy
    }

    /** Applies sharpness, clarity and grain to one row of already colour-mapped ARGB pixels. */
    fun processRow(y: Int, row: IntArray) {
        if (!active) return
        for (x in 0 until width) {
            val c = row[x]
            val yv = lumaAt(x, y)
            var d = 0.0
            if (sharpAmt != 0.0) {
                val s = lumaAt(x - 1, y) + lumaAt(x + 1, y) + lumaAt(x, y - 1) + lumaAt(x, y + 1)
                d += sharpAmt * (yv - s / 4.0)
            }
            val t = yv / 255.0
            val mid = 4 * t * (1 - t)
            if (clarityAmt != 0.0) d += clarityAmt * mid * (yv - blurredAt(x, y))
            if (grainSigma > 0.0) d += grainSigma * (0.35 + 0.65 * mid) * grainNoise(x, y)
            if (d == 0.0) continue
            val di = Math.round(d).toInt()
            val r = ((c shr 16) and 0xFF) + di
            val g = ((c shr 8) and 0xFF) + di
            val b = (c and 0xFF) + di
            row[x] = (c and -0x1000000) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }
    }

    /** Zero-mean noise with standard deviation ~1; larger grain is smoothed over 2-pixel cells. */
    private fun grainNoise(x: Int, y: Int): Double {
        if (grainCell == 1) return noise(x, y)
        val fx = x / 2.0; val fy = y / 2.0
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val dx = fx - x0; val dy = fy - y0
        val a = noise(x0, y0) * (1 - dx) + noise(x0 + 1, y0) * dx
        val b = noise(x0, y0 + 1) * (1 - dx) + noise(x0 + 1, y0 + 1) * dx
        // Bilinear smoothing lowers the spread; scale back up.
        return (a * (1 - dy) + b * dy) * 1.5
    }

    private fun noise(x: Int, y: Int): Double {
        var h = x * 374761393 + y * 668265263 + seed * 362437
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        val u1 = (h and 0xFFFF) / 65535.0
        val u2 = ((h ushr 16) and 0xFFFF) / 65535.0
        // Sum of two uniforms: triangular, mean 0, sd ~0.41; scale to sd ~1.
        return (u1 + u2 - 1.0) * 2.45
    }

    companion object {
        fun lumaOf(argb: Int): Int {
            val r = (argb shr 16) and 0xFF; val g = (argb shr 8) and 0xFF; val b = argb and 0xFF
            return (r * 54 + g * 183 + b * 19) shr 8
        }
    }
}
