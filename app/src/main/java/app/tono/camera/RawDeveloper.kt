package app.tono.camera

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Develops a raw (DNG) photo the way a film-recipe camera does: the recipe's white balance is
 * applied to the real sensor data, and its dynamic range setting decides how far highlights roll
 * off instead of clipping. Output is display sRGB, ready for the recipe's colour cube ([FilmLook]
 * with fromRaw = true) and texture ([FilmTexture]).
 *
 * Steps: black level and lens shading -> demosaic (Malvar-He-Cutler) -> white balance (auto =
 * the phone's measured neutral, presets/Kelvin = that light from the camera's colour matrices)
 * -> camera to sRGB matrix -> chroma noise reduction -> exposure (matched to the phone's JPEG
 * when given) -> highlight shoulder by DR -> sRGB encoding. Optional distortion correction and
 * centre crop for zoom. Pure Kotlin.
 *
 * Use: construct, [prepare], then [renderRow] for each output row (rows are independent).
 */
class RawDeveloper(
    private val raw: RawImage,
    private val recipe: FilmRecipe,
    /** Digital zoom (>= 1): the output is the centre 1/zoom of the frame. */
    zoom: Double = 1.0,
    /** Mean log luminance of the phone's own JPEG of the same shot, to match its brightness. */
    private val targetMeanLog: Double? = null,
    private val chromaNoiseReduction: Boolean = true,
    /** Edge-directed demosaic (true) or Malvar-He-Cutler (false). */
    private val directional: Boolean = Tuning.directionalDemosaic,
    /** Set black at the scene's flare level, as a camera's rendering does (Tuning.blackQuantile). */
    private val blackPoint: Boolean = false,
    /** How many stops darker than mid-grey a dark scene may be shown (0 = always mid-grey). */
    private val darkMaxStops: Float = Tuning.darkMaxStops,
    /** The brightness slider (exposure compensation) in stops, on top of the automatic target. */
    private val evBias: Double = 0.0,
    /**
     * Highlight recovery: roll highlights off over the range the scene really reaches (its
     * brightest [Tuning.highlights] quantile maps to white) instead of the fixed shoulder, so a
     * window shot darker on purpose keeps its sky and roofs. Mid-tones and shadows are unchanged.
     */
    private val holdHighlights: Boolean = false,
    /** Colour clean-up blur radius in Bayer blocks. */
    private val chromaRadius: Int = 2,
    /**
     * Never brighter than this mean log luminance: the phone's own frame of the same shot, which is
     * what the viewfinder showed (Darath 2026-12-12: a moody room came out a stop lighter than the
     * viewfinder, because the developer aimed every lit room at mid-grey). Includes the brightness
     * slider already, since the phone's exposure does.
     */
    private val maxMeanLog: Double? = null,
    /**
     * Measure the brightness over the centre 1/[sampleZoom] of the output only: the part the
     * viewfinder showed when the RAW frame covers more than the zoomed view (RAW ignores the zoom).
     */
    private val sampleZoom: Double = 1.0,
    /**
     * With [targetMeanLog] (or [maxMeanLog]): hit it as the finished picture measures it (black point, shoulder,
     * the middle 80% that [meanLogLuminance] reads), not just the scene before them. Used when
     * the photo must match the viewfinder exactly (metered shots, Darath 2026-12-12).
     */
    private val exactTarget: Boolean = false,
) {
    private val w = raw.width
    private val h = raw.height
    val outWidth: Int = (w / zoom.coerceAtLeast(1.0)).roundToInt().coerceIn(2, w)
    val outHeight: Int = (h / zoom.coerceAtLeast(1.0)).roundToInt().coerceIn(2, h)
    private val ox = (w - outWidth) / 2
    private val oy = (h - outHeight) / 2

    /** Linearised sensor data, 0..1 scaled by [LIN] (values above 1 come from lens shading gain). */
    private lateinit var lin: ShortArray

    /** Camera-space white balance multipliers (smallest = 1) and camera -> linear sRGB matrix. */
    var wbGains = doubleArrayOf(1.0, 1.0, 1.0); private set
    var camToSrgb = DoubleArray(9); private set
    var exposure = 1.0; private set
    var neutralKelvin = 5500.0; private set
    /** Scene brightness (EV at ISO 100) when the DNG gave the exposure, for the log. */
    var sceneEv: Double? = null; private set
    /** Display-linear level taken as black (0 = none). */
    var black = 0.0; private set
    /** True when [maxMeanLog] made the picture darker than the developer's own choice. */
    var viewfinderCapped = false; private set
    /** With [holdHighlights]: the display-linear level that becomes white (0 = the fixed shoulder). */
    var highlightRange = 0.0; private set

    private val cw = (w + 1) / 2
    private val ch = (h + 1) / 2
    private var cr = FloatArray(0)
    private var cb = FloatArray(0)

    private val shoulderK: Double

    private val redX: Int
    private val redY: Int

    init {
        val ri = raw.cfa.indexOf(0)
        require(ri >= 0 && raw.cfa.indexOf(2) >= 0) { "CFA needs red and blue" }
        redX = ri and 1; redY = ri shr 1
        // Highlight shoulder: display-linear values above k roll off toward 1.0. A lower knee keeps
        // detail in brighter highlights: DR100 is nearly clipped at ~1.6x white, DR400 holds ~3-4x.
        val k = when (recipe.dynamicRange) {
            FilmRecipe.DynamicRange.DR100 -> 0.8
            FilmRecipe.DynamicRange.DR200 -> 0.6
            FilmRecipe.DynamicRange.DR400 -> 0.4
        }
        // Holding a window: start the roll-off a little lower, so its range gets room to show.
        shoulderK = if (holdHighlights) minOf(k, Tuning.highlights.knee) else k
    }

    fun prepare() {
        linearise()
        if (Tuning.hotPixels) removeHotPixels()
        if (Tuning.greenMatch) matchGreens()
        setupColour()
        if (chromaNoiseReduction) buildChroma()
        exposure = chooseExposure()
    }

    // ------------------------------------------------------------------ sensor data

    private fun linearise() {
        lin = raw.data // in place: the raw values are not needed afterwards
        val scale = FloatArray(4) { i -> LIN / (raw.white - raw.black[i]).coerceAtLeast(1f) }
        // Lens shading gain, per Bayer position, sampled on a coarse grid then interpolated.
        val maps = arrayOfNulls<RawImage.GainMap>(4)
        for (m in raw.gainMaps) for (i in 0 until 4) if (m.applies(i and 1, i shr 1)) maps[i] = m
        parallel(h) { y ->
            val o = y * w
            for (x in 0 until w) {
                val p = ((y and 1) shl 1) or (x and 1)
                var v = ((raw.data[o + x].toInt() and 0xFFFF) - raw.black[p]) * scale[p]
                val m = maps[p]
                if (m != null) v *= m.gainAt(x, y, w, h)
                lin[o + x] = v.coerceIn(0f, 65535f).toInt().toShort()
            }
        }
    }

    /**
     * Hot and stuck pixels: a raw value far above all four same-colour neighbours two pixels away
     * (and above the noise) is a defect, not detail; it takes their mean. Merging frames doesn't
     * remove them because they sit at the same place in every frame, and the demosaic would turn
     * each into a coloured speck.
     */
    private fun removeHotPixels() {
        val src = lin.copyOf()
        var fixed = 0
        val counts = IntArray(h)
        parallel(h) { y ->
            if (y < 2 || y >= h - 2) return@parallel
            val o = y * w
            var c = 0
            for (x in 2 until w - 2) {
                val v = src[o + x].toInt() and 0xFFFF
                val a = src[o + x - 2].toInt() and 0xFFFF
                val b = src[o + x + 2].toInt() and 0xFFFF
                val u = src[o - 2 * w + x].toInt() and 0xFFFF
                val d = src[o + 2 * w + x].toInt() and 0xFFFF
                val mx = maxOf(maxOf(a, b), maxOf(u, d))
                // Well above every neighbour: twice the brightest plus a noise margin.
                if (v > 2 * mx + HOT_MARGIN) { lin[o + x] = ((a + b + u + d) / 4).toShort(); c++ }
            }
            counts[y] = c
        }
        fixed = counts.sum()
        hotPixels = fixed
    }

    /** How many defects [removeHotPixels] fixed (for the log). */
    var hotPixels = 0; private set

    /**
     * The two green pixels of each 2x2 block (next to red, next to blue) respond slightly
     * differently on most sensors; left alone, the demosaic turns that into a fine 2-pixel grid on
     * smooth surfaces. The difference is a smooth gain error across the sensor, so it is measured
     * per 64-pixel tile (log ratio of each green to its four diagonal greens, flat spots only),
     * smoothed, and each kind is scaled half way. Texture is not touched.
     */
    private fun matchGreens() {
        val T = 64
        val tw = (w + T - 1) / T; val th = (h + T - 1) / T
        val sum = DoubleArray(tw * th); val cnt = IntArray(tw * th)
        // Which green kind sits on even rows: its log ratio counts +, the other kind's -.
        val evenRowGreenIsFirst = redY == 0
        val rowsPer = T
        parallel(th) { ty ->
            val ls = DoubleArray(tw); val lc = IntArray(tw)
            for (y in maxOf(1, ty * rowsPer) until minOf(h - 1, (ty + 1) * rowsPer)) {
                val o = y * w
                val sign = if (((y and 1) == 0) == evenRowGreenIsFirst) 1.0 else -1.0
                for (x in 1 until w - 1) {
                    if (!isGreen(x, y)) continue
                    val g = (lin[o + x].toInt() and 0xFFFF).toFloat()
                    if (g < 0.02f * LIN || g > 0.9f * LIN) continue
                    val a = (lin[o - w + x - 1].toInt() and 0xFFFF).toFloat(); val b = (lin[o - w + x + 1].toInt() and 0xFFFF).toFloat()
                    val c = (lin[o + w + x - 1].toInt() and 0xFFFF).toFloat(); val d = (lin[o + w + x + 1].toInt() and 0xFFFF).toFloat()
                    val diag = (a + b + c + d) * 0.25f
                    val spread = maxOf(maxOf(a, b), maxOf(c, d)) - minOf(minOf(a, b), minOf(c, d))
                    if (spread > 0.08f * diag || diag <= 0f) continue // edges and texture would bias it
                    val lr = ln((g / diag).toDouble()).coerceIn(-0.1, 0.1)
                    ls[x / T] += sign * lr; lc[x / T]++
                }
            }
            for (tx in 0 until tw) { sum[ty * tw + tx] = ls[tx]; cnt[ty * tw + tx] = lc[tx] }
        }
        // Per tile: log(first kind / second kind); fill thin tiles from the frame mean, then smooth 3x3.
        var tot = 0.0; var totN = 0
        for (i in sum.indices) { tot += sum[i]; totN += cnt[i] }
        if (totN < 1000) return
        val global = tot / totN
        val field = DoubleArray(tw * th) { i -> if (cnt[i] >= 200) sum[i] / cnt[i] else global }
        val smooth = DoubleArray(tw * th)
        for (ty in 0 until th) for (tx in 0 until tw) {
            var s = 0.0; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val yy = ty + dy; val xx = tx + dx
                if (yy in 0 until th && xx in 0 until tw) { s += field[yy * tw + xx]; n++ }
            }
            smooth[ty * tw + tx] = s / n
        }
        parallel(h) { y ->
            val o = y * w
            val first = ((y and 1) == 0) == evenRowGreenIsFirst
            val fy = (y.toFloat() / T - 0.5f).coerceIn(0f, th - 1f)
            val y0 = fy.toInt().coerceAtMost(th - 1); val y1 = minOf(y0 + 1, th - 1); val ty = fy - y0
            for (x in 0 until w) {
                if (!isGreen(x, y)) continue
                val fx = (x.toFloat() / T - 0.5f).coerceIn(0f, tw - 1f)
                val x0 = fx.toInt().coerceAtMost(tw - 1); val x1 = minOf(x0 + 1, tw - 1); val tx = fx - x0
                val lr = (smooth[y0 * tw + x0] * (1 - tx) + smooth[y0 * tw + x1] * tx) * (1 - ty) +
                    (smooth[y1 * tw + x0] * (1 - tx) + smooth[y1 * tw + x1] * tx) * ty
                // lr = log(first kind / second kind): bring each half way to the middle.
                val gain = exp((if (first) -0.5 else 0.5) * lr).toFloat()
                val v = (lin[o + x].toInt() and 0xFFFF) * gain
                lin[o + x] = v.coerceIn(0f, 65535f).toInt().toShort()
            }
        }
    }

    private fun at(x: Int, y: Int): Float {
        val xx = if (x < 0) -x else if (x >= w) 2 * w - 2 - x else x
        val yy = if (y < 0) -y else if (y >= h) 2 * h - 2 - y else y
        return (lin[yy * w + xx].toInt() and 0xFFFF) / LIN
    }


    /** Demosaic at one site: edge-directed colour-difference method, or Malvar-He-Cutler. */
    private fun demosaic(x: Int, y: Int, out: FloatArray) {
        if (directional) demosaicDirectional(x, y, out) else demosaicMalvar(x, y, out)
    }

    /**
     * Our own edge-directed demosaic (in the family of ratio/difference-corrected methods):
     * green at red/blue sites is interpolated along the direction with the weaker gradient
     * (blended continuously by the two gradients, with a second-order correction from the site's
     * own colour), and red/blue are rebuilt from colour differences to nearby green, which keeps
     * edges free of colour fringes and zipper artefacts better than a fixed kernel.
     */
    private fun greenAt(x: Int, y: Int): Float {
        if (isGreen(x, y)) return at(x, y)
        val c = at(x, y)
        val wv = at(x - 1, y); val e = at(x + 1, y); val n = at(x, y - 1); val s = at(x, y + 1)
        val w2 = at(x - 2, y); val e2 = at(x + 2, y); val n2 = at(x, y - 2); val s2 = at(x, y + 2)
        val gradH = abs(wv - e) + abs(2 * c - w2 - e2) + 1e-6f
        val gradV = abs(n - s) + abs(2 * c - n2 - s2) + 1e-6f
        val gH = (wv + e) * 0.5f + (2 * c - w2 - e2) * 0.25f
        val gV = (n + s) * 0.5f + (2 * c - n2 - s2) * 0.25f
        // Weight each direction by the other's gradient (squared: decisive at real edges).
        val wh = gradV * gradV; val wvv = gradH * gradH
        val g = (gH * wh + gV * wvv) / (wh + wvv)
        // Keep within the local green range (no overshoot halos).
        val lo = minOf(minOf(wv, e), minOf(n, s)); val hi = maxOf(maxOf(wv, e), maxOf(n, s))
        return g.coerceIn(lo - 0.25f * (hi - lo), hi + 0.25f * (hi - lo))
    }

    /** Simple green estimate (mean of the 4 neighbours) used for colour differences around a site. */
    private fun greenMean(x: Int, y: Int): Float =
        if (isGreen(x, y)) at(x, y) else (at(x - 1, y) + at(x + 1, y) + at(x, y - 1) + at(x, y + 1)) * 0.25f

    private fun isGreen(x: Int, y: Int): Boolean = ((y and 1) == redY) != ((x and 1) == redX)

    private fun demosaicDirectional(x: Int, y: Int, out: FloatArray) {
        val isRedRow = (y and 1) == redY
        val isRedCol = (x and 1) == redX
        val g = greenAt(x, y)
        if (isRedRow == isRedCol) {
            // Red or blue site: the other colour sits on the four diagonals.
            val c = at(x, y)
            var d = 0f; var wsum = 0f
            for ((dx, dy) in DIAG) {
                val ox = x + dx; val oy = y + dy
                // Diagonal pairs: trust the diagonal with the smaller change.
                val grad = abs(at(ox, oy) - at(x - dx, y - dy)) + abs(c - at(x + 2 * dx, y + 2 * dy)) + 1e-6f
                val wt = 1f / (grad * grad)
                d += wt * (at(ox, oy) - greenMean(ox, oy)); wsum += wt
            }
            val other = g + d / wsum
            if (isRedRow) { out[0] = c; out[1] = g; out[2] = other } else { out[0] = other; out[1] = g; out[2] = c }
        } else {
            // Green site: one colour left/right, the other above/below, from colour differences.
            val horiz = g + ((at(x - 1, y) - greenMean(x - 1, y)) + (at(x + 1, y) - greenMean(x + 1, y))) * 0.5f
            val vert = g + ((at(x, y - 1) - greenMean(x, y - 1)) + (at(x, y + 1) - greenMean(x, y + 1))) * 0.5f
            out[1] = g
            if (isRedRow) { out[0] = horiz; out[2] = vert } else { out[0] = vert; out[2] = horiz }
        }
    }

    /** Malvar-He-Cutler demosaic at one site: camera RGB, linear. */
    private fun demosaicMalvar(x: Int, y: Int, out: FloatArray) {
        val c = at(x, y)
        val isRedRow = (y and 1) == redY
        val isRedCol = (x and 1) == redX
        val n = at(x, y - 1); val s = at(x, y + 1); val wv = at(x - 1, y); val e = at(x + 1, y)
        val n2 = at(x, y - 2); val s2 = at(x, y + 2); val w2 = at(x - 2, y); val e2 = at(x + 2, y)
        val nw = at(x - 1, y - 1); val ne = at(x + 1, y - 1); val sw = at(x - 1, y + 1); val se = at(x + 1, y + 1)
        if (isRedRow == isRedCol) {
            // Red or blue site.
            val g = (4 * c + 2 * (n + s + wv + e) - (n2 + s2 + w2 + e2)) / 8
            val other = (6 * c + 2 * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) / 8
            if (isRedRow) { out[0] = c; out[1] = g; out[2] = other } else { out[0] = other; out[1] = g; out[2] = c }
        } else {
            // Green site: one colour left/right, the other above/below.
            val horiz = (5 * c + 4 * (wv + e) - (nw + ne + sw + se) - (w2 + e2) + 0.5f * (n2 + s2)) / 8
            val vert = (5 * c + 4 * (n + s) - (nw + ne + sw + se) - (n2 + s2) + 0.5f * (w2 + e2)) / 8
            out[1] = c
            if (isRedRow) { out[0] = horiz; out[2] = vert } else { out[0] = vert; out[2] = horiz }
        }
    }

    // ------------------------------------------------------------------ colour

    private fun setupColour() {
        val asShot = raw.asShotNeutral?.takeIf { it.size == 3 && it.all { v -> v > 0 } } ?: doubleArrayOf(1.0, 1.0, 1.0)
        val asShotK = estimateKelvin(asShot)
        val presetK: Double? = when (recipe.whiteBalance) {
            FilmRecipe.WhiteBalance.AUTO, FilmRecipe.WhiteBalance.AUTO_WHITE -> null
            FilmRecipe.WhiteBalance.AUTO_AMBIENCE -> null
            FilmRecipe.WhiteBalance.KELVIN -> recipe.kelvin.toDouble()
            else -> recipe.whiteBalance.kelvin?.toDouble()
        }
        var neutral = when {
            presetK != null -> neutralFor(presetK)
            recipe.whiteBalance == FilmRecipe.WhiteBalance.AUTO_AMBIENCE -> {
                // Keep a quarter of the light's colour, as ambience priority does.
                val d = neutralFor(5500.0)
                DoubleArray(3) { exp(0.75 * ln(asShot[it]) + 0.25 * ln(d[it])) }
            }
            else -> asShot
        }
        if (recipe.whiteBalance == FilmRecipe.WhiteBalance.UNDERWATER) neutral = doubleArrayOf(neutral[0] / 1.1, neutral[1], neutral[2])
        neutralKelvin = presetK ?: asShotK
        val inv = DoubleArray(3) { 1.0 / neutral[it] }
        val mn = inv.min()
        wbGains = DoubleArray(3) { inv[it] / mn }
        camToSrgb = matrixFor(neutral, neutralKelvin)
    }

    /** Camera values of a grey lit by a light of this colour temperature. */
    fun neutralFor(kelvin: Double): DoubleArray {
        val cm = interpolate(raw.colorMatrix1, raw.colorMatrix2, kelvin) ?: return doubleArrayOf(1.0, 1.0, 1.0)
        val xyz = kelvinToXyz(kelvin)
        val n = mul(cm, xyz)
        val mx = n.max().coerceAtLeast(1e-9)
        return DoubleArray(3) { (n[it] / mx).coerceAtLeast(1e-4) }
    }

    /** Colour temperature of a camera neutral, by iterating the matrix interpolation. */
    private fun estimateKelvin(neutral: DoubleArray): Double {
        if (raw.colorMatrix1 == null) return 5500.0
        var t = 5000.0
        repeat(12) {
            val cm = interpolate(raw.colorMatrix1, raw.colorMatrix2, t) ?: return t
            val xyz = mul(invert(cm), neutral)
            val sum = xyz.sum()
            if (sum <= 0) return t
            val x = xyz[0] / sum; val y = xyz[1] / sum
            val nn = (x - 0.3320) / (0.1858 - y)
            t = (449 * nn * nn * nn + 3525 * nn * nn + 6823.3 * nn + 5520.33).coerceIn(2000.0, 12000.0)
        }
        return t
    }

    private fun illuminantKelvin(code: Int) = when (code) {
        17 -> 2856.0; 21 -> 6504.0; 23 -> 5003.0; 20 -> 5503.0; 22 -> 7504.0
        1, 4, 9 -> 5500.0; 2, 12, 13, 14, 15 -> 4150.0; 3 -> 2856.0; 10 -> 6500.0; 11 -> 7500.0
        else -> 5000.0
    }

    private fun interpolate(m1: DoubleArray?, m2: DoubleArray?, kelvin: Double): DoubleArray? {
        if (m1 == null || m1.size < 9) return m2?.takeIf { it.size >= 9 }
        if (m2 == null || m2.size < 9 || raw.illuminant2 == 0) return m1
        val t1 = illuminantKelvin(raw.illuminant1); val t2 = illuminantKelvin(raw.illuminant2)
        if (t1 == t2) return m1
        // Interpolate in inverse temperature, as the DNG spec does.
        val f = ((1 / kelvin - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0)
        return DoubleArray(9) { m1[it] * f + m2[it] * (1 - f) }
    }

    private fun matrixFor(neutral: DoubleArray, kelvin: Double): DoubleArray {
        val fm = interpolate(raw.forwardMatrix1, raw.forwardMatrix2, kelvin)
        val toSrgb: DoubleArray
        if (fm != null) {
            // Forward matrix maps white-balanced camera RGB (neutral = 1,1,1) to XYZ D50.
            toSrgb = mul(XYZ_D50_TO_SRGB, fm)
        } else {
            val cm = interpolate(raw.colorMatrix1, raw.colorMatrix2, kelvin)
                ?: return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
            val camToXyz = invert(cm)
            // White-balanced camera c' = c / neutral, so camera c = neutral * c'.
            val diag = doubleArrayOf(neutral[0], 0.0, 0.0, 0.0, neutral[1], 0.0, 0.0, 0.0, neutral[2])
            val whiteXyz = mul(camToXyz, neutral)
            val adapt = bradford(whiteXyz, doubleArrayOf(0.95047, 1.0, 1.08883))
            toSrgb = mul(XYZ_D65_TO_SRGB, mul(adapt, mul(camToXyz, diag)))
        }
        // Normalise so the white-balanced neutral (1,1,1) maps to sRGB white of the same brightness.
        val white = mul(toSrgb, doubleArrayOf(1.0, 1.0, 1.0))
        val out = toSrgb.copyOf()
        for (r in 0 until 3) for (c in 0 until 3) out[r * 3 + c] /= white[r].coerceAtLeast(1e-6)
        return out
    }

    /** Camera RGB (linear) -> white balanced, highlight-clipped, linear sRGB. */
    private fun toSrgb(cam: FloatArray, out: FloatArray) {
        val r = minOf(cam[0] * wbGains[0], 1.0)
        val g = minOf(cam[1] * wbGains[1], 1.0)
        val b = minOf(cam[2] * wbGains[2], 1.0)
        val m = camToSrgb
        out[0] = (m[0] * r + m[1] * g + m[2] * b).toFloat()
        out[1] = (m[3] * r + m[4] * g + m[5] * b).toFloat()
        out[2] = (m[6] * r + m[7] * g + m[8] * b).toFloat()
    }

    // ------------------------------------------------------------------ chroma noise reduction

    private fun buildChroma() {
        cr = FloatArray(cw * ch); cb = FloatArray(cw * ch)
        parallel(ch) { by ->
            val cam = FloatArray(3); val rgb = FloatArray(3)
            for (bx in 0 until cw) {
                val x = bx * 2; val y = by * 2
                var r = 0f; var g = 0f; var b = 0f; var ng = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val v = at(x + dx, y + dy)
                    when (raw.colourAt(x + dx, y + dy)) { 0 -> r = v; 1 -> { g += v; ng++ }; else -> b = v }
                }
                cam[0] = r; cam[1] = g / maxOf(1, ng); cam[2] = b
                toSrgb(cam, rgb)
                val yv = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
                cr[by * cw + bx] = rgb[0] - yv
                cb[by * cw + bx] = rgb[2] - yv
            }
        }
        repeat(2) { boxBlur(cr, cw, ch, chromaRadius); boxBlur(cb, cw, ch, chromaRadius) }
    }

    private fun boxBlur(a: FloatArray, bw: Int, bh: Int, r: Int) {
        val tmp = FloatArray(a.size)
        parallel(bh) { y ->
            var s = 0f
            for (i in -r..r) s += a[y * bw + i.coerceIn(0, bw - 1)]
            for (x in 0 until bw) {
                tmp[y * bw + x] = s / (2 * r + 1)
                s += a[y * bw + (x + r + 1).coerceAtMost(bw - 1)] - a[y * bw + (x - r).coerceAtLeast(0)]
            }
        }
        parallel(bw) { x ->
            var s = 0f
            for (i in -r..r) s += tmp[i.coerceIn(0, bh - 1) * bw + x]
            for (y in 0 until bh) {
                a[y * bw + x] = s / (2 * r + 1)
                s += tmp[(y + r + 1).coerceAtMost(bh - 1) * bw + x] - tmp[(y - r).coerceAtLeast(0) * bw + x]
            }
        }
    }

    private fun chromaAt(x: Int, y: Int, out: FloatArray) {
        val fx = ((x - 0.5f) / 2f).coerceIn(0f, (cw - 1).toFloat())
        val fy = ((y - 0.5f) / 2f).coerceIn(0f, (ch - 1).toFloat())
        val x0 = minOf(fx.toInt(), maxOf(0, cw - 2)); val y0 = minOf(fy.toInt(), maxOf(0, ch - 2))
        val x1 = minOf(x0 + 1, cw - 1); val y1 = minOf(y0 + 1, ch - 1)
        val dx = fx - x0; val dy = fy - y0
        fun bl(a: FloatArray) = (a[y0 * cw + x0] * (1 - dx) + a[y0 * cw + x1] * dx) * (1 - dy) +
            (a[y1 * cw + x0] * (1 - dx) + a[y1 * cw + x1] * dx) * dy
        out[0] = bl(cr); out[1] = bl(cb)
    }

    // ------------------------------------------------------------------ tone

    /** Display-linear highlight shoulder: straight up to the knee, then an exponential roll-off to 1.0 (slope 1 at the knee). */
    fun shoulder(v: Double): Double {
        if (v <= shoulderK) return v
        val r = 1 - shoulderK
        val range = highlightRange
        if (range > 1.0) {
            // Extended Reinhard on what lies above the knee: slope 1 at the knee (no kink), and
            // exactly white at [range]; brighter than that is clipped.
            if (v >= range) return 1.0
            val x = (v - shoulderK) / r
            val lw = (range - shoulderK) / r
            return shoulderK + r * x * (1 + x / (lw * lw)) / (1 + x)
        }
        return shoulderK + r * (1 - exp(-(v - shoulderK) / r))
    }

    private fun chooseExposure(): Double {
        val base = 2.0.pow(raw.baselineExposure)
        // Sample scene luminance on a coarse grid.
        val samples = ArrayList<Double>()
        /** The samples inside the middle 80%, where [meanLogLuminance] measures the finished picture. */
        val inner = ArrayList<Double>()
        val cam = FloatArray(3); val rgb = FloatArray(3)
        val sw = (outWidth / sampleZoom.coerceAtLeast(1.0)).roundToInt().coerceIn(2, outWidth)
        val sh = (outHeight / sampleZoom.coerceAtLeast(1.0)).roundToInt().coerceIn(2, outHeight)
        val sx0 = ox + (outWidth - sw) / 2
        val sy0 = oy + (outHeight - sh) / 2
        val step = maxOf(4, minOf(sw, sh) / 96) and 0x7FFFFFFE
        var y = sy0 + (sh % step) / 2
        while (y < sy0 + sh) {
            var x = sx0 + (sw % step) / 2
            while (x < sx0 + sw) {
                demosaic(x, y, cam); toSrgb(cam, rgb)
                val lum = (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]).coerceAtLeast(0.0)
                samples += lum
                if (x - sx0 >= sw / 10 && x - sx0 < sw - sw / 10 && y - sy0 >= sh / 10 && y - sy0 < sh - sh / 10) inner += lum
                x += step
            }
            y += step
        }
        val own = targetMeanLog ?: run {
            // A dark room should still look like a dark room (Darath's comparison with the Pixel,
            // 2026-12-08: Tono lifted a near-dark room to daylight brightness, so noise, casts and
            // hot pixels all came up with it). Below a lit room's brightness, every stop darker
            // in the scene is shown [Tuning.darkSlope] of a stop darker, down to [Tuning.darkMaxStops].
            val geo = exp(samples.sumOf { ln(it + 1e-5) } / samples.size.coerceAtLeast(1))
            val ev = raw.sceneEv(geo)
            sceneEv = ev
            val below = if (ev == null) 0.0 else (Tuning.darkEv - ev).coerceAtLeast(0.0)
            ln(0.16) - ln(2.0) * (below * Tuning.darkSlope).coerceAtMost(darkMaxStops.toDouble()) +
                ln(2.0) * evBias.coerceIn(-3.0, 3.0)
        }
        val target = maxMeanLog?.let { minOf(own, it) } ?: own
        viewfinderCapped = maxMeanLog != null && maxMeanLog < own
        val exact = exactTarget && (targetMeanLog != null || maxMeanLog != null) && inner.isNotEmpty()
        // The flare black scales with the exposure up to its cap: its quantile once, then per exposure.
        val blackQ = if (exact && blackPoint) samples.sorted().let { it[(it.size * Tuning.blackQuantile).toInt().coerceIn(0, it.size - 1)] } else 0.0
        fun blackAt(e: Double) = if (exact && blackPoint) (blackQ * e * Tuning.blackShare).coerceAtMost(Tuning.blackMax.toDouble()) else 0.0
        /** The developer's own measure: the scene through the shoulder, over every sample. */
        fun sceneMeanLog(e: Double) = samples.sumOf { ln(shoulder(it * e).coerceAtLeast(0.0) + 1e-3) } / samples.size
        /** The finished picture's measure ([meanLogLuminance]): black point, shoulder, the middle 80%. */
        fun pictureMeanLog(e: Double): Double {
            val bk = blackAt(e); val bs = 1.0 / (1.0 - bk)
            return inner.sumOf { ln(shoulder(((it * e - bk) * bs).coerceAtLeast(0.0)) + 1e-3) } / inner.size
        }
        fun solve(goal: Double, measure: (Double) -> Double): Double {
            var lo = ln(base) - 4; var hi = ln(base) + 6
            repeat(40) {
                val mid = (lo + hi) / 2
                if (measure(exp(mid)) < goal) lo = mid else hi = mid
            }
            return exp((lo + hi) / 2)
        }
        // Exact: a target (or cap) from the viewfinder is met as the picture measures it; the
        // developer's own choice keeps its own measure, and the darker of the two wins.
        fun exposureFor(): Double = when {
            !exact -> solve(target, ::sceneMeanLog)
            targetMeanLog != null -> solve(minOf(targetMeanLog, maxMeanLog ?: Double.MAX_VALUE), ::pictureMeanLog)
            else -> minOf(solve(own, ::sceneMeanLog), solve(maxMeanLog!!, ::pictureMeanLog))
        }
        var e = exposureFor()
        if (holdHighlights && samples.isNotEmpty()) {
            // The scene's own highlight range: its brightest tones (the window) become white, and
            // everything between the knee and there keeps its gradation. Twice, because the
            // range changes the mean a little.
            val hp = Tuning.highlights
            repeat(2) {
                val sorted = samples.map { it * e }.sorted()
                val top = sorted[(sorted.size * hp.rangeQuantile).toInt().coerceIn(0, sorted.size - 1)]
                highlightRange = if (top <= 1.0) 0.0 else top.coerceIn(hp.minRange, hp.maxRange)
                e = exposureFor()
            }
        }
        if (blackPoint && samples.isNotEmpty()) black = flareBlack(samples.map { it * e })
        return e
    }

    // ------------------------------------------------------------------ output

    /** Renders one output row as display sRGB ARGB. */
    fun renderRow(row: Int, out: IntArray) {
        val cam = FloatArray(3); val rgb = FloatArray(3); val chroma = FloatArray(2)
        val warp = raw.warp?.takeIf { !it.isIdentity }
        val wcx = (warp?.cx ?: 0.5) * (w - 1); val wcy = (warp?.cy ?: 0.5) * (h - 1)
        val m = sqrt(maxOf(wcx, w - 1 - wcx).pow(2) + maxOf(wcy, h - 1 - wcy).pow(2))
        val e = exposure.toFloat()
        val bk = black.toFloat(); val bs = 1f / (1f - bk)
        val y = row + oy
        for (i in 0 until outWidth) {
            var sx = i + ox; var sy = y
            if (warp != null) {
                val dx = (sx - wcx) / m; val dy = (sy - wcy) / m
                val r2 = dx * dx + dy * dy
                val f = warp.kr[0] + r2 * (warp.kr[1] + r2 * (warp.kr[2] + r2 * warp.kr[3]))
                val ddx = f * dx + 2 * warp.kt0 * dx * dy + warp.kt1 * (r2 + 2 * dx * dx)
                val ddy = f * dy + warp.kt0 * (r2 + 2 * dy * dy) + 2 * warp.kt1 * dx * dy
                sx = (wcx + ddx * m).roundToInt().coerceIn(0, w - 1)
                sy = (wcy + ddy * m).roundToInt().coerceIn(0, h - 1)
            }
            demosaic(sx, sy, cam)
            toSrgb(cam, rgb)
            if (chromaNoiseReduction) {
                val yv = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
                chromaAt(sx, sy, chroma)
                rgb[0] = yv + chroma[0]
                rgb[2] = yv + chroma[1]
                rgb[1] = (yv - 0.2126f * rgb[0] - 0.0722f * rgb[2]) / 0.7152f
            }
            if (bk > 0f) {
                out[i] = (0xFF shl 24) or (enc((rgb[0] * e - bk) * bs) shl 16) or (enc((rgb[1] * e - bk) * bs) shl 8) or enc((rgb[2] * e - bk) * bs)
            } else {
                out[i] = (0xFF shl 24) or (enc(rgb[0] * e) shl 16) or (enc(rgb[1] * e) shl 8) or enc(rgb[2] * e)
            }
        }
    }

    /** Shoulder + sRGB encoding as a table over 0..ENC_MAX (12 steps per 1/1000): pow() per pixel was slow. */
    private val encLut: ByteArray by lazy {
        ByteArray(ENC_STEPS + 1) { i -> encDirect(i.toFloat() / ENC_STEPS * ENC_MAX).toByte() }
    }

    private fun enc(v: Float): Int {
        if (v <= 0f) return 0
        if (v >= ENC_MAX) return encDirect(v)
        return encLut[(v * (ENC_STEPS / ENC_MAX)).toInt()].toInt() and 0xFF
    }

    private fun encDirect(v: Float): Int {
        val s = shoulder(v.toDouble().coerceAtLeast(0.0))
        val c = if (s <= 0.0031308) 12.92 * s else 1.055 * s.pow(1 / 2.4) - 0.055
        return (c * 255 + 0.5).toInt().coerceIn(0, 255)
    }

    companion object {
        private val DIAG = arrayOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)
        private const val ENC_MAX = 8f
        private const val ENC_STEPS = 96_000
        private const val LIN = 16384f
        /** Margin above the neighbours for a hot pixel, in [LIN] units (about 2% of white). */
        private const val HOT_MARGIN = 320

        /**
         * Black level from the scene's darkest tones (display-linear luminances after exposure):
         * a low quantile is flare or haze, pulled most of the way to black, capped.
         */
        fun flareBlack(lum: List<Double>): Double {
            if (lum.isEmpty()) return 0.0
            val s = lum.sorted()
            val q = s[(s.size * Tuning.blackQuantile).toInt().coerceIn(0, s.size - 1)].coerceAtLeast(0.0)
            return (q * Tuning.blackShare).coerceAtMost(Tuning.blackMax.toDouble())
        }

        /**
         * The viewfinder's brightness for a RAW shot: the mean log luminance of the phone's own JPEG
         * of a frame, plus [heldStops] (frames shot darker to keep the highlights; the developer
         * brings that back). Null when the JPEG can't be read.
         */
        fun viewfinderMeanLog(argb: IntArray?, width: Int, height: Int, heldStops: Double = 0.0): Double? =
            argb?.let { meanLogLuminance(it, width, height) + ln(2.0) * heldStops }

        /** Mean log of display-linear luminance over the centre of an sRGB ARGB image, for exposure matching. */
        fun meanLogLuminance(argb: IntArray, width: Int, height: Int): Double {
            var sum = 0.0; var n = 0
            val x0 = width / 10; val x1 = width - x0; val y0 = height / 10; val y1 = height - y0
            val step = maxOf(1, minOf(width, height) / 96)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = argb[y * width + x]
                    val yl = 0.2126 * dec((p shr 16) and 0xFF) + 0.7152 * dec((p shr 8) and 0xFF) + 0.0722 * dec(p and 0xFF)
                    sum += ln(yl + 1e-3); n++
                    x += step
                }
                y += step
            }
            return if (n == 0) ln(0.16) else sum / n
        }

        private fun dec(c: Int): Double { val v = c / 255.0; return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }

        fun kelvinToXyz(kelvin: Double): DoubleArray {
            val rgb = FilmLook.kelvinToLinearRgb(kelvin)
            // Back to XYZ from the linear sRGB the helper returns (Y = 1).
            return mul(SRGB_TO_XYZ_D65, rgb)
        }

        private val SRGB_TO_XYZ_D65 = doubleArrayOf(
            0.4124564, 0.3575761, 0.1804375,
            0.2126729, 0.7151522, 0.0721750,
            0.0193339, 0.1191920, 0.9503041,
        )
        private val XYZ_D65_TO_SRGB = doubleArrayOf(
            3.2404542, -1.5371385, -0.4985314,
            -0.9692660, 1.8760108, 0.0415560,
            0.0556434, -0.2040259, 1.0572252,
        )
        private val XYZ_D50_TO_SRGB = doubleArrayOf(
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427,
        )

        fun mul(a: DoubleArray, v: DoubleArray): DoubleArray =
            if (v.size == 3) DoubleArray(3) { r -> a[r * 3] * v[0] + a[r * 3 + 1] * v[1] + a[r * 3 + 2] * v[2] }
            else DoubleArray(9) { i -> val r = i / 3; val c = i % 3; a[r * 3] * v[c] + a[r * 3 + 1] * v[3 + c] + a[r * 3 + 2] * v[6 + c] }

        fun invert(m: DoubleArray): DoubleArray {
            val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
            val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
            require(kotlin.math.abs(det) > 1e-12) { "singular colour matrix" }
            return doubleArrayOf(
                (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
                (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
                (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
            )
        }

        private val BRADFORD = doubleArrayOf(0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296)

        fun bradford(src: DoubleArray, dst: DoubleArray): DoubleArray {
            val s = mul(BRADFORD, src); val d = mul(BRADFORD, dst)
            val scale = doubleArrayOf(d[0] / s[0], 0.0, 0.0, 0.0, d[1] / s[1], 0.0, 0.0, 0.0, d[2] / s[2])
            return mul(invert(BRADFORD), mul(scale, BRADFORD))
        }

        private fun parallel(n: Int, body: (Int) -> Unit) = IntStream.range(0, n).parallel().forEach { body(it) }
    }
}
