package app.tono.camera

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.tanh

/**
 * "Auto" look: Tono's own small colour model. A tiny neural network (20 scene features, 16 hidden,
 * 4 outputs) looks at the photo's colour make-up (hue spread, brightness, how much skin, sky and
 * foliage there is) and blends four of our own Leica-style variants of Classic:
 *  0 Classic, 1 Portrait (gentler skin, softer contrast), 2 Landscape (calmer greens, deeper sky),
 *  3 Low-key (denser shadows, warmer, quieter colour for night scenes).
 * Trained by us on generated scenes (no Leica images, LUTs or app output). The viewfinder shows
 * plain Classic; the saved photo gets the blend.
 */
object AdaptiveColour {
    private val C = Look.CLASSIC
    val VARIANTS: List<Look> = listOf(
        C,
        C.copy(
            id = "auto-portrait", label = "Portrait",
            contrast = 5.2, black = 0.018, warmth = 0.022,
            bands = C.bands.map { if (it.centerDeg == 60.0) it.copy(sat = 0.88, light = 0.98) else it },
        ),
        C.copy(
            id = "auto-land", label = "Landscape",
            contrast = 5.7,
            bands = C.bands.map {
                when (it.centerDeg) {
                    145.0 -> it.copy(sat = 0.85, hueShiftDeg = -8.0)
                    262.0 -> it.copy(sat = 1.02, light = 0.92)
                    else -> it
                }
            },
        ),
        C.copy(id = "auto-low", label = "Low-key", saturation = 0.93, contrast = 5.9, black = 0.025, warmth = 0.028),
    )

    private val MU = floatArrayOf(0.13854f, 0.17100f, 0.06803f, 0.09003f, 0.07427f, 0.04645f, 0.10891f, 0.10988f, 0.04707f, 0.04913f, 0.04845f, 0.04824f, 0.36927f, 0.22378f, 0.36775f, 0.48423f, 0.09813f, 0.27012f, 0.15475f, 0.13142f)
    private val SD = floatArrayOf(0.20197f, 0.22776f, 0.12483f, 0.14193f, 0.12876f, 0.11263f, 0.19420f, 0.19435f, 0.11455f, 0.11826f, 0.11588f, 0.11699f, 0.17139f, 0.13688f, 0.20476f, 0.23330f, 0.16061f, 0.41577f, 0.20908f, 0.07957f)
    private val W1 = floatArrayOf(-0.31609f, -0.81864f, 0.32097f, -0.57066f, -0.17651f, 0.53066f, -0.15025f, 0.19851f, -0.53775f, -0.14355f, -0.04754f, 0.16458f, -0.87850f, -0.70055f, 0.27664f, 0.04153f, -0.41646f, 0.12064f, 0.41452f, -0.57656f, -0.16244f, 1.24414f, -0.24927f, 0.08640f, 0.78569f, -0.09510f, 0.15594f, -0.18127f, -0.56595f, -0.93111f, 0.78349f, 0.15588f, 0.24948f, -0.03176f, -0.05191f, 0.09477f, -0.02857f, -0.40076f, -0.03814f, -0.33748f, -0.22108f, 0.08986f, 0.06292f, 0.15053f, -0.78381f, -0.07230f, 0.25855f, -0.11216f, -0.02376f, -0.02837f, -0.31957f, 0.07467f, 0.20136f, -0.81355f, -0.35108f, 0.14125f, -1.84938f, 0.24133f, -0.14057f, 0.31211f, -0.52815f, 0.16977f, -0.03341f, 0.97844f, 0.08662f, 0.16636f, -0.29163f, 0.04865f, -0.15679f, -0.75981f, -0.18159f, 0.11126f, -0.46294f, -0.02571f, -0.05407f, 0.30722f, -0.42953f, 0.53103f, 0.19095f, -0.06274f, -0.09105f, 0.59566f, -0.10214f, 0.03089f, -0.20595f, -0.85705f, -0.24041f, -0.01361f, 0.33723f, 0.30389f, -0.20346f, 0.02208f, 0.34015f, 0.91999f, 0.20251f, -0.17702f, 0.29926f, 1.49054f, -0.04825f, 0.42824f, -0.41799f, -0.08953f, 0.16413f, -0.27891f, 0.12380f, -0.03521f, -0.30974f, 0.31791f, 0.64208f, 0.47059f, 0.09971f, 0.48060f, 0.56258f, 0.72245f, 0.04476f, 0.21808f, -0.41264f, -0.27574f, 0.35794f, 0.19075f, -0.10149f, 0.15720f, 0.43676f, 0.26190f, 0.80373f, 0.42606f, -0.02857f, -0.14497f, -0.09337f, 0.13624f, 0.28395f, 0.32036f, 0.06937f, 0.25699f, -0.43803f, 0.25503f, 0.04445f, 0.12209f, -0.19774f, 0.00487f, 0.14780f, 0.40937f, -0.03736f, -0.08305f, 0.17055f, 0.23701f, 0.10298f, 0.07271f, 0.02478f, -0.29062f, -0.00385f, 0.29027f, -0.21303f, 0.05307f, -0.21745f, 0.15849f, 0.28286f, 0.55319f, -0.07995f, 0.15802f, -0.02540f, -0.22218f, -0.03049f, 0.00861f, 0.16776f, 0.03215f, -0.19630f, 0.34077f, 0.29837f, -0.07021f, -0.27446f, 0.19072f, -0.47890f, -1.01636f, 0.04095f, -1.18475f, 0.01672f, -0.71738f, 0.02503f, 0.20321f, 0.10459f, 0.12149f, -0.10877f, 0.12191f, -0.21275f, 0.12941f, -0.05555f, 0.15580f, 1.02906f, 0.89034f, 0.03363f, -0.10168f, -0.38676f, 0.86075f, -0.12558f, 0.21906f, -0.57542f, -0.31746f, -0.26375f, 0.73058f, 0.05222f, 0.41315f, -0.29852f, 0.06878f, 0.41829f, 0.18742f, -2.13377f, -0.04647f, 0.27168f, 0.58126f, 0.46448f, 0.12996f, -0.65299f, 0.07032f, 0.02289f, 0.93005f, -0.63395f, -0.05564f, -0.86032f, -0.16227f, -0.13696f, 0.59712f, -1.14468f, -0.00048f, 0.17391f, 0.26041f, 0.71010f, -0.05594f, 0.67273f, -0.39204f, -0.06989f, 0.87326f, -0.00386f, 0.22844f, -0.77755f, -0.13224f, 1.42751f, 0.39069f, -2.04537f, -0.26634f, -0.14991f, -1.25610f, -0.64682f, -0.63048f, -0.34326f, 0.46524f, 0.54367f, 0.40462f, 0.21174f, 0.09677f, -0.53637f, 0.37027f, -1.39580f, -1.11976f, -0.55839f, 0.47150f, 0.86428f, -0.94201f, 0.12326f, 1.27652f, 3.63717f, -0.86869f, 0.15234f, 0.13469f, 0.80807f, 3.48923f, -0.84378f, 5.44644f, 0.35001f, -0.25371f, 0.01928f, -2.30005f, 0.42048f, 0.94172f, -2.55687f, 0.21640f, -0.31390f, -0.24624f, 0.57402f, -0.19513f, -0.71786f, 0.42331f, 1.69919f, 1.22188f, -0.76174f, -1.03524f, 0.75060f, 0.94398f, -1.75387f, -0.90388f, -0.81508f, 0.19659f, -0.13304f, 0.04144f, -0.21383f, -0.04716f, -1.54747f, 0.15267f, 0.51355f, 0.16951f, -0.33144f, 0.93520f, 0.29924f, 0.97124f, -0.06475f, 0.73044f, -0.41752f, -0.43337f, -1.33008f, 1.10312f, 0.46153f, 1.06861f, -0.60484f, -0.55100f, 0.66790f, -0.10947f, -1.11561f, -1.22338f, -0.72545f, 0.96606f) // 20x16 row-major
    private val B1 = floatArrayOf(-2.24249f, 0.43483f, 3.64728f, -2.05929f, -0.46862f, 1.42811f, 0.27430f, 2.97642f, 1.26949f, -0.85098f, -0.27410f, 1.40877f, -1.05678f, -0.59783f, -4.73680f, 0.08906f)
    private val W2 = floatArrayOf(0.50355f, 0.56987f, -0.21143f, 0.21915f, -0.45709f, 0.01719f, -0.06264f, -0.16908f, 1.15756f, 1.02638f, -1.17404f, -0.12250f, 0.80774f, -0.61002f, 0.22247f, -0.07777f, -0.41256f, 0.22133f, 0.25694f, 0.09528f, -0.17260f, 0.50967f, 0.17253f, 0.16793f, -0.40929f, -0.28567f, 0.16462f, -0.02588f, 0.65698f, 0.29900f, 0.68226f, 0.40613f, 0.24408f, -0.34748f, -0.24271f, -0.08494f, -0.70289f, 0.48783f, 0.25094f, 0.21466f, 0.07688f, 0.00596f, 0.42447f, -0.07317f, -0.23745f, 1.19501f, -0.25124f, -0.04253f, 0.48371f, -0.06188f, 0.12924f, 0.15375f, -0.31426f, 0.32726f, 0.03284f, 0.00489f, -1.01702f, -0.06912f, 0.06924f, 1.91755f, 0.40271f, -0.20757f, -0.00228f, 0.08379f) // 16x4 row-major
    private val B2 = floatArrayOf(-0.19061f, -0.54938f, 0.60600f, 1.15964f)

    /** Scene features, exactly as in training (64x48 sample of the display picture). */
    fun features(bmp: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(bmp, 64, 48, true)
        val px = IntArray(64 * 48)
        s.getPixels(px, 0, 64, 0, 0, 64, 48)
        if (s !== bmp) s.recycle()
        val n = px.size
        val hist = FloatArray(12)
        val lum = FloatArray(n)
        var cSum = 0f; var skin = 0; var sky = 0; var skyN = 0; var green = 0
        for (i in 0 until n) {
            val r = ((px[i] shr 16) and 255) / 255f; val g = ((px[i] shr 8) and 255) / 255f; val b = (px[i] and 255) / 255f
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b); val c = mx - mn
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            var h = 0f
            if (c > 1e-6f) {
                h = when (mx) {
                    r -> 60f * ((g - b) / c)
                    g -> 60f * ((b - r) / c) + 120f
                    else -> 60f * ((r - g) / c) + 240f
                }
                h = ((h % 360f) + 360f) % 360f
            }
            hist[(floor(h / 30f).toInt()) % 12] += c
            cSum += c; lum[i] = l
            if (h in 10f..50f && c > 0.08f && c < 0.6f && l > 0.2f && l < 0.9f) skin++
            if (i / 64 < 16) { skyN++; if (h in 185f..250f && c > 0.08f && l > 0.3f) sky++ }
            if (h in 70f..160f && c > 0.08f) green++
        }
        for (k in 0 until 12) hist[k] /= maxOf(cSum, 1e-6f)
        val sorted = lum.copyOf().also { it.sort() }
        fun pct(p: Float): Float { val pos = p / 100f * (n - 1); val lo = pos.toInt(); val hi = minOf(lo + 1, n - 1); return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo) }
        return hist + floatArrayOf(lum.average().toFloat(), pct(10f), pct(50f), pct(90f), skin / n.toFloat(), sky / skyN.toFloat(), green / n.toFloat(), cSum / n)
    }

    /** Blend weights for the four variants. */
    fun weights(f: FloatArray): FloatArray {
        val d = MU.size
        val hid = FloatArray(16) { j ->
            var s = B1[j]
            for (i in 0 until d) s += (f[i] - MU[i]) / SD[i] * W1[i * 16 + j]
            tanh(s)
        }
        val z = FloatArray(4) { k -> var s = B2[k]; for (j in 0 until 16) s += hid[j] * W2[j * 4 + k]; s }
        val m = z.max()
        val e = FloatArray(4) { exp(z[it] - m) }
        val t = e.sum()
        return FloatArray(4) { e[it] / t }
    }

    /** Blended float cube for this picture. [cubeOf] gives each variant's cube. */
    fun cubeFor(bmp: Bitmap, cubeOf: (ColourLook) -> FloatArray): Pair<FloatArray, FloatArray> {
        val w = weights(features(bmp))
        val cubes = VARIANTS.map(cubeOf)
        val out = FloatArray(cubes[0].size)
        for (k in cubes.indices) { val c = cubes[k]; val wk = w[k]; for (i in out.indices) out[i] += wk * c[i] }
        return out to w
    }
}
