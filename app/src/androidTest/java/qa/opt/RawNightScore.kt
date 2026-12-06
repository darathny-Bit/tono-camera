package qa.opt

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.NightMerge
import app.tono.camera.RawMerge
import app.tono.camera.RawStackDeveloper
import app.tono.camera.Tuning
import qa.film.TestDng
import qa.iq.GhostMeasure
import qa.iq.ImageMetrics
import qa.iq.TestScene
import java.io.File
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Scores the RAW path the way the app runs it: RawMerge → RawStackDeveloper → finishBitmap.
 * Two cases, both from synthetic DNG bursts with sensor-like noise (fine per-pixel grain, no JPEG blocks):
 *  - Photo: 3 frames, micro-contrast on, highlights not softened (the standard Photo shot)
 *  - Night: 8 frames, no micro-contrast, soft highlights
 * Each is compared with one frame through the same pipeline; colour against a noise-free frame.
 * The bursts are written once, so every parameter set sees the same files.
 */
class RawNightScore(private val w: Int = 800, private val h: Int = 600) {
    private val scene = TestScene(w, h)
    private val W = w.toDouble(); private val H = h.toDouble()
    private val exposure = 0.18
    private val dng = TestDng(width = w, height = h)
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rawscore").apply { deleteRecursively(); mkdirs() }
    private val objSize = (w * 0.06).toInt()
    private val objY = (h * 0.80).toInt()

    private class Case(val name: String, val still: List<File>, val moving: List<File>, val photo: Boolean)
    private val cases: List<Case>
    private val cleanFile: File

    init {
        val rnd = Random(7)
        fun burst(tag: String, n: Int, mov: Boolean) = TestScene.handShake(n, rnd).mapIndexed { i, (sx, sy) ->
            val box = if (mov) { val x0 = (w * 0.30).toInt() + i * objSize / 2; TestScene.Box(x0, objY, x0 + objSize, objY + objSize) } else null
            frame("$tag$i", if (mov) rnd.nextFloat() - 0.5f else sx, if (mov) rnd.nextFloat() - 0.5f else sy, rnd, box)
        }
        cases = listOf(
            Case("photo", burst("p", 3, false), burst("pm", 3, true), photo = true),
            Case("night", burst("n", 8, false), burst("nm", 8, true), photo = false),
        )
        cleanFile = frame("clean", 0f, 0f, rnd, null, noisy = false)
    }

    /** One DNG of the scene shifted by (sx, sy) with shot and read noise, like a dim indoor RAW. */
    private fun frame(name: String, sx: Float, sy: Float, rnd: Random, moving: TestScene.Box?, noisy: Boolean = true): File {
        val bytes = dng.build(exposure) { x, y ->
            val fx = x + sx; val fy = y + sy
            val x0 = floor(fx).toInt().coerceIn(0, w - 2); val y0 = floor(fy).toInt().coerceIn(0, h - 2)
            val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
            fun s(a: FloatArray): Double {
                val i = y0 * w + x0
                return ((a[i] * (1 - ax) + a[i + 1] * ax) * (1 - ay) + (a[i + w] * (1 - ax) + a[i + w + 1] * ax) * ay).toDouble()
            }
            var c = doubleArrayOf(s(scene.r), s(scene.g), s(scene.b))
            if (moving != null && scene.inBox(x, y, moving)) c = doubleArrayOf(0.95, 0.9, 0.2)
            if (!noisy) c else DoubleArray(3) { k ->
                val e = c[k] * exposure
                val sigma = sqrt(0.06 * 0.06 * e + 0.012 * 0.012)
                (e + sigma * gauss(rnd)) / exposure
            }
        }
        return File(dir, "$name.dng").apply { writeBytes(bytes) }
    }

    private fun gauss(rnd: Random): Double {
        val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble()
        return sqrt(-2 * ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)
    }

    private suspend fun develop(files: List<File>, photo: Boolean): Bitmap {
        val (raw, eff) = RawMerge.merge(files)
        val dev = RawStackDeveloper.develop(raw, softHighlights = !photo)
        val micro = if (photo) Tuning.night.microContrast else 0f
        val fusion = if (photo) Tuning.night.fusionPhoto else Tuning.night.fusionNight
        return NightMerge.finishBitmap(dev, eff, false, false, micro, fusion, neural = !photo)
    }

    data class Result(val score: Double, val metrics: Map<String, Double>, val ms: Double)

    private fun snr(b: Bitmap, sx: Double, sy: Double) = scene.greyBoxes.drop(1).map { bx ->
        ImageMetrics.meanRgb(b, bx, sx, sy).average() / ImageMetrics.noise(b, bx, sx, sy).coerceAtLeast(0.05)
    }.average()

    private fun hueError(b: Bitmap, ref: Bitmap, sx: Double, sy: Double, rx: Double, ry: Double) = scene.colourBoxes.map { bx ->
        val m = ImageMetrics.meanRgb(b, bx, sx, sy); val c = ImageMetrics.meanRgb(ref, bx, rx, ry)
        fun rel(a: Double, b: Double) = kotlin.math.abs(a - b) / b.coerceAtLeast(0.05)
        (rel(m[0] / m[1].coerceAtLeast(1.0), c[0] / c[1].coerceAtLeast(1.0)) + rel(m[2] / m[1].coerceAtLeast(1.0), c[2] / c[1].coerceAtLeast(1.0))) / 2
    }.average()

    // References depend on Tuning too (finishBitmap runs on them), so they are rebuilt with each parameter set.
    suspend fun measure(): Result {
        val all = linkedMapOf<String, Double>()
        var score = 0.0
        var ms = 0.0
        for (c in cases) {
            val single = develop(c.still.take(1), c.photo)
            val clean = develop(listOf(cleanFile), c.photo)
            val t0 = System.nanoTime()
            val out = develop(c.still, c.photo)
            ms += (System.nanoTime() - t0) / 1e6
            val sx = out.width / W; val sy = out.height / H
            val s1x = single.width / W; val s1y = single.height / H
            val cx = clean.width / W; val cy = clean.height / H
            val snrGain = snr(out, sx, sy) / snr(single, s1x, s1y)
            val edge = (ImageMetrics.edgeRise(out, scene.edgeBox, sx, sy) / sx) / (ImageMetrics.edgeRise(clean, scene.edgeBox, cx, cy) / cx)
            val detail = ImageMetrics.starDetail(out, scene, 0.35, sx, sy) / ImageMetrics.starDetail(clean, scene, 0.35, cx, cy)
            val hue = hueError(out, clean, sx, sy, cx, cy)
            out.recycle(); single.recycle(); clean.recycle()

            val mov = develop(c.moving, c.photo)
            val msx = mov.width / W; val msy = mov.height / H
            val trail = TestScene.Box((W * 0.30).toInt(), objY, (W * 0.30).toInt() + objSize * (c.moving.size / 2 + 2), objY + objSize)
            val ghost = GhostMeasure.measure(mov, trail, objSize, msx, msy).ratio
            mov.recycle()

            // Ideal SNR gain is sqrt(frames); score it against that so both cases weigh the same.
            val ideal = sqrt(c.still.size.toDouble())
            score += ln(snrGain.coerceAtLeast(0.1)) / ln(ideal) +
                detail.coerceAtMost(1.1) -
                1.5 * (edge - 1.0).coerceAtLeast(0.0) -
                ghost -
                3.0 * hue
            all += mapOf("${c.name} snrGain" to snrGain, "${c.name} edge" to edge, "${c.name} detail" to detail,
                "${c.name} ghost" to ghost, "${c.name} hue" to hue)
        }
        return Result(score, all, ms)
    }
}
