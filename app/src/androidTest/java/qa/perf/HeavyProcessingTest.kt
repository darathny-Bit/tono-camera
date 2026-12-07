package qa.perf

import android.graphics.Bitmap
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.NightMerge
import app.tono.camera.RawStackDeveloper
import app.tono.camera.RawSuperRes
import app.tono.camera.SuperRes
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import qa.film.TestDng
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * Full-size processing time and peak memory on the phone (skipped on emulators, which have too
 * little memory for 50 MP): RAW super-resolution at 25 and 50 MP from 12.5 MP DNGs, and the local
 * tone mapping step on a 12 MP photo.
 */
@RunWith(AndroidJUnit4::class)
class HeavyProcessingTest {

    private val onEmulator = android.os.Build.HARDWARE.let { it.contains("ranchu") || it.contains("goldfish") }
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    /** Runs [block] while sampling whole-app memory; returns (ms, peak MB above the start). */
    private fun measure(block: suspend () -> Unit): Pair<Double, Double> {
        System.gc(); Thread.sleep(300)
        val base = Debug.getPss() / 1024.0
        var peak = base
        val on = AtomicBoolean(true)
        val t = Thread { while (on.get()) { peak = maxOf(peak, Debug.getPss() / 1024.0); Thread.sleep(100) } }.apply { start() }
        val t0 = System.nanoTime()
        runBlocking { block() }
        val ms = (System.nanoTime() - t0) / 1e6
        on.set(false); t.join()
        return ms to (peak - base)
    }

    private fun rawSr(scale: Float, frames: Int, name: String, budgetMs: Double, budgetMb: Double) {
        assumeFalse("Full-size RAW super-res is measured on the phone only", onEmulator)
        val r = QaReport("raw-superres-speed-$name")
        val w = 4080; val h = 3072
        val dng = TestDng(width = w, height = h)
        val dir = File(ctx.cacheDir, "rawsr-speed").apply { deleteRecursively(); mkdirs() }
        val files = (0 until frames).map { i ->
            val sx = 1.7f * sin(i * 0.7f); val sy = 1.1f * sin(i * 0.5f + 1f)
            File(dir, "$i.dng").apply {
                writeBytes(dng.build(0.6) { x, y ->
                    val v = 0.4 + 0.3 * sin((x + sx) * 0.9) * sin((y + sy) * 0.7)
                    doubleArrayOf(v, v * 0.9, v * 0.8)
                })
            }
        }
        var size = ""
        val (ms, mb) = measure {
            val mosaic = RawSuperRes.merge(files, scale)
            val big = mosaic.width.toLong() * mosaic.height > 30_000_000L
            val dev = RawStackDeveloper.develop(mosaic, softHighlights = false, chroma = !big)
            SuperRes.sharpen(dev, Tuning.superRes.rawSharpenAmount)
            size = "${dev.width}x${dev.height}"
            dev.recycle()
        }
        dir.deleteRecursively()
        r.info("$size from $frames RAW frames")
        val ok = r.metric("RAW super-res $name time", ms, "ms", budgetMs) and
            r.metric("RAW super-res $name peak memory", mb, "MB", budgetMb)
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun rawSuperRes25Mp() = rawSr(SuperRes.MID_SCALE, SuperRes.MID_FRAMES, "25mp", 8000.0, 1200.0)
    @Test fun rawSuperRes50Mp() = rawSr(SuperRes.SCALE.toFloat(), SuperRes.FRAMES, "50mp", 15000.0, 1800.0)

    /**
     * The standard Photo shot's processing, step by step, on three 12.5 MP synthetic DNGs:
     * RAW merge, develop, finish (denoise, micro-contrast, local tone mapping). Runs on the
     * emulator too (times there are info only), so slow steps show up in CI.
     */
    @Test fun photoPipelineStagesAt12Mp() {
        val r = QaReport("photo-pipeline-stages")
        val w = 4080; val h = 3072
        val dng = TestDng(width = w, height = h)
        val dir = File(ctx.cacheDir, "photo-stages").apply { deleteRecursively(); mkdirs() }
        val rnd = kotlin.random.Random(1)
        val files = (0 until Tuning.night.photoFrames).map { i ->
            File(dir, "$i.dng").apply {
                writeBytes(dng.build(0.3) { x, y ->
                    val v = 0.35 + 0.25 * sin(x * 0.05) * sin(y * 0.04) + 0.02 * (rnd.nextDouble() - 0.5)
                    doubleArrayOf(v, v * 0.95, v * 0.85)
                })
            }
        }
        var mergeMs = 0.0; var devMs = 0.0; var finishMs = 0.0
        val (totalMs, mb) = measure {
            var t = System.nanoTime()
            val (merged, eff) = app.tono.camera.RawMerge.merge(files)
            mergeMs = (System.nanoTime() - t) / 1e6; t = System.nanoTime()
            val dev = RawStackDeveloper.develop(merged, softHighlights = false)
            devMs = (System.nanoTime() - t) / 1e6; t = System.nanoTime()
            val out = NightMerge.finishBitmap(dev, eff, false, false, Tuning.night.microContrast, Tuning.night.fusionPhoto)
            finishMs = (System.nanoTime() - t) / 1e6
            if (out !== dev) out.recycle(); dev.recycle()
        }
        dir.deleteRecursively()
        r.info("12.5 MP, ${files.size} frames: merge %.0f ms, develop %.0f ms, finish %.0f ms, total %.0f ms, peak +%.0f MB%s"
            .format(mergeMs, devMs, finishMs, totalMs, mb, if (onEmulator) " (emulator)" else ""))
        if (onEmulator) return
        val ok = r.metric("Photo processing at 12 MP (merge + develop + finish)", totalMs, "ms", 2500.0) and
            r.metric("Photo processing peak memory", mb, "MB", 700.0)
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun toneFusionAt12Mp() {
        assumeFalse("12 MP timing is measured on the phone only", onEmulator)
        val r = QaReport("tone-fusion-speed")
        val w = 4080; val h = 3072
        fun bmp(): Bitmap = qa.iq.ToneFusionQualityTest.sceneBitmap(w, h)
        val a = bmp()
        val (offMs, _) = measure { NightMerge.finishBitmap(a, 3f, false, false, 0f, 0f).let { if (it !== a) it.recycle() } }
        val b = bmp()
        val (onMs, mb) = measure { NightMerge.finishBitmap(b, 3f, false, false, 0f, Tuning.night.fusionPhoto).let { if (it !== b) it.recycle() } }
        a.recycle(); b.recycle()
        r.info("finishBitmap 12 MP: %.0f ms without fusion, %.0f ms with".format(offMs, onMs))
        val ok = r.metric("Extra time for local tone mapping at 12 MP", onMs - offMs, "ms", 400.0) and
            r.metric("Peak memory, finish step with fusion", mb, "MB", 600.0)
        assertTrue(r.failures.joinToString("\n"), ok)
    }
}
