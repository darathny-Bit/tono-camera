package qa.lens

import app.tono.camera.LensRenderer
import app.tono.camera.LensShot
import kotlin.math.pow
import kotlin.math.sqrt

/** Synthetic test photos with exactly known depth, and the measurements taken from the results. */
object LensScenes {
    const val W = 1600
    const val H = 1200

    fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    fun linear(c: Int): Double {
        val v = c / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    /** Linear-light brightness of a pixel, 0..1. */
    fun luma(p: Int) = 0.2126 * linear((p shr 16) and 0xFF) + 0.7152 * linear((p shr 8) and 0xFF) + 0.0722 * linear(p and 0xFF)

    class Scene(val px: IntArray, val depth: FloatArray) {
        fun fill(x0: Int, y0: Int, x1: Int, y1: Int, colour: Int? = null, depthValue: Float? = null) {
            for (y in y0.coerceAtLeast(0) until y1.coerceAtMost(H)) for (x in x0.coerceAtLeast(0) until x1.coerceAtMost(W)) {
                if (colour != null) px[y * W + x] = colour
                if (depthValue != null) depth[y * W + x] = depthValue
            }
        }

        fun render(shot: LensShot, withDepth: Boolean = true): IntArray {
            val out = px.copyOf()
            LensRenderer.render(out, W, H, if (withDepth) LensRenderer.DepthMap(depth, W, H) else null, shot)
            return out
        }
    }

    fun scene(background: Int, depthValue: Float) =
        Scene(IntArray(W * H) { background }, FloatArray(W * H) { depthValue })

    /**
     * A dark far wall with one small bright light at ([lx], [ly]) and an in-focus card at the
     * left edge to focus on. Depth units are dioptres, so the scale is known exactly.
     */
    fun pointLight(focusDioptres: Float, lightDioptres: Float, lx: Int = W / 2, ly: Int = H / 2): Scene {
        val s = scene(rgb(6, 6, 6), lightDioptres)
        s.fill(lx - 2, ly - 2, lx + 3, ly + 3, rgb(255, 255, 255))
        s.fill(0, H / 2 - 220, 200, H / 2 + 220, rgb(120, 120, 120), focusDioptres)
        return s
    }

    /** Tap point on the focus card of [pointLight]. */
    const val CARD_X = 100f / W
    const val CARD_Y = 0.5f

    class Blob(val diameter: Double, val aspect: Double, val rimRatio: Double, val cx: Double, val cy: Double)

    /**
     * Measures the bokeh disc around (x, y): its width, how round it is, and how bright its
     * outer ring is next to its middle.
     */
    fun measureBlob(px: IntArray, x: Int, y: Int, reach: Int): Blob {
        val x0 = (x - reach).coerceAtLeast(0); val x1 = (x + reach).coerceAtMost(W - 1)
        val y0 = (y - reach).coerceAtLeast(0); val y1 = (y + reach).coerceAtMost(H - 1)
        var floor = Double.MAX_VALUE; var peak = 0.0
        for (yy in y0..y1) for (xx in x0..x1) {
            val l = luma(px[yy * W + xx]); if (l < floor) floor = l; if (l > peak) peak = l
        }
        // The disc is everything above a third of the way from the wall to the typical disc level.
        val levels = ArrayList<Double>()
        for (yy in y0..y1) for (xx in x0..x1) { val l = luma(px[yy * W + xx]) - floor; if (l > 0.25 * (peak - floor)) levels.add(l) }
        levels.sort()
        val typical = levels[levels.size / 2]
        val cut = floor + typical / 3
        var n = 0.0; var sx = 0.0; var sy = 0.0
        for (yy in y0..y1) for (xx in x0..x1) if (luma(px[yy * W + xx]) > cut) { n++; sx += xx; sy += yy }
        val cx = sx / n; val cy = sy / n
        var mxx = 0.0; var myy = 0.0; var mxy = 0.0
        for (yy in y0..y1) for (xx in x0..x1) if (luma(px[yy * W + xx]) > cut) {
            mxx += (xx - cx) * (xx - cx); myy += (yy - cy) * (yy - cy); mxy += (xx - cx) * (yy - cy)
        }
        mxx /= n; myy /= n; mxy /= n
        val tr = mxx + myy; val det = mxx * myy - mxy * mxy
        val root = sqrt((tr * tr / 4 - det).coerceAtLeast(0.0))
        val big = tr / 2 + root; val small = tr / 2 - root
        val diameter = 2 * sqrt(n / Math.PI)
        // Ring against middle, by distance from the centre.
        val r = diameter / 2
        var inner = 0.0; var innerN = 0; var outer = 0.0; var outerN = 0
        for (yy in y0..y1) for (xx in x0..x1) {
            val d = sqrt((xx - cx) * (xx - cx) + (yy - cy) * (yy - cy))
            val l = luma(px[yy * W + xx]) - floor
            if (d < 0.5 * r) { inner += l; innerN++ } else if (d > 0.84 * r && d < 0.94 * r) { outer += l; outerN++ }
        }
        val rim = if (innerN > 0 && outerN > 0) (outer / outerN) / (inner / innerN) else 1.0
        return Blob(diameter, sqrt(small / big), rim, cx, cy)
    }

    /** Contrast of 2-pixel horizontal stripes in a block: (bright - dark) / (bright + dark). */
    fun stripeContrast(px: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var a = 0.0; var an = 0; var b = 0.0; var bn = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val l = luma(px[y * W + x])
            if ((y / 2) % 2 == 0) { a += l; an++ } else { b += l; bn++ }
        }
        val hi = maxOf(a / an, b / bn); val lo = minOf(a / an, b / bn)
        return (hi - lo) / (hi + lo)
    }

    fun stripes(s: Scene, x0: Int, y0: Int, x1: Int, y1: Int, bright: Int, dark: Int, depthValue: Float) {
        for (y in y0 until y1) for (x in x0 until x1) {
            s.px[y * W + x] = if ((y / 2) % 2 == 0) bright else dark
            s.depth[y * W + x] = depthValue
        }
    }

    fun meanLuma(px: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var s = 0.0
        for (y in y0 until y1) for (x in x0 until x1) s += luma(px[y * W + x])
        return s / ((y1 - y0) * (x1 - x0))
    }
}
