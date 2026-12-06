package qa.iq

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.RawStackDeveloper
import app.tono.camera.RawSuperRes
import app.tono.camera.SuperRes
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import qa.film.TestDng
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * RAW super-resolution (25 and 50 MP): a handheld burst of synthetic DNGs with sub-pixel shifts,
 * merged into a bigger Bayer mosaic and developed like the app does. Compared with
 *  - enlarging one developed RAW frame (what you'd get without the merge)
 *  - the JPEG SuperRes merge of the same frames (the old path, still the fallback)
 * and checked for colour against a noise-free frame (a Bayer colour slip shows as a hue shift).
 */
@RunWith(AndroidJUnit4::class)
class RawSuperResQualityTest {

    private val w = 800; private val h = 600
    private val scene by lazy { TestScene(w, h) }
    private val dng by lazy { TestDng(width = w, height = h) }
    private val dir by lazy { File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rawsr").apply { deleteRecursively(); mkdirs() } }

    private fun frame(name: String, sx: Float, sy: Float, rnd: Random, noisy: Boolean = true): File {
        val bytes = dng.build(0.9) { x, y ->
            val fx = x + sx; val fy = y + sy
            val x0 = floor(fx).toInt().coerceIn(0, w - 2); val y0 = floor(fy).toInt().coerceIn(0, h - 2)
            val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
            fun s(a: FloatArray): Double {
                val i = y0 * w + x0
                return ((a[i] * (1 - ax) + a[i + 1] * ax) * (1 - ay) + (a[i + w] * (1 - ax) + a[i + w + 1] * ax) * ay).toDouble()
            }
            val c = doubleArrayOf(s(scene.r), s(scene.g), s(scene.b))
            if (!noisy) c else DoubleArray(3) { k ->
                val e = c[k] * 0.9
                val sigma = sqrt(0.01 * 0.01 * e + 0.003 * 0.003)
                (e + sigma * gauss(rnd)) / 0.9
            }
        }
        return File(dir, "$name.dng").apply { writeBytes(bytes) }
    }

    private fun gauss(rnd: Random): Double {
        val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble()
        return sqrt(-2 * ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)
    }

    private suspend fun developOne(f: File): Bitmap = RawStackDeveloper.develop(app.tono.camera.RawMerge.read(f), softHighlights = false)

    private fun run(scale: Float, frames: Int, name: String) = runBlocking<Unit> {
        val r = QaReport("raw-superres-$name")
        val rnd = Random(5)
        val files = TestScene.handShake(frames, rnd, amp = 2.5f).mapIndexed { i, (sx, sy) -> frame("$name$i", sx, sy, rnd) }
        val clean = developOne(frame("${name}clean", 0f, 0f, rnd, noisy = false))

        val t0 = System.nanoTime()
        val mosaic = RawSuperRes.merge(files, scale)
        val out = RawStackDeveloper.develop(mosaic, softHighlights = false)
        SuperRes.sharpen(out, Tuning.superRes.rawSharpenAmount)
        val ms = (System.nanoTime() - t0) / 1e6

        val single = developOne(files[0])
        val up = Bitmap.createScaledBitmap(single, out.width, out.height, true)
        // The old path: the same frames developed one by one, saved as JPEG, merged by SuperRes
        val jpegs = files.map { f ->
            val b = developOne(f); val o = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.JPEG, 95, o); b.recycle(); o.toByteArray()
        }
        val jsr = SuperRes.merge(jpegs, scale).let { if (it.width == out.width) it else Bitmap.createScaledBitmap(it, out.width, out.height, true) }
        val s = out.width.toDouble() / w
        val cs = clean.width.toDouble() / w

        val frac = 0.22
        fun detail(b: Bitmap) = ImageMetrics.starDetail(b, scene, frac, s, s)
        fun edge(b: Bitmap) = ImageMetrics.edgeRise(b, scene.edgeBox, s, s)
        val hue = scene.colourBoxes.maxOf { bx ->
            val m = ImageMetrics.meanRgb(out, bx, s, s); val c = ImageMetrics.meanRgb(clean, bx, cs, cs)
            fun rel(a: Double, b: Double) = kotlin.math.abs(a - b) / b.coerceAtLeast(0.05)
            maxOf(rel(m[0] / m[1].coerceAtLeast(1.0), c[0] / c[1].coerceAtLeast(1.0)), rel(m[2] / m[1].coerceAtLeast(1.0), c[2] / c[1].coerceAtLeast(1.0)))
        }
        r.info("${out.width}x${out.height} from $frames frames of ${w}x$h, %.0f ms".format(ms))
        r.info("detail: RAW SR %.1f, JPEG SR %.1f, enlarged frame %.1f".format(detail(out), detail(jsr), detail(up)))
        r.info("edge width px: RAW SR %.2f, JPEG SR %.2f, enlarged frame %.2f".format(edge(out), edge(jsr), edge(up)))
        val ok = listOf(
            r.check("Output size", out.width >= (w * scale * 0.97).toInt(), "${out.width}x${out.height} at x$scale"),
            r.metric("Fine detail vs enlarging one frame", detail(out) / detail(up), "x", 1.10, higherIsBetter = true),
            r.metric("Fine detail vs the JPEG SuperRes", detail(out) / detail(jsr), "x", 1.0, higherIsBetter = true),
            r.metric("Edge width vs enlarging one frame", edge(out) / edge(up), "x", 0.95),
            r.metric("Edge width vs the JPEG SuperRes", edge(out) / edge(jsr), "x", 1.05),
            r.metric("Worst colour ratio error vs a clean frame (Bayer colour)", hue, "", 0.05),
        ).all { it }
        listOf(out, up, single, jsr, clean).forEach { it.recycle() }
        dir.deleteRecursively()
        assertTrue("RAW SuperRes $name: " + r.failures.joinToString("; "), ok)
    }

    @Test fun rawSuperRes50MpResolvesMoreDetail() = run(SuperRes.SCALE.toFloat(), SuperRes.FRAMES, "50mp")
    @Test fun rawSuperRes25MpResolvesMoreDetail() = run(SuperRes.MID_SCALE, SuperRes.MID_FRAMES, "25mp")
}
