package app.tono.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Night merge, in the spirit of burst photography pipelines:
 *  1. Pick the sharpest frame of the burst as the reference ("lucky" frame).
 *  2. Align every other frame to it tile by tile (32 px tiles, sub-pixel), so hand rotation and
 *     small subject motion line up locally, not just one shift for the whole picture.
 *  3. Merge with a per-tile robust weight: tiles that match the reference well count fully,
 *     tiles that changed (something moved) fade out, so there's no ghosting.
 *  4. Finish: strong chroma denoise, edge-aware luminance smoothing in flat dark areas, then a
 *     thresholded sharpen so edges come back crisp without lifting grain.
 */
object NightMerge {
    // Tuning lives in Tuning.night; these read the current values.
    val HOLD_MS get() = Tuning.night.holdMs
    val MIN_FRAMES get() = Tuning.night.minFrames
    val MAX_FRAMES get() = Tuning.night.maxFrames
    val RICH_FRAMES get() = Tuning.night.richFrames
    private const val TAG = "TonoNight"

    private fun decode(jpeg: ByteArray, sample: Int = 1): Bitmap =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("Could not decode frame")

    /** Half-resolution brightness (green), as floats. */
    private fun halfLuma(bmp: Bitmap): Triple<FloatArray, Int, Int> {
        val w = bmp.width / 2; val h = bmp.height / 2
        val px = IntArray(bmp.width * 2)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            bmp.getPixels(px, 0, bmp.width, 0, y * 2, bmp.width, 2)
            for (x in 0 until w) {
                val a = px[2 * x]; val b = px[2 * x + 1]; val c = px[bmp.width + 2 * x]; val d = px[bmp.width + 2 * x + 1]
                out[y * w + x] = (((a shr 8) and 0xFF) + ((b shr 8) and 0xFF) + ((c shr 8) and 0xFF) + ((d shr 8) and 0xFF)) / 4f
            }
        }
        return Triple(out, w, h)
    }

    /** Gradient energy of a quarter-size decode: higher = sharper (less shake). */
    private fun sharpness(jpeg: ByteArray): Double {
        val b = decode(jpeg, 4)
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        b.recycle()
        var s = 0.0
        for (y in 1 until h) for (x in 1 until w) {
            val g = (px[y * w + x] shr 8) and 0xFF
            val dx = g - ((px[y * w + x - 1] shr 8) and 0xFF)
            val dy = g - ((px[(y - 1) * w + x] shr 8) and 0xFF)
            s += (dx * dx + dy * dy).toDouble()
        }
        return s / (w * h)
    }

    private fun tileCost(ref: FloatArray, img: FloatArray, w: Int, h: Int, x0: Int, y0: Int, size: Int, dx: Int, dy: Int): Float {
        var s = 0f
        var y = y0
        while (y < y0 + size) {
            val sy = (y + dy).coerceIn(0, h - 1)
            var x = x0
            while (x < x0 + size) {
                s += abs(ref[y * w + x] - img[sy * w + (x + dx).coerceIn(0, w - 1)])
                x += 2
            }
            y += 2
        }
        return s
    }

    private fun parabola(a: Float, b: Float, c: Float): Float {
        val d = a - 2 * b + c
        return if (d <= 0f) 0f else (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f)
    }

    /** Whole-frame shift at half resolution, coarse to fine. */
    private fun globalShift(ref: FloatArray, img: FloatArray, w: Int, h: Int): Pair<Int, Int> {
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        val cx = w / 4; val cy = h / 4; val size = minOf(w, h) / 2
        for (dy in -12..12 step 2) for (dx in -12..12 step 2) {
            val c = tileCost(ref, img, w, h, cx, cy, size, dx, dy)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        val gx = bx; val gy = by
        for (dy in gy - 1..gy + 1) for (dx in gx - 1..gx + 1) {
            val c = tileCost(ref, img, w, h, cx, cy, size, dx, dy)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        return bx to by
    }

    /**
     * Merges a burst. [onProgress] gets 0..1. Returns the finished, not-yet-turned picture.
     */
    suspend fun merge(frames: List<ByteArray>, hdr: Boolean = false, rich: Boolean = false, onProgress: (Float) -> Unit = {}): Bitmap = withContext(Dispatchers.Default) {
        val tp = Tuning.night
        val TILE = tp.tile // full-res tile size
        // 1. Lucky reference.
        val scores = frames.map { sharpness(it) }
        val refIndex = scores.indices.maxByOrNull { scores[it] } ?: 0
        Log.i(TAG, "frames=${frames.size} ref=$refIndex sharpness=$scores")
        onProgress(0.1f)

        val refBmp = decode(frames[refIndex])
        val w = refBmp.width; val h = refBmp.height
        val (refHalf, hw, hh) = halfLuma(refBmp)
        val n = w * h
        val sumR = FloatArray(n); val sumG = FloatArray(n); val sumB = FloatArray(n)
        val tw = (w + TILE - 1) / TILE; val th = (h + TILE - 1) / TILE
        val tileWeight = FloatArray(tw * th)

        // The reference counts once, fully.
        run {
            val row = IntArray(w)
            for (y in 0 until h) {
                refBmp.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val c = row[x]; val i = y * w + x
                    sumR[i] = ((c shr 16) and 0xFF).toFloat(); sumG[i] = ((c shr 8) and 0xFF).toFloat(); sumB[i] = (c and 0xFF).toFloat()
                }
            }
            for (i in tileWeight.indices) tileWeight[i] = 1f
        }
        refBmp.recycle()

        val others = frames.indices.filter { it != refIndex }
        var px: IntArray? = IntArray(n)
        val shiftX = FloatArray(tw * th); val shiftY = FloatArray(tw * th); val wgt = FloatArray(tw * th)
        for ((k, fi) in others.withIndex()) {
            val bmp = decode(frames[fi])
            if (bmp.width != w || bmp.height != h) { bmp.recycle(); continue }
            val (half, _, _) = halfLuma(bmp)
            // Whole frame as one array: per-tile shifts jump between rows, so row caching thrashes.
            val pxa = px!!
            bmp.getPixels(pxa, 0, w, 0, 0, w, h)
            bmp.recycle()
            val (gx, gy) = globalShift(refHalf, half, hw, hh)
            // 2. Per-tile search (half-res tiles of TILE/2) around the global shift, sub-pixel.
            val ht = TILE / 2
            val costs = FloatArray(tw * th)
            coroutineScope {
                (0 until th).map { ty ->
                    async {
                        for (tx in 0 until tw) {
                            val x0 = (tx * ht).coerceAtMost(hw - ht); val y0 = (ty * ht).coerceAtMost(hh - ht)
                            var best = Float.MAX_VALUE; var bx = gx; var by = gy
                            for (dy in gy - 2..gy + 2) for (dx in gx - 2..gx + 2) {
                                val c = tileCost(refHalf, half, hw, hh, x0, y0, ht, dx, dy)
                                if (c < best) { best = c; bx = dx; by = dy }
                            }
                            val fx = parabola(
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx - 1, by), best,
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx + 1, by),
                            )
                            val fy = parabola(
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx, by - 1), best,
                                tileCost(refHalf, half, hw, hh, x0, y0, ht, bx, by + 1),
                            )
                            val t = ty * tw + tx
                            shiftX[t] = (bx + fx) * 2f; shiftY[t] = (by + fy) * 2f
                            costs[t] = best
                        }
                    }
                }.awaitAll()
            }
            // 3. Robust weights: a tile whose best match is much worse than typical has moved.
            val sorted = costs.copyOf().also { it.sort() }
            val typical = sorted[sorted.size / 2].coerceAtLeast(1f)
            for (t in wgt.indices) {
                val r = costs[t] / (tp.ghostCostRatio * typical)
                wgt[t] = if (r <= 1f) 1f else (1f / (r * r)).let { if (it < tp.ghostMinWeight) 0f else it }
                tileWeight[t] += wgt[t]
            }
            // Accumulate with bilinear sampling at each tile's sub-pixel shift.
            coroutineScope {
                val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
                val rowsPer = (h + parts - 1) / parts
                (0 until parts).map { p ->
                    async {
                        for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                            val ty = y / TILE
                            for (x in 0 until w) {
                                val t = ty * tw + x / TILE
                                val wt = wgt[t]
                                if (wt == 0f) continue
                                val sx = x + shiftX[t]; val sy = y + shiftY[t]
                                val ix = floor(sx).toInt().coerceIn(0, w - 2); val iy = floor(sy).toInt().coerceIn(0, h - 2)
                                val fx = (sx - ix).coerceIn(0f, 1f); val fy = (sy - iy).coerceIn(0f, 1f)
                                val o = iy * w + ix
                                val a = pxa[o]; val b = pxa[o + 1]; val c = pxa[o + w]; val d = pxa[o + w + 1]
                                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                                val i = y * w + x
                                sumR[i] += wt * (w00 * ((a shr 16) and 0xFF) + w10 * ((b shr 16) and 0xFF) + w01 * ((c shr 16) and 0xFF) + w11 * ((d shr 16) and 0xFF))
                                sumG[i] += wt * (w00 * ((a shr 8) and 0xFF) + w10 * ((b shr 8) and 0xFF) + w01 * ((c shr 8) and 0xFF) + w11 * ((d shr 8) and 0xFF))
                                sumB[i] += wt * (w00 * (a and 0xFF) + w10 * (b and 0xFF) + w01 * (c and 0xFF) + w11 * (d and 0xFF))
                            }
                        }
                    }
                }.awaitAll()
            }
            onProgress(0.1f + 0.7f * (k + 1) / others.size.coerceAtLeast(1))
        }

        // 4. Normalise into Y / Cb / Cr (reusing the sum buffers), clean up, sharpen.
        val yP = sumG; val cb = sumB; val cr = sumR
        for (i in 0 until n) {
            val t = (i / w / TILE) * tw + (i % w) / TILE
            val k = 1f / tileWeight[t]
            val r = sumR[i] * k; val g = sumG[i] * k; val b = sumB[i] * k
            val yy = 0.299f * r + 0.587f * g + 0.114f * b
            yP[i] = yy; cb[i] = b - yy; cr[i] = r - yy
        }
        px = null // free the frame buffer before the finishing passes
        val framesUsed = tileWeight.average().toFloat()
        // Every shot gets the micro-contrast pop (Darath, 2026-12-07), the JPEG fallback included.
        finishYcc(yP, cb, cr, w, h, framesUsed, hdr, rich, onProgress, Tuning.night.pop,
            if (rich) Tuning.night.fusionRich else Tuning.night.fusionNight, !rich)
    }

    /** Finishing for a merged picture that is already a display-sRGB bitmap (e.g. developed raw). */
    suspend fun finishBitmap(bmp: Bitmap, framesUsed: Float, hdr: Boolean, rich: Boolean, micro: Float = 0f, fusion: Float = 0f, neural: Boolean = false, toneLut: FloatArray? = null, rawChroma: Float = 1f, onProgress: (Float) -> Unit = {}): Bitmap = withContext(Dispatchers.Default) {
        val w = bmp.width; val h = bmp.height; val n = w * h
        val yP = FloatArray(n); val cb = FloatArray(n); val cr = FloatArray(n)
        parallelRange(h) { y0, y1 ->
            val row = IntArray(w)
            for (y in y0 until y1) {
                bmp.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val c = row[x]; val i = y * w + x
                    val r = ((c shr 16) and 0xFF).toFloat(); val g = ((c shr 8) and 0xFF).toFloat(); val b = (c and 0xFF).toFloat()
                    val yy = 0.299f * r + 0.587f * g + 0.114f * b
                    yP[i] = yy; cb[i] = b - yy; cr[i] = r - yy
                }
            }
        }
        bmp.recycle()
        finishYcc(yP, cb, cr, w, h, framesUsed, hdr, rich, onProgress, micro, fusion, neural, toneLut, rawChroma)
    }

    /** Denoise, optional HDR / Rich tone, sharpen; Y/Cb/Cr in 0..255 units. Returns the finished bitmap. */
    private suspend fun finishYcc(
        yP: FloatArray, cb: FloatArray, cr: FloatArray, w: Int, h: Int,
        framesUsed: Float, hdr: Boolean, rich: Boolean, onProgress: (Float) -> Unit, micro: Float = 0f, fusion: Float = 0f, neural: Boolean = false,
        toneLut: FloatArray? = null,
        rawChroma: Float = 1f,
    ): Bitmap {
        val tp = Tuning.night
        val n = w * h
        val s1 = FloatArray(n); val s2 = FloatArray(n)
        // Where the time goes, for the log (speed work).
        val laps = StringBuilder()
        var lapAt = android.os.SystemClock.elapsedRealtime()
        fun lap(name: String) { val now = android.os.SystemClock.elapsedRealtime(); laps.append(' ').append(name).append('=').append(now - lapAt).append("ms"); lapAt = now }

        // Noise left after merging, from the median absolute fine detail (robust: edges are rare).
        System.arraycopy(yP, 0, s1, 0, n)
        boxBlur(s1, w, h, 1)
        val sigma = run {
            val hist = IntArray(256); var cnt = 0
            var i = 0
            while (i < n) { hist[abs(yP[i] - s1[i]).times(8).toInt().coerceIn(0, 255)]++; cnt++; i += 7 }
            var acc = 0; var bin = 0
            while (bin < 255 && acc + hist[bin] < cnt / 2) { acc += hist[bin]; bin++ }
            (bin / 8f * 1.4826f * 1.6f).coerceIn(0.4f, 12f)
        }
        Log.i(TAG, "effective frames ${"%.1f".format(framesUsed)}, residual noise sigma ${"%.2f".format(sigma)}, hdr=$hdr")
        onProgress(0.84f)

        // Very dark Night shots: our own small neural denoiser first (it knows noise from texture);
        // the filters below then only tidy up, at reduced strength.
        lap("sigma")
        val neuralRan = neural && sigma >= tp.neuralSigma && NeuralDenoise.denoiseYcc(yP, cb, cr, w, h, sigma * tp.neuralSigmaScale)
        val after = if (neuralRan) tp.neuralFilterScale else 1f

        lap("neural")
        // Colour noise: wide blur of the colour difference channels (the eye barely sees colour detail).
        boxBlur(cb, w, h, tp.chromaRadius)
        boxBlur(cr, w, h, tp.chromaRadius)

        // Brightness noise: edge-preserving guided filter; stronger in the dark where noise shows most.
        guidedAny(yP, s1, s2, w, h, tp.lumaRadius, tp.lumaEpsK * sigma, tp.lumaEpsBias)
        parallelRange(n) { i0, i1 ->
            for (i in i0 until i1) {
                val dark = 1f - (yP[i] / 255f).coerceIn(0f, 1f)
                val k = (tp.lumaBlendBase + tp.lumaBlendDark * dark) * after
                yP[i] += (s1[i] - yP[i]) * k
            }
        }
        // Phone JPEGs carry blotchy, low-frequency noise (what's left after the phone's own clean-up),
        // which a small filter can't see. A wide guided pass flattens it on smooth surfaces (walls,
        // carpet, sky) and leaves edges alone; strongest in the shadows.
        val r2 = (maxOf(w, h) / 300).coerceIn(6, 16)
        guidedAny(yP, s1, s2, w, h, r2, tp.wideEpsK * sigma, tp.wideEpsBias)
        parallelRange(n) { i0, i1 ->
            for (i in i0 until i1) {
                val dark = 1f - (yP[i] / 255f).coerceIn(0f, 1f)
                yP[i] += (s1[i] - yP[i]) * (tp.wideBlendBase + tp.wideBlendDark * dark) * after
            }
        }
        onProgress(0.9f)
        lap("denoise")

        if (fusion > 0f && !hdr) {
            // Local tone mapping by exposure fusion: skies from a darker take, shadows and faces
            // from a brighter one, blended so contrast stays natural. Gain applies in linear light.
            ToneFusion.gainMap(yP, w, h, fusion, s2)
            for (i in 0 until n) {
                val old = yP[i].coerceAtLeast(0f)
                val nv = 255f * ToneFusion.enc((ToneFusion.dec(old / 255f) * s2[i]).coerceIn(0f, 1f))
                yP[i] = nv
                val k = if (old > 1f) (nv / old).coerceIn(0.6f, 2.5f) else 1f
                val ck = 1f + (k - 1f) * 0.8f
                cb[i] *= ck; cr[i] *= ck
            }
            onProgress(0.92f)
        }

        if (hdr || (rich && fusion <= 0f)) {
            // Local tone map on log brightness: compress the large-scale light (edge-aware base),
            // keep the fine detail. Shadows come up, bright lights stay put.
            for (i in 0 until n) s2[i] = ln(yP[i].coerceAtLeast(0.5f) / 255f)
            System.arraycopy(s2, 0, yP, 0, n) // yP holds log brightness for now
            val r = (maxOf(w, h) / 80).coerceAtLeast(8)
            guidedAny(yP, s1, s2, w, h, r, 0f, tp.hdrBaseEps)
            var maxBase = -10f
            for (i in 0 until n step 13) if (s1[i] > maxBase) maxBase = s1[i]
            val anchor = minOf(maxBase, ln(0.92f))
            for (i in 0 until n) {
                val l = yP[i]; val base = s1[i]
                // Rich keeps more of the scene's contrast (deep shadows), Night HDR lifts harder.
                val newBase = anchor + (base - anchor) * (if (rich) tp.richCompress else tp.hdrCompress)
                val gain = exp(newBase - base).coerceIn(tp.gainMin, if (rich) tp.richGainMax else tp.hdrGainMax)
                val y = exp(l) * 255f * gain
                yP[i] = y
                // Chroma follows brightness, a little less so colours don't get garish.
                val cg = 1f + (gain - 1f) * 0.85f
                cb[i] *= cg; cr[i] *= cg
            }
            onProgress(0.93f)
        }

        if (rich) {
            // Depth: wide, gentle local contrast on the mid-tones (the clean merge lets it go further
            // than one frame could), and a little more colour where noise used to be.
            System.arraycopy(yP, 0, s1, 0, n)
            boxBlur(s1, w, h, (maxOf(w, h) / 120).coerceAtLeast(6))
            for (i in 0 until n) {
                val y = yP[i] / 255f
                val mid = (4f * y * (1f - y)).coerceIn(0f, 1f)
                yP[i] += tp.richLocalContrast * mid * (yP[i] - s1[i])
                cb[i] *= tp.richChroma; cr[i] *= tp.richChroma
            }
        }

        // RAW develops are colorimetric and look pale next to a camera JPEG: give the colour back.
        if (rawChroma != 1f) {
            val k = rawChroma
            parallelRange(n) { i0, i1 ->
                for (i in i0 until i1) {
                    val g = ColourDepth.neutralAwareGain(yP[i], sqrt(cb[i] * cb[i] + cr[i] * cr[i]), k)
                    cb[i] *= g; cr[i] *= g
                }
            }
            // Deeper reds and warmer skin, nothing else (ColourDepth).
            ColourDepth.applyYcc(yP, cb, cr)
        }
        // Photo shots: Darath's tone curve (before the pop, so the pop's mid-tone weighting sees
        // the final tones).
        ToneCurve.applyYcc(yP, cb, cr, toneLut)
        lap("tone+colour")

        if (micro > 0f) {
            // Leica-style micro-contrast pop: three edge-aware texture bands, capped so outlines
            // don't halo, cored by the noise, with slightly deeper shadows (see MicroPop).
            MicroPop.apply(yP, cb, cr, w, h, micro, sigma, MicroPop.Guided { src, out, ww, hh, r, eps ->
                guidedAny(src, out, s2, ww, hh, r, 0f, eps) // s2 is free here: CPU scratch
            })
            onProgress(0.94f)
        }
        lap("pop")

        // Sharpen: unsharp mask radius 2 on detail clearly above the noise only.
        System.arraycopy(yP, 0, s1, 0, n)
        boxBlur(s1, w, h, 2)
        val thr = tp.sharpenThresholdSigma * sigma
        parallelRange(n) { i0, i1 ->
            for (i in i0 until i1) {
                val detail = yP[i] - s1[i]
                val a = abs(detail)
                if (a > thr) yP[i] += tp.sharpenAmount * (if (detail > 0) a - thr else -(a - thr))
            }
        }
        onProgress(0.96f)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        parallelRange(h) { y0, y1 ->
            val row = IntArray(w)
            for (y in y0 until y1) {
                for (x in 0 until w) {
                    val i = y * w + x
                    val yy = yP[i]
                    val r = (yy + cr[i]).roundToInt().coerceIn(0, 255)
                    val b = (yy + cb[i]).roundToInt().coerceIn(0, 255)
                    val g = ((yy - 0.299f * r - 0.114f * b) / 0.587f).roundToInt().coerceIn(0, 255)
                    row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
        }
        onProgress(1f)
        lap("sharpen+out")
        Log.i(TAG, "finish ${w}x$h:$laps")
        return out
    }

    /** Splits 0 until [n] over the cores; [body] gets [from, to). Per-pixel loops only (no shared writes). */
    private suspend fun parallelRange(n: Int, body: (Int, Int) -> Unit) = coroutineScope {
        val parts = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        (0 until parts).map { p ->
            async(Dispatchers.Default) { body(p.toLong().times(n).div(parts).toInt(), (p + 1).toLong().times(n).div(parts).toInt()) }
        }.awaitAll()
    }

    /**
     * Self-guided filter (edge-preserving smoothing) of [p] with box radius [r]. The result goes in
     * [out]; [tmp] is scratch. [eps] gives the smoothing strength for a local mean.
     */
    private suspend fun guided(p: FloatArray, out: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int, eps: (Float) -> Float) {
        val n = w * h
        System.arraycopy(p, 0, out, 0, n)
        for (i in 0 until n) tmp[i] = p[i] * p[i]
        boxBlur(out, w, h, r)
        boxBlur(tmp, w, h, r)
        for (i in 0 until n) {
            val m = out[i]
            val v = (tmp[i] - m * m).coerceAtLeast(0f)
            val a = v / (v + eps(m))
            tmp[i] = a
            out[i] = m - a * m
        }
        boxBlur(tmp, w, h, r)
        boxBlur(out, w, h, r)
        for (i in 0 until n) out[i] = tmp[i] * p[i] + out[i]
    }

    /** Separable box blur of radius [r], two passes, in place. */
    /** Box blur on the GPU when it's available, else on the CPU. */
    private suspend fun boxBlur(p: FloatArray, w: Int, h: Int, r: Int) {
        if (!GpuFilters.boxBlur(p, w, h, r)) cpuBoxBlur(p, w, h, r)
    }

    /** Guided filter with eps = (epsA * (epsB - mean/255))^2 (or epsB when epsA == 0): GPU first. */
    private suspend fun guidedAny(p: FloatArray, out: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int, epsA: Float, epsB: Float) {
        if (GpuFilters.guided(p, out, w, h, r, epsA, epsB)) return
        guided(p, out, tmp, w, h, r) { m -> if (epsA == 0f) epsB else { val k = epsA * (epsB - m / 255f); k * k } }
    }

    private suspend fun cpuBoxBlur(p: FloatArray, w: Int, h: Int, r: Int) = coroutineScope {
        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        repeat(2) {
            (0 until parts).map { part ->
                async(Dispatchers.Default) {
                    val tmp = FloatArray(w)
                    for (y in part * h / parts until (part + 1) * h / parts) {
                        val o = y * w
                        var s = 0f
                        for (x in -r..r) s += p[o + x.coerceIn(0, w - 1)]
                        for (x in 0 until w) {
                            tmp[x] = s / (2 * r + 1)
                            s += p[o + (x + r + 1).coerceAtMost(w - 1)] - p[o + (x - r).coerceAtLeast(0)]
                        }
                        System.arraycopy(tmp, 0, p, o, w)
                    }
                }
            }.awaitAll()
            (0 until parts).map { part ->
                async(Dispatchers.Default) {
                    // Columns a block at a time, reading along rows: one column at a time jumped a
                    // whole row per step and missed the cache on every read (several times slower).
                    val block = 32
                    val sums = FloatArray(block)
                    val tmp = FloatArray(block * h)
                    val inv = 1f / (2 * r + 1)
                    val xEnd = (part + 1) * w / parts
                    var bx = part * w / parts
                    while (bx < xEnd) {
                        val bw = minOf(block, xEnd - bx)
                        java.util.Arrays.fill(sums, 0f)
                        for (y in -r..r) { val o = y.coerceIn(0, h - 1) * w + bx; for (k in 0 until bw) sums[k] += p[o + k] }
                        for (y in 0 until h) {
                            val t = y * bw
                            for (k in 0 until bw) tmp[t + k] = sums[k] * inv
                            val add = (y + r + 1).coerceAtMost(h - 1) * w + bx
                            val sub = (y - r).coerceAtLeast(0) * w + bx
                            for (k in 0 until bw) sums[k] += p[add + k] - p[sub + k]
                        }
                        for (y in 0 until h) System.arraycopy(tmp, y * bw, p, y * w + bx, bw)
                        bx += bw
                    }
                }
            }.awaitAll()
        }
    }
}
