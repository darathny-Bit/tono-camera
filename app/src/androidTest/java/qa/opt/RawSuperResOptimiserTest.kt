package qa.opt

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.RawMerge
import app.tono.camera.RawStackDeveloper
import app.tono.camera.RawSuperRes
import app.tono.camera.SuperRes
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import qa.film.TestDng
import qa.iq.ImageMetrics
import qa.iq.TestScene
import java.io.File
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Grid sweep of the RAW super-res splat width (rawSplatSigma) and its sharpening (rawSharpenAmount)
 * at 25 and 50 MP on a handheld synthetic DNG burst. Score: fine detail on the Siemens star vs
 * enlarging one frame, minus noise growth and edge-width growth. Results: files/qa/raw-superres-optimiser.md
 */
@RunWith(AndroidJUnit4::class)
class RawSuperResOptimiserTest {
    private val w = 800; private val h = 600
    private val scene = TestScene(w, h)
    private val dng = TestDng(width = w, height = h)
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rawsr-opt").apply { deleteRecursively(); mkdirs() }

    private fun gauss(rnd: Random): Double { val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble(); return sqrt(-2 * ln(u1)) * kotlin.math.cos(2 * Math.PI * u2) }

    private fun burst(n: Int, tag: String): List<File> {
        val rnd = Random(5)
        return TestScene.handShake(n, rnd, amp = 2.5f).mapIndexed { i, (sx, sy) ->
            File(dir, "$tag$i.dng").apply { writeBytes(dng.build(0.9) { x, y ->
                val fx = x + sx; val fy = y + sy
                val x0 = floor(fx).toInt().coerceIn(0, w - 2); val y0 = floor(fy).toInt().coerceIn(0, h - 2)
                val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
                fun s(a: FloatArray): Double { val k = y0 * w + x0; return ((a[k] * (1 - ax) + a[k + 1] * ax) * (1 - ay) + (a[k + w] * (1 - ax) + a[k + w + 1] * ax) * ay).toDouble() }
                DoubleArray(3) { c -> val e = s(listOf(scene.r, scene.g, scene.b)[c]) * 0.9; (e + sqrt(0.0001 * e + 0.000009) * gauss(rnd)) / 0.9 }
            }) }
        }
    }

    @Test fun sweepRawSuperRes() = runBlocking<Unit> {
        val r = QaReport("raw-superres-optimiser")
        val original = Tuning.superRes
        try {
            for ((name, scale, frames) in listOf(Triple("25mp", SuperRes.MID_SCALE, SuperRes.MID_FRAMES), Triple("50mp", SuperRes.SCALE.toFloat(), SuperRes.FRAMES))) {
                val files = burst(frames, name)
                val single = RawStackDeveloper.develop(RawMerge.read(files[0]), softHighlights = false)
                var bestS = -1e9; var best = ""
                for (sigma in listOf(0.4f, 0.5f, 0.6f, 0.75f, 0.9f)) {
                    Tuning.superRes = original.copy(rawSplatSigma = sigma)
                    val mosaic = RawSuperRes.merge(files, scale)
                    val big = mosaic.width.toLong() * mosaic.height > 30_000_000L
                    val base = RawStackDeveloper.develop(mosaic, softHighlights = false, chroma = !big)
                    val up = Bitmap.createScaledBitmap(single, base.width, base.height, true)
                    val s = base.width.toDouble() / w
                    val dUp = ImageMetrics.starDetail(up, scene, 0.22, s, s); val eUp = ImageMetrics.edgeRise(up, scene.edgeBox, s, s)
                    val nUp = ImageMetrics.noise(up, scene.greyBoxes[2], s, s).coerceAtLeast(0.05)
                    for (amount in listOf(0.6f, 0.8f, 1.0f, 1.3f, 1.6f, 2.0f)) {
                        val b = base.copy(Bitmap.Config.ARGB_8888, true)
                        SuperRes.sharpen(b, amount)
                        val detail = ImageMetrics.starDetail(b, scene, 0.22, s, s) / dUp
                        val edge = ImageMetrics.edgeRise(b, scene.edgeBox, s, s) / eUp
                        val noise = ImageMetrics.noise(b, scene.greyBoxes[2], s, s) / nUp
                        val score = detail - 0.5 * (noise - 1).coerceAtLeast(0.0) - 0.5 * (edge - 1).coerceAtLeast(0.0)
                        r.info("$name sigma %.2f sharpen %.1f: detail x%.2f, edge x%.2f, noise x%.2f, score %.3f".format(sigma, amount, detail, edge, noise, score))
                        if (score > bestS) { bestS = score; best = "rawSplatSigma %.2f, rawSharpenAmount %.1f (detail x%.2f, edge x%.2f, noise x%.2f)".format(sigma, amount, detail, edge, noise) }
                        b.recycle()
                    }
                    base.recycle(); up.recycle()
                }
                r.info("$name best: $best (shipped: rawSplatSigma ${original.rawSplatSigma}, rawSharpenAmount ${original.rawSharpenAmount})")
                single.recycle()
            }
            r.check("Sweep finished", true)
        } finally { Tuning.superRes = original; dir.deleteRecursively() }
    }
}
