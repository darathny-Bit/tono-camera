package app.tono.camera

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Leica-style micro-contrast "pop": tonal separation inside textures (bark, fabric, hair, petals)
 * while outlines stay calm and shadows stay deep. Our own method:
 *
 * - The brightness is split into three detail bands (fine, medium, wide texture) with a cascade
 *   of edge-aware guided filters, so a band never contains the step across a strong outline.
 * - Each band is lifted, but its amplitude is capped (tanh), so texture rises and big edges
 *   don't get halos, and it is cored by the noise level, so grain isn't amplified.
 * - The lift is strongest in the mid-tones and fades toward paper white and ink black.
 * - Dark areas sink slightly below where they were ("depth"), the opposite of phone HDR lifting.
 * - Colour follows the brightness change a little, so the pop doesn't look grey.
 *
 * Pure Kotlin (no Android), so the JVM tests run it. The caller passes the guided filter, which
 * on the phone is the GPU one.
 */
object MicroPop {
    data class Params(
        /** Gain on each detail band at strength 1. */
        val fine: Float = 0.55f,
        val mid: Float = 0.45f,
        val wide: Float = 0.20f,
        /** Band caps on 0..1 brightness: detail larger than about this is an outline, not texture. */
        val capFine: Float = 0.04f,
        val capMid: Float = 0.06f,
        val capWide: Float = 0.08f,
        /** Band radii in pixels on a 4000-px-wide photo (scaled to the real size). */
        val radiusFine: Float = 6f,
        val radiusMid: Float = 24f,
        val radiusWide: Float = 90f,
        /** Guided-filter edge thresholds (0..1 brightness): steps bigger than these are kept as edges. */
        val edgeFine: Float = 0.02f,
        val edgeMid: Float = 0.04f,
        val edgeWide: Float = 0.063f,
        /** How far the darkest large areas sink (fraction of their brightness at strength 1). */
        val depth: Float = 0.06f,
        /** Shadows below this large-scale brightness (0..1) take part in [depth]. */
        val depthKnee: Float = 0.45f,
        /** Colour follows brightness to this power (0 = none, 1 = fully). */
        val chroma: Float = 0.25f,
        /** Detail below this many noise sigmas is left alone. */
        val coreSigmas: Float = 2f,
    )

    /** Edge-aware smoothing of [src] into [out] with box radius [r] and eps on 0..255 values. */
    fun interface Guided { suspend fun run(src: FloatArray, out: FloatArray, w: Int, h: Int, r: Int, eps: Float) }

    /**
     * Applies the pop in place. [y] brightness 0..255, [cb]/[cr] colour differences, [sigma] the
     * remaining noise (0..255 units), [strength] 0 = off, 1 = the tuned look.
     */
    suspend fun apply(
        y: FloatArray, cb: FloatArray, cr: FloatArray, w: Int, h: Int,
        strength: Float, sigma: Float, guided: Guided, p: Params = Params(),
    ) {
        if (strength <= 0f) return
        val n = w * h
        val g = Geometry(w, h, p)

        // Cascade: b1 = smooth(y), b2 = smooth(b1). Bands are y-b1 and b1-b2.
        val b1 = FloatArray(n); val b2 = FloatArray(n)
        guided.run(y, b1, w, h, g.r1, eps(p.edgeFine))
        guided.run(b1, b2, w, h, g.r2, eps(p.edgeMid))

        // The wide base is smooth by nature: fit it at quarter size (fast guided filter: the linear
        // coefficients are fitted small and applied to the full-size b2, so edges stay sharp).
        val small = FloatArray(g.sw * g.sh)
        shrinkInto(b2, w, h, 0, h, small, g)
        val (ca, cbb) = coefficients(small, g.sw, g.sh, g.rw, eps(p.edgeWide))
        val core = (p.coreSigmas * sigma / 255f).let { it * it }
        for (yy in 0 until h) {
            for (xx in 0 until w) {
                val i = yy * w + xx
                val l = y[i] / 255f
                if (l <= 0.0005f) continue
                val l2 = pixel(l, b1[i], b2[i], wideBase(ca, cbb, b2[i], xx, yy, g), core, strength, p)
                y[i] = l2 * 255f
                val f = (l2 / l).pow(p.chroma)
                cb[i] *= f; cr[i] *= f
            }
        }
    }

    /**
     * The same pop for pictures too big to hold as float planes (25/50 MP): the brightness is read
     * and written a strip of rows at a time. Pass 1 builds the quarter-size wide base for the whole
     * picture; pass 2 redoes the fine and medium bands per strip (with enough overlap that the
     * strip edges don't show) and calls [write] with the brightness before and after for the
     * strip's own rows. [read] fills `dst` with brightness 0..255 for `rows` rows from `y0`.
     */
    suspend fun applyLarge(
        w: Int, h: Int, strength: Float, sigma: Float, guided: Guided, p: Params = Params(),
        stripRows: Int = 512,
        read: (y0: Int, rows: Int, dst: FloatArray) -> Unit,
        write: (y0: Int, rows: Int, before: FloatArray, after: FloatArray) -> Unit,
    ) {
        if (strength <= 0f) return
        val g = Geometry(w, h, p)
        val strip = (stripRows / g.q).coerceAtLeast(1) * g.q
        // Guided filter reach: two box passes per filter, two filters in the cascade.
        val pad = 2 * (g.r1 + g.r2) + 4
        var lum = FloatArray(0); var b1 = FloatArray(0); var b2 = FloatArray(0)
        /** Reads rows [y0 - pad, y0 + rows + pad) and their bands; returns the first row read. */
        suspend fun bands(y0: Int, rows: Int): Int {
            val top = maxOf(0, y0 - pad); val bot = minOf(h, y0 + rows + pad)
            val n = (bot - top) * w
            if (lum.size != n) { lum = FloatArray(n); b1 = FloatArray(n); b2 = FloatArray(n) }
            read(top, bot - top, lum)
            guided.run(lum, b1, w, bot - top, g.r1, eps(p.edgeFine))
            guided.run(b1, b2, w, bot - top, g.r2, eps(p.edgeMid))
            return top
        }
        // Pass 1: the quarter-size medium base of the whole picture.
        val small = FloatArray(g.sw * g.sh)
        var y0 = 0
        while (y0 < h) {
            val rows = minOf(strip, h - y0)
            val top = bands(y0, rows)
            shrinkInto(b2, w, h, y0 - top, rows, small, g, y0)
            y0 += rows
        }
        val (ca, cbb) = coefficients(small, g.sw, g.sh, g.rw, eps(p.edgeWide))
        val core = (p.coreSigmas * sigma / 255f).let { it * it }
        // Pass 2: bands again, then the pop, a strip at a time.
        y0 = 0
        val before = FloatArray(strip * w); val after = FloatArray(strip * w)
        while (y0 < h) {
            val rows = minOf(strip, h - y0)
            val top = bands(y0, rows)
            for (r in 0 until rows) {
                val yy = y0 + r
                val o = (yy - top) * w
                for (xx in 0 until w) {
                    val l = lum[o + xx] / 255f
                    before[r * w + xx] = lum[o + xx]
                    after[r * w + xx] = if (l <= 0.0005f) lum[o + xx] else
                        255f * pixel(l, b1[o + xx], b2[o + xx], wideBase(ca, cbb, b2[o + xx], xx, yy, g), core, strength, p)
                }
            }
            write(y0, rows, before, after)
            y0 += rows
        }
    }

    private fun eps(e: Float) = (e * 255f) * (e * 255f)

    private class Geometry(val w: Int, val h: Int, p: Params) {
        val s = max(w, h) / 4000f
        val r1 = max(1, (p.radiusFine * s).roundToInt())
        val r2 = max(2, (p.radiusMid * s).roundToInt())
        val q = 4
        val sw = (w + q - 1) / q; val sh = (h + q - 1) / q
        val rw = max(2, (p.radiusWide * s / q).roundToInt())
    }

    /**
     * Quarter-size block means of [rows] rows of [b2] starting at local row [localY0], which are
     * the picture's rows from [globalY0] (a multiple of 4).
     */
    private fun shrinkInto(b2: FloatArray, w: Int, h: Int, localY0: Int, rows: Int, small: FloatArray, g: Geometry, globalY0: Int = localY0) {
        val q = g.q
        for (sy in globalY0 / q until (globalY0 + rows + q - 1) / q) for (sx in 0 until g.sw) {
            var acc = 0f; var c = 0
            for (yy in sy * q until minOf(h, sy * q + q)) for (xx in sx * q until minOf(w, sx * q + q)) {
                acc += b2[(yy - globalY0 + localY0) * w + xx]; c++
            }
            small[sy * g.sw + sx] = acc / c
        }
    }

    /** Bilinear sample of the quarter-size wide-base fit at full-size pixel (xx, yy), on 0..1. */
    private fun wideBase(ca: FloatArray, cbb: FloatArray, b2: Float, xx: Int, yy: Int, g: Geometry): Float {
        val q = g.q; val sw = g.sw; val sh = g.sh
        val fy = ((yy + 0.5f) / q - 0.5f).coerceIn(0f, (sh - 1).toFloat())
        val y0 = fy.toInt(); val y1 = minOf(sh - 1, y0 + 1); val ty = fy - y0
        val fx = ((xx + 0.5f) / q - 0.5f).coerceIn(0f, (sw - 1).toFloat())
        val x0 = fx.toInt(); val x1 = minOf(sw - 1, x0 + 1); val tx = fx - x0
        fun up(c: FloatArray): Float {
            val top = c[y0 * sw + x0] * (1 - tx) + c[y0 * sw + x1] * tx
            val bot = c[y1 * sw + x0] * (1 - tx) + c[y1 * sw + x1] * tx
            return top * (1 - ty) + bot * ty
        }
        return (up(ca) * b2 + up(cbb)) / 255f
    }

    /** New brightness (0..1) for brightness [l] with band bases [b1], [b2] (0..255) and wide base [b3] (0..1). */
    private fun pixel(l: Float, b1: Float, b2: Float, b3: Float, core: Float, k: Float, p: Params): Float {
        val d1 = cored(l - b1 / 255f, core)
        val d2 = cored(b1 / 255f - b2 / 255f, core)
        val d3 = b2 / 255f - b3
        val wm = (4f * l * (1f - l) * 1.15f).coerceIn(0f, 1f).pow(0.7f)
        var l2 = l + k * wm * (p.fine * cap(d1, p.capFine) + p.mid * cap(d2, p.capMid) + p.wide * cap(d3, p.capWide))
        val dark = ((p.depthKnee - b3) / p.depthKnee).coerceIn(0f, 1f)
        l2 -= k * p.depth * dark * dark.pow(0.5f) * l2
        return l2.coerceIn(0f, 1f)
    }

    /** Guided-filter coefficients (out = a * guide + b), box-averaged, for a self-guided fit. */
    private fun coefficients(src: FloatArray, w: Int, h: Int, r: Int, eps: Float): Pair<FloatArray, FloatArray> {
        val n = w * h
        val m = src.copyOf(); val sq = FloatArray(n) { src[it] * src[it] }
        box(m, w, h, r); box(sq, w, h, r)
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val v = (sq[i] - m[i] * m[i]).coerceAtLeast(0f)
            a[i] = v / (v + eps); b[i] = m[i] - a[i] * m[i]
        }
        box(a, w, h, r); box(b, w, h, r)
        return a to b
    }

    private fun cap(d: Float, c: Float) = c * tanh(d / c)

    /** Soft coring: detail at the noise level shrinks toward zero, clear detail passes. */
    private fun cored(d: Float, core: Float) = if (core <= 0f) d else d * d * d / (d * d + core)

    /** Plain CPU guided filter (self-guided), for tests and as a fallback. */
    val cpuGuided = Guided { src, out, w, h, r, eps ->
        val (a, b) = coefficients(src, w, h, r, eps)
        for (i in 0 until w * h) out[i] = a[i] * src[i] + b[i]
    }

    private fun box(p: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(maxOf(w, h))
        for (y in 0 until h) {
            val o = y * w; var s = 0f
            for (x in -r..r) s += p[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[x] = s / (2 * r + 1)
                s += p[o + (x + r + 1).coerceAtMost(w - 1)] - p[o + (x - r).coerceAtLeast(0)]
            }
            System.arraycopy(tmp, 0, p, o, w)
        }
        // Columns 32 at a time, reading along rows (one column at a time missed the cache on every read).
        val block = 32
        val sums = FloatArray(block)
        val col = FloatArray(block * h)
        var bx = 0
        while (bx < w) {
            val bw = minOf(block, w - bx)
            java.util.Arrays.fill(sums, 0f)
            for (y in -r..r) { val o = y.coerceIn(0, h - 1) * w + bx; for (k in 0 until bw) sums[k] += p[o + k] }
            for (y in 0 until h) {
                val t = y * bw
                for (k in 0 until bw) col[t + k] = sums[k] / (2 * r + 1)
                val add = (y + r + 1).coerceAtMost(h - 1) * w + bx
                val sub = (y - r).coerceAtLeast(0) * w + bx
                for (k in 0 until bw) sums[k] += p[add + k] - p[sub + k]
            }
            for (y in 0 until h) System.arraycopy(col, y * bw, p, y * w + bx, bw)
            bx += bw
        }
    }
}
