package qa.colour

import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Colour accuracy tests. Run with: ./gradlew :app:testDebugUnitTest --tests 'qa.colour.*'
 * Report: app/build/reports/colour/colour-report.md
 */
class ColourAccuracyTest {

    companion object {
        private val results = LinkedHashMap<String, LookResult>()
        private val perf = LinkedHashMap<String, Double>()
        private val paths = LinkedHashMap<String, Double>()

        @JvmStatic @AfterClass
        fun writeReport() {
            ColourReport.write(results.values.toList(), perf, paths)
            println(java.io.File(ColourReport.dir, "colour-report.md").readText())
        }

        /** CI budget for the CPU photo path, one thread. Generous so slow CI runners don't flake. */
        const val PHOTO_PATH_BUDGET_MS_PER_MP = 400.0
    }

    private fun runLook(name: String) {
        val (spec, look) = LooksUnderTest.pairs.first { it.first.name == name }
        val r = ColourEvaluator.evaluate(spec, LooksUnderTest.pure(look))
        results[name] = r
        assertTrue("$name look failed colour checks:\n - " + r.failures.joinToString("\n - "), r.passed)
    }

    @Test fun naturalLookStaysTrue() = runLook("Natural")
    @Test fun classicLookIsSoftWarmAndAccurate() = runLook("Classic")
    @Test fun vividLookIsRicherButNotStockPunchy() = runLook("Vivid")
    @Test fun monoLookIsNeutralWithFilmContrast() = runLook("Mono")

    /** The targets themselves must pass their own checks, or the thresholds contradict each other. */
    @Test fun targetsPassTheirOwnChecks() {
        val groups = ReferenceScenes.all.associate { it.rgb().toList() to it.group }
        val problems = LookSpec.byName.values.filter { !it.monochrome }.flatMap { spec ->
            val targetLook: LookFn = { rgb ->
                ColourScience.labToSrgb(spec.target(ColourScience.srgbToLab(rgb), groups[rgb.toList()] ?: Patch.Group.CHROMATIC))
            }
            val r = ColourEvaluator.evaluate(spec, targetLook)
            println("${spec.name} target: " + r.metrics.entries.joinToString { "%s=%.2f".format(it.key, it.value) })
            r.failures.map { "${spec.name} target: $it" }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /** Proves the tests would catch oversaturated stock-style processing: it must fail the Classic spec. */
    @Test fun stockStyleProcessingIsRejected() {
        val r = ColourEvaluator.evaluate(LookSpec.CLASSIC, stockLikeLook)
        println("Stock-style control failures (expected):\n - " + r.failures.joinToString("\n - "))
        assertFalse("Stock-style oversaturated look passed the Classic spec: thresholds are too loose", r.passed)
        assertTrue(r.failures.any { "saturation" in it })
    }

    /** What you see in the viewfinder must match the saved photo, and both must match the look maths. */
    @Test fun previewAndPhotoMatchTheLook() {
        val problems = mutableListOf<String>()
        for ((spec, look) in LooksUnderTest.pairs) {
            val pure = LooksUnderTest.pure(look)
            val photo = LooksUnderTest.photoPath(look)
            val preview = LooksUnderTest.previewPath(look)
            val rnd = Random(7)
            val inputs = ReferenceScenes.all.map { it.rgb() } + List(4000) { floatArrayOf(rnd.nextFloat(), rnd.nextFloat(), rnd.nextFloat()) }
            fun stats(a: LookFn, b: LookFn): Pair<Double, Double> {
                val d = inputs.map { ColourScience.deltaE2000(ColourScience.srgbToLab(a(it)), ColourScience.srgbToLab(b(it))) }
                return d.average() to d.max()
            }
            val (pm, px) = stats(pure, photo)
            val (vm, vx) = stats(photo, preview)
            paths["${spec.name}: saved photo vs look maths, mean"] = pm; paths["${spec.name}: saved photo vs look maths, max"] = px
            paths["${spec.name}: viewfinder vs saved photo, mean"] = vm; paths["${spec.name}: viewfinder vs saved photo, max"] = vx
            if (pm > 0.8 || px > 3.0) problems += "${spec.name}: saved photo differs from look maths (mean %.2f, max %.2f)".format(pm, px)
            if (vm > 0.8 || vx > 3.0) problems += "${spec.name}: viewfinder differs from saved photo (mean %.2f, max %.2f)".format(vm, vx)
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /** Time in the colour step of the saved-photo path, per megapixel, one CPU thread. */
    @Test fun photoColourStepIsFast() {
        val n = 33
        for ((spec, look) in LooksUnderTest.pairs) {
            if (look.identity) continue
            val cube = look.floatCube(n)
            val rnd = Random(1)
            val px = IntArray(1_000_000) { rnd.nextInt() }
            repeat(3) { for (i in 0 until 200_000) px[i] = LooksUnderTest.lookupArgb(px[i], cube, n) } // warm up
            val times = (1..5).map {
                val t0 = System.nanoTime()
                for (i in px.indices) px[i] = LooksUnderTest.lookupArgb(px[i], cube, n)
                (System.nanoTime() - t0) / 1e6
            }
            val ms = times.sorted()[2]
            perf["${spec.name} photo colour step"] = ms
            assertTrue("${spec.name}: colour step %.0f ms/MP > budget %.0f".format(ms, PHOTO_PATH_BUDGET_MS_PER_MP), ms <= PHOTO_PATH_BUDGET_MS_PER_MP)
        }
    }
}
