package qa.colour

import kotlin.math.*

/**
 * Colour maths used by the colour tests. No Android imports, so it runs as a plain JVM unit test.
 * sRGB values are gamma-encoded 0..1; Lab is CIE L*a*b* (D65 white).
 */
data class Lab(val l: Double, val a: Double, val b: Double) {
    val chroma: Double get() = hypot(a, b)
    /** Hue angle in degrees, 0..360. */
    val hue: Double get() = (Math.toDegrees(atan2(b, a)) + 360.0) % 360.0
    override fun toString() = "L%.1f a%.1f b%.1f".format(l, a, b)
}

object ColourScience {
    private const val XN = 0.95047
    private const val YN = 1.00000
    private const val ZN = 1.08883

    fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    fun linearToSrgb(c: Double): Double =
        if (c <= 0.0031308) c * 12.92 else 1.055 * c.pow(1.0 / 2.4) - 0.055

    fun srgbToLab(rgb: FloatArray): Lab {
        val r = srgbToLinear(rgb[0].toDouble().coerceIn(0.0, 1.0))
        val g = srgbToLinear(rgb[1].toDouble().coerceIn(0.0, 1.0))
        val b = srgbToLinear(rgb[2].toDouble().coerceIn(0.0, 1.0))
        val x = 0.4124564 * r + 0.3575761 * g + 0.1804375 * b
        val y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
        val z = 0.0193339 * r + 0.1191920 * g + 0.9503041 * b
        return xyzToLab(x, y, z)
    }

    fun labToSrgb(lab: Lab): FloatArray {
        val fy = (lab.l + 16.0) / 116.0
        val fx = fy + lab.a / 500.0
        val fz = fy - lab.b / 200.0
        fun inv(t: Double) = if (t > 6.0 / 29.0) t * t * t else 3 * (6.0 / 29.0).pow(2) * (t - 4.0 / 29.0)
        val x = XN * inv(fx); val y = YN * inv(fy); val z = ZN * inv(fz)
        val r = 3.2404542 * x - 1.5371385 * y - 0.4985314 * z
        val g = -0.9692660 * x + 1.8760108 * y + 0.0415560 * z
        val b = 0.0556434 * x - 0.2040259 * y + 1.0572252 * z
        return floatArrayOf(
            linearToSrgb(r.coerceIn(0.0, 1.0)).toFloat(),
            linearToSrgb(g.coerceIn(0.0, 1.0)).toFloat(),
            linearToSrgb(b.coerceIn(0.0, 1.0)).toFloat(),
        )
    }

    private fun xyzToLab(x: Double, y: Double, z: Double): Lab {
        fun f(t: Double) = if (t > (6.0 / 29.0).pow(3)) cbrt(t) else t / (3 * (6.0 / 29.0).pow(2)) + 4.0 / 29.0
        val fx = f(x / XN); val fy = f(y / YN); val fz = f(z / ZN)
        return Lab(116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz))
    }

    /** Signed hue difference b - a in degrees, in -180..180. */
    fun hueDelta(a: Double, b: Double): Double {
        var d = b - a
        while (d > 180) d -= 360
        while (d < -180) d += 360
        return d
    }

    /** CIEDE2000 colour difference (kL = kC = kH = 1). About 1 is a just-visible difference. */
    fun deltaE2000(x: Lab, y: Lab): Double {
        val c1 = hypot(x.a, x.b); val c2 = hypot(y.a, y.b)
        val cBar = (c1 + c2) / 2
        val g = 0.5 * (1 - sqrt(cBar.pow(7) / (cBar.pow(7) + 25.0.pow(7))))
        val a1p = (1 + g) * x.a; val a2p = (1 + g) * y.a
        val c1p = hypot(a1p, x.b); val c2p = hypot(a2p, y.b)
        fun hp(b: Double, ap: Double) = if (b == 0.0 && ap == 0.0) 0.0 else (Math.toDegrees(atan2(b, ap)) + 360) % 360
        val h1p = hp(x.b, a1p); val h2p = hp(y.b, a2p)
        val dLp = y.l - x.l
        val dCp = c2p - c1p
        val dhp = when {
            c1p * c2p == 0.0 -> 0.0
            abs(h2p - h1p) <= 180 -> h2p - h1p
            h2p - h1p > 180 -> h2p - h1p - 360
            else -> h2p - h1p + 360
        }
        val dHp = 2 * sqrt(c1p * c2p) * sin(Math.toRadians(dhp / 2))
        val lBarP = (x.l + y.l) / 2
        val cBarP = (c1p + c2p) / 2
        val hBarP = when {
            c1p * c2p == 0.0 -> h1p + h2p
            abs(h1p - h2p) <= 180 -> (h1p + h2p) / 2
            h1p + h2p < 360 -> (h1p + h2p + 360) / 2
            else -> (h1p + h2p - 360) / 2
        }
        val t = 1 - 0.17 * cos(Math.toRadians(hBarP - 30)) + 0.24 * cos(Math.toRadians(2 * hBarP)) +
            0.32 * cos(Math.toRadians(3 * hBarP + 6)) - 0.20 * cos(Math.toRadians(4 * hBarP - 63))
        val dTheta = 30 * exp(-((hBarP - 275) / 25).pow(2))
        val rc = 2 * sqrt(cBarP.pow(7) / (cBarP.pow(7) + 25.0.pow(7)))
        val sl = 1 + 0.015 * (lBarP - 50).pow(2) / sqrt(20 + (lBarP - 50).pow(2))
        val sc = 1 + 0.045 * cBarP
        val sh = 1 + 0.015 * cBarP * t
        val rt = -sin(Math.toRadians(2 * dTheta)) * rc
        return sqrt((dLp / sl).pow(2) + (dCp / sc).pow(2) + (dHp / sh).pow(2) + rt * (dCp / sc) * (dHp / sh))
    }
}
