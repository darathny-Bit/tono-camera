package app.tono.camera

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Local tone mapping by exposure fusion (Mertens-style, our own implementation): from one merged
 * picture we make a darker, the normal and a brighter version, weight each pixel by how well
 * exposed it is in each, and blend them with Laplacian pyramids so there are no seams or halos.
 * Skies keep their detail from the darker version, faces and shadows open up from the brighter one,
 * and global contrast stays (it is not a flat "HDR" look).
 *
 * Runs on a 1/4-size brightness image and returns a smooth gain map; the caller applies it at full
 * resolution, so fine detail is never touched and memory stays small.
 */
object ToneFusion {
    private const val SCALE = 4

    /**
     * [y] display brightness 0..255 (sRGB-encoded), full size. Returns a gain per pixel
     * (multiply linear light by it), full size, written into [gainOut].
     * [strength] 0..1 blends between no change and full fusion.
     */
    fun gainMap(y: FloatArray, w: Int, h: Int, strength: Float, gainOut: FloatArray) {
        val sw = (w + SCALE - 1) / SCALE; val sh = (h + SCALE - 1) / SCALE
        // Small linear brightness.
        val lin = FloatArray(sw * sh)
        for (sy in 0 until sh) for (sx in 0 until sw) {
            var s = 0f; var c = 0
            for (yy in sy * SCALE until minOf(h, sy * SCALE + SCALE)) for (xx in sx * SCALE until minOf(w, sx * SCALE + SCALE)) {
                s += dec(y[yy * w + xx] / 255f); c++
            }
            lin[sy * sw + sx] = s / c
        }
        val evs = floatArrayOf(-1.3f, 0f, 1.3f)
        val levels = levelsFor(sw, sh)
        var fused: List<FloatArray>? = null
        var wsum: List<FloatArray>? = null
        val sizes = pyramidSizes(sw, sh, levels)
        for (ev in evs) {
            val g = 2f.pow(ev)
            val img = FloatArray(sw * sh) { enc((lin[it] * g).coerceAtMost(1f)) }
            // Well-exposedness, with a little extra weight on the normal exposure to keep contrast.
            val wt = FloatArray(sw * sh) {
                val v = img[it]
                exp(-(v - 0.5f) * (v - 0.5f) / (2f * 0.2f * 0.2f)) + if (ev == 0f) 0.15f else 0.02f
            }
            val lap = laplacian(img, sw, sh, levels, sizes)
            val gw = gaussian(wt, sw, sh, levels, sizes)
            if (fused == null) {
                fused = lap.mapIndexed { i, l -> FloatArray(l.size) { k -> l[k] * gw[i][k] } }
                wsum = gw.map { it.copyOf() }
            } else {
                for (i in lap.indices) {
                    val f = fused[i]; val l = lap[i]; val gg = gw[i]; val ws = wsum!![i]
                    for (k in f.indices) { f[k] += l[k] * gg[k]; ws[k] += gg[k] }
                }
            }
        }
        for (i in fused!!.indices) { val f = fused[i]; val ws = wsum!![i]; for (k in f.indices) f[k] /= ws[k].coerceAtLeast(1e-6f) }
        val out = collapse(fused, sizes)
        // Gain in linear light, softened and limited, then blurred a little so it is smooth.
        val logGain = FloatArray(sw * sh) {
            val target = dec(out[it].coerceIn(0f, 1f))
            var g = strength * ln((target + 1e-4f) / (lin[it] + 1e-4f))
            if (g < 0f) g *= Tuning.night.fusionDarken // hold highlights back gently, not dimmed
            g.coerceIn(ln(Tuning.night.fusionFloor), ln(3f))
        }
        // Edge-aware: fit the gain as a local linear function of log brightness (guided filter at
        // small size), then evaluate that fit with the full-size brightness. The gain then follows
        // real edges (window frames, horizons) instead of bleeding across them as a halo.
        val guide = FloatArray(sw * sh) { ln(lin[it] + 1e-3f) }
        // Edge-aware smoothing with a large reach (domain transform): inside a flat region (a wall)
        // the gain becomes one value, so no slow ramp toward a bright window; real edges stop it.
        domainTransform(logGain, guide, sw, sh, Tuning.night.fusionSpatial / SCALE, Tuning.night.fusionRange)
        val r = Tuning.night.fusionRadius
        val mI = guide.copyOf(); box(mI, sw, sh, r)
        val mP = logGain.copyOf(); box(mP, sw, sh, r)
        val mIP = FloatArray(sw * sh) { guide[it] * logGain[it] }; box(mIP, sw, sh, r)
        val mII = FloatArray(sw * sh) { guide[it] * guide[it] }; box(mII, sw, sh, r)
        val ca = FloatArray(sw * sh); val cbv = FloatArray(sw * sh)
        for (i in 0 until sw * sh) {
            val varI = mII[i] - mI[i] * mI[i]
            val cov = mIP[i] - mI[i] * mP[i]
            ca[i] = cov / (varI + Tuning.night.fusionEps)
            cbv[i] = mP[i] - ca[i] * mI[i]
        }
        box(ca, sw, sh, r); box(cbv, sw, sh, r)
        for (yy in 0 until h) {
            val fy = ((yy + 0.5f) / SCALE - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = minOf(y0 + 1, sh - 1); val dy = fy - y0
            for (xx in 0 until w) {
                val fx = ((xx + 0.5f) / SCALE - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt(); val x1 = minOf(x0 + 1, sw - 1); val dx = fx - x0
                fun bl(a: FloatArray) = (a[y0 * sw + x0] * (1 - dx) + a[y0 * sw + x1] * dx) * (1 - dy) +
                    (a[y1 * sw + x0] * (1 - dx) + a[y1 * sw + x1] * dx) * dy
                val iFull = ln(dec(y[yy * w + xx] / 255f) + 1e-3f)
                val lg = (bl(ca) * iFull + bl(cbv)).coerceIn(ln(Tuning.night.fusionFloor), ln(3f))
                gainOut[yy * w + xx] = exp(lg)
            }
        }
    }

    /**
     * Recursive edge-aware filter (domain transform, Gastal & Oliveira 2011; our implementation):
     * smooths [p] along paths where the guide [g] doesn't change. [sigmaS] in pixels, [sigmaR] in guide units.
     */
    private fun domainTransform(p: FloatArray, g: FloatArray, w: Int, h: Int, sigmaS: Float, sigmaR: Float) {
        val iters = 3
        val ratio = sigmaS / sigmaR
        val dx = FloatArray(w * h); val dy = FloatArray(w * h)
        for (y in 0 until h) for (x in 1 until w) { val i = y * w + x; dx[i] = 1f + ratio * kotlin.math.abs(g[i] - g[i - 1]) }
        for (y in 1 until h) for (x in 0 until w) { val i = y * w + x; dy[i] = 1f + ratio * kotlin.math.abs(g[i] - g[i - w]) }
        for (it in 0 until iters) {
            val sH = sigmaS * kotlin.math.sqrt(3f) * 2f.pow(iters - it - 1) / kotlin.math.sqrt(4f.pow(iters) - 1f)
            val a = exp(-kotlin.math.sqrt(2f) / sH)
            for (y in 0 until h) {
                val o = y * w
                for (x in 1 until w) { val i = o + x; p[i] += a.pow(dx[i]) * (p[i - 1] - p[i]) }
                for (x in w - 2 downTo 0) { val i = o + x; p[i] += a.pow(dx[i + 1]) * (p[i + 1] - p[i]) }
            }
            for (x in 0 until w) {
                for (y in 1 until h) { val i = y * w + x; p[i] += a.pow(dy[i]) * (p[i - w] - p[i]) }
                for (y in h - 2 downTo 0) { val i = y * w + x; p[i] += a.pow(dy[i + w]) * (p[i + w] - p[i]) }
            }
        }
    }

    /** Box mean of radius [r] (separable running sums), in place. */
    private fun box(a: FloatArray, w: Int, h: Int, r: Int) {
        val t = FloatArray(maxOf(w, h))
        for (y in 0 until h) {
            var s = 0f; val o = y * w
            for (x in -r..r) s += a[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) { t[x] = s / (2 * r + 1); s += a[o + (x + r + 1).coerceAtMost(w - 1)] - a[o + (x - r).coerceAtLeast(0)] }
            System.arraycopy(t, 0, a, o, w)
        }
        for (x in 0 until w) {
            var s = 0f
            for (yy in -r..r) s += a[yy.coerceIn(0, h - 1) * w + x]
            for (yy in 0 until h) { t[yy] = s / (2 * r + 1); s += a[(yy + r + 1).coerceAtMost(h - 1) * w + x] - a[(yy - r).coerceAtLeast(0) * w + x] }
            for (yy in 0 until h) a[yy * w + x] = t[yy]
        }
    }

    fun dec(v: Float): Float = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    fun enc(v: Float): Float = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f

    private fun levelsFor(w: Int, h: Int): Int {
        var l = 1; var m = minOf(w, h)
        while (m > 16 && l < 8) { m /= 2; l++ }
        return l
    }

    private fun pyramidSizes(w: Int, h: Int, levels: Int): List<Pair<Int, Int>> {
        val s = ArrayList<Pair<Int, Int>>()
        var cw = w; var ch = h
        repeat(levels) { s += cw to ch; cw = (cw + 1) / 2; ch = (ch + 1) / 2 }
        return s
    }

    /** 5-tap binomial blur, then every other pixel. */
    private fun down(src: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val k = floatArrayOf(1f, 4f, 6f, 4f, 1f)
        val tmp = FloatArray(nw * h)
        for (y in 0 until h) for (x in 0 until nw) {
            var s = 0f
            for (i in -2..2) s += k[i + 2] * src[y * w + (2 * x + i).coerceIn(0, w - 1)]
            tmp[y * nw + x] = s / 16f
        }
        val out = FloatArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            var s = 0f
            for (i in -2..2) s += k[i + 2] * tmp[(2 * y + i).coerceIn(0, h - 1) * nw + x]
            out[y * nw + x] = s / 16f
        }
        return out
    }

    /** Bilinear expand to (w, h). */
    private fun up(src: FloatArray, sw: Int, sh: Int, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = minOf(y0 + 1, sh - 1); val dy = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / 2f - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt(); val x1 = minOf(x0 + 1, sw - 1); val dx = fx - x0
                out[y * w + x] = (src[y0 * sw + x0] * (1 - dx) + src[y0 * sw + x1] * dx) * (1 - dy) +
                    (src[y1 * sw + x0] * (1 - dx) + src[y1 * sw + x1] * dx) * dy
            }
        }
        return out
    }

    private fun gaussian(img: FloatArray, w: Int, h: Int, levels: Int, sizes: List<Pair<Int, Int>>): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        var cur = img
        for (l in 0 until levels) {
            out += cur
            if (l + 1 < levels) cur = down(cur, sizes[l].first, sizes[l].second, sizes[l + 1].first, sizes[l + 1].second)
        }
        return out
    }

    private fun laplacian(img: FloatArray, w: Int, h: Int, levels: Int, sizes: List<Pair<Int, Int>>): List<FloatArray> {
        val g = gaussian(img, w, h, levels, sizes)
        return g.indices.map { l ->
            if (l == levels - 1) g[l].copyOf() else {
                val (cw, ch) = sizes[l]; val (nw, nh) = sizes[l + 1]
                val u = up(g[l + 1], nw, nh, cw, ch)
                FloatArray(cw * ch) { g[l][it] - u[it] }
            }
        }
    }

    private fun collapse(lap: List<FloatArray>, sizes: List<Pair<Int, Int>>): FloatArray {
        var cur = lap.last()
        for (l in lap.size - 2 downTo 0) {
            val (cw, ch) = sizes[l]; val (nw, nh) = sizes[l + 1]
            val u = up(cur, nw, nh, cw, ch)
            cur = FloatArray(cw * ch) { u[it] + lap[l][it] }
        }
        return cur
    }

    private fun blur3(a: FloatArray, w: Int, h: Int) {
        val t = a.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (dy in -1..1) for (dx in -1..1) s += t[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
            a[y * w + x] = s / 9f
        }
    }
}
