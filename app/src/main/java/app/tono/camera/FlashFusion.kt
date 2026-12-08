package app.tono.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Flash / no-flash fusion (Petschnigg et al. 2004, Eisemann & Durand 2004; the idea behind the
 * flash + burst pictures of current phones). Our own implementation.
 *
 * The no-flash RAW merge has the room's real light and colour but is noisy in a dark room. The
 * flash frame is clean and sharp but harshly lit: flat front light, hard shadows, cold colour.
 * The picture keeps the room's light and colour and borrows the flash frame's detail:
 *
 *   out = flash × (ambient base / flash base)
 *
 * Both bases are edge-preserving smooth layers at half size; the ambient one is filtered with
 * the clean flash frame as the guide, so its noise goes but its edges stay where the flash frame
 * says they are (a joint / cross guided filter). Their ratio is the room's lighting relative to
 * the flash's, a smooth field. Where the flash frame says nothing useful (its own shadows, its
 * blown highlights) the ambient base is used as it is; where the ambient frame is too dark to
 * hold any signal, the flash frame is used, brightened to match, so nothing turns to mush.
 *
 * Works on display-encoded sRGB in Y / Cb / Cr (Cb = B - Y, Cr = R - Y, 0..255), pure Kotlin.
 */
object FlashFusion {
    class Result(val argb: IntArray, val shiftX: Int, val shiftY: Int, val ambientShare: Float)

    private fun luma(c: Int) = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)

    /** Half-size Y, Cb, Cr by 2x2 averages. */
    private class Half(val w: Int, val h: Int, val y: FloatArray, val cb: FloatArray, val cr: FloatArray)

    private fun half(argb: IntArray, w: Int, h: Int, dx: Int = 0, dy: Int = 0): Half {
        val hw = w / 2; val hh = h / 2
        val y = FloatArray(hw * hh); val cb = FloatArray(hw * hh); val cr = FloatArray(hw * hh)
        for (j in 0 until hh) for (i in 0 until hw) {
            var r = 0f; var g = 0f; var b = 0f
            for (k in 0 until 4) {
                val sx = (2 * i + (k and 1) + dx).coerceIn(0, w - 1); val sy = (2 * j + (k shr 1) + dy).coerceIn(0, h - 1)
                val c = argb[sy * w + sx]
                r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255
            }
            r /= 4; g /= 4; b /= 4
            val yy = 0.299f * r + 0.587f * g + 0.114f * b
            val o = j * hw + i
            y[o] = yy; cb[o] = b - yy; cr[o] = r - yy
        }
        return Half(hw, hh, y, cb, cr)
    }

    /** Box mean with clamped edges, separable, radius [r]. */
    fun boxMean(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        val n = (2 * r + 1).toFloat()
        for (y in 0 until h) {
            val o = y * w
            var s = 0f
            for (i in -r..r) s += src[o + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = s / n
                s += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (i in -r..r) s += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = s / n
                s += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
        return out
    }

    /** Guided filter (He et al.): [src] smoothed with the edges of [guide]. */
    fun guided(guide: FloatArray, src: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val mI = boxMean(guide, w, h, r); val mP = boxMean(src, w, h, r)
        val ii = FloatArray(n) { guide[it] * guide[it] }; val ip = FloatArray(n) { guide[it] * src[it] }
        val cI = boxMean(ii, w, h, r); val cIP = boxMean(ip, w, h, r)
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = cI[i] - mI[i] * mI[i]
            val cov = cIP[i] - mI[i] * mP[i]
            a[i] = cov / (varI + eps)
            b[i] = mP[i] - a[i] * mI[i]
        }
        val ma = boxMean(a, w, h, r); val mb = boxMean(b, w, h, r)
        return FloatArray(n) { ma[it] * guide[it] + mb[it] }
    }

    /** Noise of a picture (0..255 units), from the median absolute fine detail. */
    fun noiseSigma(y: FloatArray, w: Int, h: Int): Float {
        val m = boxMean(y, w, h, 1)
        val d = FloatArray((y.size + 6) / 7) { abs(y[it * 7] - m[it * 7]) }
        d.sort()
        return (d[d.size / 2] * 1.4826f * 1.6f).coerceIn(0.3f, 40f)
    }

    /**
     * Global shift of the ambient frame against the flash frame, in full-size pixels, from the
     * edges of both at 1/8 size (the lighting differs, the edges don't).
     */
    fun alignShift(ambient: IntArray, flash: IntArray, w: Int, h: Int, maxShift: Int = 48): Pair<Int, Int> {
        val s = 8; val sw = w / s; val sh = h / s
        fun edges(argb: IntArray): FloatArray {
            val g = FloatArray(sw * sh)
            for (j in 0 until sh) for (i in 0 until sw) {
                var acc = 0f
                for (k in 0 until 4) acc += luma(argb[(j * s + (k shr 1) * 4) * w + i * s + (k and 1) * 4])
                g[j * sw + i] = acc / 4
            }
            val e = FloatArray(sw * sh)
            for (j in 1 until sh - 1) for (i in 1 until sw - 1) {
                val o = j * sw + i
                e[o] = abs(g[o + 1] - g[o - 1]) + abs(g[o + sw] - g[o - sw])
            }
            // Normalise each so brightness differences between the frames don't matter.
            val mean = e.average().toFloat().coerceAtLeast(1e-3f)
            for (i in e.indices) e[i] = min(e[i] / mean, 4f)
            return e
        }
        val ea = edges(ambient); val ef = edges(flash)
        val m = maxShift / s
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -m..m) for (dx in -m..m) {
            var c = 0f; var n = 0
            for (j in m + 1 until sh - m - 1 step 2) for (i in m + 1 until sw - m - 1 step 2) {
                c += abs(ef[j * sw + i] - ea[(j + dy) * sw + i + dx]); n++
            }
            c /= max(n, 1)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        return bx * s to by * s
    }

    /**
     * Fuses two pictures of the same size. [ambient]: the no-flash merge; [flash]: the flash frame.
     * Returns ARGB of the flash frame's size and geometry.
     */
    fun fuse(ambient: IntArray, flash: IntArray, w: Int, h: Int): Result {
        val tp = Tuning.flashFusion
        val (sx, sy) = alignShift(ambient, flash, w, h)
        val a = half(ambient, w, h, sx, sy)
        val f = half(flash, w, h)
        val hw = a.w; val hh = a.h; val n = hw * hh
        val sigA = noiseSigma(a.y, hw, hh)
        val sigF = noiseSigma(f.y, hw, hh)
        val r = max(4, (max(hw, hh) * tp.radiusFraction).roundToInt())
        // Bases: the flash frame's own smooth layer, and the ambient one cleaned along the flash
        // frame's edges. eps follows the ambient noise, so a noisier room is smoothed harder.
        val fBase = guided(f.y, f.y, hw, hh, r, (tp.flashEpsK * sigF) * (tp.flashEpsK * sigF) + 1f)
        val aBase = guided(f.y, a.y, hw, hh, r, (tp.ambientEpsK * sigA) * (tp.ambientEpsK * sigA) + 4f)
        // The room's colour, cleaned the same way (colour detail is barely seen; wide is fine).
        val aCb = guided(f.y, a.cb, hw, hh, r * 2, (tp.ambientEpsK * sigA) * (tp.ambientEpsK * sigA) + 4f)
        val aCr = guided(f.y, a.cr, hw, hh, r * 2, (tp.ambientEpsK * sigA) * (tp.ambientEpsK * sigA) + 4f)

        // Brightness match for where the flash frame stands in alone.
        val sortedA = aBase.sortedArray(); val sortedF = fBase.sortedArray()
        val matchK = (sortedA[n / 2] / sortedF[n / 2].coerceAtLeast(1f)).coerceIn(0.2f, 4f)

        // Per half pixel: ratio (room light / flash light) and how much to trust the room frame.
        val ratio = FloatArray(n); val trust = FloatArray(n); val useBase = FloatArray(n)
        var share = 0.0
        for (i in 0 until n) {
            val fb = fBase[i]; val ab = aBase[i].coerceAtLeast(0f)
            // Room signal over its noise: below ~1.5 there is nothing there, above ~5 it is solid.
            val snr = ab / (sigA * tp.snrScale + 0.5f)
            val t = ((snr - tp.snrLo) / (tp.snrHi - tp.snrLo)).coerceIn(0f, 1f)
            trust[i] = t * t * (3 - 2 * t)
            // The flash frame is no use in its own deep shadows or where it clipped.
            val shadow = ((tp.flashShadow - fb) / tp.flashShadow).coerceIn(0f, 1f)
            val clipped = ((fb - tp.flashClip) / (255f - tp.flashClip)).coerceIn(0f, 1f)
            useBase[i] = max(shadow, clipped)
            ratio[i] = (ab / max(fb, 4f)).coerceIn(0f, tp.maxRatio)
            share += trust[i]
        }
        // Smooth the control fields so no seams show.
        val ratioS = boxMean(ratio, hw, hh, 2)
        val trustS = boxMean(trust, hw, hh, r / 2 + 1)
        val useBaseS = boxMean(useBase, hw, hh, 3)

        val out = IntArray(w * h)
        for (y in 0 until h) {
            val fy = ((y - 0.5f) / 2f).coerceIn(0f, (hh - 1).toFloat())
            val y0 = min(fy.toInt(), hh - 1); val y1 = min(y0 + 1, hh - 1); val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x - 0.5f) / 2f).coerceIn(0f, (hw - 1).toFloat())
                val x0 = min(fx.toInt(), hw - 1); val x1 = min(x0 + 1, hw - 1); val tx = fx - x0
                fun bl(v: FloatArray) = (v[y0 * hw + x0] * (1 - tx) + v[y0 * hw + x1] * tx) * (1 - ty) +
                    (v[y1 * hw + x0] * (1 - tx) + v[y1 * hw + x1] * tx) * ty
                val c = flash[y * w + x]
                val fr = ((c shr 16) and 255).toFloat(); val fg = ((c shr 8) and 255).toFloat(); val fbb = (c and 255).toFloat()
                val fyv = 0.299f * fr + 0.587f * fg + 0.114f * fbb
                val ub = bl(useBaseS); val tr = bl(trustS)
                // Room-lit brightness with flash detail; the plain room base where the flash can't help.
                val roomY = fyv * bl(ratioS) * (1 - ub) + bl(aBase) * ub
                val roomCb = bl(aCb); val roomCr = bl(aCr)
                // Flash stands in, brightness matched, where the room holds no signal.
                val flashY = fyv * matchK
                val flashCb = (fbb - fyv) * matchK; val flashCr = (fr - fyv) * matchK
                val yy = roomY * tr + flashY * (1 - tr)
                val cbv = roomCb * tr + flashCb * (1 - tr)
                val crv = roomCr * tr + flashCr * (1 - tr)
                val rr = yy + crv; val bb = yy + cbv
                val gg = (yy - 0.299f * rr - 0.114f * bb) / 0.587f
                out[y * w + x] = (0xFF shl 24) or (rr.roundToInt().coerceIn(0, 255) shl 16) or
                    (gg.roundToInt().coerceIn(0, 255) shl 8) or bb.roundToInt().coerceIn(0, 255)
            }
        }
        return Result(out, sx, sy, (share / n).toFloat())
    }
}

/** Knobs for [FlashFusion]. */
data class FlashFusionParams(
    /** No-flash frames merged for the room's light. 0 = flash frame alone (old behaviour). */
    val ambientFrames: Int = 4,
    /** Guided filter radius as a fraction of the half-size picture's long side. */
    val radiusFraction: Float = 0.008f,
    val flashEpsK: Float = 2f,
    val ambientEpsK: Float = 3f,
    /** Room SNR (signal / noise) where the room frame starts to count, and where it fully counts. */
    val snrLo: Float = 1.5f,
    val snrHi: Float = 5f,
    val snrScale: Float = 1f,
    /** Flash-frame base below this (0..255) is its own shadow; above [flashClip] it clipped. */
    val flashShadow: Float = 10f,
    val flashClip: Float = 245f,
    /** Room light / flash light is capped so flash noise isn't blown up where the flash barely reached. */
    val maxRatio: Float = 6f,
    /** The room frame is developed at most this many stops darker than mid-grey in a dark scene. */
    val ambientDarkStops: Float = 1.5f,
)
