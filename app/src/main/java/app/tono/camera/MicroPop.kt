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
        val s = max(w, h) / 4000f
        val r1 = max(1, (p.radiusFine * s).roundToInt())
        val r2 = max(2, (p.radiusMid * s).roundToInt())
        fun eps(e: Float) = (e * 255f) * (e * 255f)

        // Cascade: b1 = smooth(y), b2 = smooth(b1). Bands are y-b1 and b1-b2.
        val b1 = FloatArray(n); val b2 = FloatArray(n)
        guided.run(y, b1, w, h, r1, eps(p.edgeFine))
        guided.run(b1, b2, w, h, r2, eps(p.edgeMid))

        // The wide base is smooth by nature: fit it at quarter size (fast guided filter: the linear
        // coefficients are fitted small and applied to the full-size b2, so edges stay sharp).
        val q = 4
        val sw = (w + q - 1) / q; val sh = (h + q - 1) / q
        val small = FloatArray(sw * sh)
        for (sy in 0 until sh) for (sx in 0 until sw) {
            var acc = 0f; var c = 0
            for (yy in sy * q until minOf(h, sy * q + q)) for (xx in sx * q until minOf(w, sx * q + q)) { acc += b2[yy * w + xx]; c++ }
            small[sy * sw + sx] = acc / c
        }
        val (ca, cbb) = coefficients(small, sw, sh, max(2, (p.radiusWide * s / q).roundToInt()), eps(p.edgeWide))

        val core = (p.coreSigmas * sigma / 255f).let { it * it }
        val k = strength
        for (yy in 0 until h) {
            // Bilinear sample of the quarter-size wide base.
            val fy = ((yy + 0.5f) / q - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = minOf(sh - 1, y0 + 1); val ty = fy - y0
            for (xx in 0 until w) {
                val i = yy * w + xx
                val fx = ((xx + 0.5f) / q - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt(); val x1 = minOf(sw - 1, x0 + 1); val tx = fx - x0
                fun up(c: FloatArray): Float {
                    val top = c[y0 * sw + x0] * (1 - tx) + c[y0 * sw + x1] * tx
                    val bot = c[y1 * sw + x0] * (1 - tx) + c[y1 * sw + x1] * tx
                    return top * (1 - ty) + bot * ty
                }
                val b3 = (up(ca) * b2[i] + up(cbb)) / 255f

                val l = y[i] / 255f
                if (l <= 0.0005f) continue
                val d1 = cored(l - b1[i] / 255f, core)
                val d2 = cored(b1[i] / 255f - b2[i] / 255f, core)
                val d3 = b2[i] / 255f - b3
                val wm = (4f * l * (1f - l) * 1.15f).coerceIn(0f, 1f).pow(0.7f)
                var l2 = l + k * wm * (p.fine * cap(d1, p.capFine) + p.mid * cap(d2, p.capMid) + p.wide * cap(d3, p.capWide))
                val dark = ((p.depthKnee - b3) / p.depthKnee).coerceIn(0f, 1f)
                l2 -= k * p.depth * dark * dark.pow(0.5f) * l2
                l2 = l2.coerceIn(0f, 1f)
                y[i] = l2 * 255f
                val f = (l2 / l).pow(p.chroma)
                cb[i] *= f; cr[i] *= f
            }
        }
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
        for (x in 0 until w) {
            var s = 0f
            for (y in -r..r) s += p[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                tmp[y] = s / (2 * r + 1)
                s += p[(y + r + 1).coerceAtMost(h - 1) * w + x] - p[(y - r).coerceAtLeast(0) * w + x]
            }
            for (y in 0 until h) p[y * w + x] = tmp[y]
        }
    }
}
