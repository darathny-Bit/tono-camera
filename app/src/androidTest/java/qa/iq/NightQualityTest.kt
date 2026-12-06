package qa.iq

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.NightMerge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import kotlin.random.Random

/**
 * Night mode image quality on a synthetic dark, handheld burst with a known clean answer.
 * Runs on the emulator in CI and on the phone (scripts/phone-full-test.sh).
 */
@RunWith(AndroidJUnit4::class)
class NightQualityTest {

    companion object {
        // Small enough for the CI emulator; the phone run uses the same size so numbers compare.
        const val W = 1600; const val H = 1200
        const val FRAMES = 12
        const val EXPOSURE = 0.18f      // a dim scene
        const val SHOT = 0.06f; const val READ = 0.012f
    }

    private val scene by lazy { TestScene(W, H) }

    private fun snr(bmp: Bitmap, sx: Double, sy: Double): Double =
        scene.greyBoxes.drop(1).map { bx -> // skip the darkest patch, it is mostly read noise
            val m = ImageMetrics.meanRgb(bmp, bx, sx, sy).average()
            m / ImageMetrics.noise(bmp, bx, sx, sy).coerceAtLeast(0.05)
        }.average()

    /** Hue fidelity: chromaticity (r/g, b/g) error per colour patch, as a fraction. Brightness changes don't count. */
    private fun chromaError(bmp: Bitmap, sx: Double, sy: Double): Double =
        scene.colourBoxes.indices.map { k ->
            val m = ImageMetrics.meanRgb(bmp, scene.colourBoxes[k], sx, sy)
            val c = scene.colours[k]
            // Compare in gamma space: encode the scene colours the same way the frames were
            val e = { v: Float -> TestScene.encode(v * EXPOSURE) }
            val gr = e(c[0]) / e(c[1]); val gb = e(c[2]) / e(c[1])
            val rg = m[0] / m[1].coerceAtLeast(1.0); val bg = m[2] / m[1].coerceAtLeast(1.0)
            (kotlin.math.abs(rg - gr) / gr + kotlin.math.abs(bg - gb) / gb) / 2
        }.average()

    @Test fun nightMergeImprovesNoiseKeepsDetailAndColour() = runBlocking {
        val report = QaReport("night-quality")
        val rnd = Random(42)
        val shakes = TestScene.handShake(FRAMES, rnd)
        val frames = shakes.map { (sx, sy) -> scene.frame(sx, sy, EXPOSURE, SHOT, READ, rnd) }
        val single = BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size)

        val heapBefore = Debug.getNativeHeapAllocatedSize() + Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val t0 = System.nanoTime()
        val merged = NightMerge.merge(frames)
        val ms = (System.nanoTime() - t0) / 1e6
        val heapAfter = Debug.getNativeHeapAllocatedSize() + Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val sx = merged.width.toDouble() / W; val sy = merged.height.toDouble() / H

        val snrGain = snr(merged, sx, sy) / snr(single, 1.0, 1.0)
        val riseSingle = ImageMetrics.edgeRise(single, scene.edgeBox, 1.0, 1.0)
        val riseMerged = ImageMetrics.edgeRise(merged, scene.edgeBox, sx, sy) / sx
        val detailRatio = ImageMetrics.starDetail(merged, scene, 0.35, sx, sy) / ImageMetrics.starDetail(single, scene, 0.35, 1.0, 1.0)
        val chroma = chromaError(merged, sx, sy)
        val stopsSingle = ImageMetrics.gradientStops(single, scene, 1.0, 1.0)
        val stopsMerged = ImageMetrics.gradientStops(merged, scene, sx, sy)

        val ok = listOf(
            report.metric("Noise: signal-to-noise gain over one frame ($FRAMES frames)", snrGain, "x", 2.5, higherIsBetter = true),
            report.metric("Sharpness: edge width vs one frame", riseMerged / riseSingle, "x", 1.25),
            report.metric("Fine detail kept vs one frame (Siemens star)", detailRatio, "x", 0.85, higherIsBetter = true),
            report.metric("Colour: hue error on colour patches", chroma * 100, "%", 8.0),
            report.metric("Dynamic range: usable stops in gradient", stopsMerged, "stops", stopsSingle + 0.5, higherIsBetter = true),
            report.metric("Merge time (${W}x$H, $FRAMES frames)", ms, "ms", 15000.0),
            report.metric("Extra memory during merge", (heapAfter - heapBefore) / 1e6, "MB", 400.0),
        ).all { it }
        report.info("one frame: %.1f stops, edge %.1f px".format(stopsSingle, riseSingle))
        assertTrue("Night quality: " + report.failures.joinToString("; "), ok)
    }

    @Test fun nightMergeDoesNotGhostMovingSubjects() = runBlocking {
        val report = QaReport("night-ghosting")
        val rnd = Random(7)
        val size = (W * 0.05).toInt()
        val y0 = (H * 0.80).toInt()
        val frames = (0 until FRAMES).map { i ->
            val x0 = (W * 0.30).toInt() + i * size / 2 // moves half its width per frame
            scene.frame(rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f, EXPOSURE, SHOT, READ, rnd,
                moving = TestScene.Box(x0, y0, x0 + size, y0 + size))
        }
        val merged = NightMerge.merge(frames)
        val sx = merged.width.toDouble() / W; val sy = merged.height.toDouble() / H
        val trail = TestScene.Box((W * 0.30).toInt(), y0, (W * 0.30).toInt() + size * (FRAMES + 2) / 2, y0 + size)
        // Count object-coloured pixels across the whole trail: one clean copy is about size*size.
        var objectPx = 0; var faintPx = 0
        for (y in (trail.y0 * sy).toInt() until (trail.y1 * sy).toInt()) for (x in (trail.x0 * sx).toInt() until (trail.x1 * sx).toInt()) {
            val c = merged.getPixel(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            val yellowness = (r + g) / 2 - b
            if (yellowness > 60) objectPx++ else if (yellowness > 15) faintPx++
        }
        val copies = objectPx / (size * size * sx * sy)
        val ghost = faintPx / (size * size * sx * sy)
        val ok = report.metric("Moving subject: solid copies in the photo", copies, "copies", 1.3) and
            report.metric("Moving subject: faint ghost trail", ghost, "object areas", 0.5)
        assertTrue("Night ghosting: " + report.failures.joinToString("; "), ok)
    }
}
