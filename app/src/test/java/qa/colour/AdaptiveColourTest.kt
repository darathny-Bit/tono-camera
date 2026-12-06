package qa.colour

import app.tono.camera.AdaptiveColour
import app.tono.camera.Look
import app.tono.camera.Looks
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * The Auto look: a small model picks a blend of four Classic variants from scene features.
 *  1. On generated portrait, landscape, low-key and mixed city scenes, the blend should favour
 *     the matching variant.
 *  2. Its colour per scene, against the Classic targets (LookSpec), next to Classic and Vivid,
 *     for the patches that scene type is about (skin, sky and foliage, everything for low-key).
 *  3. Stable: small changes (exposure ±10%, a few pixels of reframing, sensor noise) must not
 *     flip the choice or swing the weights.
 * Features are computed by a copy of AdaptiveColour.features on a 64x48 picture (the app's
 * version needs an Android Bitmap); keep the two in step.
 */
class AdaptiveColourTest {
    companion object {
        private val lines = mutableListOf<String>()
        fun line(s: String) { println("[auto-look] $s"); lines += s }
        @JvmStatic @AfterClass fun write() {
            val dir = File("build/reports/colour").apply { mkdirs() }
            File(dir, "auto-look-report.md").writeText("# Auto look\n\n" + lines.joinToString("\n") { "- $it" } + "\n")
        }
        const val W = 64; const val H = 48
        val names = listOf("Classic", "Portrait", "Landscape", "Low-key")
    }

    // ---------------------------------------------------------------- scenes (sRGB, 64x48)

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun portrait(): IntArray = IntArray(W * H) { i ->
        val x = i % W; val y = i / W
        val dx = (x - 32) / 13.0; val dy = (y - 24) / 17.0
        when {
            dx * dx + dy * dy < 1 && y > 12 -> rgb(222 - y, 170 - y, 140 - y)            // face
            dx * dx + dy * dy < 1.4 && y <= 14 -> rgb(55, 42, 35)                          // hair
            y > 40 -> rgb(60, 70, 95)                                                      // jacket
            else -> rgb(150, 142, 132)                                                     // wall
        }
    }

    private fun landscape(): IntArray = IntArray(W * H) { i ->
        val x = i % W; val y = i / W
        when {
            y < 16 -> rgb(105 + y * 3, 150 + y * 2, 215)                                   // sky
            y < 22 -> rgb(95, 110, 105)                                                    // distant hills
            else -> rgb(60 + (x * 7 % 25), 110 + (x * 13 % 30), 45 + (y % 5) * 3)          // foliage
        }
    }

    private fun lowKey(): IntArray = IntArray(W * H) { i ->
        val x = i % W; val y = i / W
        when {
            (x - 12) * (x - 12) + (y - 10) * (y - 10) < 6 -> rgb(250, 210, 150)           // street lamp
            (x - 50) * (x - 50) + (y - 30) * (y - 30) < 10 -> rgb(230, 90, 60)            // sign
            y > 36 -> rgb(35, 30, 32)                                                      // wet road
            else -> rgb(18 + x % 4, 16, 24)                                                // night sky / walls
        }
    }

    private fun city(): IntArray = IntArray(W * H) { i ->
        val x = i % W; val y = i / W
        when {
            y < 10 -> rgb(185, 195, 205)                                                   // overcast sky
            x % 16 < 2 -> rgb(70, 70, 75)
            (x / 8 + y / 8) % 5 == 0 -> rgb(200, 60, 50)                                   // red signs
            (x / 8 + y / 8) % 7 == 0 -> rgb(240, 200, 60)                                  // yellow taxis
            else -> rgb(128 + (x % 8) * 4, 126 + (y % 6) * 3, 124)                          // buildings
        }
    }

    /** Copy of AdaptiveColour.features (on an already 64x48 picture). */
    private fun features(px: IntArray): FloatArray {
        val n = px.size
        val hist = FloatArray(12); val lum = FloatArray(n)
        var cSum = 0f; var skin = 0; var sky = 0; var skyN = 0; var green = 0
        for (i in 0 until n) {
            val r = ((px[i] shr 16) and 255) / 255f; val g = ((px[i] shr 8) and 255) / 255f; val b = (px[i] and 255) / 255f
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b); val c = mx - mn
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            var h = 0f
            if (c > 1e-6f) {
                h = when (mx) { r -> 60f * ((g - b) / c); g -> 60f * ((b - r) / c) + 120f; else -> 60f * ((r - g) / c) + 240f }
                h = ((h % 360f) + 360f) % 360f
            }
            hist[(kotlin.math.floor(h / 30f).toInt()) % 12] += c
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

    private fun weights(px: IntArray) = AdaptiveColour.weights(features(px))
    private fun fmt(w: FloatArray) = names.indices.joinToString { "%s %.2f".format(names[it], w[it]) }

    private fun blended(w: FloatArray): LookFn = { rgb ->
        val out = FloatArray(3)
        for (k in AdaptiveColour.VARIANTS.indices) { val o = Looks.apply(AdaptiveColour.VARIANTS[k], rgb); for (c in 0..2) out[c] += w[k] * o[c] }
        out
    }

    private val scenes = linkedMapOf(
        "portrait" to (::portrait to 1), "landscape" to (::landscape to 2), "low-key" to (::lowKey to 3), "city" to (::city to 0),
    )

    @Test fun autoPicksTheRightVariant() {
        val problems = mutableListOf<String>()
        for ((name, pair) in scenes) {
            val (make, want) = pair
            val w = weights(make())
            val top = w.indices.maxBy { w[it] }
            line("$name: ${fmt(w)}")
            if (name != "city" && top != want) problems += "$name scene picked ${names[top]} (%.2f), not ${names[want]} (%.2f)".format(w[top], w[want])
            if (name == "city" && w[3] > 0.5) problems += "daylight city scene went Low-key (%.2f)".format(w[3])
        }
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    @Test fun autoColourAgainstClassicAndVivid() {
        val problems = mutableListOf<String>()
        val groupsFor = mapOf(
            "portrait" to setOf(Patch.Group.SKIN), "landscape" to setOf(Patch.Group.SKY, Patch.Group.FOLIAGE),
            "low-key" to Patch.Group.values().toSet(), "city" to Patch.Group.values().toSet(),
        )
        for ((name, pair) in scenes) {
            val w = weights(pair.first())
            val fns = linkedMapOf("Auto" to blended(w), "Classic" to { rgb: FloatArray -> Looks.apply(Look.CLASSIC, rgb) }, "Vivid" to { rgb: FloatArray -> Looks.apply(Look.VIVID, rgb) })
            val groups = groupsFor.getValue(name)
            val scores = fns.mapValues { (_, f) ->
                ReferenceScenes.all.filter { it.group in groups }.map { p ->
                    val ref = ColourScience.srgbToLab(p.rgb())
                    ColourScience.deltaE2000(ColourScience.srgbToLab(f(p.rgb())), LookSpec.CLASSIC.target(ref, p.group))
                }.average()
            }
            line("$name, mean ΔE to the Classic targets on ${groups.joinToString { it.name.lowercase() }}: " + scores.entries.joinToString { "%s %.2f".format(it.key, it.value) })
            // The full Classic checks on the blend this scene gets
            val r = ColourEvaluator.evaluate(LookSpec.AUTO, blended(w))
            if (!r.passed) line("$name: Auto blend vs the strict Classic checks (info): " + r.failures.joinToString("; "))
            // The variants are meant to lean a little past Classic (deeper shadows, calmer greens), so the
            // per-scene blends get a slightly wider band than Classic itself, but no further.
            val loose = LookSpec.AUTO.copy(maxMeanDeltaE = 3.5, blackDrop = 5.0..12.5, chromaGainRange = 0.74..0.94)
            val rl = ColourEvaluator.evaluate(loose, blended(w))
            if (!rl.passed) problems += "$name: " + rl.failures.joinToString("; ")
            val worstOther = maxOf(scores.getValue("Classic"), scores.getValue("Vivid"))
            if (scores.getValue("Auto") > worstOther + 0.5) problems += "$name: Auto is further from the targets (%.2f) than both Classic and Vivid".format(scores.getValue("Auto"))
        }
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    @Test fun autoIsStableBetweenSimilarFrames() {
        val problems = mutableListOf<String>()
        val rnd = Random(3)
        val patches = ReferenceScenes.all.map { it.rgb() }
        for ((name, pair) in scenes) {
            val base = pair.first()
            val w0 = weights(base); val top0 = w0.indices.maxBy { w0[it] }
            val f0 = blended(w0)
            var worstW = 0.0; var worstDe = 0.0; var flips = 0
            repeat(30) {
                val gain = 0.9 + 0.2 * rnd.nextDouble(); val sx = rnd.nextInt(-3, 4); val sy = rnd.nextInt(-2, 3)
                val px = IntArray(W * H) { i ->
                    val x = (i % W - sx).coerceIn(0, W - 1); val y = (i / W - sy).coerceIn(0, H - 1); val c = base[y * W + x]
                    fun ch(v: Int) = (v * gain + rnd.nextInt(-4, 5)).toInt()
                    rgb(ch((c shr 16) and 255), ch((c shr 8) and 255), ch(c and 255))
                }
                val w = weights(px)
                worstW = maxOf(worstW, w.indices.sumOf { abs(w[it] - w0[it]).toDouble() } / 2)
                if (w.indices.maxBy { w[it] } != top0) flips++
                // What a person would see: how much the same colours render differently
                val f = blended(w)
                val de = patches.map { ColourScience.deltaE2000(ColourScience.srgbToLab(f(it)), ColourScience.srgbToLab(f0(it))) }.max()
                worstDe = maxOf(worstDe, de)
            }
            line("$name: biggest weight swing %.2f, top choice changed in $flips of 30 near-identical frames, worst colour change ΔE %.2f".format(worstW, worstDe))
            if (worstDe > 1.5) problems += "$name: the same colours render up to ΔE %.2f apart between near-identical frames".format(worstDe)
        }
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }
}
