package qa.iq

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.NeuralDenoise
import app.tono.camera.NightMerge
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Our neural denoiser in Night: the same dim handheld bursts merged with it on and off
 * (off = Tuning.night.neuralSigma set very high). Checks that it lowers noise without the
 * waxy look: fine low-contrast texture (like skin, fabric or foliage) must survive, as must
 * fine detail, edges and colour. Also reports the merge's own noise estimate, to see whether
 * the 1.5 threshold is reached by real Night bursts, and the denoiser's time per 12 MP.
 */
@RunWith(AndroidJUnit4::class)
class NeuralDenoiseQualityTest {

    private val w = 800; private val h = 600
    private val texBox = TestScene.Box((0.04 * w).toInt(), (0.58 * h).toInt(), (0.30 * w).toInt(), (0.95 * h).toInt())

    /** The standard chart plus a patch of fine, low-contrast texture (±25%, 3-10 px features) in the free lower-left corner. */
    private fun scene(): TestScene = TestScene(w, h).also { s ->
        val rnd = Random(9)
        val waves = (0 until 6).map { Triple(0.05 + 0.02 * it, rnd.nextDouble() * PI, rnd.nextDouble() * PI) }
        for (y in texBox.y0 until texBox.y1) for (x in texBox.x0 until texBox.x1) {
            var t = 0.0
            for ((f, a, p) in waves) t += sin(2 * PI * f * (x * kotlin.math.cos(a) + y * sin(a)) + p)
            val v = (0.30 * (1 + 0.25 * t / 2.5)).toFloat()
            val i = y * w + x; s.r[i] = v; s.g[i] = v * 0.95f; s.b[i] = v * 0.85f
        }
    }

    private fun luma(c: Int) = ImageMetrics.luma(c)

    /** How much of the true texture is still there: regression slope of output on the clean scene (1 = all kept). */
    private fun textureKept(out: Bitmap, clean: Bitmap, s: Double): Double {
        val a = ArrayList<Double>(); val b = ArrayList<Double>()
        val inset = 6
        for (y in texBox.y0 + inset until texBox.y1 - inset) for (x in texBox.x0 + inset until texBox.x1 - inset) {
            a += luma(clean.getPixel(x, y)); b += luma(out.getPixel((x * s).toInt(), (y * s).toInt()))
        }
        val ma = a.average(); val mb = b.average()
        var cov = 0.0; var va = 0.0
        for (i in a.indices) { cov += (a[i] - ma) * (b[i] - mb); va += (a[i] - ma) * (a[i] - ma) }
        // Normalise by the brightness the finish gave the patch, so tone changes don't count
        return (cov / va) * (ma / mb.coerceAtLeast(1.0))
    }

    private fun lastSigma(): String = runCatching {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -d -t 50 -s TonoNight:I")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readLines()
            .lastOrNull { it.contains("residual noise sigma") }?.substringAfter("sigma ")?.substringBefore(",") ?: "?"
    }.getOrDefault("?")

    private fun case(r: QaReport, name: String, exposure: Float, frames: Int): Boolean = runBlocking {
        val sc = scene()
        val rnd = Random(42)
        val burst = TestScene.handShake(frames, rnd).map { (sx, sy) -> sc.frame(sx, sy, exposure, 0.06f, 0.012f, rnd) }
        val clean = sc.clean(exposure)
        val saved = Tuning.night
        try {
            Tuning.night = saved.copy(neuralSigma = 1e9f)
            val off = NightMerge.merge(burst)
            val sigmaOff = lastSigma()
            // Force the model on whatever the shipped threshold, so the model itself is measured.
            Tuning.night = saved.copy(neuralSigma = 0f)
            val t0 = System.nanoTime()
            val on = NightMerge.merge(burst)
            val ms = (System.nanoTime() - t0) / 1e6
            val ran = NeuralDenoise.status
            val s = on.width.toDouble() / w
            fun snr(b: Bitmap) = sc.greyBoxes.drop(1).map { bx -> ImageMetrics.meanRgb(b, bx, s, s).average() / ImageMetrics.noise(b, bx, s, s).coerceAtLeast(0.05) }.average()
            fun hue(b: Bitmap) = sc.colourBoxes.map { bx ->
                val m = ImageMetrics.meanRgb(b, bx, s, s); val c = ImageMetrics.meanRgb(clean, bx, 1.0, 1.0)
                (abs(m[0] / m[1].coerceAtLeast(1.0) - c[0] / c[1].coerceAtLeast(1.0)) / (c[0] / c[1].coerceAtLeast(1.0)) +
                    abs(m[2] / m[1].coerceAtLeast(1.0) - c[2] / c[1].coerceAtLeast(1.0)) / (c[2] / c[1].coerceAtLeast(1.0))) / 2
            }.average()
            val snrGain = snr(on) / snr(off)
            val detail = ImageMetrics.starDetail(on, sc, 0.35, s, s) / ImageMetrics.starDetail(off, sc, 0.35, s, s)
            val edge = ImageMetrics.edgeRise(on, sc.edgeBox, s, s) / ImageMetrics.edgeRise(off, sc.edgeBox, s, s)
            val texOn = textureKept(on, clean, s); val texOff = textureKept(off, clean, s)
            val hueOn = hue(on); val hueOff = hue(off)
            r.info("$name: exposure $exposure, $frames frames, merge noise sigma $sigmaOff (shipped threshold ${saved.neuralSigma}, filters after it x${saved.neuralFilterScale}); denoiser: $ran; merge with it %.0f ms".format(ms))
            r.info("$name: texture kept %.2f with, %.2f without; hue error %.1f%% with, %.1f%% without".format(texOn, texOff, hueOn * 100, hueOff * 100))
            val didRun = ran.startsWith("ran")
            if (!didRun) { r.info("$name: denoiser did not run at this noise level"); return@runBlocking true }
            var ok = r.metric("$name: noise (SNR gain vs off)", snrGain, "x", 1.15, higherIsBetter = true)
            ok = r.metric("$name: fine detail vs off", detail, "x", 0.95, higherIsBetter = true) && ok
            ok = r.metric("$name: edge width vs off", edge, "x", 1.10) && ok
            // In the darkest scenes the merge alone already loses the faint texture patch (kept < 0.2),
            // so the ratio is just noise there: report it, judge it only where texture survives.
            if (texOff >= 0.2) ok = r.metric("$name: low-contrast texture vs off (waxiness)", texOn / texOff, "x", 0.85, higherIsBetter = true) && ok
            else r.info("$name: texture patch already lost without the denoiser (%.2f), waxiness not judged".format(texOff))
            ok = r.metric("$name: extra hue error", (hueOn - hueOff) * 100, "%", 2.0) && ok
            on.recycle(); off.recycle()
            ok
        } finally { Tuning.night = saved }
    }

    @Test fun neuralDenoiseHelpsWithoutWax() {
        NeuralDenoise.init(InstrumentationRegistry.getInstrumentation().targetContext)
        val r = QaReport("neural-denoise")
        var ok = case(r, "dim", 0.18f, 12)
        ok = case(r, "very dark", 0.05f, 12) && ok
        ok = case(r, "very dark, short burst", 0.05f, 4) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun neuralDenoiseSpeed() {
        NeuralDenoise.init(InstrumentationRegistry.getInstrumentation().targetContext)
        val r = QaReport("neural-denoise-speed")
        val onEmulator = android.os.Build.HARDWARE.let { it.contains("ranchu") || it.contains("goldfish") }
        // 3 MP on the emulator (memory), the full 12 MP on the phone
        val (tw, th) = if (onEmulator) 2000 to 1500 else 4000 to 3000
        val rnd = Random(1)
        val n = tw * th
        val y = FloatArray(n) { 60f + 20f * rnd.nextFloat() }; val cb = FloatArray(n) { rnd.nextFloat() - 0.5f }; val cr = FloatArray(n) { rnd.nextFloat() - 0.5f }
        val t0 = System.nanoTime()
        val ran = NeuralDenoise.denoiseYcc(y, cb, cr, tw, th, 8f)
        val ms = (System.nanoTime() - t0) / 1e6
        val per12 = ms * 12_000_000.0 / n
        r.info("${tw}x$th: ${NeuralDenoise.status}; %.0f ms, about %.0f ms per 12 MP%s".format(ms, per12, if (onEmulator) " (emulator)" else ""))
        var ok = r.check("Denoiser loads and runs", ran, NeuralDenoise.status)
        if (!onEmulator) ok = r.metric("Neural denoise time per 12 MP", per12, "ms", 2500.0) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }
}
