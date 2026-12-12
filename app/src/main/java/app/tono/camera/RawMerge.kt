package app.tono.camera

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Burst merge on the raw sensor data (before any of the phone's processing), in the spirit of
 * published burst-photography pipelines. Our own implementation:
 *
 *  1. Each DNG becomes a half-resolution grey image (one value per 2x2 Bayer block).
 *  2. Reference = the sharpest of the first few frames.
 *  3. Alignment, coarse to fine: a whole-frame shift on a 1/4 grey image, then per-tile shifts
 *     on the grey image. Shifts are whole Bayer blocks, so the colour pattern always lines up.
 *  4. Noise-aware robust merge: each tile's difference from the reference is compared with the
 *     shot noise expected at that brightness; tiles that differ by more than noise (motion) fade
 *     out, so no ghosts. Accumulated in linear light, as floats.
 *  5. The result is a new [RawImage] with 4 extra bits of precision, ready for [RawDeveloper]
 *     (calibrated colour from the DNG's matrices, white balance, highlight roll-off).
 */
object RawMerge {
    private const val TAG = "TonoRawMerge"
    /** Grey tile size (one grey pixel = one 2x2 Bayer block, so tiles are 32x32 sensor pixels). */
    private const val TILE = 16

    fun read(file: File): RawImage = RandomAccessFile(file, "r").use { f ->
        DngReader.read(f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()))
    }

    internal class Grey(val v: FloatArray, val w: Int, val h: Int)

    /** Linear grey, black removed, one value per Bayer block. */
    internal fun grey(r: RawImage): Grey {
        val gw = r.width / 2; val gh = r.height / 2
        val out = FloatArray(gw * gh)
        val b = r.black
        for (y in 0 until gh) {
            val o0 = 2 * y * r.width; val o1 = o0 + r.width
            for (x in 0 until gw) {
                val i = 2 * x
                out[y * gw + x] = ((r.data[o0 + i].toInt() and 0xFFFF) - b[0] + (r.data[o0 + i + 1].toInt() and 0xFFFF) - b[1] +
                    (r.data[o1 + i].toInt() and 0xFFFF) - b[2] + (r.data[o1 + i + 1].toInt() and 0xFFFF) - b[3]) * 0.25f
            }
        }
        return Grey(out, gw, gh)
    }

    internal fun shrink4(g: Grey): Grey {
        val w = g.w / 4; val h = g.h / 4
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (yy in 0 until 4) for (xx in 0 until 4) s += g.v[(4 * y + yy) * g.w + 4 * x + xx]
            out[y * w + x] = s / 16f
        }
        return Grey(out, w, h)
    }

    private fun sharpness(g: Grey): Double {
        var s = 0.0
        var y = 1
        while (y < g.h) {
            var x = 1
            while (x < g.w) {
                val c = g.v[y * g.w + x]
                val dx = c - g.v[y * g.w + x - 1]; val dy = c - g.v[(y - 1) * g.w + x]
                s += (dx * dx + dy * dy).toDouble()
                x += 3
            }
            y += 3
        }
        return s
    }

    /** Sum of absolute differences of a block of [ref] at (x0, y0) against [img] shifted by (dx, dy). */
    internal fun cost(ref: Grey, img: Grey, x0: Int, y0: Int, bw: Int, bh: Int, dx: Int, dy: Int, step: Int): Float {
        var s = 0f
        var y = y0
        while (y < y0 + bh) {
            val sy = (y + dy).coerceIn(0, img.h - 1)
            var x = x0
            while (x < x0 + bw) {
                s += abs(ref.v[y * ref.w + x] - img.v[sy * img.w + (x + dx).coerceIn(0, img.w - 1)])
                x += step
            }
            y += step
        }
        return s
    }

    /**
     * Per grey pixel weight for one aligned frame: tile weight times a motion check. The 3x3 mean
     * absolute difference from the reference is compared with the difference expected from noise
     * alone at that brightness (calibrated by the tile costs); pixels beyond it fade out, so moving
     * leaves come from the reference frame only. Writes the weights into [pa] and adds them to [wsum].
     */
    private suspend fun pixelWeights(
        rg: Grey, g: Grey, shiftX: IntArray, shiftY: IntArray, tw: Int, th: Int, wgt: FloatArray,
        calib: Float, floor: Float, pa: FloatArray, pb: FloatArray, wsum: FloatArray,
    ) = coroutineScope {
        val w = rg.w; val h = rg.h
        val tp = Tuning.night
        val lo = tp.pixelLo; val hi = tp.pixelHi
        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + parts - 1) / parts
        // |difference| per pixel, then a horizontal 3-tap sum.
        (0 until parts).map { p -> async {
            for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                val ty = (y / TILE).coerceAtMost(th - 1)
                for (x in 0 until w) {
                    val t = ty * tw + (x / TILE).coerceAtMost(tw - 1)
                    val sy = (y + shiftY[t]).coerceIn(0, h - 1); val sx = (x + shiftX[t]).coerceIn(0, w - 1)
                    pa[y * w + x] = abs(g.v[sy * w + sx] - rg.v[y * w + x])
                }
                val o = y * w
                for (x in 0 until w) pb[o + x] = pa[o + maxOf(x - 1, 0)] + pa[o + x] + pa[o + minOf(x + 1, w - 1)]
            }
        } }.awaitAll()
        // Vertical 3-tap, compare with the expected noise difference, write the weight.
        (0 until parts).map { p -> async {
            for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                val ty = (y / TILE).coerceAtMost(th - 1)
                val ym = maxOf(y - 1, 0) * w; val yc = y * w; val yp = minOf(y + 1, h - 1) * w
                for (x in 0 until w) {
                    val t = ty * tw + (x / TILE).coerceAtMost(tw - 1)
                    val tw0 = wgt[t]
                    val i = yc + x
                    if (tw0 == 0f) { pa[i] = 0f; continue }
                    val mad = (pb[ym + x] + pb[i] + pb[yp + x]) / 9f
                    val level = rg.v[i].coerceAtLeast(0f)
                    val expected = calib * 1.6f * sqrt(level * 0.5f + floor * floor * 0.25f)
                    val r = mad / expected.coerceAtLeast(1e-3f)
                    val pw = ((hi - r) / (hi - lo)).coerceIn(0f, 1f)
                    val v = tw0 * pw
                    pa[i] = v
                    wsum[i] += v
                }
            }
        } }.awaitAll()
        Unit
    }

    suspend fun merge(files: List<File>, onProgress: (Float) -> Unit = {}): Pair<RawImage, Float> = withContext(Dispatchers.Default) {
        require(files.isNotEmpty())
        // 2. Reference: sharpest of the first three.
        val candidates = files.take(3)
        var refIdx = 0
        var refRaw: RawImage? = null
        var refGrey: Grey? = null
        var best = -1.0
        for ((i, f) in candidates.withIndex()) {
            val r = read(f)
            val g = grey(r)
            val s = sharpness(g)
            if (s > best) { best = s; refIdx = i; refRaw = r; refGrey = g }
        }
        val ref = refRaw!!
        val rg = refGrey!!
        val rgSmall = shrink4(rg)
        val w = ref.width; val h = ref.height
        Log.i(TAG, "frames=${files.size} ref=$refIdx size=${w}x$h white=${ref.white} black=${ref.black.toList()}")
        onProgress(0.1f)

        val n = w * h
        val sum = FloatArray(n)
        val tw = (rg.w + TILE - 1) / TILE; val th = (rg.h + TILE - 1) / TILE
        val tileW = FloatArray(tw * th)
        // Expected noise: shot noise grows with sqrt(signal); read noise floor ~1% of range.
        val range = (ref.white - ref.black.average().toFloat()).coerceAtLeast(64f)
        val floor = range * 0.01f

        // The reference counts once, fully.
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val p = ((y and 1) shl 1) or (x and 1)
                sum[o + x] = (ref.data[o + x].toInt() and 0xFFFF) - ref.black[p]
            }
        }
        for (t in tileW.indices) tileW[t] = 1f

        // Per grey pixel (2x2 Bayer block): summed weight of the other frames, and scratch for the motion check.
        val gn = rg.w * rg.h
        val tpm = Tuning.night
        val pixelRobust = tpm.pixelRobust
        val wsumG = if (pixelRobust) FloatArray(gn) else null
        val pa = if (pixelRobust) FloatArray(gn) else null
        val pb = if (pixelRobust) FloatArray(gn) else null
        val shiftX = IntArray(tw * th); val shiftY = IntArray(tw * th)
        val wgt = FloatArray(tw * th); val score = FloatArray(tw * th)
        val order = files.indices.filter { it != refIdx }
        for ((k, fi) in order.withIndex()) {
            val r = try { read(files[fi]) } catch (t: Throwable) { Log.w(TAG, "frame $fi unreadable", t); continue }
            if (r.width != w || r.height != h) continue
            val g = grey(r)
            val gs = shrink4(g)
            // 3a. Coarse whole-frame shift on the 1/4 grey image (covers +-48 grey px).
            var bc = Float.MAX_VALUE; var cx = 0; var cy = 0
            val mx = rgSmall.w / 6; val my = rgSmall.h / 6
            for (dy in -12..12) for (dx in -12..12) {
                val c = cost(rgSmall, gs, mx, my, rgSmall.w - 2 * mx, rgSmall.h - 2 * my, dx, dy, 2)
                if (c < bc) { bc = c; cx = dx; cy = dy }
            }
            val gx = cx * 4; val gy = cy * 4
            // 3b. Per-tile search around it on the grey image, then 4. noise-aware weight.
            coroutineScope {
                (0 until th).map { ty ->
                    async {
                        for (tx in 0 until tw) {
                            val x0 = (tx * TILE).coerceAtMost(rg.w - TILE); val y0 = (ty * TILE).coerceAtMost(rg.h - TILE)
                            var bb = Float.MAX_VALUE; var bx = gx; var by = gy
                            for (dy in gy - 5..gy + 5) for (dx in gx - 5..gx + 5) {
                                val c = cost(rg, g, x0, y0, TILE, TILE, dx, dy, 2)
                                if (c < bb) { bb = c; bx = dx; by = dy }
                            }
                            // Mean absolute difference per sample vs expected noise of a difference.
                            var mean = 0f
                            var yy = y0
                            while (yy < y0 + TILE) { var xx = x0; while (xx < x0 + TILE) { mean += rg.v[yy * rg.w + xx]; xx += 4 }; yy += 4 }
                            mean /= (TILE / 4) * (TILE / 4)
                            val sigma = sqrt(mean.coerceAtLeast(0f) * 0.5f + floor * floor * 0.25f) // grey averages 4 samples
                            val t = ty * tw + tx
                            shiftX[t] = bx; shiftY[t] = by
                            score[t] = (bb / ((TILE / 2) * (TILE / 2))) / (1.13f * sigma * 1.414f)
                        }
                    }
                }.awaitAll()
            }
            // Calibrate the noise scale on this frame: most tiles are static, so the median score is "noise".
            val sorted = score.copyOf().also { it.sort() }
            // In a windy tree scene most tiles move and the median would be motion, so it is capped by
            // a low quantile (static scenes: the two are close, nothing changes).
            val tp = Tuning.night
            val low = sorted[(sorted.size * tp.ghostQuantile).toInt().coerceIn(0, sorted.size - 1)]
            val med = minOf(sorted[sorted.size / 2], low * 1.5f).coerceAtLeast(1e-3f)
            for (t in wgt.indices) {
                val rr = score[t] / (tp.ghostCostRatio * med)
                wgt[t] = if (rr <= 1f) 1f else (1f / (rr * rr)).let { if (it < tp.ghostMinWeight) 0f else it }
                tileW[t] += wgt[t]
            }
            // Per-pixel motion check: leaves and branches that move inside a tile that otherwise matches.
            if (pixelRobust) pixelWeights(rg, g, shiftX, shiftY, tw, th, wgt, med, floor, pa!!, pb!!, wsumG!!)
            // Accumulate: shift is in grey pixels = whole Bayer blocks (2 sensor pixels).
            coroutineScope {
                val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
                val rowsPer = (h + parts - 1) / parts
                (0 until parts).map { p ->
                    async {
                        val b = r.black
                        for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                            val ty = ((y / 2) / TILE).coerceAtMost(th - 1)
                            val o = y * w
                            for (x in 0 until w) {
                                val t = ty * tw + ((x / 2) / TILE).coerceAtMost(tw - 1)
                                val wt = if (pa != null) pa[((y shr 1).coerceAtMost(rg.h - 1)) * rg.w + (x shr 1).coerceAtMost(rg.w - 1)] else wgt[t]
                                if (wt == 0f) continue
                                var sx = x + 2 * shiftX[t]; var sy = y + 2 * shiftY[t]
                                // Out of frame: step back in whole blocks so the colour stays the same.
                                while (sx < 0) sx += 2; while (sx >= w) sx -= 2
                                while (sy < 0) sy += 2; while (sy >= h) sy -= 2
                                val ps = ((sy and 1) shl 1) or (sx and 1)
                                sum[o + x] += wt * ((r.data[sy * w + sx].toInt() and 0xFFFF) - b[ps])
                            }
                        }
                    }
                }.awaitAll()
            }
            onProgress(0.1f + 0.8f * (k + 1) / order.size.coerceAtLeast(1))
        }

        // 5. Normalise into a new raw image with extra precision (black level 0).
        val scale = (60000f / range).coerceIn(1f, 16f)
        val data = ShortArray(n)
        for (y in 0 until h) {
            val ty = ((y / 2) / TILE).coerceAtMost(th - 1)
            val o = y * w
            for (x in 0 until w) {
                val t = ty * tw + ((x / 2) / TILE).coerceAtMost(tw - 1)
                val ws = if (wsumG != null) 1f + wsumG[((y shr 1).coerceAtMost(rg.h - 1)) * rg.w + (x shr 1).coerceAtMost(rg.w - 1)] else tileW[t]
                val v = sum[o + x] / ws * scale
                data[o + x] = v.coerceIn(0f, 65535f).toInt().toShort()
            }
        }
        val effective = if (wsumG != null) 1f + wsumG.average().toFloat() else tileW.average().toFloat()
        Log.i(TAG, "effective frames ${"%.1f".format(effective)}, scale $scale")
        onProgress(1f)
        RawImage(
            width = w, height = h, cfa = ref.cfa, data = data,
            black = FloatArray(4), white = range * scale,
            colorMatrix1 = ref.colorMatrix1, colorMatrix2 = ref.colorMatrix2,
            forwardMatrix1 = ref.forwardMatrix1, forwardMatrix2 = ref.forwardMatrix2,
            illuminant1 = ref.illuminant1, illuminant2 = ref.illuminant2,
            asShotNeutral = ref.asShotNeutral, baselineExposure = ref.baselineExposure,
            orientation = ref.orientation, gainMaps = ref.gainMaps, warp = ref.warp,
            exposureTime = ref.exposureTime, iso = ref.iso, fNumber = ref.fNumber,
        ) to effective
    }
}

/** Develops a merged raw with the phone's own colour calibration (no film recipe). */
object RawStackDeveloper {
    /** The developer [develop] uses, with the same settings: the JVM pattern tests render through it. */
    fun developer(
        raw: RawImage, softHighlights: Boolean, chroma: Boolean = true, darkMaxStops: Float = Tuning.darkMaxStops,
        evBias: Double = 0.0, holdHighlights: Boolean = false, chromaRadius: Int = 2, maxMeanLog: Double? = null,
        targetMeanLog: Double? = null, sampleZoom: Double = 1.0, exactCap: Boolean = false,
    ): RawDeveloper {
        val recipe = FilmRecipe(
            id = "tono-stack", name = "Tono",
            dynamicRange = if (softHighlights) FilmRecipe.DynamicRange.DR400 else FilmRecipe.DynamicRange.DR200,
        )
        // Without colour clean-up (50 MP), Malvar gives fewer false colours than the edge-directed demosaic.
        return RawDeveloper(raw, recipe, 1.0, targetMeanLog, chroma, directional = chroma && Tuning.directionalDemosaic, blackPoint = true, darkMaxStops = darkMaxStops, evBias = evBias, holdHighlights = holdHighlights, chromaRadius = chromaRadius, maxMeanLog = maxMeanLog, sampleZoom = sampleZoom, exactTarget = targetMeanLog != null || exactCap)
    }

    /**
     * [holdHighlights]: the frames were shot darker to keep a bright window or sky (see
     * Tuning.highlights); roll the highlights off over their real range instead of clipping them.
     * [chromaRadius]: colour clean-up blur radius in Bayer blocks (larger on a 50 MP mosaic, whose
     * blocks are half the size).
     */
    suspend fun develop(
        raw: RawImage, softHighlights: Boolean, chroma: Boolean = true, darkMaxStops: Float = Tuning.darkMaxStops,
        evBias: Double = 0.0, holdHighlights: Boolean = false, chromaRadius: Int = 2, maxMeanLog: Double? = null,
        targetMeanLog: Double? = null, sampleZoom: Double = 1.0, exactCap: Boolean = false,
    ): android.graphics.Bitmap = withContext(Dispatchers.Default) {
        val dev = developer(raw, softHighlights, chroma, darkMaxStops, evBias, holdHighlights, chromaRadius, maxMeanLog, targetMeanLog, sampleZoom, exactCap)
        dev.prepare()
        val bmp = android.graphics.Bitmap.createBitmap(dev.outWidth, dev.outHeight, android.graphics.Bitmap.Config.ARGB_8888)
        coroutineScope {
            val h = dev.outHeight
            val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
            val rowsPer = (h + stripes - 1) / stripes
            (0 until stripes).map { s ->
                async(Dispatchers.Default) {
                    val row = IntArray(dev.outWidth)
                    for (y in s * rowsPer until minOf(h, (s + 1) * rowsPer)) {
                        dev.renderRow(y, row)
                        bmp.setPixels(row, 0, dev.outWidth, 0, y, dev.outWidth, 1)
                    }
                }
            }.awaitAll()
        }
        Log.i("TonoRawMerge", "developed ${dev.outWidth}x${dev.outHeight} at ${dev.neutralKelvin.toInt()} K, exposure ${"%.2f".format(dev.exposure)}, black ${"%.4f".format(dev.black)}, highlight range ${"%.2f".format(dev.highlightRange)}, viewfinder cap ${dev.viewfinderCapped}, scene EV ${dev.sceneEv?.let { "%.1f".format(it) } ?: "?"}, hot pixels ${dev.hotPixels}")
        bmp
    }

    /** DNG orientation tag to clockwise degrees. */
    fun turnOf(raw: RawImage) = when (raw.orientation) { 3 -> 180; 6 -> 90; 8 -> 270; else -> 0 }
}


/**
 * RAW super-resolution for 25 / 50 MP: every raw sample of every frame is placed at its true,
 * sub-pixel position (hand shake moves each frame a little) on a finer grid, into the matching
 * colour of a new, larger Bayer mosaic. The mosaic then goes through the normal raw developer.
 * Our own implementation. Accumulates one value per output pixel, so 50 MP stays within memory.
 */
object RawSuperRes {
    private const val TAG = "TonoRawSR"

    private fun parabola(a: Float, b: Float, c: Float): Float {
        val d = a - 2 * b + c
        return if (d <= 0f) 0f else (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f)
    }

    /** Whole-frame shift of [img] against [ref] in grey pixels, sub-pixel. */
    private fun shift(ref: RawMerge.Grey, refSmall: RawMerge.Grey, img: RawMerge.Grey): Pair<Float, Float> {
        val small = RawMerge.shrink4(img)
        var best = Float.MAX_VALUE; var cx = 0; var cy = 0
        val mx = refSmall.w / 6; val my = refSmall.h / 6
        for (dy in -12..12) for (dx in -12..12) {
            val c = RawMerge.cost(refSmall, small, mx, my, refSmall.w - 2 * mx, refSmall.h - 2 * my, dx, dy, 2)
            if (c < best) { best = c; cx = dx; cy = dy }
        }
        val x0 = ref.w / 4; val y0 = ref.h / 4; val bw = ref.w / 2; val bh = ref.h / 2
        fun c(dx: Int, dy: Int) = RawMerge.cost(ref, img, x0, y0, bw, bh, dx, dy, 3)
        var bx = cx * 4; var by = cy * 4; var bc = Float.MAX_VALUE
        // Search around the coarse result (fixed centre: the loop must not chase its own best).
        val sx0 = bx; val sy0 = by
        for (dy in sy0 - 4..sy0 + 4) for (dx in sx0 - 4..sx0 + 4) { val v = c(dx, dy); if (v < bc) { bc = v; bx = dx; by = dy } }
        val fx = parabola(c(bx - 1, by), bc, c(bx + 1, by))
        val fy = parabola(c(bx, by - 1), bc, c(bx, by + 1))
        return (bx + fx) to (by + fy)
    }

    /**
     * Motion check for one frame, per grey pixel of the reference: the 3x3 mean |difference| between
     * the reference and the frame (sampled at its sub-pixel shift) is compared with the difference
     * that noise and the leftover sub-pixel misalignment at edges would explain. The noise scale is
     * calibrated on the frame itself (median, capped at 1.5x the 25% quantile, as in RawMerge), so a
     * person who moved between frames comes from the reference frame only instead of ghosting.
     */
    internal suspend fun motionWeights(rg: RawMerge.Grey, g: RawMerge.Grey, gx: Float, gy: Float, floor: Float): FloatArray = coroutineScope {
        val w = rg.w; val h = rg.h
        val d = FloatArray(w * h)
        val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + parts - 1) / parts
        val ix = kotlin.math.floor(gx).toInt(); val iy = kotlin.math.floor(gy).toInt()
        val ax = gx - ix; val ay = gy - iy
        (0 until parts).map { p -> async {
            for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                val y0 = (y + iy).coerceIn(0, h - 1); val y1 = (y + iy + 1).coerceIn(0, h - 1)
                for (x in 0 until w) {
                    val x0 = (x + ix).coerceIn(0, w - 1); val x1 = (x + ix + 1).coerceIn(0, w - 1)
                    val top = g.v[y0 * w + x0] * (1 - ax) + g.v[y0 * w + x1] * ax
                    val bot = g.v[y1 * w + x0] * (1 - ax) + g.v[y1 * w + x1] * ax
                    d[y * w + x] = abs(top * (1 - ay) + bot * ay - rg.v[y * w + x])
                }
            }
        } }.awaitAll()
        val tp = Tuning.superRes
        val r = FloatArray(w * h)
        (0 until parts).map { p -> async {
            for (y in p * rowsPer until minOf(h, (p + 1) * rowsPer)) {
                val ym = maxOf(y - 1, 0); val yp = minOf(y + 1, h - 1)
                for (x in 0 until w) {
                    val xm = maxOf(x - 1, 0); val xp = minOf(x + 1, w - 1)
                    val mad = (d[ym * w + xm] + d[ym * w + x] + d[ym * w + xp] + d[y * w + xm] + d[y * w + x] +
                        d[y * w + xp] + d[yp * w + xm] + d[yp * w + x] + d[yp * w + xp]) / 9f
                    val c = rg.v[y * w + x]
                    val grad = (abs(rg.v[y * w + xp] - rg.v[y * w + xm]) + abs(rg.v[yp * w + x] - rg.v[ym * w + x])) * 0.5f
                    val noise = sqrt(c.coerceAtLeast(0f) * 0.5f + floor * floor * 0.25f)
                    r[y * w + x] = mad / (noise + tp.rawRobustGrad * grad).coerceAtLeast(1e-3f)
                }
            }
        } }.awaitAll()
        // Calibrate: most of the frame is static, so a low quantile of the ratio is "noise".
        val n = w * h; val m = minOf(20_000, n)
        val sample = FloatArray(m) { r[(it.toLong() * n / m).toInt()] }
        sample.sort()
        val low = sample[(sample.size * 0.25f).toInt().coerceIn(0, sample.size - 1)]
        val med = minOf(sample[sample.size / 2], low * 1.5f).coerceAtLeast(1e-3f)
        val lo = Tuning.night.pixelLo; val hi = Tuning.night.pixelHi
        for (i in r.indices) r[i] = ((hi - r[i] / med) / (hi - lo)).coerceIn(0f, 1f)
        r
    }

    /**
     * Fixed-point weight steps per unit. Each sample's weight is rounded to this grid ONCE and the
     * same rounded weight goes into both the value sum and the weight sum, so the normalised value
     * is an exact weighted mean. (Until build 160 the value used the exact weight but the weight sum
     * a truncated x512 copy: far samples lost up to 100% of their weight in the sum only, which
     * brightened sparse sites. At 2x those are the same red and blue sites every 4 pixels, so 50 MP
     * and lens-style crops showed a 4-pixel grid over the whole picture and a magenta lift.)
     */
    internal const val WEIGHT_STEPS = 4096f

    suspend fun merge(files: List<java.io.File>, scale: Float, onProgress: (Float) -> Unit = {}): RawImage =
        mergeFrames(files.size, { i -> RawMerge.read(files[i]) }, scale, onProgress)

    /** As [merge], with frames from [load] (index 0 is the reference). Tests pass in-memory DNGs. */
    internal suspend fun mergeFrames(count: Int, load: (Int) -> RawImage, scale: Float, onProgress: (Float) -> Unit = {}): RawImage = withContext(Dispatchers.Default) {
        val ref = load(0)
        val w = ref.width; val h = ref.height
        val ow = ((w * scale).toInt()) and 0x7FFFFFFE; val oh = ((h * scale).toInt()) and 0x7FFFFFFE
        val rg = RawMerge.grey(ref); val rs = RawMerge.shrink4(rg)
        val range = (ref.white - ref.black.average().toFloat()).coerceAtLeast(64f)
        val sum = FloatArray(ow * oh)
        val wsum = ShortArray(ow * oh) // weight x WEIGHT_STEPS, unsigned
        val tp = Tuning.superRes
        val sig = tp.rawSplatSigma
        val inv2s2 = 1f / (2f * sig * sig)
        var used = 0
        for (fi in 0 until count) {
            val raw = if (fi == 0) ref else try { load(fi) } catch (t: Throwable) { Log.w(TAG, "frame $fi unreadable", t); continue }
            if (raw.width != w || raw.height != h) continue
            // Shift in sensor pixels (grey pixels are 2x2 blocks).
            val fg = if (fi == 0) rg else RawMerge.grey(raw)
            val (gx, gy) = if (fi == 0) 0f to 0f else shift(rg, rs, fg)
            val dx = 2 * gx; val dy = 2 * gy
            if (abs(dx) > w * tp.maxShiftFraction * 2 || abs(dy) > h * tp.maxShiftFraction * 2) continue
            // Per-pixel motion check against the reference (people moving between frames).
            val mw = if (fi == 0 || !tp.rawRobust) null else motionWeights(rg, fg, gx, gy, range * 0.01f)
            val gw = rg.w; val gh = rg.h
            used++
            coroutineScope {
                val parts = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
                (0 until parts).map { p ->
                    async {
                        // This worker owns output rows [oy0, oy1); it reads the input rows that land there.
                        val oy0 = p * oh / parts; val oy1 = (p + 1) * oh / parts
                        val iy0 = (((oy0 - 2) + 0.5f) / scale - 0.5f + dy).toInt().coerceIn(0, h - 1)
                        val iy1 = (((oy1 + 2) + 0.5f) / scale - 0.5f + dy).toInt().coerceIn(0, h - 1)
                        for (y in iy0..iy1) {
                            val fy = (y - dy + 0.5f) * scale - 0.5f
                            val o = y * w
                            for (x in 0 until w) {
                                val pc = ((y and 1) shl 1) or (x and 1)
                                val colour = raw.cfa[pc]
                                val v = (raw.data[o + x].toInt() and 0xFFFF) - raw.black[pc]
                                // Where this frame moved against the reference, its samples count less or not at all.
                                val mot = if (mw == null) 1f else
                                    mw[(((y - dy) * 0.5f).toInt().coerceIn(0, gh - 1)) * gw + ((x - dx) * 0.5f).toInt().coerceIn(0, gw - 1)]
                                if (mot == 0f) continue
                                val fx = (x - dx + 0.5f) * scale - 0.5f
                                val X0 = kotlin.math.floor(fx).toInt() - 1; val Y0 = kotlin.math.floor(fy).toInt() - 1
                                for (Y in Y0..Y0 + 3) {
                                    if (Y < oy0 || Y >= oy1) continue
                                    val ddy = Y - fy
                                    val wy = exp(-ddy * ddy * inv2s2)
                                    if (wy < 0.01f) continue
                                    for (X in X0..X0 + 3) {
                                        if (X < 0 || X >= ow) continue
                                        if (ref.cfa[((Y and 1) shl 1) or (X and 1)] != colour) continue
                                        val ddx = X - fx
                                        val wx = exp(-ddx * ddx * inv2s2)
                                        if (wx < 0.01f) continue
                                        val q = (wx * wy * mot * WEIGHT_STEPS + 0.5f).toInt()
                                        if (q == 0) continue
                                        val i = Y * ow + X
                                        val cur = wsum[i].toInt() and 0xFFFF
                                        // Full (16 weight units): leave the site as it is rather than skew its mean.
                                        if (cur + q > 0xFFFF) continue
                                        sum[i] += q * v
                                        wsum[i] = (cur + q).toShort()
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            onProgress(0.9f * (fi + 1) / count)
        }
        Log.i(TAG, "frames used $used of $count, output ${ow}x$oh")
        // Normalise into the weight array's storage; fill rare holes from same-colour neighbours.
        val k = (60000f / range).coerceIn(1f, 16f)
        val data = wsum // reuse: becomes the mosaic
        for (i in 0 until ow * oh) {
            val wt = wsum[i].toInt() and 0xFFFF
            sum[i] = if (wt > 0) sum[i] / wt else -1f
        }
        for (Y in 0 until oh) for (X in 0 until ow) {
            val i = Y * ow + X
            var v = sum[i]
            if (v < 0f) {
                var s = 0f; var c = 0
                for (yy in Y - 2..Y + 2 step 2) for (xx in X - 2..X + 2 step 2) {
                    if (yy < 0 || yy >= oh || xx < 0 || xx >= ow) continue
                    val u = sum[yy * ow + xx]; if (u >= 0f) { s += u; c++ }
                }
                v = if (c > 0) s / c else 0f
            }
            data[i] = (v * k).coerceIn(0f, 65535f).toInt().toShort()
        }
        onProgress(1f)
        RawImage(
            width = ow, height = oh, cfa = ref.cfa, data = data,
            black = FloatArray(4), white = range * k,
            colorMatrix1 = ref.colorMatrix1, colorMatrix2 = ref.colorMatrix2,
            forwardMatrix1 = ref.forwardMatrix1, forwardMatrix2 = ref.forwardMatrix2,
            illuminant1 = ref.illuminant1, illuminant2 = ref.illuminant2,
            asShotNeutral = ref.asShotNeutral, baselineExposure = ref.baselineExposure,
            orientation = ref.orientation, gainMaps = ref.gainMaps, warp = ref.warp,
            exposureTime = ref.exposureTime, iso = ref.iso, fNumber = ref.fNumber,
        )
    }
}
