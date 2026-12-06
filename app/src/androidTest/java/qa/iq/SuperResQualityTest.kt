package qa.iq

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.SuperRes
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

    @Test fun fullResolutionMergeResolvesMoreDetail() = run(SuperRes.SCALE.toFloat(), SuperRes.FRAMES, "2x")
    @Test fun midResolutionMergeResolvesMoreDetail() = run(SuperRes.MID_SCALE, SuperRes.MID_FRAMES, "mid")
}
