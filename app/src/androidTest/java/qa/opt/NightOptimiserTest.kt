package qa.opt

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.NightParams
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport

/**
 * Searches Night's denoise, sharpening and ghost settings for the best balance of noise, detail,
 * sharpness, ghosting and colour, starting from the shipped values (coordinate search: try each
 * setting lower and higher, keep any improvement, then repeat with smaller steps).
 *
 * Not part of the normal test run. Start it with:
 *   adb shell am instrument -w -e class qa.opt.NightOptimiserTest app.tono.camera.test/androidx.test.runner.AndroidJUnitRunner
 * or the "Optimise" GitHub Actions workflow. Results: files/qa/night-optimiser.md
 */
@RunWith(AndroidJUnit4::class)
class NightOptimiserTest {

    private data class Knob(val name: String, val min: Float, val max: Float, val get: (NightParams) -> Float, val set: (NightParams, Float) -> NightParams)

    private val knobs = listOf(
        Knob("lumaEpsK", 0.8f, 5f, { it.lumaEpsK }) { p, v -> p.copy(lumaEpsK = v) },
        Knob("lumaBlendBase", 0.2f, 1f, { it.lumaBlendBase }) { p, v -> p.copy(lumaBlendBase = v) },
        Knob("lumaBlendDark", 0f, 0.8f, { it.lumaBlendDark }) { p, v -> p.copy(lumaBlendDark = v) },
        Knob("wideEpsK", 1f, 7f, { it.wideEpsK }) { p, v -> p.copy(wideEpsK = v) },
        Knob("wideBlendBase", 0f, 0.8f, { it.wideBlendBase }) { p, v -> p.copy(wideBlendBase = v) },
        Knob("sharpenAmount", 0f, 1.5f, { it.sharpenAmount }) { p, v -> p.copy(sharpenAmount = v) },
        Knob("sharpenThresholdSigma", 1f, 5f, { it.sharpenThresholdSigma }) { p, v -> p.copy(sharpenThresholdSigma = v) },
        Knob("ghostCostRatio", 1.1f, 3f, { it.ghostCostRatio }) { p, v -> p.copy(ghostCostRatio = v) },
        Knob("chromaRadius", 3f, 16f, { it.chromaRadius.toFloat() }) { p, v -> p.copy(chromaRadius = v.toInt()) },
    )

    @Test fun optimiseNight() = runBlocking<Unit> {
        val report = QaReport("night-optimiser")
        val args = InstrumentationRegistry.getArguments()
        val rounds = args.getString("rounds")?.toIntOrNull() ?: 2
        val scorer = NightScore()
        val original = Tuning.night
        try {
            suspend fun eval(p: NightParams): NightScore.Result { Tuning.night = p; return scorer.measure() }
            var best = original
            var bestR = eval(best)
            val start = bestR
            report.info("start: score %.3f %s".format(bestR.score, fmt(bestR.metrics)))
            var step = 0.35f
            repeat(rounds) { round ->
                for (k in knobs) {
                    for (dir in listOf(-1f, 1f)) {
                        val cur = k.get(best)
                        val v = (cur * (1 + dir * step)).coerceIn(k.min, k.max)
                        if (v == cur) continue
                        val cand = k.set(best, v)
                        val r = eval(cand)
                        if (r.score > bestR.score + 0.005) {
                            report.info("round ${round + 1}: ${k.name} %.3f → %.3f, score %.3f → %.3f".format(cur, v, bestR.score, r.score))
                            best = cand; bestR = r
                            break
                        }
                    }
                }
                step *= 0.5f
            }
            report.info("best: score %.3f %s, %.0f ms".format(bestR.score, fmt(bestR.metrics), bestR.ms))
            report.info("changed settings: " + knobs.filter { it.get(best) != it.get(original) }
                .joinToString { "%s = %.3f (was %.3f)".format(it.name, it.get(best), it.get(original)) }.ifEmpty { "none, the shipped values are already best" })
            report.check("Optimiser finished", true, "score %.3f → %.3f".format(start.score, bestR.score))
        } finally {
            Tuning.night = original
        }
    }

    private fun fmt(m: Map<String, Double>) = m.entries.joinToString(", ") { "%s %.3f".format(it.key, it.value) }
}
