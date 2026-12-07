package qa.iq

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.SuperRes
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import kotlin.random.Random

/**
 * Multi-frame high resolution (the 25 MP and 50 MP fallback paths): does merging handheld frames
 * really resolve more detail than enlarging one frame?
 */
@RunWith(AndroidJUnit4::class)
class SuperResQualityTest {

    private val w = 1200; private val h = 900
    private val scene by lazy { TestScene(w, h) }

    private fun run(scale: Float, frames: Int, name: String) = runBlocking<Unit> {
        val report = QaReport("superres-$name")
        val rnd = Random(3)
        val burst = TestScene.handShake(frames, rnd, amp = 2.5f).map { (sx, sy) -> scene.frame(sx, sy, 1f, 0.01f, 0.004f, rnd) }
        val single = BitmapFactory.decodeByteArray(burst[0], 0, burst[0].size)
        val t0 = System.nanoTime()
        val out = SuperRes.merge(burst, scale)
        val ms = (System.nanoTime() - t0) / 1e6
        val up = Bitmap.createScaledBitmap(single, out.width, out.height, true)
        val s = out.width.toDouble() / w

        // Detail where the star's spokes are close to the sensor's resolution limit
        val frac = 0.22
        val gain = ImageMetrics.starDetail(out, scene, frac, s, s) / ImageMetrics.starDetail(up, scene, frac, s, s)
        val rise = ImageMetrics.edgeRise(out, scene.edgeBox, s, s) / ImageMetrics.edgeRise(up, scene.edgeBox, s, s)
        val noise = ImageMetrics.noise(out, scene.greyBoxes[2], s, s) / ImageMetrics.noise(up, scene.greyBoxes[2], s, s).coerceAtLeast(0.05)

        val ok = listOf(
            report.check("Output size", out.width >= (w * scale * 0.98).toInt(), "${out.width}x${out.height} from ${w}x$h at x$scale"),
            report.metric("Fine detail vs enlarging one frame", gain, "x", 1.10, higherIsBetter = true),
            report.metric("Edge width vs enlarging one frame", rise, "x", 0.95),
            report.metric("Noise vs enlarging one frame", noise, "x", 1.0),
            report.metric("Merge time ($frames frames)", ms, "ms", 20000.0),
        ).all { it }
        assertTrue("SuperRes $name: " + report.failures.joinToString("; "), ok)
    }

    /**
     * Real handheld bursts: two frames streaked by motion blur (one of them frame 0), every frame
     * turned 0.1-0.2 degrees. Compared with the sharpest single frame enlarged.
     */
    private fun realBurst(frames: Int): Pair<List<ByteArray>, Int> {
        val rnd = Random(7)
        val shake = TestScene.handShake(frames, rnd, amp = 2.5f)
        val burst = shake.mapIndexed { i, (sx, sy) ->
            val rot = (0.1f + 0.1f * rnd.nextFloat()) * (if (rnd.nextBoolean()) 1 else -1)
            scene.frame(sx, sy, 1f, 0.01f, 0.004f, rnd, rotDeg = if (i == 1) 0f else rot, blurPx = when (i) { 0 -> 3f; frames / 2 -> 1.5f; frames - 1 -> 2f; else -> 0f })
        }
        return burst to 1 // frame 1: sharp and straight
    }

    private suspend fun score(burst: List<ByteArray>, sharpIdx: Int, scale: Float): DoubleArray {
        val single = BitmapFactory.decodeByteArray(burst[sharpIdx], 0, burst[sharpIdx].size)
        val t0 = System.nanoTime()
        val out = SuperRes.merge(burst, scale)
        val ms = (System.nanoTime() - t0) / 1e6
        val up = Bitmap.createScaledBitmap(single, out.width, out.height, true)
        val s = out.width.toDouble() / w
        val gain = ImageMetrics.starDetail(out, scene, 0.22, s, s) / ImageMetrics.starDetail(up, scene, 0.22, s, s)
        val rise = ImageMetrics.edgeRise(out, scene.edgeBox, s, s) / ImageMetrics.edgeRise(up, scene.edgeBox, s, s)
        val noise = ImageMetrics.noise(out, scene.greyBoxes[2], s, s) / ImageMetrics.noise(up, scene.greyBoxes[2], s, s).coerceAtLeast(0.05)
        out.recycle(); up.recycle(); single.recycle()
        return doubleArrayOf(gain, rise, noise, ms)
    }

    @Test fun handheldBurstWithBlurAndRotation() = runBlocking<Unit> {
        val report = QaReport("superres-handheld")
        val (burst, sharp) = realBurst(SuperRes.FRAMES)
        val (gain, rise, noise, ms) = score(burst, sharp, SuperRes.SCALE.toFloat()).toList()
        report.info("2x, 3 of ${burst.size} frames motion-blurred 1.5-3 px (incl. frame 0), 0.1-0.2 deg turns: ${SuperRes.lastReport}")
        val ok = listOf(
            report.metric("Fine detail vs the sharpest frame enlarged", gain, "x", 1.0, higherIsBetter = true),
            report.metric("Edge width vs the sharpest frame enlarged", rise, "x", 1.0),
            report.metric("Noise vs the sharpest frame enlarged", noise, "x", 1.0),
            report.metric("Merge time (${burst.size} frames)", ms, "ms", 20000.0),
        ).all { it }
        assertTrue("SuperRes handheld: " + report.failures.joinToString("; "), ok)
    }

    /** Info only: minSharpness and robustBase on the handheld burst. */
    @Test fun sweepHandheldSettings() = runBlocking<Unit> {
        val report = QaReport("superres-handheld-sweep")
        val (burst, sharp) = realBurst(SuperRes.FRAMES)
        val saved = Tuning.superRes
        try {
            for (ms in listOf(0.5f, 0.65f, 0.75f, 0.85f)) for (rb in listOf(5f, 10f, 20f)) {
                Tuning.superRes = saved.copy(minSharpness = ms, robustBase = rb)
                val r = score(burst, sharp, SuperRes.SCALE.toFloat())
                report.info("minSharpness %.2f robustBase %.0f: detail x%.2f, edge x%.2f, noise x%.2f, %.0f ms (%s)".format(ms, rb, r[0], r[1], r[2], r[3], SuperRes.lastReport))
            }
        } finally { Tuning.superRes = saved }
    }

    @Test fun fullResolutionMergeResolvesMoreDetail() = run(SuperRes.SCALE.toFloat(), SuperRes.FRAMES, "2x")
    @Test fun midResolutionMergeResolvesMoreDetail() = run(SuperRes.MID_SCALE, SuperRes.MID_FRAMES, "mid")
}
