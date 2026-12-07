package app.tono.camera

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Draws a photo the way a fast prime would: depth of field from a depth map, bokeh discs with
 * the lens's own shape and edge, corner darkening and glow. Pure Kotlin so tests run on the JVM.
 *
 * How it works. The blur is built at a reduced "working" size (blurred areas hold no fine
 * detail), in linear light, by splatting every pixel as a disc the size the lens would draw it,
 * in depth layers from far to near so near things cover far ones. The full-size photo then
 * keeps its own pixels wherever the lens would be sharp and takes the blurred layer elsewhere.
 */
object LensRenderer {
    /** Long side of the working image the blur is built at. */
    const val WORK_LONG_SIDE = 1024

    /** Largest blur radius drawn, as a fraction of the long side (a 3.6% wide disc). */
    const val MAX_RADIUS_FRACTION = 0.018

    /**
     * Things nearer than the focus plane (the ground at the bottom of the frame) blur this much
     * of the thin-lens size. Depth models overstate how near the foreground is, and a strongly
     * blurred floor reads as fake "tilt-shift"; Darath wants it subtle.
     */
    const val FOREGROUND_SCALE = 0.55f

    private const val LAYERS = 24

    /** Where the blur reaches half its thin-lens size, in units of the in-focus band. */
    private const val ROLL_OFF = 1.6f
    private const val RIM_INNER = 0.8f

    /** Relative inverse depth: larger = nearer, 0 = infinitely far. Any scale. */
    class DepthMap(val data: FloatArray, val width: Int, val height: Int)

    /**
     * Large photos stay in the sensor's orientation and are turned by an EXIF tag. The depth model and
     * the tapped focus point belong to the upright picture, so these two bring them back to the
     * stored orientation. [turn] is the clockwise turn (0, 90, 180, 270) that makes the stored
     * picture upright.
     */
    fun toStored(upright: DepthMap, turn: Int): DepthMap {
        val uw = upright.width; val uh = upright.height
        val t = ((turn % 360) + 360) % 360
        if (t == 0) return upright
        val w = if (t == 180) uw else uh
        val h = if (t == 180) uh else uw
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + x] = when (t) {
                90 -> upright.data[x * uw + (uw - 1 - y)]
                180 -> upright.data[(uh - 1 - y) * uw + (uw - 1 - x)]
                else -> upright.data[(uh - 1 - x) * uw + y]
            }
        }
        return DepthMap(out, w, h)
    }

    fun toStored(shot: LensShot, turn: Int): LensShot {
        val t = ((turn % 360) + 360) % 360
        fun turnPoint(x: Float, y: Float): Pair<Float, Float> = when (t) {
            90 -> y to 1f - x
            180 -> 1f - x to 1f - y
            270 -> 1f - y to x
            else -> x to y
        }
        val faces = shot.faces.map { f ->
            val (ax, ay) = turnPoint(f[0], f[1]); val (bx, by) = turnPoint(f[2], f[3])
            floatArrayOf(minOf(ax, bx), minOf(ay, by), maxOf(ax, bx), maxOf(ay, by))
        }
        val fx = shot.focusX; val fy = shot.focusY
        if (fx == null || fy == null) return shot.copy(faces = faces)
        val (nx, ny) = turnPoint(fx, fy)
        return shot.copy(focusX = nx, focusY = ny, faces = faces)
    }

    /** Where the focus plane sits in the depth map and how depth-map units turn into dioptres. */
    class FocusPlan(
        val focusDepth: Float,
        val dioptresPerUnit: Float,
        val focusDioptres: Float,
        val deadZoneDioptres: Float,
        val how: String,
    )

    // ------------------------------------------------------------------ colour tables

    private val toLinear = FloatArray(256) { i ->
        val c = i / 255.0
        (if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)).toFloat()
    }

    private const val ENC = 4095

    /** Linear 0..1 to sRGB 0..255, indexed by sqrt(linear) so the darks keep their precision. */
    private val toSrgb255 = FloatArray(ENC + 1) { i ->
        val s = i / ENC.toDouble()
        val v = s * s
        ((if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055) * 255.0).toFloat()
    }

    private fun encode(v: Float, dither: Float): Int {
        val c = if (v <= 0f) 0f else if (v >= 1f) 1f else v
        val out = toSrgb255[(sqrt(c) * ENC + 0.5f).toInt()] + dither
        return if (out <= 0f) 0 else if (out >= 255f) 255 else out.toInt()
    }

    // ------------------------------------------------------------------ threads

    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private val pool by lazy {
        Executors.newFixedThreadPool(threads) { r -> Thread(r, "tono-lens").apply { isDaemon = true } }
    }

    /** Runs [block] for every index in 0 until [n], spread over the cores. */
    private fun parallel(n: Int, block: (Int) -> Unit) {
        if (n <= 0) return
        if (n == 1 || threads == 1) {
            for (i in 0 until n) block(i); return
        }
        val next = java.util.concurrent.atomic.AtomicInteger()
        val jobs = (0 until min(threads, n)).map {
            Callable {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= n) break
                    block(i)
                }
            }
        }
        pool.invokeAll(jobs).forEach { it.get() }
    }

    private fun parallelRows(h: Int, block: (y0: Int, y1: Int) -> Unit) {
        val chunk = max(8, h / (threads * 4))
        val n = (h + chunk - 1) / chunk
        parallel(n) { i -> block(i * chunk, min(h, (i + 1) * chunk)) }
    }

    // ------------------------------------------------------------------ focus

    /** Picks the focus plane and the depth scale for [depth] (already at w x h). */
    fun planFocus(depth: FloatArray, w: Int, h: Int, shot: LensShot): FocusPlan {
        val lo = percentile(depth, w, h, 0, 0, w, h, 0.02f)
        val hi = percentile(depth, w, h, 0, 0, w, h, 0.98f)
        if (hi - lo < 1e-5f * max(1f, abs(hi)) || hi <= 0f) {
            return FocusPlan(hi, 0f, 0f, 0f, "flat scene, no blur")
        }
        val fx = shot.focusX
        val fy = shot.focusY
        val focus: Float
        val how: String
        if (fx != null && fy != null) {
            // The middle depth of a small patch where the photographer tapped.
            val r = max(2, (0.03f * max(w, h)).roundToInt())
            val cx = (fx.coerceIn(0f, 1f) * (w - 1)).roundToInt()
            val cy = (fy.coerceIn(0f, 1f) * (h - 1)).roundToInt()
            focus = percentile(depth, w, h, max(0, cx - r), max(0, cy - r), min(w, cx + r + 1), min(h, cy + r + 1), 0.5f)
            how = "tapped point"
        } else {
            // No tap: the subject is the nearer part of the middle of the frame.
            focus = percentile(depth, w, h, (w * 0.3f).toInt(), (h * 0.3f).toInt(), (w * 0.7f).toInt(), (h * 0.7f).toInt(), 0.8f)
            how = "centre subject"
        }
        val reported = shot.focusDiopters?.takeIf { it.isFinite() && it > 0.02f && it < 12f }
        // Depth maps are relative. The camera's focus distance pins the scale when the focus
        // point is a real near subject; otherwise assume the nearest thing is at arm's length.
        var k = if (reported != null && focus > 0.08f * hi) reported / focus
        else max(DEFAULT_NEAR_DIOPTRES, reported ?: 0f) / hi
        k = k.coerceIn(0.25f / hi, 8f / hi)
        val focusD = k * focus
        // Depth maps wobble by several percent across one subject; keep that whole band sharp.
        return FocusPlan(focus, k, focusD, 0.10f * focusD + 0.02f, how + if (reported != null) ", camera distance" else ", assumed distance")
    }

    private const val DEFAULT_NEAR_DIOPTRES = 1.5f

    private fun percentile(d: FloatArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, p: Float): Float {
        val step = max(1, min(x1 - x0, y1 - y0) / 96)
        val vals = ArrayList<Float>()
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) { vals.add(d[y * w + x]); x += step }
            y += step
        }
        if (vals.isEmpty()) return 0f
        vals.sort()
        return vals[((vals.size - 1) * p).roundToInt()]
    }

    // ------------------------------------------------------------------ prepare

    /**
     * Builds the lens rendering for a working-size copy of the photo ([work], ARGB, w x h, long
     * side about [WORK_LONG_SIDE]). With no [depth] the result has no blur, only the lens's
     * corner darkening, glow and colour.
     */
    fun prepare(work: IntArray, w: Int, h: Int, depth: DepthMap?, shot: LensShot): Field {
        val style = shot.style
        val n = w * h
        val longSide = max(w, h)
        val lr = FloatArray(n); val lg = FloatArray(n); val lb = FloatArray(n)
        val hg = style.highlightGain.toFloat()
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val p = work[i]
                val r = toLinear[(p shr 16) and 0xFF]; val g = toLinear[(p shr 8) and 0xFF]; val b = toLinear[p and 0xFF]
                // A clipped highlight was really much brighter than white; give it that energy
                // back so it draws a bright bokeh ball instead of a grey smudge.
                val t = smooth(0.90f, 1.0f, max(r, max(g, b)))
                val gain = 1f + hg * t * t
                lr[i] = r * gain; lg[i] = g * gain; lb[i] = b * gain
            }
        }
        val glow = buildGlow(lr, lg, lb, w, h, style.glow * style.openness(shot.aperture))

        if (depth == null) return Field(w, h, null, null, glow, shot, null)

        val disp = snapToEdges(resize(depth, w, h), lr, lg, lb, w, h)
        val plan = planFocus(disp, w, h, shot)
        if (plan.dioptresPerUnit == 0f) return Field(w, h, null, null, glow, shot, plan)

        // Blur radius of every pixel, in working pixels.
        val maxR = (MAX_RADIUS_FRACTION * longSide).toFloat()
        val perDioptre = (0.5 * longSide * style.blurFraction(style.blurAperture(shot.aperture), 1.0, 0.0)).toFloat()
        val corner = (style.cornerSoftness * style.openness(shot.aperture) * longSide).toFloat()
        val radius = FloatArray(n)
        val layer = ByteArray(n)
        val dLo = percentile(disp, w, h, 0, 0, w, h, 0.005f)
        val dHi = percentile(disp, w, h, 0, 0, w, h, 0.995f)
        val bin = max(1e-9f, (dHi - dLo) / LAYERS)
        val focusLayer = ((plan.focusDepth - dLo) / bin).coerceIn(0f, LAYERS - 1f)
        val cx = (w - 1) * 0.5f; val cy = (h - 1) * 0.5f
        val invHalfDiag2 = 1f / (cx * cx + cy * cy)
        parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x
                // A real lens blurs in proportion to the distance from the focus plane. Depth
                // maps wobble across one subject, so the blur is held back near the plane and
                // eases up to the full thin-lens size, with no step anywhere along the way.
                val dd = abs(plan.dioptresPerUnit * (disp[i] - plan.focusDepth))
                val knee = ROLL_OFF * plan.deadZoneDioptres
                var r = dd * perDioptre * (dd * dd / (dd * dd + knee * knee))
                if (disp[i] > plan.focusDepth) r *= FOREGROUND_SCALE
                if (corner > 0f) {
                    val rho2 = ((x - cx) * (x - cx) + (y - cy) * (y - cy)) * invHalfDiag2
                    r = hypot(r, corner * rho2)
                }
                radius[i] = min(r, maxR)
                // Layers are centred on the focus plane so the subject is never split in two.
                layer[i] = floor((disp[i] - plan.focusDepth) / bin + focusLayer + 0.5f).toInt().coerceIn(0, LAYERS - 1).toByte()
            }
        }

        keepFacesSharp(radius, w, h, shot.faces)
        val blur = scatter(lr, lg, lb, radius, layer, focusLayer.roundToInt(), w, h, shot)
        return Field(w, h, blur, soften(soften(blur[3], w, h), w, h), glow, shot, plan)
    }

    /**
     * Faces (and the hair round them) are never blurred: inside a soft ellipse round each face the
     * blur radius goes to zero, easing back to normal over a margin so there is no visible edge.
     */
    internal fun keepFacesSharp(radius: FloatArray, w: Int, h: Int, faces: List<FloatArray>) {
        for (f in faces) {
            val fw = (f[2] - f[0]) * w; val fh = (f[3] - f[1]) * h
            if (fw <= 1f || fh <= 1f) continue
            val cx = (f[0] + f[2]) * 0.5f * w
            val cy = (f[1] + f[3]) * 0.5f * h - 0.08f * fh  // a little upward, for hair
            val ax = 0.5f * fw * FACE_GROW_X; val ay = 0.5f * fh * FACE_GROW_Y
            val x0 = max(0, (cx - ax * 1.6f).toInt()); val x1 = min(w - 1, (cx + ax * 1.6f).toInt())
            val y0 = max(0, (cy - ay * 1.6f).toInt()); val y1 = min(h - 1, (cy + ay * 1.6f).toInt())
            for (y in y0..y1) for (x in x0..x1) {
                val dx = (x - cx) / ax; val dy = (y - cy) / ay
                val d = kotlin.math.sqrt(dx * dx + dy * dy)
                // 1 inside the ellipse, easing to 0 by 1.6 times its size.
                val keep = 1f - smooth(1f, 1.6f, d)
                val i = y * w + x
                radius[i] *= 1f - keep
            }
        }
    }

    /** How far beyond the detected face box stays sharp (hair, ears, chin). */
    private const val FACE_GROW_X = 1.35f
    private const val FACE_GROW_Y = 1.55f

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Bilinear resize of a depth map to w x h. */
    private fun resize(d: DepthMap, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val sx = d.width.toFloat() / w; val sy = d.height.toFloat() / h
        parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, d.height - 1f)
                val ya = fy.toInt(); val yb = min(d.height - 1, ya + 1); val wy = fy - ya
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, d.width - 1f)
                    val xa = fx.toInt(); val xb = min(d.width - 1, xa + 1); val wx = fx - xa
                    val top = d.data[ya * d.width + xa] * (1 - wx) + d.data[ya * d.width + xb] * wx
                    val bot = d.data[yb * d.width + xa] * (1 - wx) + d.data[yb * d.width + xb] * wx
                    out[y * w + x] = max(0f, top * (1 - wy) + bot * wy)
                }
            }
        }
        return out
    }

    /**
     * Depth models draw soft, slightly misplaced outlines. Average each depth value with
     * neighbours of similar brightness and colour, so depth edges land on the picture's edges.
     */
    private fun snapToEdges(d: FloatArray, lr: FloatArray, lg: FloatArray, lb: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        // Compare in a perceptual-ish space (square root of linear light).
        val gr = FloatArray(w * h) { sqrt(min(1f, lr[it])) }
        val gg = FloatArray(w * h) { sqrt(min(1f, lg[it])) }
        val gb = FloatArray(w * h) { sqrt(min(1f, lb[it])) }
        val reach = 3; val step = 1
        val inv = 1f / (2f * 0.07f * 0.07f)
        parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x
                val r0 = gr[i]; val g0 = gg[i]; val b0 = gb[i]
                var sum = 0f; var wt = 0f
                for (dy in -reach..reach) {
                    val yy = y + dy * step
                    if (yy < 0 || yy >= h) continue
                    for (dx in -reach..reach) {
                        val xx = x + dx * step
                        if (xx < 0 || xx >= w) continue
                        val j = yy * w + xx
                        val dr = gr[j] - r0; val dg = gg[j] - g0; val db = gb[j] - b0
                        val k = exp(-(dr * dr + dg * dg + db * db) * inv) + 1e-4f
                        sum += k * d[j]; wt += k
                    }
                }
                out[i] = sum / wt
            }
        }
        return out
    }

    /** A 3 x 3 tent blur, so the sharp/blurred boundary is a smooth edge, not a staircase. */
    private fun soften(s: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val ya = max(0, y - 1) * w; val yb = y * w; val yc = min(h - 1, y + 1) * w
                for (x in 0 until w) {
                    val xa = max(0, x - 1); val xc = min(w - 1, x + 1)
                    out[yb + x] = (s[ya + xa] + 2 * s[ya + x] + s[ya + xc] +
                        2 * s[yb + xa] + 4 * s[yb + x] + 2 * s[yb + xc] +
                        s[yc + xa] + 2 * s[yc + x] + s[yc + xc]) / 16f
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ scatter

    /**
     * Splat every pixel as its bokeh disc, far layers first. Returns [r, g, b, sharp] planes,
     * where sharp is the share of each pixel that came from in-focus sources nothing blurry
     * covers (the full-size photo is used there).
     */
    private fun scatter(
        lr: FloatArray, lg: FloatArray, lb: FloatArray, radius: FloatArray, layer: ByteArray,
        focusLayer: Int, w: Int, h: Int, shot: LensShot,
    ): Array<FloatArray> {
        val style = shot.style
        val n = w * h
        val stride = w + 2
        val aR = FloatArray(stride * h); val aG = FloatArray(stride * h); val aB = FloatArray(stride * h)
        val aW = FloatArray(stride * h); val aS = FloatArray(stride * h)
        val oR = FloatArray(n); val oG = FloatArray(n); val oB = FloatArray(n)
        val oA = FloatArray(n); val oS = FloatArray(n)

        val maxR = ceil(MAX_RADIUS_FRACTION * max(w, h)).toInt() + 1
        // Stripes of source rows; even stripes never write into each other's rows, nor do odd.
        val stripeH = 2 * maxR + 2
        val stripes = (h + stripeH - 1) / stripeH
        // Disc shape follows the aperture the blur is drawn at: rounder, more even discs when gentle.
        val catEye = (style.catEye * style.blurOpenness(shot.aperture, 1.5)).toFloat()
        val rim = (if (style.rim > 0) style.rim * style.blurOpenness(shot.aperture) else style.rim).toFloat()
        val cx = (w - 1) * 0.5f; val cy = (h - 1) * 0.5f
        val invHalfDiag = 1f / sqrt(cx * cx + cy * cy)

        // Which layers have any pixels in which stripe, to skip empty work.
        val present = Array(stripes) { BooleanArray(LAYERS) }
        parallel(stripes) { s ->
            for (i in s * stripeH * w until min(h, (s + 1) * stripeH) * w) present[s][layer[i].toInt()] = true
        }

        for (li in 0 until LAYERS) {
            val lb8 = li.toByte()
            val background = li < focusLayer
            // A soft-edged style is soft everywhere. A bright-ringed one has its ring behind the
            // focus plane and a soft edge in front of it, as spherical aberration draws it.
            val e = if (rim <= 0f || background) rim else -0.5f * rim
            var any = false
            for (phase in 0..1) {
                val list = (phase until stripes step 2).filter { present[it][li] }
                if (list.isEmpty()) continue
                any = true
                parallel(list.size) { k ->
                    val s = list[k]
                    val spanA = FloatArray(2 * maxR + 3); val spanB = FloatArray(2 * maxR + 3)
                    val innA = FloatArray(2 * maxR + 3); val innB = FloatArray(2 * maxR + 3)
                    for (y in s * stripeH until min(h, (s + 1) * stripeH)) {
                        for (x in 0 until w) {
                            val i = y * w + x
                            if (layer[i] != lb8) continue
                            val r = radius[i]
                            val sharp = 1f - smooth(0.3f, 1.6f, r)
                            if (r < 0.5f) {
                                val j = y * stride + x
                                aR[j] += lr[i]; aR[j + 1] -= lr[i]
                                aG[j] += lg[i]; aG[j + 1] -= lg[i]
                                aB[j] += lb[i]; aB[j + 1] -= lb[i]
                                aW[j] += 1f; aW[j + 1] -= 1f
                                aS[j] += sharp; aS[j + 1] -= sharp
                                continue
                            }
                            // Off-centre, the lens barrel clips the disc with a second circle
                            // pushed toward the middle of the frame: a cat's eye.
                            var sx = 0f; var sy = 0f
                            if (catEye > 0f && r >= 1.5f) {
                                val px = (x - cx) * invHalfDiag; val py = (y - cy) * invHalfDiag
                                val rho = sqrt(px * px + py * py)
                                if (rho > 1e-4f) {
                                    val shift = catEye * rho * sqrt(rho) * r
                                    sx = -px / rho * shift; sy = -py / rho * shift
                                }
                            }
                            val clipped = sx != 0f || sy != 0f
                            val ring = e != 0f && r >= 3f
                            val ri = r * RIM_INNER
                            val rr = ceil(r).toInt()
                            val r2 = r * r; val ri2 = ri * ri
                            var area = 0f; var areaIn = 0f
                            for (dy in -rr..rr) {
                                val t = dy + rr
                                val q = r2 - dy * dy
                                if (q < 0f) { spanB[t] = -1f; spanA[t] = 0f; innB[t] = -1f; innA[t] = 0f; continue }
                                var a = -sqrt(q); var b = -a
                                if (clipped) {
                                    val q2 = r2 - (dy - sy) * (dy - sy)
                                    if (q2 < 0f) { a = 0f; b = -1f } else {
                                        val hw = sqrt(q2)
                                        a = max(a, sx - hw); b = min(b, sx + hw)
                                    }
                                }
                                spanA[t] = a; spanB[t] = b
                                if (b >= a) area += b - a + 1f
                                var ia = 0f; var ib = -1f
                                if (ring && b >= a) {
                                    val qi = ri2 - dy * dy
                                    if (qi >= 0f) {
                                        ia = -sqrt(qi); ib = -ia
                                        if (clipped) {
                                            val q2 = ri2 - (dy - sy) * (dy - sy)
                                            if (q2 < 0f) { ia = 0f; ib = -1f } else {
                                                val hw = sqrt(q2)
                                                ia = max(ia, sx - hw); ib = min(ib, sx + hw)
                                            }
                                        }
                                        if (ib >= ia) areaIn += ib - ia + 1f
                                    }
                                }
                                innA[t] = ia; innB[t] = ib
                            }
                            if (area <= 0f) continue
                            val total = if (ring) area * (1f + e) - areaIn * e else area
                            val wOut = (if (ring) 1f + e else 1f) / total
                            val wIn = -e / total
                            val vr = lr[i]; val vg = lg[i]; val vb = lb[i]
                            for (dy in -rr..rr) {
                                val yy = y + dy
                                if (yy < 0 || yy >= h) continue
                                val t = dy + rr
                                if (spanB[t] < spanA[t]) continue
                                val base = yy * stride
                                span(aR, aG, aB, aW, base, w, x + spanA[t] - 0.5f, x + spanB[t] + 0.5f, vr * wOut, vg * wOut, vb * wOut, wOut)
                                if (sharp > 0f) span1(aS, base, w, x + spanA[t] - 0.5f, x + spanB[t] + 0.5f, sharp * wOut)
                                if (ring && innB[t] >= innA[t]) {
                                    span(aR, aG, aB, aW, base, w, x + innA[t] - 0.5f, x + innB[t] + 0.5f, vr * wIn, vg * wIn, vb * wIn, wIn)
                                    if (sharp > 0f) span1(aS, base, w, x + innA[t] - 0.5f, x + innB[t] + 0.5f, sharp * wIn)
                                }
                            }
                        }
                    }
                }
            }
            if (!any) continue
            // Running sums turn the span ends into filled spans; then lay this layer over the
            // farther ones and clear the buffers for the next.
            parallelRows(h) { y0, y1 ->
                for (y in y0 until y1) {
                    var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f; var ss = 0f
                    val base = y * stride
                    for (x in 0 until w) {
                        val j = base + x
                        sr += aR[j]; sg += aG[j]; sb += aB[j]; sw += aW[j]; ss += aS[j]
                        aR[j] = 0f; aG[j] = 0f; aB[j] = 0f; aW[j] = 0f; aS[j] = 0f
                        if (sw > 1e-4f) {
                            val a = if (sw > 1f) 1f else sw
                            val f = a / sw
                            val keep = 1f - a
                            val i = y * w + x
                            oR[i] = oR[i] * keep + sr * f
                            oG[i] = oG[i] * keep + sg * f
                            oB[i] = oB[i] * keep + sb * f
                            oS[i] = oS[i] * keep + ss * f
                            oA[i] = oA[i] * keep + a
                        }
                    }
                    aR[base + w] = 0f; aG[base + w] = 0f; aB[base + w] = 0f; aW[base + w] = 0f; aS[base + w] = 0f
                    aR[base + w + 1] = 0f; aG[base + w + 1] = 0f; aB[base + w + 1] = 0f; aW[base + w + 1] = 0f; aS[base + w + 1] = 0f
                }
            }
        }
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val a = oA[i]
                if (a > 0.02f) {
                    val f = 1f / a
                    oR[i] = max(0f, oR[i] * f); oG[i] = max(0f, oG[i] * f); oB[i] = max(0f, oB[i] * f)
                    oS[i] = (oS[i] * f).coerceIn(0f, 1f)
                } else {
                    oR[i] = lr[i]; oG[i] = lg[i]; oB[i] = lb[i]; oS[i] = 1f
                }
            }
        }
        return arrayOf(oR, oG, oB, oS)
    }

    /**
     * Adds weight over the continuous span xl..xr of one row, as differences a running sum
     * later fills in. The two end pixels get their covered fraction, so edges are smooth.
     */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun span(
        aR: FloatArray, aG: FloatArray, aB: FloatArray, aW: FloatArray, base: Int, w: Int,
        xl: Float, xr: Float, r: Float, g: Float, b: Float, wt: Float,
    ) {
        if (xr <= -0.5f || xl >= w - 0.5f) return
        var il = floor(xl + 0.5f).toInt()
        var cl = il + 0.5f - xl
        if (il < 0) { il = 0; cl = 1f }
        val ir = floor(xr + 0.5f).toInt()
        val cr = xr - (ir - 0.5f)
        if (il == ir) {
            val c = xr - xl
            val j = base + il
            aR[j] += r * c; aG[j] += g * c; aB[j] += b * c; aW[j] += wt * c
            aR[j + 1] -= r * c; aG[j + 1] -= g * c; aB[j + 1] -= b * c; aW[j + 1] -= wt * c
            return
        }
        var j = base + il
        aR[j] += r * cl; aG[j] += g * cl; aB[j] += b * cl; aW[j] += wt * cl
        val rest = 1f - cl
        j++
        aR[j] += r * rest; aG[j] += g * rest; aB[j] += b * rest; aW[j] += wt * rest
        if (ir < w) {
            val keep = 1f - cr
            j = base + ir
            aR[j] -= r * keep; aG[j] -= g * keep; aB[j] -= b * keep; aW[j] -= wt * keep
            j++
            aR[j] -= r * cr; aG[j] -= g * cr; aB[j] -= b * cr; aW[j] -= wt * cr
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun span1(a: FloatArray, base: Int, w: Int, xl: Float, xr: Float, v: Float) {
        if (xr <= -0.5f || xl >= w - 0.5f) return
        var il = floor(xl + 0.5f).toInt()
        var cl = il + 0.5f - xl
        if (il < 0) { il = 0; cl = 1f }
        val ir = floor(xr + 0.5f).toInt()
        val cr = xr - (ir - 0.5f)
        if (il == ir) {
            val c = xr - xl
            a[base + il] += v * c; a[base + il + 1] -= v * c
            return
        }
        a[base + il] += v * cl; a[base + il + 1] += v * (1f - cl)
        if (ir < w) { a[base + ir] -= v * (1f - cr); a[base + ir + 1] -= v * cr }
    }

    // ------------------------------------------------------------------ glow

    private const val GLOW_SCALE = 4

    /** A soft halo of the picture's light, at quarter size: a tight one plus a wide veil. */
    private fun buildGlow(lr: FloatArray, lg: FloatArray, lb: FloatArray, w: Int, h: Int, amount: Double): Glow? {
        if (amount < 0.004) return null
        val gw = max(1, w / GLOW_SCALE); val gh = max(1, h / GLOW_SCALE)
        val planes = arrayOf(lr, lg, lb).map { src ->
            val small = FloatArray(gw * gh)
            for (y in 0 until gh) for (x in 0 until gw) {
                var s = 0f
                for (dy in 0 until GLOW_SCALE) for (dx in 0 until GLOW_SCALE) s += src[(y * GLOW_SCALE + dy) * w + x * GLOW_SCALE + dx]
                small[y * gw + x] = s / (GLOW_SCALE * GLOW_SCALE)
            }
            val long = max(gw, gh)
            val tight = boxBlur3(small, gw, gh, max(1, (0.006f * long).roundToInt()))
            val wide = boxBlur3(small, gw, gh, max(2, (0.035f * long).roundToInt()))
            FloatArray(gw * gh) { 0.65f * tight[it] + 0.35f * wide[it] }
        }
        return Glow(planes[0], planes[1], planes[2], gw, gh, amount.toFloat())
    }

    class Glow(val r: FloatArray, val g: FloatArray, val b: FloatArray, val w: Int, val h: Int, val amount: Float)

    /** Three box blurs, close to a Gaussian. Edges repeat the border pixel. */
    private fun boxBlur3(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val a = src.copyOf()
        val b = FloatArray(w * h)
        repeat(3) {
            boxPass(a, b, w, h, radius, horizontal = true)
            boxPass(b, a, w, h, radius, horizontal = false)
        }
        return a
    }

    private fun boxPass(src: FloatArray, dst: FloatArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val stepIn = if (horizontal) 1 else w
        val inv = 1f / (2 * radius + 1)
        for (line in 0 until lines) {
            val start = if (horizontal) line * w else line
            var sum = 0f
            for (k in -radius..radius) sum += src[start + k.coerceIn(0, len - 1) * stepIn]
            for (i in 0 until len) {
                dst[start + i * stepIn] = sum * inv
                sum += src[start + min(len - 1, i + radius + 1) * stepIn] - src[start + max(0, i - radius) * stepIn]
            }
        }
    }

    // ------------------------------------------------------------------ compose

    /** The finished lens rendering at working size, ready to be laid over the full photo. */
    class Field internal constructor(
        val w: Int, val h: Int,
        private val blur: Array<FloatArray>?, private val sharp: FloatArray?,
        private val glow: Glow?, val shot: LensShot, val plan: FocusPlan?,
    ) {
        val hasBlur: Boolean get() = blur != null

        /** Makes a row painter for a photo of the given full size. Rows can run in parallel. */
        fun composer(fullW: Int, fullH: Int): Composer = Composer(this, fullW, fullH)

        internal fun blurPlanes() = blur
        internal fun sharpPlane() = sharp
        internal fun glowPlanes() = glow
    }

    class Composer internal constructor(private val f: Field, private val fullW: Int, private val fullH: Int) {
        private val style = f.shot.style
        private val xa = IntArray(fullW); private val xb = IntArray(fullW); private val xw = FloatArray(fullW)
        private val gxa = IntArray(fullW); private val gxb = IntArray(fullW); private val gxw = FloatArray(fullW)
        private val vignette = FloatArray(VIG + 1)
        private val warmR = (1.0 + style.warmth).toFloat()
        private val warmB = (1.0 - style.warmth).toFloat()

        init {
            for (x in 0 until fullW) {
                val fx = ((x + 0.5f) * f.w / fullW - 0.5f).coerceIn(0f, f.w - 1f)
                xa[x] = fx.toInt(); xb[x] = min(f.w - 1, xa[x] + 1); xw[x] = fx - xa[x]
            }
            f.glowPlanes()?.let { g ->
                for (x in 0 until fullW) {
                    val fx = ((x + 0.5f) * g.w / fullW - 0.5f).coerceIn(0f, g.w - 1f)
                    gxa[x] = fx.toInt(); gxb[x] = min(g.w - 1, gxa[x] + 1); gxw[x] = fx - gxa[x]
                }
            }
            // Corner darkening: gentle at first, steep into the corners, easing as the lens
            // is stopped down.
            val stops = style.vignetteStops * (0.12 + 0.88 * style.openness(f.shot.aperture, 1.5))
            for (i in 0..VIG) {
                val rho2 = i / VIG.toDouble()
                vignette[i] = exp(-ln(2.0) * stops * (0.35 * rho2 + 0.65 * rho2 * rho2)).toFloat()
            }
        }

        /** Rewrites one row of the full-size photo ([px], ARGB, fullW long) in place. */
        fun row(y: Int, px: IntArray) {
            val blur = f.blurPlanes()
            val sharp = f.sharpPlane()
            val glow = f.glowPlanes()
            val fy = ((y + 0.5f) * f.h / fullH - 0.5f).coerceIn(0f, f.h - 1f)
            val ya = fy.toInt(); val yb = min(f.h - 1, ya + 1); val wy = fy - ya
            val ra = ya * f.w; val rb = yb * f.w
            var ga = 0; var gb = 0; var gwy = 0f
            if (glow != null) {
                val gy = ((y + 0.5f) * glow.h / fullH - 0.5f).coerceIn(0f, glow.h - 1f)
                val gya = gy.toInt(); gwy = gy - gya
                ga = gya * glow.w; gb = min(glow.h - 1, gya + 1) * glow.w
            }
            val cx = (fullW - 1) * 0.5f; val cy = (fullH - 1) * 0.5f
            val invHalfDiag2 = 1f / (cx * cx + cy * cy)
            val dy2 = (y - cy) * (y - cy)
            val amount = glow?.amount ?: 0f
            for (x in 0 until fullW) {
                val p = px[x]
                var r = toLinear[(p shr 16) and 0xFF]; var g = toLinear[(p shr 8) and 0xFF]; var b = toLinear[p and 0xFF]
                if (blur != null && sharp != null) {
                    val a = xa[x]; val bb = xb[x]; val wx = xw[x]
                    val w00 = (1 - wx) * (1 - wy); val w10 = wx * (1 - wy); val w01 = (1 - wx) * wy; val w11 = wx * wy
                    val s = sharp[ra + a] * w00 + sharp[ra + bb] * w10 + sharp[rb + a] * w01 + sharp[rb + bb] * w11
                    if (s < 0.999f) {
                        val k = 1f - s
                        val p0 = blur[0]; val p1 = blur[1]; val p2 = blur[2]
                        r = r * s + k * (p0[ra + a] * w00 + p0[ra + bb] * w10 + p0[rb + a] * w01 + p0[rb + bb] * w11)
                        g = g * s + k * (p1[ra + a] * w00 + p1[ra + bb] * w10 + p1[rb + a] * w01 + p1[rb + bb] * w11)
                        b = b * s + k * (p2[ra + a] * w00 + p2[ra + bb] * w10 + p2[rb + a] * w01 + p2[rb + bb] * w11)
                    }
                }
                if (glow != null) {
                    val a = gxa[x]; val bb = gxb[x]; val wx = gxw[x]
                    val w00 = (1 - wx) * (1 - gwy); val w10 = wx * (1 - gwy); val w01 = (1 - wx) * gwy; val w11 = wx * gwy
                    val keep = 1f - amount
                    r = r * keep + amount * (glow.r[ga + a] * w00 + glow.r[ga + bb] * w10 + glow.r[gb + a] * w01 + glow.r[gb + bb] * w11)
                    g = g * keep + amount * (glow.g[ga + a] * w00 + glow.g[ga + bb] * w10 + glow.g[gb + a] * w01 + glow.g[gb + bb] * w11)
                    b = b * keep + amount * (glow.b[ga + a] * w00 + glow.b[ga + bb] * w10 + glow.b[gb + a] * w01 + glow.b[gb + bb] * w11)
                }
                val rho2 = ((x - cx) * (x - cx) + dy2) * invHalfDiag2
                val v = vignette[(rho2 * VIG + 0.5f).toInt().coerceIn(0, VIG)]
                // A whisper of noise hides banding in the smooth blurred tones.
                var hsh = x * 374761393 + y * 668265263
                hsh = (hsh xor (hsh ushr 13)) * 1274126177
                val dither = ((hsh xor (hsh ushr 16)) and 0xFFFF) / 65536f
                px[x] = (0xFF shl 24) or
                    (encode(r * v * warmR, dither) shl 16) or
                    (encode(g * v, dither) shl 8) or
                    encode(b * v * warmB, dither)
            }
        }

        private companion object { const val VIG = 1024 }
    }

    // ------------------------------------------------------------------ helpers

    /** Working size for a photo: long side [WORK_LONG_SIDE], never larger than the photo. */
    fun workSize(fullW: Int, fullH: Int): Pair<Int, Int> {
        val scale = min(1.0, WORK_LONG_SIDE.toDouble() / max(fullW, fullH))
        return max(1, (fullW * scale).roundToInt()) to max(1, (fullH * scale).roundToInt())
    }

    /** Area-averaging downscale in linear light, for callers without a bitmap scaler (tests). */
    fun downscale(px: IntArray, w: Int, h: Int, ow: Int, oh: Int): IntArray {
        if (ow == w && oh == h) return px.copyOf()
        val out = IntArray(ow * oh)
        parallelRows(oh) { y0, y1 ->
            for (oy in y0 until y1) {
                val ya = oy * h / oh; val yb = max(ya + 1, (oy + 1) * h / oh)
                for (ox in 0 until ow) {
                    val xa = ox * w / ow; val xb = max(xa + 1, (ox + 1) * w / ow)
                    var r = 0f; var g = 0f; var b = 0f
                    for (y in ya until yb) for (x in xa until xb) {
                        val p = px[y * w + x]
                        r += toLinear[(p shr 16) and 0xFF]; g += toLinear[(p shr 8) and 0xFF]; b += toLinear[p and 0xFF]
                    }
                    val k = 1f / ((yb - ya) * (xb - xa))
                    out[oy * ow + ox] = (0xFF shl 24) or (encode(r * k, 0.5f) shl 16) or (encode(g * k, 0.5f) shl 8) or encode(b * k, 0.5f)
                }
            }
        }
        return out
    }

    /** The whole lens step on a full photo held in memory: [px] is rewritten in place. */
    fun render(px: IntArray, w: Int, h: Int, depth: DepthMap?, shot: LensShot): Field {
        val (ww, wh) = workSize(w, h)
        val field = prepare(downscale(px, w, h, ww, wh), ww, wh, depth, shot)
        val composer = field.composer(w, h)
        parallelRows(h) { y0, y1 ->
            val row = IntArray(w)
            for (y in y0 until y1) {
                System.arraycopy(px, y * w, row, 0, w)
                composer.row(y, row)
                System.arraycopy(row, 0, px, y * w, w)
            }
        }
        return field
    }
}
