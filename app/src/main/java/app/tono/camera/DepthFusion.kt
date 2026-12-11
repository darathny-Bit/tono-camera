package app.tono.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sharper depth outlines from the same small depth model, run a few times.
 *
 * The model only sees a 518 x 518 picture, so on a whole photo a face profile, fingers or a strand
 * of hair are a pixel or two wide and come out as soft blobs: the blur then bleeds across them and
 * the subject looks cut out. Here the model also looks at four overlapping close-ups (each about
 * 60% of the frame). Each close-up is matched to the whole-frame answer (scale and offset, by least
 * squares), the close-ups are feathered together, and only their fine detail is kept: the broad
 * layout (what is near and far) still comes from the whole frame, so the close-ups can't disagree
 * about it. Pure Kotlin so it runs in JVM tests; the model is passed in.
 */
object DepthFusion {
    /** The model's square input size. */
    const val SIZE = 518

    /** Long side of the fused depth map (the lens step's working size). */
    const val OUT_LONG_SIDE = 1024

    /** Each close-up covers this much of the frame's width and height. */
    const val TILE_FRACTION = 0.6

    /** Detail finer than this (as a fraction of the long side) comes from the close-ups. */
    const val DETAIL_SIGMA = 0.04

    /**
     * [px] is the upright photo (ARGB, [w] x [h]); [model] takes a SIZE x SIZE ARGB picture and returns
     * SIZE x SIZE relative inverse depth. [grid] close-ups across and down (0 = whole frame only).
     */
    fun estimate(px: IntArray, w: Int, h: Int, grid: Int = 2, model: (IntArray) -> FloatArray): LensRenderer.DepthMap {
        val s = min(1.0, OUT_LONG_SIDE.toDouble() / max(w, h))
        val ow = max(1, (w * s).roundToInt()); val oh = max(1, (h * s).roundToInt())
        val global = resize(model(squeeze(px, w, h, 0, 0, w, h)), SIZE, SIZE, ow, oh)
        if (grid <= 0) return LensRenderer.DepthMap(clampPositive(global), ow, oh)

        val acc = FloatArray(ow * oh); val wacc = FloatArray(ow * oh)
        val tw = (TILE_FRACTION * w).roundToInt(); val th = (TILE_FRACTION * h).roundToInt()
        for (j in 0 until grid) for (i in 0 until grid) {
            val x0 = if (grid == 1) (w - tw) / 2 else (i.toLong() * (w - tw) / (grid - 1)).toInt()
            val y0 = if (grid == 1) (h - th) / 2 else (j.toLong() * (h - th) / (grid - 1)).toInt()
            val tile = model(squeeze(px, w, h, x0, y0, tw, th))
            // The close-up's place in the output map.
            val ox0 = (x0 * s).roundToInt(); val oy0 = (y0 * s).roundToInt()
            val ox1 = min(ow, ((x0 + tw) * s).roundToInt()); val oy1 = min(oh, ((y0 + th) * s).roundToInt())
            val rw = ox1 - ox0; val rh = oy1 - oy0
            if (rw < 4 || rh < 4) continue
            val t = resize(tile, SIZE, SIZE, rw, rh)
            // Match its scale and offset to the whole-frame map (the model's depth is only relative).
            var st = 0.0; var sg = 0.0; var stt = 0.0; var stg = 0.0
            for (y in 0 until rh) for (x in 0 until rw) {
                val a = t[y * rw + x].toDouble(); val g = global[(oy0 + y) * ow + ox0 + x].toDouble()
                st += a; sg += g; stt += a * a; stg += a * g
            }
            val n = (rw * rh).toDouble()
            val varT = stt - st * st / n
            val scale = if (varT > 1e-12) (stg - st * sg / n) / varT else 0.0
            val offset = (sg - scale * st) / n
            // Feathered weight: full in the middle half, easing to nothing at the close-up's edges.
            for (y in 0 until rh) {
                val wy = min(1f, min(y + 1, rh - y) / (0.25f * rh))
                for (x in 0 until rw) {
                    val wx = min(1f, min(x + 1, rw - x) / (0.25f * rw))
                    val wt = wx * wy + 1e-6f
                    val o = (oy0 + y) * ow + ox0 + x
                    acc[o] += wt * (scale * t[y * rw + x] + offset).toFloat()
                    wacc[o] += wt
                }
            }
        }
        val tiles = FloatArray(ow * oh) { if (wacc[it] > 0f) acc[it] / wacc[it] else global[it] }
        // Broad layout from the whole frame, fine detail from the close-ups.
        val r = max(1, (DETAIL_SIGMA * max(ow, oh)).roundToInt())
        val gLow = gaussian(global, ow, oh, r)
        val tLow = gaussian(tiles, ow, oh, r)
        val out = FloatArray(ow * oh) { gLow[it] + tiles[it] - tLow[it] }
        return LensRenderer.DepthMap(clampPositive(out), ow, oh)
    }

    private fun clampPositive(a: FloatArray): FloatArray { for (i in a.indices) if (a[i] < 0f) a[i] = 0f; return a }

    /** Bilinear squeeze of the rectangle x0, y0, cw x ch of [px] into a SIZE x SIZE picture. */
    internal fun squeeze(px: IntArray, w: Int, h: Int, x0: Int, y0: Int, cw: Int, ch: Int): IntArray {
        val out = IntArray(SIZE * SIZE)
        val sx = cw.toFloat() / SIZE; val sy = ch.toFloat() / SIZE
        // Shrinking: average a block about one output pixel wide so fine texture doesn't alias.
        val step = max(1, min(sx, sy).roundToInt())
        for (y in 0 until SIZE) {
            val fy = (y0 + (y + 0.5f) * sy - 0.5f).coerceIn(0f, h - 1f)
            for (x in 0 until SIZE) {
                val fx = (x0 + (x + 0.5f) * sx - 0.5f).coerceIn(0f, w - 1f)
                if (step == 1) {
                    val xa = fx.toInt(); val ya = fy.toInt()
                    val xb = min(w - 1, xa + 1); val yb = min(h - 1, ya + 1)
                    val wx = fx - xa; val wy = fy - ya
                    var p = 0
                    for (sh in intArrayOf(16, 8, 0)) {
                        fun c(i: Int) = ((px[i] shr sh) and 0xFF).toFloat()
                        val v = (c(ya * w + xa) * (1 - wx) + c(ya * w + xb) * wx) * (1 - wy) +
                            (c(yb * w + xa) * (1 - wx) + c(yb * w + xb) * wx) * wy
                        p = p or ((v + 0.5f).toInt().coerceIn(0, 255) shl sh)
                    }
                    out[y * SIZE + x] = (0xFF shl 24) or p
                } else {
                    val cx = fx.roundToInt(); val cy = fy.roundToInt()
                    var r = 0; var g = 0; var b = 0; var n = 0
                    val bx = cx - step / 2; val by = cy - step / 2
                    for (yy in max(0, by)..min(h - 1, by + step - 1)) for (xx in max(0, bx)..min(w - 1, bx + step - 1)) {
                        val q = px[yy * w + xx]
                        r += (q shr 16) and 0xFF; g += (q shr 8) and 0xFF; b += q and 0xFF; n++
                    }
                    out[y * SIZE + x] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
                }
            }
        }
        return out
    }

    /** Bilinear resize of a float map. */
    internal fun resize(d: FloatArray, w: Int, h: Int, ow: Int, oh: Int): FloatArray {
        val out = FloatArray(ow * oh)
        val sx = w.toFloat() / ow; val sy = h.toFloat() / oh
        for (y in 0 until oh) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, h - 1f)
            val ya = fy.toInt(); val yb = min(h - 1, ya + 1); val wy = fy - ya
            for (x in 0 until ow) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, w - 1f)
                val xa = fx.toInt(); val xb = min(w - 1, xa + 1); val wx = fx - xa
                out[y * ow + x] = (d[ya * w + xa] * (1 - wx) + d[ya * w + xb] * wx) * (1 - wy) +
                    (d[yb * w + xa] * (1 - wx) + d[yb * w + xb] * wx) * wy
            }
        }
        return out
    }

    /** Three box passes each way: close to a Gaussian of about [r] pixels. */
    fun gaussian(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        var cur = a.copyOf(); val tmp = FloatArray(a.size)
        repeat(3) {
            box(cur, tmp, w, h, r, true); box(tmp, cur, w, h, r, false)
        }
        return cur
    }

    private fun box(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val inv = 1f / (2 * r + 1)
        for (l in 0 until lines) {
            fun at(k: Int): Float { val c = k.coerceIn(0, len - 1); return if (horizontal) src[l * w + c] else src[c * w + l] }
            var sum = 0f
            for (k in -r..r) sum += at(k)
            for (k in 0 until len) {
                if (horizontal) dst[l * w + k] = sum * inv else dst[k * w + l] = sum * inv
                sum += at(k + r + 1) - at(k - r)
            }
        }
    }
}
