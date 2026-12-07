package qa.opt

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.NightParams
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import qa.iq.ToneFusionQualityTest

/**
 * Sweeps the local tone mapping settings on the back-lit scene. Score rewards opening the
 * shadows and keeping highlight texture and global contrast; halos are penalised hard.
 * Results: files/qa/tone-fusion-optimiser.md
 */
@RunWith(AndroidJUnit4::class)
class ToneFusionOptimiserTest {
    private data class Knob(val name: String, val min: Float, val max: Float, val get: (NightParams) -> Float, val set: (NightParams, Float) -> NightParams)
    private val knobs = listOf(
        Knob("fusionEps", 0.001f, 0.05f, { it.fusionEps }) { p, v -> p.copy(fusionEps = v) },
        Knob("fusionDarken", 0.1f, 1f, { it.fusionDarken }) { p, v -> p.copy(fusionDarken = v) },
        Knob("fusionFloor", 0.6f, 1f, { it.fusionFloor }) { p, v -> p.copy(fusionFloor = v) },
        Knob("fusionPhoto", 0.1f, 1f, { it.fusionPhoto }) { p, v -> p.copy(fusionPhoto = v) },
        Knob("fusionSpatial", 50f, 1600f, { it.fusionSpatial }) { p, v -> p.copy(fusionSpatial = v) },
        Knob("fusionRange", 0.05f, 2f, { it.fusionRange }) { p, v -> p.copy(fusionRange = v) },
    )

    private fun score(m: ToneFusionQualityTest.Companion.Metrics) =
        (m.shadowLift - 1).coerceAtMost(0.6) + 0.5 * (m.shadowDetail - 1).coerceAtMost(0.6) -
            2.0 * (0.95 - m.highDetail).coerceAtLeast(0.0) - 6.0 * (m.halo - 0.02).coerceAtLeast(0.0) -
            2.0 * (0.8 - m.contrast).coerceAtLeast(0.0)

    private fun fmt(m: ToneFusionQualityTest.Companion.Metrics) =
        "shadows %.2fx, shadow texture %.2fx, highlight texture %.2fx, highlight level %.2fx, halo %.3f, contrast %.2fx".format(
            m.shadowLift, m.shadowDetail, m.highDetail, m.highLevel, m.halo, m.contrast)

    /** Grid: edge-aware smoothing reach (fusionSpatial, full-size px) x range (fusionRange), at the shipped Photo strength. */
    @Test fun gridFusionSpatialAndRange() = runBlocking<Unit> {
        val r = QaReport("tone-fusion-grid")
        val original = Tuning.night
        try {
            var best = -1e9; var bestTxt = ""
            // The test picture is 1600x1200 (scaled here to 800x600), so spatial reach is scaled by the same factor as a 12 MP photo would be.
            for (spatial in listOf(100f, 200f, 400f, 800f)) for (range in listOf(0.1f, 0.25f, 0.5f, 1.0f)) {
                Tuning.night = original.copy(fusionSpatial = spatial, fusionRange = range)
                val m = ToneFusionQualityTest.measure(1600, 1200, original.fusionPhoto)
                val s = score(m)
                r.info("spatial $spatial, range $range: score %.3f, %s".format(s, fmt(m)))
                if (s > best && m.halo <= 0.05) { best = s; bestTxt = "spatial $spatial, range $range (${fmt(m)})" }
            }
            r.info("best without a visible halo: " + bestTxt.ifEmpty { "none: every setting halos" })
            r.check("Grid finished", true)
        } finally { Tuning.night = original }
    }

    @Test fun optimiseToneFusion() = runBlocking<Unit> {
        val r = QaReport("tone-fusion-optimiser")
        val original = Tuning.night
        try {
            suspend fun eval(p: NightParams): Pair<Double, ToneFusionQualityTest.Companion.Metrics> {
                Tuning.night = p; val m = ToneFusionQualityTest.measure(800, 600, p.fusionPhoto); return score(m) to m
            }
            var best = original; var (bs, bm) = eval(best)
            r.info("start: score %.3f, %s".format(bs, fmt(bm)))
            var step = 0.4f
            repeat(3) { round ->
                for (k in knobs) for (dir in listOf(-1f, 1f)) {
                    val cur = k.get(best); val v = (cur * (1 + dir * step)).coerceIn(k.min, k.max)
                    if (v == cur) continue
                    val cand = k.set(best, v); val (s, m) = eval(cand)
                    if (s > bs + 0.003) { r.info("round ${round + 1}: ${k.name} %.4f → %.4f, score %.3f → %.3f".format(cur, v, bs, s)); best = cand; bs = s; bm = m; break }
                }
                step *= 0.5f
            }
            r.info("best: score %.3f, %s".format(bs, fmt(bm)))
            r.info("changed settings: " + knobs.filter { it.get(best) != it.get(original) }.joinToString { "%s = %.4f (was %.4f)".format(it.name, it.get(best), it.get(original)) }.ifEmpty { "none" })
            r.check("Optimiser finished", true)
        } finally { Tuning.night = original }
    }
}
